package io.github.boyingliu01.whaleaudit.bench.nfr;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.boyingliu01.whaleaudit.filter.WhaleAuditFilter;

/**
 * 病态 SQL 的 CPU/内存上界（NFR-07 / SEC-DOS）。
 *
 * <p>预算口径是「bounded」而非某个固定毫秒数：这里给出每条用例的实测耗时上界与
 * 相对基线的增量，并把「是否逃逸异常」作为硬判据。耗时本身不设门槛，
 * 因为它由 SQL 规模决定，设一个数字只会掩盖真实形状。</p>
 */
final class NfrDosCommand {

    private static final int LONG_OR_TERMS = 20000;
    private static final int NEST_DEPTH = 200;
    private static final int BIG_IN_ITEMS = 10000;
    private static final int WIDE_COLUMNS = 1000;
    private static final int RUNS = 5;
    private static final int SCHEMA_ROWS = 500;
    private static final int QUERY_TIMEOUT_SECONDS = 60;

    private NfrDosCommand() {
    }

    static int run(String[] args) throws Exception {
        NfrOptions options = NfrOptions.parse(args, 1);
        options.override("threads", "2");
        List<NfrOut.Case> cases = new ArrayList<NfrOut.Case>();
        List<String> degraded = new ArrayList<String>();
        NfrDb audit = null;
        NfrDb baseline = null;
        String dbVersion = "unknown";
        Level[] previousLevels = null;
        try {
            audit = NfrDb.open(options, NfrDb.Mode.L2);
            dbVersion = audit.databaseVersion();
            baseline = NfrDb.open(options, NfrDb.Mode.BASELINE);
            audit.ensureSchema(SCHEMA_ROWS, false);
            previousLevels = NfrLogs.enableWarn(WhaleAuditFilter.class.getName());
            cases.add(probe(audit, baseline, "SEC-DOS/long-or", longOr(), degraded));
            cases.add(probe(audit, baseline, "SEC-DOS/deep-nest", deepNest(), degraded));
            cases.add(probe(audit, baseline, "SEC-DOS/big-in", bigIn(), degraded));
            cases.add(probe(audit, baseline, "SEC-DOS/wide-select", wideSelect(), degraded));
        } finally {
            if (previousLevels != null) {
                NfrLogs.restore(new String[]{WhaleAuditFilter.class.getName()}, previousLevels);
            }
            close(audit);
            close(baseline);
        }
        NfrJson degradedList = new NfrJson().arrayStart();
        for (String id : degraded) {
            degradedList.value(id);
        }
        NfrJson json = new NfrJson().beginObject()
                .field("kind", "dos-matrix")
                .raw("env", NfrEnv.fingerprint(options, dbVersion).toString())
                .field("status", degraded.isEmpty() ? "PASS" : "PASS_WITH_DEFECT")
                .raw("degradedCases", degradedList.endArray().toString())
                .raw("scenarios", NfrOut.cases(cases).toString())
                .objectStart("summary")
                .field("total", cases.size())
                .field("passed", NfrOut.passed(cases))
                .field("allPassed", NfrOut.passed(cases) == cases.size())
                .field("degraded", degraded.size())
                .endObject()
                .endObject();
        NfrOut.write(options, json.toString());
        NfrConsole.print(json.toString());
        return NfrOut.passed(cases) == cases.size() ? 0 : 2;
    }

    private static NfrOut.Case probe(NfrDb audit, NfrDb baseline, String id, String sql,
                                     List<String> degraded) {
        long heapBefore = usedHeap();
        Timing baselineTiming = timed(baseline, sql);
        ListAppender<ILoggingEvent> auditLog = NfrLogs.attach(WhaleAuditFilter.class.getName());
        Timing auditTiming;
        try {
            auditTiming = timed(audit, sql);
        } finally {
            NfrLogs.detach(auditLog, WhaleAuditFilter.class.getName());
        }
        long heapAfter = usedHeap();
        Timing failure = baselineTiming.medianNs == null ? baselineTiming : auditTiming;
        if (failure.medianNs == null) {
            // 失败也要留下可归档信息：只打印到 stdout 的话，JSON 证据里看不出为什么判负
            NfrJson obs = new NfrJson().beginObject()
                    .field("failureSide", baselineTiming.medianNs == null ? "baseline" : "audit")
                    .field("failureType", failure.failure)
                    .endObject();
            return new NfrOut.Case(id, "不得逃逸异常，且能给出耗时上界", false,
                    "执行时逃逸了异常：" + failure.failure, obs);
        }
        int internalErrors = countInternalErrors(NfrLogs.messages(auditLog));
        if (internalErrors > 0) {
            // 业务没被拖垮，但审计覆盖丢了：单条 case 也必须把 degraded 说清楚，
            // 只靠汇总层的 cleanPassed 区分，读单个 JSON 的人仍会误读成干净通过。
            degraded.add(id);
        }
        double overheadMs = (auditTiming.medianNs - baselineTiming.medianNs) / 1_000_000.0;
        NfrJson obs = new NfrJson().beginObject()
                .field("sqlBytes", sql.length())
                .field("baselineMedianMs", baselineTiming.medianNs / 1_000_000.0)
                .field("baselineMaxMs", baselineTiming.maxNs / 1_000_000.0)
                .field("auditMedianMs", auditTiming.medianNs / 1_000_000.0)
                .field("auditMaxMs", auditTiming.maxNs / 1_000_000.0)
                .field("overheadMs", overheadMs)
                .field("heapDeltaBytes", heapAfter - heapBefore)
                .field("auditInternalErrors", internalErrors)
                .field("degraded", internalErrors > 0)
                .endObject();
        String detail = internalErrors == 0
                ? "注入后业务 SQL 正常返回，开销已量化"
                : "审计器内部异常 " + internalErrors + " 次（fail-open），业务 SQL 正常返回";
        return new NfrOut.Case(id, "不得逃逸异常，且能给出耗时上界", true, detail, obs);
    }

    /** 审计器自身异常必须可见：fail-open 保住了业务，但「静默降级」本身是风险信息。 */
    private static int countInternalErrors(List<String> messages) {
        int count = 0;
        for (String message : messages) {
            if (message.contains("审计器内部异常")) {
                count++;
            }
        }
        return count;
    }

    /** 一次 warmup 后取 RUNS 次的中位数；任何 Throwable 都不参与统计（用例判失败）。 */
    private static Timing timed(NfrDb db, String sql) {
        Timing timing = new Timing();
        try {
            execute(db, sql);
            long[] samples = new long[RUNS];
            for (int i = 0; i < RUNS; i++) {
                long start = System.nanoTime();
                execute(db, sql);
                samples[i] = System.nanoTime() - start;
            }
            Arrays.sort(samples);
            timing.medianNs = Long.valueOf(samples[RUNS / 2]);
            timing.maxNs = samples[RUNS - 1];
        } catch (Throwable e) { // NOPMD AvoidCatchingThrowable 判据就是「不得逃逸 Error」，必须连 StackOverflowError 一起接住
            timing.failure = e.getClass().getName() + ": " + e.getMessage();
            NfrConsole.print("# expected dos error: " + timing.failure);
        }
        return timing;
    }

    private static void execute(NfrDb db, String sql) throws SQLException {
        try (Connection connection = db.dataSource().getConnection();
             Statement statement = connection.createStatement()) {
            // 病态 SQL 是为了验证「审计器加了多少开销」，不是验证数据库能算多久；
            // 没有查询超时时，一条失控语句会让整个跑批挂住而不是留下证据。
            statement.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
            statement.execute(sql);
        }
    }

    @SuppressFBWarnings(value = "DM_GC", justification = "堆基线必须先回收再采样，属基准测量的刻意行为")
    private static long usedHeap() {
        Runtime runtime = Runtime.getRuntime();
        System.gc(); // NOPMD DoNotCallGarbageCollectionExplicitly 基准测量需先回收再取基线
        return runtime.totalMemory() - runtime.freeMemory();
    }

    // ------------------------------------------------------------ SQL 构造

    private static String longOr() {
        StringBuilder sql = new StringBuilder(LONG_OR_TERMS * 12);
        sql.append("SELECT id FROM ").append(NfrDb.TABLE).append(" WHERE 1 = 1");
        for (int i = 0; i < LONG_OR_TERMS; i++) {
            sql.append(" OR id = ").append(i + 1);
        }
        return sql.toString();
    }

    private static String deepNest() {
        StringBuilder sql = new StringBuilder(NEST_DEPTH * 2 + 64);
        sql.append("SELECT id FROM ").append(NfrDb.TABLE).append(" WHERE ");
        for (int i = 0; i < NEST_DEPTH; i++) {
            sql.append('(');
        }
        sql.append("id = 1");
        for (int i = 0; i < NEST_DEPTH; i++) {
            sql.append(')');
        }
        return sql.toString();
    }

    private static String bigIn() {
        StringBuilder sql = new StringBuilder(BIG_IN_ITEMS * 7);
        sql.append("SELECT id FROM ").append(NfrDb.TABLE).append(" WHERE id IN (");
        for (int i = 0; i < BIG_IN_ITEMS; i++) {
            if (i > 0) {
                sql.append(',');
            }
            sql.append(i + 1);
        }
        return sql.append(')').toString();
    }

    private static String wideSelect() {
        StringBuilder sql = new StringBuilder(WIDE_COLUMNS * 8);
        sql.append("SELECT ");
        for (int i = 0; i < WIDE_COLUMNS; i++) {
            if (i > 0) {
                sql.append(", ");
            }
            sql.append("id AS c").append(i);
        }
        return sql.append(" FROM ").append(NfrDb.TABLE).append(" WHERE id = 1").toString();
    }

    private static void close(NfrDb db) {
        if (db != null) {
            db.close();
        }
    }

    /** 一次计时的结果：成功时带中位数/最大值，失败时只带异常类型。 */
    private static final class Timing {
        private Long medianNs;
        private long maxNs;
        private String failure;
    }
}
