package io.github.boyingliu01.whaleaudit.bench.nfr;

import io.github.boyingliu01.whaleaudit.config.AuditConfig;
import io.github.boyingliu01.whaleaudit.config.RuleConfigLoader;

import java.io.File;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
/**
 * 故障注入矩阵（NFR-04）。原则：非阻断配置下，审计器任何自身故障都不得影响业务 SQL。
 *
 * <p>每个场景都输出「期望 / 实测 / 是否通过」，失败不会中断后续场景 ——
 * 报告需要的是完整矩阵，而不是第一个失败点。任何场景抛出的异常本身也是观测值。</p>
 */
final class NfrFaultCommand {

    private NfrFaultCommand() {
    }

    static int run(String[] args) throws Exception {
        NfrOptions options = NfrOptions.parse(args, 1);
        options.override("threads", "1");
        List<Result> results = new ArrayList<Result>();
        results.add(shadowForced(options));
        results.add(explainQueueLoad(options));
        results.add(explainDialect(options));
        results.add(configMissing(options));
        results.add(configInvalidStartup(options));
        results.add(configReloadKeepsLast());
        results.add(dbErrorPropagates(options));
        results.add(blockingWorks(options));

        int passed = 0;
        NfrJson scenarios = new NfrJson().arrayStart();
        for (Result result : results) {
            if (result.passed) {
                passed++;
            }
            scenarios.objectStart()
                    .field("id", result.id)
                    .field("expected", result.expected)
                    .field("passed", result.passed)
                    .field("detail", result.detail)
                    .raw("observations", result.observations == null
                            ? "{}" : result.observations.toString())
                    .endObject();
        }
        scenarios.endArray();

        NfrJson json = new NfrJson().beginObject()
                .field("kind", "fault-matrix")
                .raw("env", NfrEnv.fingerprint(options, "n/a-per-scenario").toString())
                .raw("scenarios", scenarios.toString())
                .objectStart("summary")
                .field("total", results.size())
                .field("passed", passed)
                .field("allPassed", passed == results.size())
                .endObject()
                .endObject();
        write(options, json.toString());
        NfrConsole.print(json.toString());
        return passed == results.size() ? 0 : 2;
    }

    // ------------------------------------------------------------------
    // 场景
    // ------------------------------------------------------------------

    // 故障矩阵的每一条都必须产出一行结果：任何异常（含被包装成 RuntimeException 的
    // 配置/反射失败）都要落成 FAIL 记录，而不是让整批 16 条中断在这一条上。
    @SuppressFBWarnings(value = "REC_CATCH_EXCEPTION",
            justification = "故障注入用例：异常即结果，捕获 Exception 才能把失败记成一条 FAIL")
    private static Result shadowForced(NfrOptions options) {
        NfrDb db = null;
        try {
            Properties extra = new Properties();
            extra.setProperty("whale.audit.rule.WH001.level", "error");
            db = NfrDb.open(options, NfrDb.Mode.L2, extra);
            db.ensureFaultTable();
            NfrDb.AuditSnapshot before = db.auditSnapshot();
            boolean threw = false;
            String error = "";
            try (Connection c = db.dataSource().getConnection(); Statement st = c.createStatement()) {
                st.executeUpdate("UPDATE nfr_fault SET flag = 1");
            } catch (SQLException e) {
                threw = true;
                error = e.getMessage();
            }
            NfrDb.AuditSnapshot after = db.auditSnapshot();
            long blocked = delta(after.blocked, before.blocked);
            long shadow = delta(after.shadow, before.shadow);
            boolean passed = !threw && blocked == 0L && shadow >= 1L;
            NfrJson obs = new NfrJson().beginObject()
                    .field("threw", threw)
                    .field("error", error)
                    .field("blockedDelta", blocked)
                    .field("shadowDelta", shadow)
                    .endObject();
            return new Result("FI-SHADOW-FORCED", "env=prod 下 error 级违规只记录不阻断",
                    passed, passed ? "违规被记为 shadow，业务 SQL 正常返回" : "阻断或未记录 shadow", obs);
        } catch (Exception e) {
            return failure("FI-SHADOW-FORCED", "env=prod 下 error 级违规只记录不阻断", e);
        } finally {
            close(db);
        }
    }

    // 故障矩阵的每一条都必须产出一行结果：任何异常（含被包装成 RuntimeException 的
    // 配置/反射失败）都要落成 FAIL 记录，而不是让整批 16 条中断在这一条上。
    @SuppressFBWarnings(value = "REC_CATCH_EXCEPTION",
            justification = "故障注入用例：异常即结果，捕获 Exception 才能把失败记成一条 FAIL")
    private static Result explainQueueLoad(NfrOptions options) {
        NfrDb db = null;
        try {
            Properties extra = new Properties();
            extra.setProperty("whale.audit.explain.queue-size", "1");
            extra.setProperty("whale.audit.explain.sample-threshold", "1");
            extra.setProperty("whale.audit.explain.rate-limit", "1000");
            db = NfrDb.open(options, NfrDb.Mode.L2, extra);
            db.ensureFaultTable();
            NfrDb.AuditSnapshot before = db.auditSnapshot();
            int attempts = 300;
            int failures = 0;
            long elapsedStart = System.nanoTime();
            try (Connection c = db.dataSource().getConnection();
                 PreparedStatement ps = c.prepareStatement(
                         "SELECT id FROM nfr_fault WHERE id = ?")) {
                for (int i = 0; i < attempts; i++) {
                    ps.setLong(1, 1L + (i % 2));
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            rs.getLong(1);
                        }
                    } catch (SQLException e) {
                        failures++;
                    }
                }
            }
            long elapsedMicros = (System.nanoTime() - elapsedStart) / 1000L;
            NfrDb.AuditSnapshot after = db.auditSnapshot();
            long blocked = delta(after.blocked, before.blocked);
            long internal = delta(after.internalErrors, before.internalErrors);
            boolean passed = failures == 0 && blocked == 0L && internal == 0L
                    && elapsedMicros < 5_000_000L;
            NfrJson obs = new NfrJson().beginObject()
                    .field("attempts", attempts)
                    .field("businessFailures", failures)
                    .field("blockedDelta", blocked)
                    .field("internalErrorsDelta", internal)
                    .field("elapsedMicros", elapsedMicros)
                    .endObject();
            return new Result("FI-EXPLAIN-QUEUE", "EXPLAIN 队列饱和不阻塞、不影响业务结果",
                    passed, passed ? "队列满时 submit 仍立即返回" : "出现业务失败/阻断/超时", obs);
        } catch (Exception e) {
            return failure("FI-EXPLAIN-QUEUE", "EXPLAIN 队列饱和不阻塞、不影响业务结果", e);
        } finally {
            close(db);
        }
    }

    // 故障矩阵的每一条都必须产出一行结果：任何异常（含被包装成 RuntimeException 的
    // 配置/反射失败）都要落成 FAIL 记录，而不是让整批 16 条中断在这一条上。
    @SuppressFBWarnings(value = "REC_CATCH_EXCEPTION",
            justification = "故障注入用例：异常即结果，捕获 Exception 才能把失败记成一条 FAIL")
    private static Result explainDialect(NfrOptions options) {
        NfrDb db = null;
        // 必须选一个与当前库不同的方言，否则在 PG 上配 postgresql 等于「支持」，
        // 该用例就测不到 unsupported 分支（会退化成普通冒烟）。
        String wrongDialect = "mysql".equalsIgnoreCase(options.require("db")) ? "postgresql" : "oracle";
        try {
            Properties extra = new Properties();
            extra.setProperty("whale.audit.explain.enabled", "true");
            extra.setProperty("whale.audit.explain.dialect", wrongDialect);
            extra.setProperty("whale.audit.explain.sample-threshold", "1");
            db = NfrDb.open(options, NfrDb.Mode.L2, extra);
            db.ensureFaultTable();
            boolean queryOk = false;
            try (Connection c = db.dataSource().getConnection();
                 Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery("SELECT id FROM nfr_fault WHERE id = 1")) {
                if (rs.next()) {
                    queryOk = rs.getLong(1) == 1L;
                }
            }
            NfrDb.AuditSnapshot snap = db.auditSnapshot();
            boolean passed = queryOk && snap.internalErrors == 0L;
            NfrJson obs = new NfrJson().beginObject()
                    .field("queryOk", queryOk)
                    .field("internalErrors", snap.internalErrors)
                    .endObject();
            return new Result("FI-EXPLAIN-DIALECT", "不支持的 EXPLAIN 方言只关闭旁路，不影响主 SQL",
                    passed, passed ? "在 " + options.require("db") + " 上配置 " + wrongDialect
                            + " 方言，主查询正常" : "主查询失败或内部异常", obs);
        } catch (Exception e) {
            return failure("FI-EXPLAIN-DIALECT", "不支持的 EXPLAIN 方言只关闭旁路，不影响主 SQL", e);
        } finally {
            close(db);
        }
    }

    private static Result configMissing(NfrOptions options) {
        NfrDb db = null;
        String path = new File(System.getProperty("java.io.tmpdir"),
                "whaleaudit-nfr-missing-" + System.nanoTime() + ".properties").getAbsolutePath();
        try {
            System.setProperty(RuleConfigLoader.SYS_PROP_CONFIG_PATH, path);
            db = NfrDb.open(options, NfrDb.Mode.L2);
            db.ensureFaultTable();
            boolean queryOk = scalarEquals(db, "SELECT flag FROM nfr_fault WHERE id = 1", 0L);
            NfrDb.AuditSnapshot snap = db.auditSnapshot();
            boolean passed = queryOk && snap.evaluations >= 0L;
            NfrJson obs = new NfrJson().beginObject()
                    .field("configPath", path)
                    .field("queryOk", queryOk)
                    .field("jmxAvailable", snap.evaluations >= 0L)
                    .endObject();
            return new Result("FI-CONFIG-MISSING", "外部配置不存在时跳过并继续审计",
                    passed, passed ? "缺失文件只告警，审计链路正常" : "查询失败或审计未初始化", obs);
        } catch (Exception e) {
            return failure("FI-CONFIG-MISSING", "外部配置不存在时跳过并继续审计", e);
        } finally {
            System.clearProperty(RuleConfigLoader.SYS_PROP_CONFIG_PATH);
            close(db);
        }
    }

    private static Result configInvalidStartup(NfrOptions options) {
        NfrDb db = null;
        Path file = null;
        try {
            file = Files.createTempFile("whaleaudit-nfr-invalid-", ".properties");
            // 用 JDBC 连接参数没有覆盖的键，确保外部文件的非法值真的进入解析：
            // 基础审计配置只设置了 env/shadow/dbtype/dataSourceId 与 WH001、WH002 级别。
            Files.write(file, "whale.audit.governance.mode=bogus\n"
                    .getBytes(Charset.forName("UTF-8")));
            System.setProperty(RuleConfigLoader.SYS_PROP_CONFIG_PATH, file.toString());
            db = NfrDb.open(options, NfrDb.Mode.L2);
            db.ensureFaultTable();
            boolean queryOk = scalarEquals(db, "SELECT flag FROM nfr_fault WHERE id = 1", 0L);
            NfrDb.AuditSnapshot snap = db.auditSnapshot();
            boolean passed = queryOk && snap.evaluations < 0L;
            NfrJson obs = new NfrJson().beginObject()
                    .field("queryOk", queryOk)
                    .field("filterInitialized", snap.evaluations >= 0L)
                    .endObject();
            return new Result("FI-CONFIG-INVALID", "配置非法导致 Filter 初始化失败时整体 fail-open",
                    passed, passed ? "配置被拒绝，连接池与业务 SQL 仍可用" : "连接池不可用或审计误判生效", obs);
        } catch (Exception e) {
            return failure("FI-CONFIG-INVALID", "配置非法导致 Filter 初始化失败时整体 fail-open", e);
        } finally {
            System.clearProperty(RuleConfigLoader.SYS_PROP_CONFIG_PATH);
            close(db);
            delete(file);
        }
    }

    private static Result configReloadKeepsLast() {
        Path file = null;
        try {
            file = Files.createTempFile("whaleaudit-nfr-reload-", ".properties");
            Files.write(file, "whale.audit.enabled=true\nwhale.audit.env=dev\n"
                    .getBytes(Charset.forName("UTF-8")));
            System.setProperty(RuleConfigLoader.SYS_PROP_CONFIG_PATH, file.toString());
            RuleConfigLoader loader = new RuleConfigLoader(new Properties());
            AuditConfig before = loader.current().getAuditConfig();
            Files.write(file, "whale.audit.env=prod\nwhale.audit.shadow=false\n"
                    .getBytes(Charset.forName("UTF-8")));
            boolean reloaded = loader.reload();
            AuditConfig after = loader.current().getAuditConfig();
            boolean passed = !reloaded && before.isEnabled() == after.isEnabled()
                    && before.isShadow() == after.isShadow()
                    && before.getConfigVersion() == after.getConfigVersion();
            NfrJson obs = new NfrJson().beginObject()
                    .field("reloadReturned", reloaded)
                    .field("enabledBefore", before.isEnabled())
                    .field("enabledAfter", after.isEnabled())
                    .field("versionBefore", before.getConfigVersion())
                    .field("versionAfter", after.getConfigVersion())
                    .endObject();
            return new Result("FI-CONFIG-RELOAD-KEEP-LAST", "损坏配置 reload 失败时保留旧配置",
                    passed, passed ? "reload 返回 false，旧配置与版本号不变" : "旧配置被替换或版本号变化", obs);
        } catch (Exception e) {
            return failure("FI-CONFIG-RELOAD-KEEP-LAST", "损坏配置 reload 失败时保留旧配置", e);
        } finally {
            System.clearProperty(RuleConfigLoader.SYS_PROP_CONFIG_PATH);
            delete(file);
        }
    }

    private static Result dbErrorPropagates(NfrOptions options) {
        NfrDb db = null;
        try {
            db = NfrDb.open(options, NfrDb.Mode.L2);
            NfrDb.AuditSnapshot before = db.auditSnapshot();
            String state = "";
            boolean threw = false;
            try (Connection c = db.dataSource().getConnection(); Statement st = c.createStatement()) {
                st.executeQuery("SELECT id FROM nfr_missing_table_xyz WHERE id = 1");
            } catch (SQLException e) {
                threw = true;
                state = e.getSQLState();
            }
            NfrDb.AuditSnapshot after = db.auditSnapshot();
            boolean passed = threw && !state.isEmpty() && delta(after.evaluations, before.evaluations) >= 1L;
            NfrJson obs = new NfrJson().beginObject()
                    .field("sqlExceptionThrown", threw)
                    .field("sqlState", state)
                    .field("evaluationsDelta", delta(after.evaluations, before.evaluations))
                    .endObject();
            return new Result("FI-DB-ERROR", "数据库错误原样抛给业务，不被审计吞掉",
                    passed, passed ? "SQLState " + state + " 正常传播" : "异常被吞或审计未执行", obs);
        } catch (Exception e) {
            return failure("FI-DB-ERROR", "数据库错误原样抛给业务，不被审计吞掉", e);
        } finally {
            close(db);
        }
    }

    // 故障矩阵的每一条都必须产出一行结果：任何异常（含被包装成 RuntimeException 的
    // 配置/反射失败）都要落成 FAIL 记录，而不是让整批 16 条中断在这一条上。
    @SuppressFBWarnings(value = "REC_CATCH_EXCEPTION",
            justification = "故障注入用例：异常即结果，捕获 Exception 才能把失败记成一条 FAIL")
    private static Result blockingWorks(NfrOptions options) {
        NfrDb db = null;
        try {
            Properties extra = new Properties();
            extra.setProperty("whale.audit.rule.WH001.level", "error");
            db = NfrDb.open(options, NfrDb.Mode.A, extra);
            db.ensureFaultTable();
            NfrDb.AuditSnapshot before = db.auditSnapshot();
            boolean threw = false;
            String state = "";
            try (Connection c = db.dataSource().getConnection(); Statement st = c.createStatement()) {
                st.executeUpdate("UPDATE nfr_fault SET flag = 1");
            } catch (SQLException e) {
                threw = true;
                state = e.getSQLState();
            }
            boolean cleanOk = scalarEquals(db, "SELECT flag FROM nfr_fault WHERE id = 1", 0L);
            NfrDb.AuditSnapshot after = db.auditSnapshot();
            long blocked = delta(after.blocked, before.blocked);
            boolean passed = threw && cleanOk && blocked >= 1L;
            NfrJson obs = new NfrJson().beginObject()
                    .field("violationThrew", threw)
                    .field("sqlState", state)
                    .field("cleanQueryOk", cleanOk)
                    .field("blockedDelta", blocked)
                    .endObject();
            return new Result("A-BLOCK-WORKS", "env=dev + shadow=false + error 时违规确实被阻断",
                    passed, passed ? "违规抛 SQLException，合规 SQL 不受影响" : "未阻断或误伤合规 SQL", obs);
        } catch (Exception e) {
            return failure("A-BLOCK-WORKS", "env=dev + shadow=false + error 时违规确实被阻断", e);
        } finally {
            close(db);
        }
    }

    // ------------------------------------------------------------------
    // 工具
    // ------------------------------------------------------------------

    private static boolean scalarEquals(NfrDb db, String sql, long expected) throws SQLException {
        try (Connection c = db.dataSource().getConnection();
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            return rs.next() && rs.getLong(1) == expected;
        }
    }

    private static long delta(long after, long before) {
        if (after < 0L || before < 0L) {
            return -1L;
        }
        return after - before;
    }

    private static Result failure(String id, String expected, Exception e) {
        String message = e.getClass().getSimpleName() + ": " + e.getMessage();
        return new Result(id, expected, false, message, null);
    }

    private static void close(NfrDb db) {
        if (db != null) {
            db.close();
        }
    }

    private static void delete(Path path) {
        if (path == null) {
            return;
        }
        try {
            Files.deleteIfExists(path);
        } catch (IOException e) {
            // 临时文件清理失败不影响结论
        }
    }

    private static void write(NfrOptions options, String json) throws IOException {
        String out = options.get("out", "");
        if (out.isEmpty()) {
            return;
        }
        Path path = java.nio.file.Paths.get(out);
        if (path.getParent() != null) {
            Files.createDirectories(path.getParent());
        }
        Files.write(path, json.getBytes(Charset.forName("UTF-8")));
    }

    private static final class Result {
        final String id;
        final String expected;
        final boolean passed;
        final String detail;
        final NfrJson observations;

        Result(String id, String expected, boolean passed, String detail, NfrJson observations) {
            this.id = id;
            this.expected = expected;
            this.passed = passed;
            this.detail = detail;
            this.observations = observations;
        }
    }
}
