package io.github.boyingliu01.whaleaudit.filter;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.alibaba.druid.DbType;
import io.github.boyingliu01.whaleaudit.api.Violation;
import io.github.boyingliu01.whaleaudit.api.ViolationLevel;
import io.github.boyingliu01.whaleaudit.config.AuditConfig;
import io.github.boyingliu01.whaleaudit.config.RuleConfigLoader;
import io.github.boyingliu01.whaleaudit.explain.PlanCorroborator;
import io.github.boyingliu01.whaleaudit.explain.PlanEvidence;
import io.github.boyingliu01.whaleaudit.explain.PlanEvidenceQuery;
import io.github.boyingliu01.whaleaudit.explain.PlanMetrics;
import io.github.boyingliu01.whaleaudit.explain.PlanResult;
import io.github.boyingliu01.whaleaudit.explain.PlanRuleEvaluator;
import io.github.boyingliu01.whaleaudit.metrics.AuditMetrics;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.sql.SQLException;
import java.util.Collections;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * PG 计划证据在 filter 层的处置闭环（AC-023）。
 *
 * <h3>为什么不能只测 explain 包</h3>
 * <p>「PG 计划能被解析成 {@link PlanResult}」与「这条计划能正确影响一条已上报的违规」
 * 是两件事，中间隔着处置层的三条独立口径：</p>
 * <ul>
 *   <li><b>降级</b>：WH006 的 WARN 是否真的变成 INFO（而不是只改了计数口径）；</li>
 *   <li><b>产出</b>：WH009 是否真的多出一条 WARN 违规（而不是只调了一次判定器）；</li>
 *   <li><b>护栏</b>：{@code planDowngraded} / {@code planRuleViolations} 是否各计一次
 *       （关闭态必须恒 0）。</li>
 * </ul>
 * <p>这三条都在 {@link ViolationDisposer} 里，而处置层的分支是<b>顺序敏感</b>的
 * （治理封顶 → 计划佐证 → 按有效级别处置）。只在 explain 包断言判定结果，
 * 会漏掉「判定对了但处置没接上」这一类最常见的接线缺陷。</p>
 *
 * <h3>为什么证据是「造」出来的</h3>
 * <p>测试环境只有 H2，它的 {@code EXPLAIN} 不产出 MySQL 表格式、也不产出 PG JSON 计划；
 * 真实 PG 需要外部服务。因此这里直接构造 PG 形状的 {@link PlanResult}
 * （与 {@code PostgresPlanNormalizer} 的输出同构），把「证据 → 处置」这段接线钉死。</p>
 */
@DisplayName("PG 计划证据的 filter 层闭环（AC-023）")
class ViolationDisposerPgPlanTest { // NOPMD UseUtilityClass JUnit 测试类须可实例化且非 final

    /** 计划缓存键（内容摘要），与 {@link SqlContext} 传入的一致。 */
    private static final String DIGEST = "sha256:pg-ctx";

    /** 参数化指纹。 */
    private static final String FINGERPRINT = "SELECT * FROM orders WHERE DATE(created_at) = ?";

    /** WH009 全表扫描告警行数阈值。 */
    private static final long ROWS_THRESHOLD = 10000L;

    private ListAppender<ILoggingEvent> violationAppender;
    private AuditMetrics metrics;
    private PlanMetrics planMetrics;

    @BeforeEach
    void setUp() {
        violationAppender = attach("whale.audit.violation");
        metrics = new AuditMetrics("pg-disposer-test");
        planMetrics = new PlanMetrics("pg-disposer-test", false);
    }

    @AfterEach
    void tearDown() {
        detach("whale.audit.violation", violationAppender);
    }

    // ==================================================================
    // WH006：降级闭环
    // ==================================================================

    @Test
    @DisplayName("WH006 + PG 索引定位证据 → 降级为 INFO，且计数一次")
    void wh006DowngradesToInfoWithPgEvidence() {
        ViolationDisposer disposer = disposer(effectivePgPlan(), effectivePgPlan());

        disposer.dispose(Collections.singletonList(wh006Violation()), loaded(), pgConfig(), ctx());

        assertThat(metrics.getViolationCounts())
                .as("降级后按 INFO 计数")
                .containsEntry("WH006|INFO", 1L)
                .doesNotContainKey("WH006|WARN");
        assertThat(planMetrics.getDowngraded()).as("降级护栏计一次").isEqualTo(1L);
        assertThat(violationAppender.list).hasSize(1);
        assertThat(violationAppender.list.get(0).getLevel()).isEqualTo(Level.INFO);
        assertThat(violationAppender.list.get(0).getFormattedMessage())
                .as("降级必须附上证据，否则日志里看不出降级发生过")
                .contains("planEvidence=")
                .contains("indexUsage=EFFECTIVE");
    }

    @Test
    @DisplayName("WH006 + PG 全表扫描证据 → 保持 WARN，不降级")
    void wh006KeepsWarnWithPgSeqScanEvidence() {
        ViolationDisposer disposer = disposer(seqScanPgPlan(20000L), seqScanPgPlan(20000L));

        disposer.dispose(Collections.singletonList(wh006Violation()), loaded(), pgConfig(), ctx());

        assertThat(metrics.getViolationCounts())
                .as("PG 全表扫描说明索引没被用上，WH006 判定成立，保持 WARN")
                .containsEntry("WH006|WARN", 1L)
                .doesNotContainKey("WH006|INFO");
        assertThat(planMetrics.getDowngraded()).as("未降级则护栏恒 0").isZero();
        assertThat(violationAppender.list).hasSize(1);
        assertThat(violationAppender.list.get(0).getLevel()).isEqualTo(Level.WARN);
    }

    @Test
    @DisplayName("WH006 + 无证据 → 保持 WARN（fail-closed）")
    void wh006KeepsWarnWithoutEvidence() {
        ViolationDisposer disposer = disposer(null, null);

        disposer.dispose(Collections.singletonList(wh006Violation()), loaded(), pgConfig(), ctx());

        assertThat(metrics.getViolationCounts()).containsEntry("WH006|WARN", 1L);
        assertThat(planMetrics.getDowngraded()).isZero();
    }

    // ==================================================================
    // WH009：产出闭环
    // ==================================================================

    @Test
    @DisplayName("WH009 开启 + PG 大表全扫证据 → 产出一条 WARN 违规并计护栏")
    void wh009ProducesWarnViolationForPgSeqScan() {
        ViolationDisposer disposer = disposer(seqScanPgPlan(20000L), seqScanPgPlan(20000L));

        disposer.dispose(Collections.<Violation>emptyList(), wh009Enabled(), pgConfig(), ctx());

        assertThat(metrics.getViolationCounts())
                .as("WH009 命中必须按 WARN 计数")
                .containsEntry("WH009|WARN", 1L);
        assertThat(planMetrics.getRuleViolations()).as("WH009 命中护栏计一次").isEqualTo(1L);
        assertThat(violationAppender.list).hasSize(1);
        assertThat(violationAppender.list.get(0).getFormattedMessage())
                .contains("ruleId=WH009")
                .contains("全表扫描");
    }

    @Test
    @DisplayName("WH009 默认关闭 → 不产出违规，护栏恒 0")
    void wh009DisabledProducesNothing() {
        ViolationDisposer disposer = disposer(seqScanPgPlan(20000L), seqScanPgPlan(20000L));

        disposer.dispose(Collections.<Violation>emptyList(), loaded(), pgConfig(), ctx());

        assertThat(metrics.getViolationCounts()).doesNotContainKey("WH009|WARN");
        assertThat(planMetrics.getRuleViolations())
                .as("规则关闭时指标必须恒 0，否则「规则没开但指标在涨」会误导排障")
                .isZero();
        assertThat(violationAppender.list).isEmpty();
    }

    @Test
    @DisplayName("WH009 开启 + 非全表扫证据 → 不产出违规")
    void wh009IgnoresNonFullScanEvidence() {
        ViolationDisposer disposer = disposer(effectivePgPlan(), effectivePgPlan());

        disposer.dispose(Collections.<Violation>emptyList(), wh009Enabled(), pgConfig(), ctx());

        assertThat(metrics.getViolationCounts()).doesNotContainKey("WH009|WARN");
        assertThat(planMetrics.getRuleViolations()).isZero();
    }

    @Test
    @DisplayName("WH009 与 WH006 同批处置：各自独立计数，互不覆盖")
    void wh006AndWh009Coexist() {
        ViolationDisposer disposer = disposer(seqScanPgPlan(20000L), seqScanPgPlan(20000L));

        disposer.dispose(Collections.singletonList(wh006Violation()), wh009Enabled(), pgConfig(), ctx());

        assertThat(metrics.getViolationCounts())
                .containsEntry("WH006|WARN", 1L)
                .containsEntry("WH009|WARN", 1L);
        assertThat(violationAppender.list).hasSize(2);
    }

    @Test
    @DisplayName("PG 证据缺失时处置不抛异常、也不阻断")
    void missingEvidenceNeverBreaksDisposal() {
        ViolationDisposer disposer = disposer(null, null);

        SQLException block = disposer.dispose(
                Collections.singletonList(wh006Violation()), loaded(), pgConfig(), ctx());

        assertThat(block == null).as("WARN 不阻断").isTrue();
        assertThat(metrics.getViolationCounts()).containsEntry("WH006|WARN", 1L);
    }

    // ==================================================================
    // 夹具
    // ==================================================================

    /**
     * 构造处置器。
     *
     * @param corroborationPlan 佐证（WH006）用的计划；null 表示无证据
     * @param wh009Plan         WH009 用的计划；null 表示无证据
     * @return 处置器
     */
    private ViolationDisposer disposer(PlanResult corroborationPlan, PlanResult wh009Plan) {
        final PlanEvidence corroborationEvidence = corroborationPlan == null
                ? null : new PlanEvidence(corroborationPlan, 1L, DIGEST, 2);
        final PlanEvidence wh009Evidence = wh009Plan == null
                ? null : new PlanEvidence(wh009Plan, 1L, DIGEST, 2);

        PlanCorroborator corroborator = new PlanCorroborator(true, digest ->
                DIGEST.equals(digest) ? corroborationEvidence : null);
        PlanEvidenceQuery evidenceQuery = digest ->
                DIGEST.equals(digest) ? wh009Evidence : null;
        return new ViolationDisposer(DisposalContext.builder(new ViolationReporter())
                .metrics(metrics).corroborator(corroborator).planMetrics(planMetrics)
                .planEvaluation(new PlanRuleEvaluator(ROWS_THRESHOLD), evidenceQuery)
                .build());
    }

    /** PG 索引定位计划（Index Scan + Index Cond → EFFECTIVE）。 */
    private static PlanResult effectivePgPlan() {
        return PlanResult.of(PlanResult.AccessType.UNKNOWN, PlanResult.IndexUsage.EFFECTIVE,
                "orders_customer_idx", "orders_customer_idx", 3L, "Index Scan x1");
    }

    /** PG 全表扫描计划（Seq Scan → ALL + 行数）。 */
    private static PlanResult seqScanPgPlan(long rows) {
        return PlanResult.of(PlanResult.AccessType.ALL, PlanResult.IndexUsage.NONE,
                null, null, rows, "Seq Scan x1");
    }

    /** WH006 违规（函数包裹列 → WARN）。 */
    private static Violation wh006Violation() {
        return Violation.builder()
                .ruleId("WH006")
                .level(ViolationLevel.WARN)
                .sqlFingerprint(FINGERPRINT)
                .dbType(DbType.postgresql)
                .tables(Collections.singletonList("orders"))
                .violationDesc("列被函数包裹: created_at")
                .build();
    }

    /** PG 形态的运行上下文。 */
    private static SqlContext ctx() {
        return new SqlContext(FINGERPRINT, DIGEST);
    }

    /** PG 形态的全局配置。 */
    private static AuditConfig pgConfig() {
        return new AuditConfig(true, false, AuditConfig.Env.DEV, DbType.postgresql,
                16, 8, 60, AuditConfig.ParseFailAction.ALLOW, 1L);
    }

    /** 默认规则配置（WH009 默认 OFF）。 */
    private static RuleConfigLoader.LoadedConfig loaded() {
        Properties props = new Properties();
        props.setProperty("whale.audit.enabled", "true");
        props.setProperty("whale.audit.env", "dev");
        props.setProperty("whale.audit.dbtype", "postgresql");
        return new RuleConfigLoader(props).load();
    }

    /** 打开 WH009 的规则配置。 */
    private static RuleConfigLoader.LoadedConfig wh009Enabled() {
        Properties props = new Properties();
        props.setProperty("whale.audit.enabled", "true");
        props.setProperty("whale.audit.env", "dev");
        props.setProperty("whale.audit.dbtype", "postgresql");
        props.setProperty("whale.audit.rule.WH009.level", "warn");
        return new RuleConfigLoader(props).load();
    }

    private static ListAppender<ILoggingEvent> attach(String loggerName) {
        Logger logger = (Logger) LoggerFactory.getLogger(loggerName);
        ListAppender<ILoggingEvent> appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        return appender;
    }

    private static void detach(String loggerName, ListAppender<ILoggingEvent> appender) {
        ((Logger) LoggerFactory.getLogger(loggerName)).detachAppender(appender);
    }
}
