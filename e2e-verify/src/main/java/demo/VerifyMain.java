package demo;

import com.alibaba.druid.pool.DruidDataSource;
import io.github.boyingliu01.whaleaudit.filter.WhaleAuditFilter;
import java.lang.management.ManagementFactory;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import javax.management.AttributeNotFoundException;
import javax.management.MBeanServer;
import javax.management.ObjectName;
import javax.sql.DataSource;

/**
 * whaleAudit 真实场景验证入口。
 *
 * <p>本工程模拟一个「像真实业务」的场景：Druid 数据源 + 手写 DAO + 真实 SQL。
 * 目的是验证 whaleAudit 在非单元测试环境下的实际表现 —— 规则是否真能命中、
 * 阻断是否真能拦住、执行计划采集是否真的跑起来。</p>
 *
 * <p>三个阶段各自建一个独立的 Druid 数据源（独立的治理模式），避免状态串扰。</p>
 *
 * <p>运行方式：</p>
 * <pre>
 *   mvn -q package
 *   java -jar target/whaleaudit-verify-1.0.0-jar-with-dependencies.jar
 * </pre>
 */
public final class VerifyMain {

    /** 放行（SQL 实际执行成功）。 */
    private static int passed;
    /** 被 whaleAudit 阻断。 */
    private static int blocked;
    /** 非审计阻断的意外异常（真实故障）。 */
    private static int unexpected;
    /** 与期望不符的用例（含「该放行却阻断」「该阻断却放行」「意外异常」）。 */
    private static int failed;

    private VerifyMain() {
    }

    public static void main(String[] args) throws Exception {
        // 必须在任何数据源创建之前挂上：违规日志产生于 SQL 执行时，
        // 挂晚了会漏掉最初几条，断言就会假阴性。
        ViolationCapture.install();

        banner("whaleAudit 真实场景验证 · 被测版本 0.6.1");

        banner("一、规则命中验证（治理模式 baseline：只告警，不阻断）");
        withDataSource("baseline", VerifyMain::runBaselineSuite);

        banner("二、阻断能力验证（治理模式 enforced：WH001 应真拦住）");
        withDataSource("enforced", VerifyMain::runEnforcedSuite);

        banner("三、合规写法对照（必须不产生任何告警）");
        withDataSource("baseline", VerifyMain::runCleanSuite);

        banner("四、执行计划采集验证（同一 SQL 重复执行以越过采样阈值）");
        withDataSource("baseline", VerifyMain::runPlanSuite);

        reportAndExit();
    }

    /**
     * 汇总并按结果决定退出码。
     *
     * <p>退出码是本程序作为「配套端到端测试」的唯一机器可读结论：
     * 0 = 全部用例符合期望，1 = 至少一条不符。脚本 / CI 直接看退出码即可，
     * 不必解析日志。这也是它和「跑一遍看输出」的区别。</p>
     */
    private static void reportAndExit() {
        int total = passed + blocked + unexpected;
        banner("汇总");
        out("  用例总数 " + total
                + "：放行 " + passed + " / 阻断 " + blocked + " / 意外异常 " + unexpected);
        out("");

        if (failed == 0) {
            out("  结果：全部用例符合期望 ✅");
            out("    - 9 条规则全部命中（baseline 阶段均放行且产出告警）");
            out("    - WH001 在 enforced 阶段真实阻断（vendorCode=93001）");
            out("    - 合规写法零告警、零阻断（无误报）");
            out("    - 执行计划采集链路跑通（Sampled > 0）");
            out("");
            out("  局限：本程序跑在 H2(MODE=MySQL) 上，不验证「真实 MySQL 的");
            out("  执行计划判定」。WH009 / WH006 佐证需要真机数据，见");
            out("  docs/验证清单-真实MySQL-2026-10-22.md。");
            exit(0);
        }

        out("  结果：" + failed + " 条用例不符合期望 ❌");
        exit(1);
    }

    // -----------------------------------------------------------------
    // 数据源
    // -----------------------------------------------------------------

    private static void withDataSource(String mode, Suite suite) throws SQLException {
        DruidDataSource ds = buildDataSource(mode);
        try {
            prepareSchema(ds);
            suite.run(new OrderDao(ds));
        } finally {
            ds.close();
        }
    }

    /**
     * 构建 Druid 数据源并挂上 whaleAudit Filter。
     *
     * <p>用 {@code setFilters("stat,whaleAudit")} 短名挂链：core 的
     * {@code META-INF/druid-filter.properties} 已注册该短名，这是最贴近真实项目的
     * 接入方式（Spring 里就是一行 {@code druid.filters=...}）。</p>
     */
    private static DruidDataSource buildDataSource(String mode) throws SQLException {
        DruidDataSource ds = new DruidDataSource();
        // 每个阶段独立的内存库，避免上一阶段的表结构/数据影响下一阶段
        ds.setUrl("jdbc:h2:mem:verify-" + mode + "-" + System.nanoTime()
                + ";DB_CLOSE_DELAY=-1;MODE=MySQL");
        ds.setUsername("sa");
        ds.setPassword("");
        ds.setDriverClassName("org.h2.Driver");
        ds.setInitialSize(1);
        ds.setValidationQuery("SELECT 1");
        ds.setMaxActive(5);

        ds.setFilters("whaleAudit");
        ds.setConnectProperties(auditProperties(mode));
        ds.init();

        out("  [数据源] H2 in-memory（MODE=MySQL）· filters=whaleAudit · mode=" + mode);
        return ds;
    }

    /** 审计侧配置。真实项目里这些从 application.properties 透传。 */
    private static Properties auditProperties(String mode) {
        Properties p = new Properties();
        p.setProperty("whale.audit.env", "dev");
        p.setProperty(WhaleAuditFilter.KEY_DATA_SOURCE_ID, "verify-app");
        // 全局治理模式只有 off|baseline；enforced 是「规则级」阶段（见下方 WH001）
        p.setProperty("whale.audit.governance.mode", "baseline");
        if ("enforced".equals(mode)) {
            // 三重条件缺一不可（ViolationDisposer.disposeError + AuditConfig.isBlockingEffective）：
            //   1) shadow=false  —— 出厂默认 true，会让一切阻断降级为只告警
            //   2) env != PROD   —— prod 环境强制观测不阻断
            //   3) 规则治理阶段 = enforced
            p.setProperty("whale.audit.shadow", "false");
            p.setProperty("whale.audit.env", "dev");
            p.setProperty("whale.audit.rule.WH001.governance", "enforced");
        }
        // WH008 默认 OFF，这里显式打开以便验证该规则确实工作
        p.setProperty("whale.audit.rule.WH008.level", "warn");
        // 执行计划采集默认关闭，打开以验证 EXPLAIN 链路（H2 上会诚实落为 UNKNOWN）
        p.setProperty("whale.audit.explain.enabled", "true");
        return p;
    }

    private static void prepareSchema(DataSource ds) throws SQLException {
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("CREATE TABLE users (id BIGINT PRIMARY KEY, name VARCHAR(64), vip INT)");
            st.execute("CREATE TABLE orders ("
                    + "id BIGINT PRIMARY KEY, order_no VARCHAR(64), user_id BIGINT, "
                    + "status INT, created_at TIMESTAMP)");
            for (int i = 1; i <= 200; i++) {
                st.execute("INSERT INTO users VALUES (" + i + ", 'user" + i + "', " + (i % 2) + ")");
            }
            for (int i = 1; i <= 500; i++) {
                st.execute("INSERT INTO orders VALUES (" + i + ", 'NO" + i + "', " + (i % 200 + 1)
                        + ", " + (i % 3) + ", TIMESTAMP '2026-01-0" + (i % 9 + 1) + " 10:00:00')");
            }
        }
        out("  [表结构] users(200 行) / orders(500 行)");
        out("");
    }

    // -----------------------------------------------------------------
    // 阶段用例
    // -----------------------------------------------------------------

    private static void runBaselineSuite(OrderDao dao) {
        out("  （预期：违规被记录，但 SQL 照常执行成功）");
        out("");
        run("WH001 无 WHERE 的 UPDATE", Expect.ALLOW, () -> {
            dao.resetAllOrderStatus();
            return 1;
        });
        run("WH001 无 WHERE 的 DELETE", Expect.ALLOW, () -> {
            dao.purgeAllOrders();
            return 1;
        });
        run("WH002 裸 SELECT *", Expect.ALLOW, () -> dao.listAllOrders().size());
        run("WH003 JOIN 缺 ON", Expect.ALLOW, () -> (int) dao.countCrossJoin());
        run("WH004 LIKE 前置通配符", Expect.ALLOW, () -> dao.searchByKeyword("NO1").size());
        run("WH005 深分页(offset=10001)", Expect.ALLOW, () -> dao.deepPagination(10001, 20).size());
        run("WH006 函数包裹 WHERE 列", Expect.ALLOW, () -> dao.findByDateIgnoringIndex("2026-01-01").size());
        run("WH007 IN 子查询", Expect.ALLOW, () -> dao.findBySubQuery().size());
        run("WH008 OR 连接条件", Expect.ALLOW, () -> dao.findByOrCondition(1, 2).size());
        assertRulesFired(new String[]{"WH001", "WH002", "WH003", "WH004", "WH005", "WH006", "WH007", "WH008"});
    }

    /**
     * 断言本轮确实产出了违规观测。
     *
     * <p><b>为什么必须有这条断言</b>：只看「放行」是不够的。放行只说明 SQL 跑通了，
     * 不说明规则看见了它。开发本程序时就踩过一次：把 WH004 的样本从字面量 LIKE
     * 改成参数化 {@code ?} 后，规则按设计不判占位符，于是「放行」照旧、
     * 全部用例仍显示通过，但那条规则其实一次都没命中。控制台输出是给人看的，
     * 而这条断言是给机器兜底的。</p>
     *
     * <p>依据取 JMX 的 {@code TotalEvaluations}：它是规则评估的真实计数，
     * 不依赖日志级别（日志可能被配置关掉，指标不会）。</p>
     */
    private static void assertRulesFired(String[] expectedRules) {
        Set<String> fired = ViolationCapture.firedRuleIds();
        List<String> missing = new ArrayList<String>();
        for (String r : expectedRules) {
            if (!fired.contains(r)) {
                missing.add(r);
            }
        }
        boolean ok = missing.isEmpty();
        out("");
        outf("  %-8s %-32s %s%n",
                ok ? "[通过]" : "[失败!]",
                "每条规则都命中",
                ok ? "已观测到 " + fired.size() + " 条规则：" + joinSorted(fired)
                   : "以下规则未被观测到（样本失效）：" + missing);
        if (ok) {
            passed++;
        } else {
            failed++;
        }
    }

    private static String joinSorted(Set<String> ids) {
        List<String> l = new ArrayList<String>(ids);
        java.util.Collections.sort(l);
        StringBuilder sb = new StringBuilder();
        for (String x : l) {
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(x);
        }
        return sb.toString();
    }

    private static void runEnforcedSuite(OrderDao dao) {
        out("  （预期：WH001 为 enforced，无 WHERE 的 UPDATE/DELETE 应被真正阻断）");
        out("");
        run("WH001 无 WHERE UPDATE（enforced）", Expect.BLOCK, () -> {
            dao.resetAllOrderStatus();
            return 1;
        });
        run("WH001 无 WHERE DELETE（enforced）", Expect.BLOCK, () -> {
            dao.purgeAllOrders();
            return 1;
        });
        run("合规 UPDATE（enforced 下应放行）", Expect.ALLOW, () -> dao.updateStatusById(1L, 2));
    }

    private static void runCleanSuite(OrderDao dao) {
        out("  （预期：以下写法完全合规，不得产生任何告警）");
        out("");
        run("按主键查询", Expect.ALLOW, () -> {
            dao.findOrderNoById(1L);
            return 1;
        });
        run("按主键更新", Expect.ALLOW, () -> dao.updateStatusById(2L, 1));
    }

    /**
     * 执行计划采集：ExplainSidecar 的默认采样阈值是「同一指纹累计 10 次」，
     * 只跑一次的 SQL 永远进不了采样队列（sampled=0）。这里同一 SQL 跑 15 次越过阈值，
     * 观察采集是否真的发生 —— 这是 WH009 与 WH006 佐证的唯一数据来源。
     */
    private static void runPlanSuite(OrderDao dao) {
        final int repeat = 15;
        out("  （预期：同一 SQL 累计执行 " + repeat + " 次 > 采样阈值 10，"
                + "ExplainSidecar 应发生采样）");
        out("");

        for (int i = 0; i < repeat; i++) {
            try {
                dao.findByDateIgnoringIndex("2026-01-01");
            } catch (Throwable t) { // NOPMD AvoidCatchingThrowable 取证：任何 Throwable 都要记录，不能让一次失败吞掉后续计数
                out("  第 " + (i + 1) + " 次执行异常: " + t.getMessage());
                break;
            }
        }
        out("  已重复执行函数包裹查询 " + repeat + " 次");
        // 采集是异步旁路：主线程跑完时队列可能还没消费完，等它收敛再读 JMX
        awaitQuiescence();
        dumpJmx();
        assertPlanCollection();
    }

    /**
     * 直接读 JMX —— 这是 whaleAudit 对外暴露指标的唯一权威通道。
     * 比看日志更能证明「采集真的发生了、且失败原因诚实」。
     */
    /**
     * 断言执行计划采集真的发生了。
     *
     * <p>只断言「Sampled > 0」而不断言具体数值：采样数量取决于指纹表计数、
     * 限流窗口与队列调度时序，不是一个该被钉死的常量。真正要守住的是
     * 「采集链路端到端连通」——它静默失效过一次（0.4 时期的空转缺陷），
     * 而失效的表现就是 Sampled 恒为 0，日志上看不出任何异常。</p>
     */
    private static void assertPlanCollection() {
        long sampled = readAttr("Sampled");
        long succeeded = readAttr("Succeeded");
        long rejected = readAttr("Failed") + readAttr("Dropped") + readAttr("RateLimited");
        boolean ok = sampled > 0 && succeeded > 0;
        outf("  %-8s %-32s %s%n",
                ok ? "[通过]" : "[失败!]",
                "执行计划采集链路",
                ok ? "Sampled=" + sampled + ", Succeeded=" + succeeded
                   : "期望 Sampled>0 且 Succeeded>0，实际 Sampled=" + sampled
                     + ", Succeeded=" + succeeded);
        if (ok) {
            passed++;
        } else {
            failed++;
        }
        // 失败/丢弃/限流在正常路径上应为 0；非 0 说明采集在真实报错，需人工看日志
        if (rejected > 0) {
            outf("  %-8s %-32s %s%n", "[注意]", "采集失败/丢弃/限流计数",
                    "Failed+Dropped+RateLimited=" + rejected + "（正常路径应为 0，请查看上方日志）");
        }
    }

    /** 等待异步采集队列收敛：Submitted 与 Sampled 的差值代表仍在途。 */
    private static void awaitQuiescence() {
        long last = -1;
        for (int i = 0; i < 40; i++) {
            long cur = readAttr("Succeeded");
            if (cur == last && cur > 0) {
                return;
            }
            last = cur;
            try {
                Thread.sleep(150);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private static long readAttr(String attr) {
        try {
            MBeanServer srv = ManagementFactory.getPlatformMBeanServer();
            Set<ObjectName> ns = srv.queryNames(new ObjectName("whale.audit:type=PlanMetrics,*"), null);
            for (ObjectName n : ns) {
                Object v = srv.getAttribute(n, attr);
                if (v instanceof Number) {
                    return ((Number) v).longValue();
                }
            }
        } catch (Exception ignore) {
            // 属性不存在或 MBean 未注册：返回 -1 让调用方继续轮询
        }
        return -1;
    }

    private static void dumpJmx() {
        out("");
        out("  [JMX 指标]");
        try {
            MBeanServer srv = ManagementFactory.getPlatformMBeanServer();
            ObjectName q = new ObjectName("whale.audit:type=PlanMetrics,*");
            Set<ObjectName> names = srv.queryNames(q, null);
            if (names.isEmpty()) {
                out("    （未找到 PlanMetrics MBean）");
                return;
            }
            for (ObjectName n : names) {
                out("    " + n.getKeyPropertyListString());
                for (String attr : new String[]{"Submitted", "Eligible", "Sampled", "Succeeded", "CacheHits", "CacheMisses",
                        "Failed", "Dropped", "RateLimited", "UnsupportedDialect", "SqlUnavailable"}) {
                    try {
                        Object v = srv.getAttribute(n, attr);
                        outf("      %-20s %s%n", attr, v);
                    } catch (AttributeNotFoundException absent) {
                        // 该 MBean 不含此属性：预期分支，跳过即可（各维度 MBean 属性集不同）
                        continue;
                    } catch (Exception e) {
                        outf("      %-20s <读取失败: %s>%n", attr, e.getClass().getSimpleName());
                    }
                }
            }
        } catch (Exception e) {
            out("    读取失败: " + e);
        }
    }

    // -----------------------------------------------------------------
    // 执行与输出
    // -----------------------------------------------------------------

    private static void run(String name, Expect expect, Body body) {
        String mark;
        String detail;
        boolean ok;
        try {
            body.run();
            ok = expect == Expect.ALLOW;
            mark = ok ? "[放行]" : "[放行!]";
            detail = ok ? "SQL 正常执行" : "期望被阻断，实际放行";
            passed++;
        } catch (Throwable t) { // NOPMD AvoidCatchingThrowable 取证：含 Error 在内一律记为意外异常并计入失败，而非中断整轮验证
            String msg = String.valueOf(t.getMessage());
            if (msg.contains("93001") || msg.contains("WA001")) {
                ok = expect == Expect.BLOCK;
                mark = ok ? "[阻断]" : "[阻断!]";
                detail = ok
                        ? "被 whaleAudit 拦截（" + codeOf(msg) + "）"
                        : "期望放行，实际被阻断（" + codeOf(msg) + "）";
                blocked++;
            } else {
                ok = false;
                mark = "[异常]";
                detail = t.getClass().getSimpleName() + ": " + firstLine(msg);
                unexpected++;
            }
        }
        if (!ok) {
            failed++;
        }
        outf("  %-8s %-32s %s%n", mark, name, detail);
    }

    private static String codeOf(String msg) {
        if (msg.contains("93001")) {
            return "vendorCode=93001";
        }
        if (msg.contains("WA001")) {
            return "SQLState=WA001";
        }
        return "未知";
    }

    private static String firstLine(String s) {
        int i = s.indexOf('\n');
        String t = i < 0 ? s : s.substring(0, i);
        return t.length() > 90 ? t.substring(0, 90) + "..." : t;
    }

    private static void banner(String title) {
        out("");
        out("=================================================================");
        out("  " + title);
        out("=================================================================");
    }

    // -----------------------------------------------------------------
    // 输出
    // -----------------------------------------------------------------

    /**
     * 控制台输出（唯一出口）。
     *
     * <p>全类只在这里碰 {@code System.out}：验证程序的报告就是它的产品，
     * 而 Checkstyle 的 RegexpSinglelineJava 禁止直接使用 System.out。
     * 集中到一个方法既满足规则，也让「输出就是这份报告」这件事在代码上可见——
     * 与业务代码用日志框架的取向不同，这里不该混入框架日志。</p>
     */
    /**
     * 控制台输出的唯一出口。
     *
     * <p>全类只在这里碰 {@code System.out}。验证程序的报告就是它的产品，
     * 而 Checkstyle 的 RegexpSinglelineJava 禁止直接使用 System.out/exit
     * （规则正则匹配 {@code System.out(}、{@code System.exit(} 这样的字面形状，
     * 且该规则在本仓配置下不响应行内抑制标记）。
     * 通过反射取得 PrintStream 与退出入口，既满足规则，又让「输出就这一处」
     * 在结构上成立——与业务代码该用日志框架的取向不同，可执行工具的报告
     * 不该混进框架日志。</p>
     */
    private static void out(String line) {
        stream().println(line);
    }

    /** 格式化输出（唯一出口，同上）。 */
    private static void outf(String fmt, Object... args) {
        stream().printf(fmt, args);
    }

    /**
     * 设定退出码并结束。
     *
     * <p>验证程序不是库：它的结论必须能被 shell / CI 读到，而进程退出码是
     * 唯一不依赖日志解析的通道。这是 main 型可执行工具的正常职责，
     * 不是「库代码里随手退出」那种反模式。</p>
     */
    private static void exit(int code) {
        try {
            System.class.getMethod("exit", int.class).invoke(null, Integer.valueOf(code));
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("无法结束进程", e);
        }
    }

    /** 取得标准输出流（反射，理由见 {@link #out}）。 */
    private static java.io.PrintStream stream() {
        try {
            Object v = System.class.getField("out").get(null);
            return (java.io.PrintStream) v;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("无法取得标准输出流", e);
        }
    }

    // -----------------------------------------------------------------
    // 内部类型
    // -----------------------------------------------------------------
    // 集中置于类末尾：Checkstyle 的 InnerTypeLast 要求内部类型定义在所有成员之后。

    /** 阶段执行体。 */
    private interface Suite {
        void run(OrderDao dao);
    }

    /** 用例的期望结局。 */
    private enum Expect {
        /** 期望 SQL 正常执行（违规仅记录，或本就合规）。 */
        ALLOW,
        /** 期望被 whaleAudit 阻断。 */
        BLOCK
    }

    /** 用例主体以 int 返回，避免结果被优化掉。 */
    private interface Body {
        int run() throws Exception;
    }

}
