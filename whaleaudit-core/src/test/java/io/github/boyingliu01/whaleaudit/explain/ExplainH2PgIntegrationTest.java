package io.github.boyingliu01.whaleaudit.explain;

import com.alibaba.druid.DbType;
import com.alibaba.druid.pool.DruidDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.management.MBeanServer;
import javax.management.ObjectName;
import java.lang.management.ManagementFactory;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

/**
 * AC-013 集成测试：真实 Druid 连接池 + 真实 H2（PostgreSQL 模式）跑通采集链路。
 *
 * <h3>这条链路在测什么</h3>
 * <p>单测（{@code PlanCollectorPgTest}）用假 JDBC 对象隔离了每一层，本类把它们接起来：
 * {@code DruidDataSource}（真连接池）→ {@link PlanCollectorFactory#assemble}（真装配）→
 * {@link ExplainSidecar}（真线程）→ {@link PlanCollector}（真借连接、真执行 EXPLAIN）→
 * {@link PlanMetrics}（真 JMX）。</p>
 *
 * <h3>为什么 H2 是「诚实的失败源」而不是「假装支持 PG」</h3>
 * <p>H2 的 {@code MODE=PostgreSQL} <b>不认识</b> {@code EXPLAIN (FORMAT JSON)}，
 * 会以 SQLState {@code 42001} 拒绝它。这恰好是本用例要验证的那条路径：
 * PG 专用前缀在 H2 上必然失败，采集层必须把它归为 {@code COLLECT_ERROR}、
 * 归还连接、<b>不把异常抛给调用方</b>。</p>
 * <p>反过来，H2 的普通 {@code EXPLAIN} 是能跑通的 —— 所以
 * {@link #mysqlPrefixSucceedsOnSameH2Database()} 用同一个库做对照：
 * 两条路径的差别只有 EXPLAIN 前缀，因此 {@code COLLECT_ERROR} 的成因被钉死在
 * 「PG 专用前缀」上，而不是「H2 坏了」这种含糊解释。</p>
 *
 * <h3>为什么不能依赖真实 PostgreSQL</h3>
 * <p>默认 {@code mvn verify} 不允许依赖任何外部服务，因此本类只用 H2。
 * 真实 PG 的闭环验证在 {@code pg-real} profile 下由
 * {@link PostgresRealSmokeTest} 承担（AC-026），默认不激活。</p>
 */
@DisplayName("AC-013 集成：H2 PG 模式装配/提交/借还，42001 → COLLECT_ERROR 不抛出")
class ExplainH2PgIntegrationTest { // NOPMD UseUtilityClass JUnit 测试类须可实例化且非 final

    /** 让每个用例的 dataSourceId 互不干扰（JMX ObjectName 是 JVM 全局的）。 */
    private static final String DS_PREFIX = "h2pg";

    /** 等待异步采集落账的上限（毫秒）。 */
    private static final long AWAIT_TIMEOUT_MILLIS = 10_000L;

    /** 等待期间的轮询间隔（毫秒）。 */
    private static final long AWAIT_INTERVAL_MILLIS = 20L;

    /** 被采集的业务 SQL：单条 SELECT（PG 准入要求恰好一条语句）。 */
    private static final String BUSINESS_SQL =
            "SELECT id FROM t_order WHERE created_at = DATE '2026-05-01'";

    /** 固定摘要：内容与业务 SQL 对应即可，缓存键只需稳定可复现。 */
    private static final String SQL_DIGEST = "h2pg0000000000000000000000000000000000000000000000000000000pg";

    private final List<DruidDataSource> dataSources = new ArrayList<DruidDataSource>();
    private final List<PlanCollectorFactory.Assembly> assemblies =
            new ArrayList<PlanCollectorFactory.Assembly>();

    @AfterEach
    void tearDown() {
        for (PlanCollectorFactory.Assembly assembly : assemblies) {
            ExplainSidecar sidecar = assembly.getSidecar();
            if (sidecar != null) {
                sidecar.close();
            }
            PlanMetrics metrics = assembly.getMetrics();
            if (metrics != null) {
                metrics.stopSummaryLog();
                metrics.unregister();
            }
        }
        assemblies.clear();
        for (DruidDataSource ds : dataSources) {
            try {
                ds.close();
            } catch (RuntimeException ignored) {
                // 清理期异常不影响判定；真实失败会由用例断言暴露
            }
        }
        dataSources.clear();
    }

    // ==================================================================
    // 装配
    // ==================================================================

    @Test
    @DisplayName("装配：PG 模式 H2 池 + postgresql 方言 → 采集可用，指标已注册，无 unsupportedDialect")
    void pgAssemblyIsAvailable() throws Exception {
        String dsId = DS_PREFIX + "_asm_" + System.nanoTime();
        DruidDataSource ds = newPgDataSource(dsId);

        PlanCollectorFactory.Assembly assembly = assemble(ds, pgProperties(), dsId);

        assertThat(assembly.isAvailable()).as("PG 模式应能装配出完整采集链路").isTrue();
        assertThat(assembly.getSidecar()).as("可用时装配必须给出旁路线程").isNotNull();
        assertThat(assembly.getMetrics()).as("可用时装配必须给出指标").isNotNull();
        assertThat(assembly.getUnavailabilityReason()).as("可用时不应有不可用原因").isNull();
        assertThat(isPlanMetricsRegistered(dsId)).as("采集指标应注册到 JMX（运维的观测入口）").isTrue();

        PlanMetrics metrics = assembly.getMetrics();
        assertThat(metrics.getUnsupportedDialect())
                .as("postgresql 是受支持方言，绝不能计入 unsupportedDialect")
                .isZero();
    }

    @Test
    @DisplayName("装配：数据源不是 javax.sql.DataSource 时降级为不可用，且不抛异常")
    void nonDataSourceDegradesToUnavailable() {
        PlanCollectorFactory.Assembly assembly =
                PlanCollectorFactory.assemble("not-a-datasource", pgProperties(), "h2pg_not_ds", null);

        assertThat(assembly.isAvailable()).as("拿不到连接就不采集（fail-open）").isFalse();
        assertThat(assembly.getUnavailabilityReason())
                .as("不可用原因必须可读，供运维定位")
                .contains("javax.sql.DataSource");
    }

    // ==================================================================
    // 42001 → COLLECT_ERROR（同步，直连真实 H2 池）
    // ==================================================================

    @Test
    @DisplayName("H2 拒绝 EXPLAIN (FORMAT JSON)（SQLState 42001）→ 计 COLLECT_ERROR 且不抛出")
    void h2RejectsJsonExplainAsCollectError() throws Exception {
        String dsId = DS_PREFIX + "_err_" + System.nanoTime();
        DruidDataSource ds = newPgDataSource(dsId);
        ExplainConfig config = ExplainConfig.fromProperties(pgProperties());
        PlanMetrics metrics = new PlanMetrics(dsId);
        PlanCollector collector = pgCollector(ds, config, metrics);

        collector.collect(pgRequest());

        assertThat(metrics.getFailed()).as("一次采集失败应计一次失败总数").isEqualTo(1L);
        Map<String, Long> byKind = metrics.getFailedByKind();
        assertThat(byKind)
                .as("42001 是普通 SQL 异常，不是权限拒绝")
                .containsEntry(PlanCollector.FailureKind.COLLECT_ERROR.name(), 1L);
        assertThat(byKind)
                .as("H2 的 42001 不得被误判为权限拒绝")
                .doesNotContainKey(PlanCollector.FailureKind.PERMISSION_DENIED.name());
        assertThat(metrics.getSucceeded()).as("失败路径不得写缓存").isZero();
    }

    @Test
    @DisplayName("失败后连接被归还：activeCount 回到 0，池不被采集拖住")
    void connectionIsReturnedAfterCollectError() throws Exception {
        String dsId = DS_PREFIX + "_ret_" + System.nanoTime();
        DruidDataSource ds = newPgDataSource(dsId);
        ExplainConfig config = ExplainConfig.fromProperties(pgProperties());
        PlanMetrics metrics = new PlanMetrics(dsId);
        PlanCollector collector = pgCollector(ds, config, metrics);

        assertThat(ds.getActiveCount()).as("采集前池里没有借出的连接").isZero();

        collector.collect(pgRequest());

        assertThat(ds.getActiveCount())
                .as("失败的采集也必须归还连接，否则连接池会被旁路采集耗尽")
                .isZero();
    }

    @Test
    @DisplayName("采集失败不影响业务 SQL：同一个池上业务查询照常成功")
    void businessSqlStillWorksAfterCollectFailure() throws Exception {
        String dsId = DS_PREFIX + "_biz_" + System.nanoTime();
        DruidDataSource ds = newPgDataSource(dsId);
        ExplainConfig config = ExplainConfig.fromProperties(pgProperties());
        PlanMetrics metrics = new PlanMetrics(dsId);
        PlanCollector collector = pgCollector(ds, config, metrics);

        collector.collect(pgRequest());

        try (Connection connection = ds.getConnection();
             Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery("SELECT COUNT(*) FROM t_order")) {
            if (!rs.next()) {
                fail("业务查询应返回一行");
            }
            assertThat(rs.getInt(1)).as("表里应有 1 行数据").isEqualTo(1);
        }
    }

    @Test
    @DisplayName("对照：同一 H2 库用 MySQL 前缀（EXPLAIN）可跑通 → 42001 的成因是 PG 专用前缀")
    void mysqlPrefixSucceedsOnSameH2Database() throws Exception {
        String dsId = DS_PREFIX + "_cmp_" + System.nanoTime();
        DruidDataSource ds = newPgDataSource(dsId);
        ExplainConfig config = ExplainConfig.fromProperties(pgProperties());
        PlanMetrics metrics = new PlanMetrics(dsId);
        // 同一套配置、同一个库，只把有效方言换成 mysql（前缀随之变成 "EXPLAIN "）
        EffectiveDialect mysql = EffectiveDialect.resolve(config, DbType.mysql);
        PlanCollector collector = new PlanCollector(config,
                new PlanCollectorFactory.DataSourceConnectionProvider(ds, config, "mysql"),
                new ExplainPlanParser(), new PlanCache(config, new SystemNanoClock()),
                new NegativePlanMemory(config, new SystemNanoClock()),
                new PlanCollectionCircuitBreaker(new SystemNanoClock(), 30_000L, 300_000L),
                new SystemNanoClock(), metrics, mysql);

        collector.collect(pgRequest());

        assertThat(metrics.getFailed())
                .as("H2 能执行普通 EXPLAIN；失败只应来自 PG 专用的 (FORMAT JSON) 前缀")
                .isZero();
        assertThat(metrics.getSucceeded()).as("MySQL 前缀在同一个 H2 库上应采集成功").isEqualTo(1L);
    }

    // ==================================================================
    // 提交（旁路线程）
    // ==================================================================

    @Test
    @DisplayName("提交：sidecar 收到请求 → 采样线程执行 → 42001 计 COLLECT_ERROR，异常不外溢")
    void submittedRequestIsCollectedAndFailureIsContained() throws Exception {
        String dsId = DS_PREFIX + "_sub_" + System.nanoTime();
        DruidDataSource ds = newPgDataSource(dsId);
        PlanCollectorFactory.Assembly assembly = assemble(ds, pgProperties(), dsId);
        ExplainSidecar sidecar = assembly.getSidecar();
        PlanMetrics metrics = assembly.getMetrics();

        sidecar.submitWithClock(SQL_DIGEST, "postgresql", "", "1", BUSINESS_SQL);

        assertThat(metrics.getSubmitted()).as("提交应在主路径同步计数").isEqualTo(1L);
        awaitFailure(metrics);

        assertThat(metrics.getFailedByKind())
                .as("旁路线程里的 42001 同样归 COLLECT_ERROR")
                .containsEntry(PlanCollector.FailureKind.COLLECT_ERROR.name(), 1L);
        assertThat(sidecar.isClosed())
                .as("一次采集失败不得停掉旁路线程（否则采集静默停摆）")
                .isFalse();
        assertThat(ds.getActiveCount()).as("失败的采集也必须归还连接").isZero();
    }

    // ==================================================================
    // 不依赖真实 PG
    // ==================================================================

    @Test
    @DisplayName("本用例跑在 H2 上，不依赖任何真实 PostgreSQL 实例")
    void runsOnH2WithoutRealPostgres() throws Exception {
        String dsId = DS_PREFIX + "_drv_" + System.nanoTime();
        DruidDataSource ds = newPgDataSource(dsId);

        try (Connection connection = ds.getConnection()) {
            assertThat(connection.getMetaData().getDatabaseProductName())
                    .as("确认用例连的是 H2 —— 真实 PG 由 pg-real profile 的 PostgresRealSmokeTest 负责")
                    .containsIgnoringCase("H2");
        }
    }

    // ==================================================================
    // 辅助
    // ==================================================================

    private PlanCollectorFactory.Assembly assemble(DruidDataSource ds, Properties props, String dsId) {
        PlanCollectorFactory.Assembly assembly =
                PlanCollectorFactory.assemble(ds, props, dsId, DbType.postgresql);
        assemblies.add(assembly);
        return assembly;
    }

    /**
     * 构造一条走真实 H2 池的 PG 采集器。
     *
     * @param ds      H2 数据源（PG 模式）
     * @param config  采集配置
     * @param metrics 指标（不注册 JMX，避免用例之间抢同一个 ObjectName）
     * @return 采集器
     */
    private static PlanCollector pgCollector(DruidDataSource ds, ExplainConfig config, PlanMetrics metrics) {
        NanoClock clock = new SystemNanoClock();
        return new PlanCollector(config,
                new PlanCollectorFactory.DataSourceConnectionProvider(ds, config, "mysql"),
                new PostgresExplainPlanParser(),
                new PlanCache(config, clock),
                new NegativePlanMemory(config, clock),
                new PlanCollectionCircuitBreaker(clock, 30_000L, 300_000L),
                clock, metrics,
                EffectiveDialect.resolve(config, DbType.postgresql));
    }

    /** 构造一条待采集的 PG 请求（单条 SELECT）。 */
    private static PlanRequest pgRequest() {
        return new PlanRequest(SQL_DIGEST, "postgresql", "", "1", BUSINESS_SQL, System.nanoTime());
    }

    /** PG 模式的采集配置：开启采集、阈值 1（首次即采样）、限流放宽。 */
    private static Properties pgProperties() {
        Properties props = new Properties();
        props.setProperty(ExplainConfig.KEY_ENABLED, "true");
        props.setProperty(ExplainConfig.KEY_SAMPLE_THRESHOLD, "1");
        props.setProperty(ExplainConfig.KEY_RATE_LIMIT, "100");
        return props;
    }

    /** 建一个 PG 模式的 H2 内存库（含一张带索引的业务表）。 */
    private DruidDataSource newPgDataSource(String dsId) throws Exception {
        DruidDataSource ds = new DruidDataSource();
        dataSources.add(ds);
        ds.setUrl("jdbc:h2:mem:" + dsId + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
        ds.setDriverClassName("org.h2.Driver");
        ds.setUsername("sa");
        ds.setPassword("");
        ds.setInitialSize(1);
        ds.setMaxActive(4);
        ds.init();
        try (Connection connection = ds.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE IF NOT EXISTS t_order (id INT PRIMARY KEY, created_at DATE)");
            statement.execute("CREATE INDEX IF NOT EXISTS idx_order_created ON t_order(created_at)");
            statement.execute("INSERT INTO t_order VALUES (1, DATE '2026-05-01')");
        }
        return ds;
    }

    /** 等待旁路线程把失败计数落账（上限 {@link #AWAIT_TIMEOUT_MILLIS}）。 */
    /**
     * 等到「失败被分类计数」为止——不是等到「失败总数 > 0」为止。
     *
     * <p>这两个不是同一个时刻：{@code PlanFunnelCounters.addFailed} 先
     * {@code failed.addAndGet(delta)} 再 {@code failedByKind...addAndGet(delta)}，
     * 中间有一个极短的窗口。测试若等前者却断言后者，就会在这个窗口里读到
     * 「总数已 +1、分类还是空」——本用例曾因此偶发假红。</p>
     *
     * <p>等自己真正要断言的东西，是这类等待的通用规则：
     * 等一个代理指标（总数）再去读另一个（分类），本质上是在赌两者同步。</p>
     */
    private static void awaitFailure(PlanMetrics metrics) {
        long deadline = System.nanoTime() + AWAIT_TIMEOUT_MILLIS * 1_000_000L;
        while (System.nanoTime() < deadline) {
            if (!metrics.getFailedByKind().isEmpty()) {
                return;
            }
            try {
                Thread.sleep(AWAIT_INTERVAL_MILLIS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private static ObjectName planMetricsName(String dataSourceId) throws Exception {
        return new ObjectName("whale.audit:type=PlanMetrics,ds=" + ObjectName.quote(dataSourceId));
    }

    private static boolean isPlanMetricsRegistered(String dataSourceId) throws Exception {
        MBeanServer server = ManagementFactory.getPlatformMBeanServer();
        return server.isRegistered(planMetricsName(dataSourceId));
    }
}
