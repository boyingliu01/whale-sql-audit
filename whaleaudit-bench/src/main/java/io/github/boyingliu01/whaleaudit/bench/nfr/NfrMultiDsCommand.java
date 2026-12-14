package io.github.boyingliu01.whaleaudit.bench.nfr;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import javax.management.MBeanServer;
import javax.management.ObjectName;
import java.lang.management.ManagementFactory;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 多数据源放大与 dsId 冲突（R01 / R13）。
 *
 * <p>验证三件事：每个连接池是否有独立 MBean、销毁其中一个是否影响其它、
 * 以及 dsId 重复时文档承诺的「后注册失败、降级为仅周期日志」是否真的发生。</p>
 */
final class NfrMultiDsCommand {

    private static final String METRICS_LOGGER = "io.github.boyingliu01.whaleaudit.metrics.AuditMetrics";
    private static final String[] IDS = {"nfr-a", "nfr-b", "nfr-c"};
    private static final int SCHEMA_ROWS = 200;
    private static final long RESIDUAL_WAIT_MILLIS = 10000L;
    private static final long RESIDUAL_POLL_MILLIS = 50L;

    private NfrMultiDsCommand() {
    }

    /**
     * 两个数据源用同一个 id：必须各自独立建 MBean，并留下一条冲突 WARN。
     *
     * <p>挂 appender / 调日志级别也要进 try：任一步抛异常时，前面已改过的环境必须还原。</p>
     */
    private static NfrOut.Case duplicateIdScenario(NfrOptions options) throws Exception {
        NfrDb first = null;
        NfrDb second = null;
        ListAppender<ILoggingEvent> dupLog = null;
        Level[] previousLevels = null;
        try {
            dupLog = NfrLogs.attach(METRICS_LOGGER);
            previousLevels = NfrLogs.enableWarn(METRICS_LOGGER);
            first = open(options, "nfr-dup");
            second = open(options, "nfr-dup");
            return duplicateId(first, second, dupLog);
        } finally {
            if (dupLog != null) {
                NfrLogs.detach(dupLog, METRICS_LOGGER);
            }
            if (previousLevels != null) {
                NfrLogs.restore(new String[]{METRICS_LOGGER}, previousLevels);
            }
            close(second);
            close(first);
        }
    }

    static int run(String[] args) throws Exception {
        NfrOptions options = NfrOptions.parse(args, 1);
        options.override("threads", "1");
        List<NfrOut.Case> cases = new ArrayList<NfrOut.Case>();
        List<NfrDb> dbs = new ArrayList<NfrDb>();
        String dbVersion = "unknown";
        try {
            for (String id : IDS) {
                dbs.add(open(options, id));
            }
            dbVersion = dbs.get(0).databaseVersion();
            dbs.get(0).ensureSchema(SCHEMA_ROWS, false);
            cases.add(independentBeans(dbs));
            cases.add(destroyIsolation(dbs));
        } finally {
            for (NfrDb db : dbs) {
                close(db);
            }
        }
        cases.add(duplicateIdScenario(options));
        cases.add(residual());
        NfrJson json = new NfrJson().beginObject()
                .field("kind", "multids-matrix")
                .raw("env", NfrEnv.fingerprint(options, dbVersion).toString())
                .raw("scenarios", NfrOut.cases(cases).toString())
                .objectStart("summary")
                .field("total", cases.size())
                .field("passed", NfrOut.passed(cases))
                .field("allPassed", NfrOut.passed(cases) == cases.size())
                .endObject()
                .endObject();
        NfrOut.write(options, json.toString());
        NfrConsole.print(json.toString());
        return NfrOut.passed(cases) == cases.size() ? 0 : 2;
    }

    // ---------------------------------------------------------------- 用例

    private static NfrOut.Case independentBeans(List<NfrDb> dbs) {
        try {
            List<Long> counts = new ArrayList<Long>();
            for (NfrDb db : dbs) {
                Long before = evaluations(dataSourceId(db));
                executeViolation(db);
                Long after = evaluations(dataSourceId(db));
                counts.add(before == null || after == null ? null : Long.valueOf(after.longValue() - before.longValue()));
            }
            boolean eachOne = true;
            for (Long value : counts) {
                eachOne = eachOne && value != null && value.longValue() == 1L;
            }
            NfrJson obs = new NfrJson().beginObject()
                    .field("metricsBeans", NfrJmx.countByType("Metrics"))
                    .field("evaluationsPerDs", counts.toString())
                    .endObject();
            return new NfrOut.Case("MULTIDS/independent-beans", "每个数据源独立 MBean 且计数不串扰",
                    eachOne && NfrJmx.countByType("Metrics") == IDS.length,
                    eachOne ? "三个数据源计数各自为 1" : "计数串扰或 MBean 缺失", obs);
        } catch (Exception e) {
            return NfrOut.Case.failed("MULTIDS/independent-beans", "每个数据源独立 MBean 且计数不串扰", e);
        }
    }

    private static NfrOut.Case destroyIsolation(List<NfrDb> dbs) {
        try {
            close(dbs.get(1));
            dbs.set(1, null); // 已在用例内销毁，finally 不再二次 close
            Set<ObjectName> remaining = NfrJmx.beans();
            boolean destroyedGone = !hasDs(remaining, IDS[1]);
            boolean othersAlive = hasDs(remaining, IDS[0]) && hasDs(remaining, IDS[2]);
            NfrJson obs = new NfrJson().beginObject()
                    .field("destroyedStillRegistered", !destroyedGone)
                    .field("remainingDs", dsList(remaining).toString())
                    .endObject();
            return new NfrOut.Case("MULTIDS/destroy-isolation", "销毁一个数据源不影响其它",
                    destroyedGone && othersAlive,
                    destroyedGone && othersAlive ? "被销毁数据源的 MBean 已注销，其余仍在" : "注销或隔离失败", obs);
        } catch (Exception e) {
            return NfrOut.Case.failed("MULTIDS/destroy-isolation", "销毁一个数据源不影响其它", e);
        }
    }

    /**
     * 两个数据源用同一个 dsId：后注册方必须告警并降级为仅周期日志。
     * JMX 只能看到先注册方（计数 = 1），第二份计数不合并——这是「告警可见、指标不可见」的
     * 已知边界，运维靠唯一 dsId 规避，用例把它钉成契约。
     */
    private static NfrOut.Case duplicateId(NfrDb first, NfrDb second, ListAppender<ILoggingEvent> appender) {
        try {
            executeViolation(first);
            executeViolation(second);
            boolean warned = false;
            for (String message : NfrLogs.messages(appender, METRICS_LOGGER)) {
                warned = warned || message.contains("ObjectName 冲突");
            }
            Long visible = evaluations("nfr-dup");
            long beans = NfrJmx.countByType("Metrics");
            NfrJson obs = new NfrJson().beginObject()
                    .field("conflictWarned", warned)
                    .field("visibleCounter", visible == null ? -1L : visible.longValue())
                    .field("metricsBeans", beans)
                    .endObject();
            boolean passed = warned && beans == 1L && visible != null && visible.longValue() == 1L;
            return new NfrOut.Case("MULTIDS/duplicate-id", "dsId 重复时后者注册失败并告警",
                    passed,
                    !warned ? "未观察到 ObjectName 冲突告警"
                            : passed ? "后注册方告警并降级，JMX 只保留先注册方（计数不合并）"
                                    : "告警了但状态与预期不符", obs);
        } catch (Exception e) {
            return NfrOut.Case.failed("MULTIDS/duplicate-id", "dsId 重复时后者注册失败并告警", e);
        }
    }

    private static NfrOut.Case residual() {
        long start = System.currentTimeMillis();
        long threads = whaleThreads();
        long beans = beanCountQuietly();
        // 回收是异步的（连接池后台线程、JMX 注销），关完立刻断言会把正常收尾判成残留
        while ((threads != 0L || beans != 0L)
                && System.currentTimeMillis() - start < RESIDUAL_WAIT_MILLIS) {
            if (!pause(RESIDUAL_POLL_MILLIS)) {
                break;
            }
            threads = whaleThreads();
            beans = beanCountQuietly();
        }
        long waited = System.currentTimeMillis() - start;
        NfrJson obs = new NfrJson().beginObject()
                .field("whaleThreads", threads)
                .field("metricsBeans", beans)
                .field("waitedMillis", waited)
                .endObject();
        boolean passed = threads == 0L && beans == 0L;
        return new NfrOut.Case("MULTIDS/residual", "全部销毁后无遗留线程与 MBean",
                passed,
                passed ? "线程与 MBean 均已回收"
                        : threads == 0L ? "MBean 有残留" : "存在遗留线程", obs);
    }

    // ------------------------------------------------------------ 工具方法

    private static NfrDb open(NfrOptions options, String dsId) throws SQLException {
        NfrOptions perDs = options.copy();
        perDs.override("ds-id", dsId);
        return NfrDb.open(perDs, NfrDb.Mode.L2);
    }

    private static String dataSourceId(NfrDb db) {
        return db == null ? "" : db.dataSourceId();
    }

    private static void executeViolation(NfrDb db) throws SQLException {
        String sql = "SELECT id FROM " + NfrDb.TABLE + " WHERE order_no LIKE '%" + System.nanoTime() + "%'";
        try (Connection connection = db.dataSource().getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static Long evaluations(String dsId) {
        MBeanServer server = ManagementFactory.getPlatformMBeanServer();
        try {
            ObjectName name = new ObjectName("whale.audit:type=Metrics,ds=" + ObjectName.quote(dsId));
            Object value = server.getAttribute(name, "TotalEvaluations");
            return value instanceof Number ? Long.valueOf(((Number) value).longValue()) : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean hasDs(Set<ObjectName> beans, String dsId) {
        for (ObjectName name : beans) {
            String quoted = name.getKeyProperty("ds");
            if (quoted != null && quoted.replace("\"", "").equals(dsId)) {
                return true;
            }
        }
        return false;
    }

    private static List<String> dsList(Set<ObjectName> beans) {
        List<String> ids = new ArrayList<String>();
        for (ObjectName name : beans) {
            String ds = name.getKeyProperty("ds");
            if (ds != null) {
                ids.add(ds.replace("\"", ""));
            }
        }
        return ids;
    }

    private static long whaleThreads() {
        long count = 0;
        for (Thread thread : Thread.getAllStackTraces().keySet()) {
            if (thread.getName().startsWith("whale")) {
                count++;
            }
        }
        return count;
    }

    private static long beanCountQuietly() {
        try {
            return NfrJmx.countByType("Metrics");
        } catch (Exception e) {
            return -1L;
        }
    }

    /** @return false 表示等待被打断，调用方应停止轮询 */
    private static boolean pause(long millis) {
        try {
            Thread.sleep(millis);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static void close(NfrDb db) {
        if (db != null) {
            db.close();
        }
    }
}
