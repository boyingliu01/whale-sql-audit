package io.github.boyingliu01.whaleaudit.filter;

import com.alibaba.druid.DbType;
import io.github.boyingliu01.whaleaudit.api.Violation;
import io.github.boyingliu01.whaleaudit.api.ViolationLevel;
import io.github.boyingliu01.whaleaudit.config.AuditConfig;
import io.github.boyingliu01.whaleaudit.config.RuleConfigLoader;
import io.github.boyingliu01.whaleaudit.explain.PlanCorroborator;
import io.github.boyingliu01.whaleaudit.explain.PlanEvidence;
import io.github.boyingliu01.whaleaudit.explain.PlanEvidenceQuery;
import io.github.boyingliu01.whaleaudit.explain.PlanResult;
import io.github.boyingliu01.whaleaudit.explain.PlanRuleEvaluator;
import io.github.boyingliu01.whaleaudit.metrics.AuditMetrics;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * WH009 接线 + 命名空间统一（REQ-002 / REQ-003 / REQ-005 / AC-004 / AC-005 / AC-007 / AC-009）。
 *
 * <h3>这个类守的是什么</h3>
 * <ul>
 *   <li><b>命名空间统一</b>：WH006 佐证与 WH009 都用「内容摘要」查计划，而非参数化指纹
 *       （后者按内容摘要存 → 恒 miss，正是 v0.4.0 佐证失效的根因）；</li>
 *   <li><b>WH009 产出</b>：type=ALL 且 rows≥阈值 → 产出一条 WARN，计入 planRuleViolations；
 *       关闭/无证据/非 ALL → 不产出（fail-open）；</li>
 *   <li><b>默认关闭零回归</b>：WH009 默认 off 时不产出任何违规。</li>
 * </ul>
 */
@DisplayName("WH009 接线 + 命名空间统一（REQ-002/REQ-003/REQ-005）")
class PlanRuleWiringTest { // NOPMD UseUtilityClass JUnit 测试类须可实例化且非 final

    private static final String DIGEST = "sha256:abc";

    // ==================================================================
    // 命名空间统一：WH006 佐证按 contentDigest 查询
    // ==================================================================

    @Test
    @DisplayName("WH006 佐证用 contentDigest 查询（而非参数化指纹）")
    void wh006CorroboratesViaContentDigest() {
        AtomicReference<String> queriedKey = new AtomicReference<String>();
        PlanCorroborator corroborator = new PlanCorroborator(true, key -> {
            queriedKey.set(key);
            return effectiveEvidence();
        });
        ViolationDisposer disposer = new ViolationDisposer(DisposalContext.builder(new ViolationReporter())
                .corroborator(corroborator)
                .planEvaluation(null, PlanEvidenceQuery.none()).build());

        disposer.dispose(Collections.singletonList(wh006Warn()), loaded(), dev(),
                new SqlContext("SELECT * FROM T WHERE DATE(c) = ?", DIGEST));

        assertThat(queriedKey.get())
                .as("佐证必须用内容摘要查询，与 PlanCache/PlanEvidence 同一命名空间")
                .isEqualTo(DIGEST);
    }

    // ==================================================================
    // WH009 产出
    // ==================================================================

    @Test
    @DisplayName("type=ALL 且 rows≥阈值 → 产出 WH009 WARN，并计入 planRuleViolations")
    void fullScanProducesWh009() {
        AuditMetrics metrics = new AuditMetrics("wh009");
        io.github.boyingliu01.whaleaudit.explain.PlanMetrics planMetrics =
                new io.github.boyingliu01.whaleaudit.explain.PlanMetrics("wh009", true);
        List<Violation> reported = new ArrayList<Violation>();
        ViolationDisposer disposer = new ViolationDisposer(DisposalContext.builder(collectingReporter(reported))
                .metrics(metrics)
                .planMetrics(planMetrics)
                .planEvaluation(new PlanRuleEvaluator(10_000L), digest -> fullScanEvidence(50_000L)).build());

        disposer.dispose(Collections.<Violation>emptyList(), wh009Loaded(), dev(),
                new SqlContext("SELECT * FROM T", DIGEST));

        assertThat(reported)
                .as("全表扫描应产出一条 WH009 违规")
                .anyMatch(v -> PlanRuleEvaluator.RULE_ID.equals(v.getRuleId())
                        && v.getLevel() == ViolationLevel.WARN);
        assertThat(planMetrics.getRuleViolations())
                .as("命中应计入 planRuleViolations 指标")
                .isEqualTo(1L);
    }

    @Test
    @DisplayName("type=RANGE（非全表扫）→ 不产出 WH009")
    void nonFullScanProducesNoWh009() {
        List<Violation> reported = new ArrayList<Violation>();
        ViolationDisposer disposer = new ViolationDisposer(DisposalContext.builder(collectingReporter(reported))
                .planEvaluation(new PlanRuleEvaluator(10_000L), digest -> rangeEvidence(999_999L)).build());

        disposer.dispose(Collections.<Violation>emptyList(), wh009Loaded(), dev(),
                new SqlContext("SELECT * FROM T", DIGEST));

        assertThat(reported).isEmpty();
    }

    @Test
    @DisplayName("无证据（query 返回 null）→ 不产出 WH009（fail-open）")
    void noEvidenceProducesNoWh009() {
        List<Violation> reported = new ArrayList<Violation>();
        ViolationDisposer disposer = new ViolationDisposer(DisposalContext.builder(collectingReporter(reported))
                .planEvaluation(new PlanRuleEvaluator(10_000L), digest -> null).build());

        disposer.dispose(Collections.<Violation>emptyList(), wh009Loaded(), dev(),
                new SqlContext("SELECT * FROM T", DIGEST));

        assertThat(reported).isEmpty();
    }

    @Test
    @DisplayName("证据查询抛异常 → 不产出且不抛（fail-open 边界）")
    void queryExceptionIsSwallowed() {
        List<Violation> reported = new ArrayList<Violation>();
        ViolationDisposer disposer = new ViolationDisposer(DisposalContext.builder(collectingReporter(reported))
                .planEvaluation(new PlanRuleEvaluator(10_000L), digest -> {
                    throw new IllegalStateException("boom");
                }).build());

        disposer.dispose(Collections.<Violation>emptyList(), wh009Loaded(), dev(),
                new SqlContext("SELECT * FROM T", DIGEST));

        assertThat(reported).isEmpty();
    }

    @Test
    @DisplayName("contentDigest 为 null（采集关闭）→ 不产 WH009、不查证据")
    void nullDigestProducesNoWh009() {
        List<Violation> reported = new ArrayList<Violation>();
        boolean[] queried = new boolean[1];
        ViolationDisposer disposer = new ViolationDisposer(DisposalContext.builder(collectingReporter(reported))
                .planEvaluation(new PlanRuleEvaluator(10_000L), digest -> {
                    queried[0] = true;
                    return fullScanEvidence(999_999L);
                }).build());

        disposer.dispose(Collections.<Violation>emptyList(), wh009Loaded(), dev(),
                new SqlContext("SELECT * FROM T", null));

        assertThat(reported).isEmpty();
        assertThat(queried[0]).as("无摘要时不查证据（零 I/O）").isFalse();
    }

    @Test
    @DisplayName("WH009=off 且有全表扫描证据 → 零产出、零指标、且不查证据（关闭态零成本）")
    void wh009OffWithFullScanEvidenceProducesNothing() {
        List<Violation> reported = new ArrayList<Violation>();
        AuditMetrics metrics = new AuditMetrics("wh009off");
        io.github.boyingliu01.whaleaudit.explain.PlanMetrics planMetrics =
                new io.github.boyingliu01.whaleaudit.explain.PlanMetrics("wh009off", true);
        AtomicReference<String> queriedKey = new AtomicReference<String>();
        ViolationDisposer disposer = new ViolationDisposer(DisposalContext.builder(collectingReporter(reported))
                .metrics(metrics)
                .planMetrics(planMetrics)
                .planEvaluation(new PlanRuleEvaluator(10_000L), digest -> {
                    queriedKey.set(digest);
                    return fullScanEvidence(50_000L);
                }).build());

        // loaded() 未设置 WH009.level → 取 DEFAULT_RULE_LEVELS 中的 OFF（默认关闭）。
        disposer.dispose(Collections.<Violation>emptyList(), loaded(), dev(),
                new SqlContext("SELECT * FROM T", DIGEST));

        assertThat(reported)
                .as("WH009=off 时即使计划是全表扫描也必须零产出（AC-007）")
                .isEmpty();
        assertThat(planMetrics.getRuleViolations())
                .as("WH009=off 时 RuleViolations 必须恒为 0，不得虚增（AC-007/AC-009）")
                .isEqualTo(0L);
        assertThat(metrics.getViolationCounts().keySet())
                .as("WH009=off 时不得污染按级别统计的违规计数（键形如 ruleId|LEVEL）")
                .noneMatch(k -> k.endsWith("|OFF"));
        assertThat(queriedKey.get())
                .as("规则关闭时连证据查询都不应发生（避免热路径持锁扫 PlanCache）")
                .isNull();
    }

    // ---------- 夹具 ----------

    private static Violation wh006Warn() {
        return Violation.builder().ruleId("WH006").level(ViolationLevel.WARN)
                .sqlFingerprint("SELECT * FROM T WHERE DATE(c) = ?").dbType(DbType.mysql)
                .violationDesc("函数包裹列").build();
    }

    private static ViolationReporter collectingReporter(final List<Violation> sink) {
        return new ViolationReporter() {
            @Override
            public synchronized boolean report(Violation v) {
                sink.add(v);
                return true;
            }
        };
    }

    private static PlanEvidence effectiveEvidence() {
        return new PlanEvidence(PlanResult.of(PlanResult.AccessType.RANGE,
                PlanResult.IndexUsage.EFFECTIVE, "idx_c", "idx_c", 10L, null), 1L, DIGEST, 2);
    }

    private static PlanEvidence fullScanEvidence(long rows) {
        return new PlanEvidence(PlanResult.of(PlanResult.AccessType.ALL,
                PlanResult.IndexUsage.NONE, null, null, rows, null), 1L, DIGEST, 2);
    }

    private static PlanEvidence rangeEvidence(long rows) {
        return new PlanEvidence(PlanResult.of(PlanResult.AccessType.RANGE,
                PlanResult.IndexUsage.EFFECTIVE, "idx_x", "idx_x", rows, null), 1L, DIGEST, 2);
    }

    private static AuditConfig dev() {
        return new AuditConfig(true, false, AuditConfig.Env.DEV, DbType.mysql,
                16, 8, 60, AuditConfig.ParseFailAction.ALLOW, 1L);
    }

    private static RuleConfigLoader.LoadedConfig loaded() {
        Properties p = new Properties();
        p.setProperty("whale.audit.enabled", "true");
        p.setProperty("whale.audit.env", "dev");
        p.setProperty("whale.audit.dbtype", "mysql");
        return new RuleConfigLoader(p).load();
    }

    /** 显式开启 WH009 的配置（用于验证产出分支）。 */
    private static RuleConfigLoader.LoadedConfig wh009Loaded() {
        Properties p = new Properties();
        p.setProperty("whale.audit.enabled", "true");
        p.setProperty("whale.audit.env", "dev");
        p.setProperty("whale.audit.dbtype", "mysql");
        p.setProperty("whale.audit.rule.WH009.level", "warn");
        return new RuleConfigLoader(p).load();
    }
}
