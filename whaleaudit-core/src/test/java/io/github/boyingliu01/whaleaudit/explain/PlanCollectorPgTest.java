package io.github.boyingliu01.whaleaudit.explain;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.sql.SQLException;
import java.util.Collections;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * {@link PlanCollector} 在 PostgreSQL 方言下的采集路径（设计 §5.1 / §5.4 / AC-012）。
 *
 * <h3>一、这个类守的是六条失败路径的「不外溢 + 恰一次归还」</h3>
 * <p>采集是旁路能力（HC-1 fail-open），但「不外溢」不等于「随便处理」：
 * 每条失败路径都必须做到三件事 —— <b>异常不逃逸</b>、<b>连接恰归还一次</b>、
 * <b>计数归到正确的分类</b>。前两件是资源与可用性，第三件是可观测性：
 * 分类错了，运维就会往错的方向查。</p>
 * <p>因此本类逐条注入失败来源：SQL 异常、borrow 失败、权限拒绝、超时、
 * 以及<b>非 SQLException 的运行时异常</b>。最后一条必须单独注入 ——
 * 它是 {@code UNEXPECTED} 分类的唯一来源，用 SQLException 注入永远测不到。</p>
 *
 * <h3>二、为什么「连接恰归还一次」要逐路径断言</h3>
 * <p>「异常路径忘了 finally」是资源泄漏最常见的形态，而在功能测试里完全不可见
 * （业务照常跑，只是连接池慢慢见底）。假 Connection 自己数 {@code close()} 次数，
 * 让每条路径都留下「归还过、且只归还一次」的证据。</p>
 *
 * <h3>三、超时语义（ADR-005）</h3>
 * <p>超时为 0 时<b>不调用</b> {@code setQueryTimeout}：对「不支持该方法的驱动」
 * 调用它会抛 {@code SQLFeatureNotSupportedException}，
 * 把一次本可成功的采集变成失败。非法配置同样回落 0（= 不设超时）。</p>
 */
@DisplayName("PG 计划采集器（设计 §5.1 / AC-012）")
class PlanCollectorPgTest { // NOPMD UseUtilityClass JUnit 测试类须可实例化且非 final

    private static final String SELECT_SQL = "SELECT * FROM t_order WHERE created_at > '2026-01-01'";

    /** PG 的 EXPLAIN (FORMAT JSON) 结果：单列 QUERY PLAN，内含一棵走索引的计划树。 */
    private static final String PG_INDEX_PLAN_JSON =
            "[{\"Plan\":{\"Node Type\":\"Index Scan\",\"Relation Name\":\"t_order\","
                    + "\"Index Name\":\"idx_created\",\"Index Cond\":\"(created_at > '2026-01-01')\","
                    + "\"Plan Rows\":42}}]";

    private PlanTestFixtures.FakeNanoClock clock;
    private PlanTestFixtures.RecordingMetricsSink metrics;
    private PlanCache cache;
    private NegativePlanMemory memory;
    private PlanCollectionCircuitBreaker breaker;
    private ListAppender<ILoggingEvent> logAppender;

    @BeforeEach
    void setUp() {
        clock = new PlanTestFixtures.FakeNanoClock();
        metrics = new PlanTestFixtures.RecordingMetricsSink();
        cache = new PlanCache(ExplainConfig.builder().build(), clock);
        memory = new NegativePlanMemory(ExplainConfig.builder().build(), clock);
        breaker = new PlanCollectionCircuitBreaker(clock, 1_000L, 4_000L);
        logAppender = attach();
    }

    @AfterEach
    void tearDown() {
        ((Logger) LoggerFactory.getLogger(PlanFailureDiagnostics.class)).detachAppender(logAppender);
        io.github.boyingliu01.whaleaudit.probe.InternalSqlMarker.clear();
    }

    private static ListAppender<ILoggingEvent> attach() {
        Logger logger = (Logger) LoggerFactory.getLogger(PlanFailureDiagnostics.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        return appender;
    }

    private static long warnCount(ListAppender<ILoggingEvent> appender) {
        return appender.list.stream().filter(e -> e.getLevel() == Level.WARN).count();
    }

    // ==================================================================
    // 一、成功路径
    // ==================================================================

    @Test
    @DisplayName("★ PG 成功路径：EXPLAIN 前缀为 \"EXPLAIN (FORMAT JSON) \"，借还恰一次，计数为成功")
    void pgSuccessPathUsesJsonExplainPrefix() {
        PlanTestFixtures.FakeProvider provider = PlanTestFixtures.provider()
                .rows(Collections.singletonList(PlanTestFixtures.pgRow(PG_INDEX_PLAN_JSON)));
        PlanCollector collector = collector(provider);

        collector.collect(pgRequest(SELECT_SQL));

        assertThat(provider.executedSql())
                .as("PG 必须用 JSON 格式 EXPLAIN，文本格式随版本漂移")
                .containsExactly("EXPLAIN (FORMAT JSON) " + SELECT_SQL);
        assertThat(provider.borrowCount()).isEqualTo(1);
        assertThat(provider.closeCount()).as("连接必须恰归还一次").isEqualTo(1);
        assertThat(metrics.deltaOf("planSucceeded")).isEqualTo(1L);
        assertThat(metrics.deltaOf("planFailed")).isZero();
        assertThat(cache.size()).as("成功的计划应进缓存").isEqualTo(1);
    }

    @Test
    @DisplayName("★ MySQL 仍是 \"EXPLAIN \" 前缀（零回归，INV-1）")
    void mysqlPrefixIsUnchanged() {
        PlanTestFixtures.FakeProvider provider = PlanTestFixtures.provider();

        collector(provider, ExplainConfig.builder().build(),
                EffectiveDialect.of(EffectiveDialect.MYSQL)).collect(mysqlRequest(SELECT_SQL));

        assertThat(provider.executedSql()).containsExactly("EXPLAIN " + SELECT_SQL);
    }

    // ==================================================================
    // 二、六条失败路径
    // ==================================================================

    @Test
    @DisplayName("★ 路径①：EXPLAIN 抛 SQL 异常 → COLLECT_ERROR，连接仍恰归还一次，无异常逃逸")
    void sqlExceptionIsClassifiedAndConnectionReturned() {
        PlanTestFixtures.FakeProvider provider = PlanTestFixtures.provider().explainFails(9999);

        assertThatCode(() -> collector(provider).collect(pgRequest(SELECT_SQL)))
                .doesNotThrowAnyException();

        assertThat(provider.closeCount()).as("异常路径也必须归还连接").isEqualTo(1);
        assertThat(metrics.deltaOf("planFailed[COLLECT_ERROR]")).isEqualTo(1L);
        assertThat(breaker.getConsecutiveFailures()).isEqualTo(1);
    }

    @Test
    @DisplayName("★ 路径②：借连接失败 → CONNECT_ERROR，没有连接可归还，无异常逃逸")
    void borrowFailureIsClassified() {
        PlanTestFixtures.FakeProvider provider = PlanTestFixtures.provider().borrowFails(0);

        assertThatCode(() -> collector(provider).collect(pgRequest(SELECT_SQL)))
                .doesNotThrowAnyException();

        assertThat(provider.closeCount()).as("没借到连接就不该有 close").isZero();
        assertThat(metrics.deltaOf("planFailed[CONNECT_ERROR]")).isEqualTo(1L);
    }

    @Test
    @DisplayName("★ 路径③：权限拒绝（SQLState 42501）→ PERMISSION_DENIED，且只 WARN 一次")
    void pgPermissionDeniedIsClassifiedAndWarnedOnce() {
        PlanTestFixtures.FakeProvider provider = PlanTestFixtures.provider()
                .explainFails(42501).explainSqlState("42501");
        // 同一个采集器连采两条：一次性 WARN 的粒度是「采集器实例」（= 每 Filter 实例 × 每数据源），
        // 不是「每条 SQL」—— 换采集器等于换了一个实例，闩锁自然重来
        PlanCollector collector = collector(provider);

        collector.collect(pgRequest(SELECT_SQL));
        collector.collect(pgRequest("SELECT id FROM t_order"));

        assertThat(metrics.deltaOf("planFailed[PERMISSION_DENIED]")).isEqualTo(2L);
        assertThat(warnCount(logAppender))
                .as("权限不足会每条 SQL 重复触发，只提示一次")
                .isEqualTo(1L);
    }

    @Test
    @DisplayName("★ 路径④：超时被设置到 Statement 上，值与配置一致")
    void queryTimeoutIsAppliedToStatement() {
        PlanTestFixtures.FakeProvider provider = PlanTestFixtures.provider();
        Properties props = new Properties();
        props.setProperty(ExplainConfig.KEY_QUERY_TIMEOUT_SECONDS, "15");

        collector(provider, props).collect(pgRequest(SELECT_SQL));

        assertThat(provider.queryTimeouts()).containsExactly(15);
    }

    @Test
    @DisplayName("★ 路径⑤：EXPLAIN 抛非 SQLException → UNEXPECTED，连接仍恰归还一次，无异常逃逸")
    void runtimeExceptionIsClassifiedAsUnexpected() {
        PlanTestFixtures.FakeProvider provider = PlanTestFixtures.provider().explainThrowsRuntime();

        assertThatCode(() -> collector(provider).collect(pgRequest(SELECT_SQL)))
                .doesNotThrowAnyException();

        assertThat(provider.closeCount()).as("非 SQL 异常路径也必须归还连接").isEqualTo(1);
        assertThat(metrics.deltaOf("planFailed[UNEXPECTED]")).isEqualTo(1L);
        assertThat(breaker.getConsecutiveFailures()).isEqualTo(1);
    }

    @Test
    @DisplayName("★ 路径⑥：PG 的取消/超时（SQLState 57014）归 COLLECT_ERROR，不与权限拒绝混淆")
    void pgStatementTimeoutIsCollectError() {
        PlanTestFixtures.FakeProvider provider = PlanTestFixtures.provider()
                .explainFails(57014).explainSqlState("57014");

        collector(provider).collect(pgRequest(SELECT_SQL));

        assertThat(metrics.deltaOf("planFailed[COLLECT_ERROR]")).isEqualTo(1L);
        assertThat(metrics.deltaOf("planFailed[PERMISSION_DENIED]")).isZero();
    }

    // ==================================================================
    // 三、失败分类随方言而变（设计 §5.1 的表格）
    // ==================================================================

    @Test
    @DisplayName("★ 分类口径随方言而变：MySQL 的 1044 是权限拒绝，PG 的 1044 不是")
    void classificationIsDialectSpecific() {
        EffectiveDialect mysql = EffectiveDialect.of(EffectiveDialect.MYSQL);
        EffectiveDialect postgres = EffectiveDialect.of(EffectiveDialect.POSTGRESQL);

        assertThat(PlanCollector.classify(new SQLException("x", "42000", 1044), mysql))
                .isEqualTo(PlanCollector.FailureKind.PERMISSION_DENIED);
        assertThat(PlanCollector.classify(new SQLException("x", "42000", 1044), postgres))
                .as("PG 按 SQLState 判定，vendor code 不参与")
                .isEqualTo(PlanCollector.FailureKind.COLLECT_ERROR);
        assertThat(PlanCollector.classify(new SQLException("x", "42501", 42501), postgres))
                .isEqualTo(PlanCollector.FailureKind.PERMISSION_DENIED);
        assertThat(PlanCollector.classify(new SQLException("x", "57014", 57014), postgres))
                .isEqualTo(PlanCollector.FailureKind.COLLECT_ERROR);
        assertThat(PlanCollector.classify(new SQLException("x", "42001", 42001), postgres))
                .as("H2 的 42001 与 MySQL 的 42000 同义，都不是权限拒绝")
                .isEqualTo(PlanCollector.FailureKind.COLLECT_ERROR);
    }

    // ==================================================================
    // 四、超时配置语义（ADR-005）
    // ==================================================================

    @Test
    @DisplayName("★ 超时为 0 时不调用 setQueryTimeout（避免驱动不支持时把采集变成失败）")
    void zeroTimeoutDoesNotCallSetQueryTimeout() {
        PlanTestFixtures.FakeProvider provider = PlanTestFixtures.provider();

        collector(provider).collect(pgRequest(SELECT_SQL));

        assertThat(provider.queryTimeouts()).isEmpty();
        assertThat(metrics.deltaOf("planSucceeded")).isEqualTo(1L);
    }

    @Test
    @DisplayName("★ 超时合法范围 1..86400 全部生效")
    void validTimeoutsAreApplied() {
        int[] values = {1, 5, 30, 3600, 86400};
        for (int value : values) {
            PlanTestFixtures.FakeProvider provider = PlanTestFixtures.provider();
            Properties props = new Properties();
            props.setProperty(ExplainConfig.KEY_QUERY_TIMEOUT_SECONDS, String.valueOf(value));

            // 每轮换一条 SQL：否则第二轮命中计划缓存，压根不会执行 EXPLAIN，断言会假绿
            collector(provider, props).collect(pgRequest(selectSql("ok" + value)));

            assertThat(provider.queryTimeouts())
                    .as("超时 %d 应被设置", value)
                    .containsExactly(value);
        }
    }

    @Test
    @DisplayName("★ 超时非法值回落 0：不设置超时，且计 planQueryTimeoutInvalid")
    void invalidTimeoutFallsBackToZero() {
        String[] invalid = {"-1", "1.5", "1e3", "abc", "86401", "+5", "  "};

        for (int i = 0; i < invalid.length; i++) {
            String value = invalid[i];
            PlanTestFixtures.FakeProvider provider = PlanTestFixtures.provider();
            Properties props = new Properties();
            props.setProperty(ExplainConfig.KEY_QUERY_TIMEOUT_SECONDS, value);

            // 每轮换一条 SQL：让每轮都真正走到 EXPLAIN（否则缓存命中会让断言空转）
            collector(provider, props).collect(pgRequest(selectSql("bad" + i)));

            assertThat(provider.queryTimeouts())
                    .as("非法值 %s 应回落为「不设超时」", value)
                    .isEmpty();
            assertThat(metrics.deltaOf("planSucceeded"))
                    .as("非法值不应让采集失败（第 %d 个非法值之后累计成功数应为 %d）", i, i + 1)
                    .isEqualTo(i + 1);
        }
    }

    @Test
    @DisplayName("★ 超时未配置：不计数、不告警（正常态，不制造日志噪音）")
    void absentTimeoutIsNotCounted() {
        PlanTestFixtures.FakeProvider provider = PlanTestFixtures.provider();

        collector(provider, new Properties()).collect(pgRequest(SELECT_SQL));

        assertThat(metrics.deltaOf("planQueryTimeoutInvalid")).isZero();
        assertThat(warnCount(logAppender)).isZero();
    }

    @Test
    @DisplayName("★ 驱动拒绝 setQueryTimeout：采集照样成功（fail-open），护栏失效被计数")
    void guardrailDisabledIsCountedWhileCollectionStillSucceeds() {
        PlanTestFixtures.FakeProvider provider = PlanTestFixtures.provider().setQueryTimeoutFails();
        Properties props = new Properties();
        props.setProperty(ExplainConfig.KEY_QUERY_TIMEOUT_SECONDS, "30");

        collector(provider, props).collect(pgRequest(SELECT_SQL));

        assertThat(metrics.deltaOf("planSucceeded"))
                .as("护栏装不上不得让采集失败（HC-2 fail-open）")
                .isEqualTo(1L);
        assertThat(metrics.deltaOf("planFailed")).isZero();
        assertThat(metrics.deltaOf("planQueryTimeoutGuardrailDisabled"))
                .as("护栏失效必须有机器可读的计数，否则运维只能看到一次性 WARN、算不出敞口")
                .isEqualTo(1L);
        assertThat(metrics.deltaOf("planQueryTimeoutInvalid"))
                .as("这是「装不上」，不是「配置写错」，两者必须分开计数")
                .isZero();
    }

    @Test
    @DisplayName("★ 驱动抛运行期异常拒绝 setQueryTimeout：算护栏失效，不算采集故障")
    void runtimeExceptionFromSetQueryTimeoutCountsAsGuardrailFailure() {
        PlanTestFixtures.FakeProvider provider = PlanTestFixtures.provider().setQueryTimeoutThrowsRuntime();
        Properties props = new Properties();
        props.setProperty(ExplainConfig.KEY_QUERY_TIMEOUT_SECONDS, "30");

        collector(provider, props).collect(pgRequest(SELECT_SQL));

        assertThat(metrics.deltaOf("planSucceeded"))
                .as("护栏装不上不得让采集失败（HC-2 fail-open），运行期异常也不例外")
                .isEqualTo(1L);
        assertThat(metrics.deltaOf("planQueryTimeoutGuardrailDisabled"))
                .as("运行期异常同样是「护栏装不上」，必须进护栏失效计数，"
                        + "否则运维算不出敞口")
                .isEqualTo(1L);
        assertThat(metrics.deltaOf("planFailed"))
                .as("护栏装不上不是采集故障：不能混进失败计数，"
                        + "否则「采集链路坏了」与「超时护栏没装上」分不开")
                .isZero();
    }

    @Test
    @DisplayName("★ 护栏失效只告警一次，但计数逐次累加（日志防刷屏，计数不失真）")
    void guardrailDisabledWarnsOnceButCountsEveryOccurrence() {
        PlanTestFixtures.FakeProvider provider = PlanTestFixtures.provider().setQueryTimeoutFails();
        Properties props = new Properties();
        props.setProperty(ExplainConfig.KEY_QUERY_TIMEOUT_SECONDS, "30");

        // 同一个采集器实例：一次性闩锁挂在采集器上（生产里一个采集器 = 一个数据源），
        // 换采集器就换了一套闩锁，那不叫「去重」。
        // 每轮换一条 SQL：否则第二轮命中计划缓存，压根不会执行 EXPLAIN，断言会假绿。
        PlanCollector collector = collector(provider, props);
        collector.collect(pgRequest(selectSql("g1")));
        collector.collect(pgRequest(selectSql("g2")));

        assertThat(metrics.deltaOf("planQueryTimeoutGuardrailDisabled"))
                .as("计数必须如实反映发生频次")
                .isEqualTo(2L);
        assertThat(warnCount(logAppender))
                .as("同一故障会在每条 SQL 上重复触发，WARN 必须去重")
                .isEqualTo(1L);
    }

    @Test
    @DisplayName("★ 超时非法值在装配期计一次并告警一次（每 Filter 实例 × 每数据源）")
    void invalidTimeoutIsCountedAtAssemblyTime() {
        Properties props = new Properties();
        props.setProperty(ExplainConfig.KEY_ENABLED, "true");
        props.setProperty(ExplainConfig.KEY_QUERY_TIMEOUT_SECONDS, "-5");

        PlanCollectorFactory.Assembly assembly =
                PlanCollectorFactory.assemble(new FakeDataSource(), props, "ds-timeout-invalid",
                        com.alibaba.druid.DbType.postgresql);
        try {
            assertThat(assembly.getMetrics().getQueryTimeoutInvalid()).isEqualTo(1L);
        } finally {
            if (assembly.isAvailable()) {
                assembly.getSidecar().close();
                assembly.getMetrics().stopSummaryLog();
                assembly.getMetrics().unregister();
            }
        }
    }

    // ==================================================================
    // 辅助
    // ==================================================================

    private PlanCollector collector(PlanTestFixtures.FakeProvider provider) {
        return collector(provider, new Properties());
    }

    private PlanCollector collector(PlanTestFixtures.FakeProvider provider, Properties props) {
        ExplainConfig config = ExplainConfig.fromProperties(props);
        return collector(provider, config, EffectiveDialect.of(EffectiveDialect.POSTGRESQL));
    }

    private PlanCollector collector(PlanTestFixtures.FakeProvider provider, ExplainConfig config,
                                    EffectiveDialect dialect) {
        return new PlanCollector(config, provider, dialect.isPostgresql()
                ? new PostgresExplainPlanParser() : new ExplainPlanParser(),
                cache, memory, breaker, clock, metrics, dialect);
    }

    private static PlanRequest pgRequest(String sql) {
        return new PlanRequest(PlanCache.sqlDigest(sql), "postgresql", "schema-1", "config-1", sql, 1_000L);
    }

    /**
     * 造一条内容唯一的 SELECT。
     *
     * <p>用途：让同一测试方法里的多轮采集各自命中「缓存未命中」这条路径。
     * 否则第二轮会命中计划缓存直接返回，{@code setQueryTimeout} 根本不会被调用 ——
     * 断言会「假绿」（测的是一个没走到的分支）。</p>
     *
     * @param tag 区分标签
     * @return SELECT 语句
     */
    private static String selectSql(String tag) {
        return "SELECT * FROM t_order WHERE tag = '" + tag + "'";
    }

    private static PlanRequest mysqlRequest(String sql) {
        return new PlanRequest(PlanCache.sqlDigest(sql), "mysql", "schema-1", "config-1", sql, 1_000L);
    }
}
