package io.github.boyingliu01.whaleaudit.filter;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.alibaba.druid.pool.DruidDataSource;
import io.github.boyingliu01.whaleaudit.explain.PlanCorroborator;
import io.github.boyingliu01.whaleaudit.explain.PlanEvidence;
import io.github.boyingliu01.whaleaudit.explain.PlanResult;
import io.github.boyingliu01.whaleaudit.metrics.AuditMetrics;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * S8：Filter 的 WH006 计划佐证降级接线（REQ-E7）。
 *
 * <h3>为什么必须用桩计划，而不是真实链路</h3>
 * <p>降级要求执行计划给出 {@code EFFECTIVE}（{@code type} ∈ ref/range/... 且 {@code key} 非空）。
 * 测试环境只有 H2，而 H2 的 {@code EXPLAIN} 返回单列文本树、没有 {@code type}/{@code key} 列，
 * 解析结果恒为 {@code UNKNOWN}+{@code NONE} —— <b>结构上就走不到降级分支</b>。
 * 因此这里注入一个返回固定计划的 {@link PlanCorroborator}，
 * 专门验证「证据 → 级别改写 → 上报」这段接线；真实 MySQL 的降级效果由
 * {@code docs/验证清单-真实MySQL-2026-10-22.md} 覆盖。</p>
 *
 * <h3>本类守的三件事</h3>
 * <ol>
 *   <li><b>只降不删</b>：降级后仍然有日志输出（INFO 级），不是消失；</li>
 *   <li><b>只降 WH006</b>：别的规则拿到同样的 EFFECTIVE 证据也不降级；</li>
 *   <li><b>证据脱敏</b>：日志里的 planEvidence 不含原始 SQL 与字面量。</li>
 * </ol>
 */
@DisplayName("S8 WH006 佐证降级接线（REQ-E7）")
class WhaleAuditExplainDowngradeTest { // NOPMD UseUtilityClass JUnit 测试类须可实例化且非 final

    private static final String DS_PREFIX = "s8dg";

    private final List<DruidDataSource> dataSources = new ArrayList<DruidDataSource>();
    private final List<File> configFiles = new ArrayList<File>();
    private final List<ListAppender<ILoggingEvent>> appenders = new ArrayList<ListAppender<ILoggingEvent>>();

    @AfterEach
    void tearDown() {
        for (ListAppender<ILoggingEvent> appender : appenders) {
            detach("whale.audit.violation", appender);
        }
        for (WhaleAuditFilter filter : filters) {
            filter.destroy();
        }
        filters.clear();
        for (DruidDataSource ds : dataSources) {
            ds.close();
        }
        dataSources.clear();
        for (File f : configFiles) {
            try {
                Files.deleteIfExists(f.toPath());
            } catch (IOException e) {
                // 临时文件清理失败不影响测试结论（JVM 退出后由 OS 清理临时目录）；
                // 这里刻意吞掉异常，避免 tearDown 因清理问题把已通过的用例判成失败
                f.deleteOnExit();
            }
        }
        configFiles.clear();
    }

    private final List<WhaleAuditFilter> filters = new ArrayList<WhaleAuditFilter>();

    // ==================================================================
    // 核心：EFFECTIVE 证据 → WH006 降为 INFO，且仍然上报
    // ==================================================================

    @Test
    @DisplayName("EFFECTIVE 证据 → WH006 降为 INFO，日志仍然输出（只降不删）")
    void effectiveEvidenceDowngradesWh006ToInfo() throws Exception {
        Harness h = harness("dg1", effectiveCorroborator());
        ListAppender<ILoggingEvent> appender = attachViolationLogger();

        try (Connection c = h.ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("CREATE TABLE t1 (id INT PRIMARY KEY, created_at DATE)");
            // WH006：WHERE 里列被函数包裹
            try (ResultSet ignored = st.executeQuery("SELECT * FROM t1 WHERE DATE(created_at) = '2026-05-01'")) {
                // 触发一次真实执行即可，结果集内容与本用例无关
            }
        }

        List<ILoggingEvent> wh006 = eventsOf(appender, "WH006");
        assertThat(wh006)
                .as("降级绝不等于删除：WH006 必须仍然有日志输出")
                .isNotEmpty();

        ILoggingEvent event = wh006.get(0);
        assertThat(event.getLevel())
                .as("降级后日志级别必须是 INFO。若仍是 WARN，应用侧 WARN 告警照旧触发，降级无意义")
                .isEqualTo(Level.INFO);
        String msg = event.getFormattedMessage();
        assertThat(msg).contains("level=INFO");
        assertThat(msg)
                .as("必须带上降级依据，便于人工复核")
                .contains("planEvidence=");
        assertThat(msg).contains("idx_created");
    }

    @Test
    @DisplayName("NONE 证据（全表扫）→ WH006 保持 WARN，不降级")
    void noneEvidenceKeepsWarn() throws Exception {
        Harness h = harness("dg2", corroboratorReturning(
                plan(PlanResult.AccessType.ALL, PlanResult.IndexUsage.NONE, null)));
        ListAppender<ILoggingEvent> appender = attachViolationLogger();

        try (Connection c = h.ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("CREATE TABLE t2 (id INT PRIMARY KEY, created_at DATE)");
            try (ResultSet ignored = st.executeQuery("SELECT * FROM t2 WHERE DATE(created_at) = '2026-05-01'")) {
                // 触发一次真实执行即可，结果集内容与本用例无关
            }
        }

        List<ILoggingEvent> wh006 = eventsOf(appender, "WH006");
        assertThat(wh006).isNotEmpty();
        assertThat(wh006.get(0).getLevel())
                .as("全表扫描说明 WH006 是对的，绝不能降级")
                .isEqualTo(Level.WARN);
    }

    @Test
    @DisplayName("FULL_INDEX_SCAN 证据 → WH006 保持 WARN，不降级")
    void fullIndexScanKeepsWarn() throws Exception {
        Harness h = harness("dg3", corroboratorReturning(
                plan(PlanResult.AccessType.INDEX, PlanResult.IndexUsage.FULL_INDEX_SCAN, "idx_c")));
        ListAppender<ILoggingEvent> appender = attachViolationLogger();

        try (Connection c = h.ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("CREATE TABLE t3 (id INT PRIMARY KEY, created_at DATE)");
            try (ResultSet ignored = st.executeQuery("SELECT * FROM t3 WHERE DATE(created_at) = '2026-05-01'")) {
                // 触发一次真实执行即可，结果集内容与本用例无关
            }
        }

        assertThat(eventsOf(appender, "WH006").get(0).getLevel())
                .as("全索引扫描仍可能很慢，保守不降级")
                .isEqualTo(Level.WARN);
    }

    @Test
    @DisplayName("佐证器为 null（默认关闭）→ WH006 保持 WARN，行为与 v0.3.4 一致")
    void nullCorroboratorKeepsWarn() throws Exception {
        Harness h = harness("dg4", null);
        ListAppender<ILoggingEvent> appender = attachViolationLogger();

        try (Connection c = h.ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("CREATE TABLE t4 (id INT PRIMARY KEY, created_at DATE)");
            try (ResultSet ignored = st.executeQuery("SELECT * FROM t4 WHERE DATE(created_at) = '2026-05-01'")) {
                // 触发一次真实执行即可，结果集内容与本用例无关
            }
        }

        assertThat(eventsOf(appender, "WH006").get(0).getLevel()).isEqualTo(Level.WARN);
    }

    // ==================================================================
    // 只降 WH006：别的规则不受影响
    // ==================================================================

    @Test
    @DisplayName("别的规则（WH002 SELECT *）即使有 EFFECTIVE 证据也不降级")
    void otherRulesAreNotDowngraded() throws Exception {
        Harness h = harness("dg5", effectiveCorroborator());
        ListAppender<ILoggingEvent> appender = attachViolationLogger();

        try (Connection c = h.ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("CREATE TABLE t5 (id INT PRIMARY KEY, name VARCHAR(16))");
            // 只有 WH002，没有函数包裹列 → 不触发 WH006
            try (ResultSet ignored = st.executeQuery("SELECT * FROM t5 WHERE id = 1")) {
                // 触发一次真实执行即可，结果集内容与本用例无关
            }
        }

        List<ILoggingEvent> wh002 = eventsOf(appender, "WH002");
        assertThat(wh002).isNotEmpty();
        assertThat(wh002.get(0).getLevel())
                .as("佐证只对 WH006 开放：别的规则的结论不来自这个 AST 判据")
                .isEqualTo(Level.WARN);
    }

    // ==================================================================
    // 脱敏：证据里不得出现 SQL 或字面量
    // ==================================================================

    @Test
    @DisplayName("证据脱敏：planEvidence 不含原始 SQL 与字面量")
    void planEvidenceIsSanitized() throws Exception {
        Harness h = harness("dg6", effectiveCorroborator());
        ListAppender<ILoggingEvent> appender = attachViolationLogger();

        try (Connection c = h.ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("CREATE TABLE t6 (id INT PRIMARY KEY, created_at DATE)");
            try (ResultSet ignored = st.executeQuery("SELECT * FROM t6 WHERE DATE(created_at) = '2026-05-01'")) {
                // 触发一次真实执行即可，结果集内容与本用例无关
            }
        }

        String msg = eventsOf(appender, "WH006").get(0).getFormattedMessage();
        int idx = msg.indexOf("planEvidence=");
        assertThat(idx).as("降级必须带 planEvidence").isGreaterThanOrEqualTo(0);
        String evidence = msg.substring(idx);

        assertThat(evidence)
                .as("证据里绝不能出现原始 SQL 或字面量（可能被落库/展示）")
                .doesNotContain("SELECT")
                .doesNotContain("2026-05-01")
                .doesNotContain("created_at");
    }

    // ==================================================================
    // 计数：降级后按 INFO 计数（口径一致）
    // ==================================================================

    @Test
    @DisplayName("降级后指标按 INFO 计数（不是 WARN）")
    void metricsCountDowngradedAsInfo() throws Exception {
        Harness h = harness("dg7", effectiveCorroborator());

        try (Connection c = h.ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("CREATE TABLE t7 (id INT PRIMARY KEY, created_at DATE)");
            try (ResultSet ignored = st.executeQuery("SELECT * FROM t7 WHERE DATE(created_at) = '2026-05-01'")) {
                // 触发一次真实执行即可，结果集内容与本用例无关
            }
        }

        Long info = h.metrics.getViolationCounts().get("WH006|INFO");
        Long warn = h.metrics.getViolationCounts().get("WH006|WARN");
        assertThat(info == null ? 0L : info)
                .as("降级后的违规必须计入 INFO（指标口径与日志口径一致）")
                .isGreaterThan(0L);
        assertThat(warn == null ? 0L : warn).as("不应再计入 WARN").isZero();
    }

    // ==================================================================
    // 辅助
    // ==================================================================

    private static List<ILoggingEvent> eventsOf(ListAppender<ILoggingEvent> appender, String ruleId) {
        List<ILoggingEvent> out = new ArrayList<ILoggingEvent>();
        for (ILoggingEvent e : appender.list) {
            if (e.getFormattedMessage().contains("ruleId=" + ruleId)) {
                out.add(e);
            }
        }
        return out;
    }

    private static PlanResult plan(PlanResult.AccessType accessType, PlanResult.IndexUsage usage,
                                   String key) {
        return PlanResult.of(accessType, usage, key, key, 42L, "");
    }

    /** 恒返回 EFFECTIVE 计划的佐证器。 */
    private static PlanCorroborator effectiveCorroborator() {
        return corroboratorReturning(plan(PlanResult.AccessType.RANGE, PlanResult.IndexUsage.EFFECTIVE,
                "idx_created"));
    }

    private static PlanCorroborator corroboratorReturning(final PlanResult plan) {
        return new PlanCorroborator(true, new PlanCorroborator.PlanLookup() {
            @Override
            public PlanEvidence find(String sqlDigest) {
                return new PlanEvidence(plan, 0L, sqlDigest, 1);
            }
        });
    }

    private ListAppender<ILoggingEvent> attachViolationLogger() {
        Logger logger = (Logger) LoggerFactory.getLogger("whale.audit.violation");
        ListAppender<ILoggingEvent> appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        appenders.add(appender);
        return appender;
    }

    private static void detach(String loggerName, ListAppender<ILoggingEvent> appender) {
        ((Logger) LoggerFactory.getLogger(loggerName)).detachAppender(appender);
    }

    private Harness harness(String tag, PlanCorroborator corroborator) throws Exception {
        String dsId = DS_PREFIX + "_" + tag + "_" + System.nanoTime();
        File configFile = File.createTempFile("whale-" + tag, ".properties");
        configFiles.add(configFile);
        writeConfig(configFile, "");

        DruidDataSource ds = new DruidDataSource();
        dataSources.add(ds);
        ds.setUrl("jdbc:h2:mem:" + dsId + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        ds.setDriverClassName("org.h2.Driver");
        ds.setUsername("sa");
        ds.setPassword("");
        ds.setFilters("whaleAudit");
        ds.setConnectProperties(auditProperties(configFile, dsId));
        ds.setInitialSize(1);
        ds.setMaxActive(2);
        ds.init();

        WhaleAuditFilter filter = null;
        AuditMetrics metrics = null;
        for (com.alibaba.druid.filter.Filter f : ds.getProxyFilters()) {
            if (f instanceof WhaleAuditFilter) {
                filter = (WhaleAuditFilter) f;
            }
        }
        if (filter == null) {
            return fail("whaleAudit filter 未加载");
        }
        filters.add(filter);
        // H2 计划恒为 UNKNOWN/NONE，真实佐证永远不降级；这里注入桩佐证器专测接线
        filter.setCorroboratorForTest(corroborator);
        // 注入"已启用"供给：使主路径计算 contentDigest（真实启用 explain 会拉采样线程，本类不需要）
        filter.setPlanFeedForTest(new PlanFeed() {
            @Override
            public boolean isEnabled() {
                return true;
            }

            @Override
            public void submit(String rawSql, String contentDigest, com.alibaba.druid.DbType dbType,
                               String configVersion) {
                // 空实现：本类只验证佐证接线，不真正采集
            }
        });
        metrics = metricsOf(filter);
        return new Harness(ds, metrics);
    }

    private static java.util.Properties auditProperties(File configFile, String dsId) {
        java.util.Properties p = new java.util.Properties();
        p.setProperty("whale.audit.config", configFile.getAbsolutePath());
        p.setProperty(WhaleAuditFilter.KEY_DATA_SOURCE_ID, dsId);
        p.setProperty("whale.audit.env", "test");
        p.setProperty("whale.audit.dbtype", "mysql");
        return p;
    }

    /**
     * 取 filter 的指标对象 —— 走 {@code getMetrics()} 公开入口，不再反射私有字段。
     *
     * <p>拆 engine 后 {@code metrics} 字段属于 {@code AuditEngine}，反射
     * {@code WhaleAuditFilter.class.getDeclaredField("metrics")} 会抛
     * {@code NoSuchFieldException}——那是「测试依赖了内部结构」的信号，
     * 而不是「行为变了」。{@code getMetrics()} 本来就是为运维/集成测试准备的入口，
     * 用它表达的是同一个意思，且不会随内部布局变化而红。</p>
     */
    private static AuditMetrics metricsOf(WhaleAuditFilter filter) {
        return filter.getMetrics();
    }

    private static void writeConfig(File file, String... lines) throws IOException {
        List<String> all = new ArrayList<String>(Arrays.asList(lines));
        all.add("");
        Files.write(file.toPath(), all, StandardCharsets.UTF_8);
    }

    /** 测试夹具（放在最后：Checkstyle InnerTypeLast）。 */
    private static final class Harness {

        private final DruidDataSource ds;
        private final AuditMetrics metrics;

        private Harness(DruidDataSource ds, AuditMetrics metrics) {
            this.ds = ds;
            this.metrics = metrics;
        }
    }
}
