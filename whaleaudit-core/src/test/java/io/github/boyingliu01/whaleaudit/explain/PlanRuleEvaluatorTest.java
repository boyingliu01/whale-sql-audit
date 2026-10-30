package io.github.boyingliu01.whaleaudit.explain;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * WH009 全表扫描判定测试（REQ-003 / AC-005 / AC-006）。
 *
 * <h3>这个类守的是什么</h3>
 * <p>WH009 是"基于计划的规则"，它最危险的失败模式是<b>误报</b>（把正常查询报成全表扫），
 * 以及<b>把不确定当确定</b>（解析失败 UNKNOWN 被当全表扫）。因此本类把每个判定分支钉死：</p>
 * <ul>
 *   <li>关闭态 / 无证据 / 非 ALL / rows 未达阈值 / UNKNOWN → <b>一律不报</b>（fail-open）；</li>
 *   <li>仅 {@code accessType==ALL} 且 {@code estimatedRows>=阈值} → 报；</li>
 *   <li>证据文本脱敏，绝不含 SQL 或字面量。</li>
 * </ul>
 */
@DisplayName("WH009 全表扫描判定（REQ-003 六分支 + fail-open + 脱敏）")
class PlanRuleEvaluatorTest { // NOPMD UseUtilityClass JUnit 测试类须可实例化且非 final

    private static final long THRESHOLD = 10_000L;

    private static PlanEvidence evidence(PlanResult.AccessType type, long rows, String possibleKeys) {
        PlanResult plan = PlanResult.of(type, indexUsageOf(type), null, possibleKeys, rows, null);
        return new PlanEvidence(plan, 1_000L, "sha256:abc", 2);
    }

    private static PlanResult.IndexUsage indexUsageOf(PlanResult.AccessType type) {
        switch (type) {
            case ALL:
                return PlanResult.IndexUsage.NONE;
            case RANGE:
            case REF:
            case EQ_REF:
            case CONST:
                return PlanResult.IndexUsage.EFFECTIVE;
            default:
                return PlanResult.IndexUsage.NONE;
        }
    }

    // ==================================================================
    // 关闭态
    // ==================================================================

    @Test
    @DisplayName("ruleEnabled=false：一律不报（关闭即零行为）")
    void disabledNeverViolates() {
        PlanRuleEvaluator e = new PlanRuleEvaluator(false, THRESHOLD);

        assertThat(e.evaluate(evidence(PlanResult.AccessType.ALL, 999_999L, null)).violated()).isFalse();
    }

    @Test
    @DisplayName("ruleEnabled=false：连证据都不看，evidenceText 说明未启用")
    void disabledShortCircuits() {
        PlanRuleEvaluator e = new PlanRuleEvaluator(false, THRESHOLD);

        PlanRuleEvaluator.Decision d = e.evaluate(evidence(PlanResult.AccessType.ALL, 999_999L, null));

        assertThat(d.violated()).isFalse();
        assertThat(d.evidenceText()).contains("未启用");
    }

    // ==================================================================
    // fail-open：无证据
    // ==================================================================

    @Test
    @DisplayName("evidence=null：不报（无证据不推断）")
    void nullEvidenceDoesNotViolate() {
        PlanRuleEvaluator e = new PlanRuleEvaluator(true, THRESHOLD);

        assertThat(e.evaluate(null).violated()).isFalse();
    }

    // ==================================================================
    // 非全表扫：不报
    // ==================================================================

    @Test
    @DisplayName("type=RANGE（走索引）：不报")
    void rangeDoesNotViolate() {
        PlanRuleEvaluator e = new PlanRuleEvaluator(true, THRESHOLD);

        assertThat(e.evaluate(evidence(PlanResult.AccessType.RANGE, 999_999L, "idx_a")).violated()).isFalse();
    }

    @Test
    @DisplayName("type=UNKNOWN（H2/解析失败）：绝不误判为全表扫")
    void unknownDoesNotViolate() {
        PlanRuleEvaluator e = new PlanRuleEvaluator(true, THRESHOLD);

        assertThat(e.evaluate(evidence(PlanResult.AccessType.UNKNOWN, 999_999L, null)).violated())
                .as("UNKNOWN 是解析容错出口，不是'全表扫'——把它报警就是误报")
                .isFalse();
    }

    // ==================================================================
    // 全表扫但未达阈值：不报
    // ==================================================================

    @Test
    @DisplayName("type=ALL 但 rows < 阈值：不报（小表全扫可接受）")
    void allBelowThresholdDoesNotViolate() {
        PlanRuleEvaluator e = new PlanRuleEvaluator(true, THRESHOLD);

        assertThat(e.evaluate(evidence(PlanResult.AccessType.ALL, THRESHOLD - 1, null)).violated()).isFalse();
    }

    // ==================================================================
    // 全表扫且达阈值：报
    // ==================================================================

    @Test
    @DisplayName("type=ALL 且 rows == 阈值（边界）：报")
    void allAtThresholdViolates() {
        PlanRuleEvaluator e = new PlanRuleEvaluator(true, THRESHOLD);

        assertThat(e.evaluate(evidence(PlanResult.AccessType.ALL, THRESHOLD, null)).violated()).isTrue();
    }

    @Test
    @DisplayName("type=ALL 且 rows > 阈值：报，且证据含 type/rows/possibleKeys/samples")
    void allAboveThresholdViolatesWithEvidence() {
        PlanRuleEvaluator e = new PlanRuleEvaluator(true, THRESHOLD);

        PlanRuleEvaluator.Decision d = e.evaluate(evidence(PlanResult.AccessType.ALL, 50_000L, "idx_x"));

        assertThat(d.violated()).isTrue();
        assertThat(d.evidenceText())
                .contains("ALL")
                .contains("50000")
                .contains("idx_x")
                .contains("samples=2");
    }

    // ==================================================================
    // 脱敏
    // ==================================================================

    @Test
    @DisplayName("证据文本不含 SQL 关键字或字面量（只含元数据）")
    void evidenceIsSanitized() {
        PlanRuleEvaluator e = new PlanRuleEvaluator(true, THRESHOLD);

        String text = e.evaluate(evidence(PlanResult.AccessType.ALL, 50_000L, "idx_x")).evidenceText();

        assertThat(text)
                .as("证据只允许元数据，绝不能回显 SQL/字面量")
                .doesNotContainIgnoringCase("select")
                .doesNotContain("FROM")
                .doesNotContain("'2026");
    }
}
