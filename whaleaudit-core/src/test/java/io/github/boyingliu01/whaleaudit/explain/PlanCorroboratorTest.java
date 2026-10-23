package io.github.boyingliu01.whaleaudit.explain;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * S8 佐证判定测试（REQ-E7）。
 *
 * <h3>这个类守的是「不许乱降级」</h3>
 * <p>降级功能最危险的失败模式不是「没降级」（那只是没享受到优化），而是
 * <b>「不该降的降了」</b> —— 那会把真实问题静音。因此本类把
 * {@code PlanCorroborator} 的四个分支逐一钉死，特别注意：</p>
 * <ul>
 *   <li>{@code FULL_INDEX_SCAN} 和 {@code NONE} 都<b>不得</b>降级；</li>
 *   <li>无证据不得降级（fail-closed）；</li>
 *   <li>{@code corroborate=false} 时行为与 v0.3.4 完全一致。</li>
 * </ul>
 */
@DisplayName("S8 计划佐证判定（REQ-E7 四分支 + fail-closed）")
class PlanCorroboratorTest { // NOPMD UseUtilityClass JUnit 测试类须可实例化且非 final

    private static final String DIGEST = "sha256:abc123";

    // ==================================================================
    // 关闭态：与 v0.3.4 完全一致
    // ==================================================================

    @Test
    @DisplayName("corroborate=false 时一律不降级（即使计划明确 EFFECTIVE）")
    void disabledNeverDowngrades() {
        PlanCorroborator c = new PlanCorroborator(false, lookupReturning(effectiveEvidence()));

        PlanCorroborator.Decision d = c.evaluate(DIGEST);

        assertThat(d.downgradable())
                .as("默认关闭：哪怕计划显示索引有效，也不得降级 —— 否则开关失去意义")
                .isFalse();
        assertThat(d.evidence()).contains("未启用");
    }

    @Test
    @DisplayName("corroborate=false 时连计划都不查（不给关闭态留 I/O）")
    void disabledDoesNotEvenLookup() {
        boolean[] called = new boolean[1];
        PlanCorroborator.PlanLookup probe = new PlanCorroborator.PlanLookup() {
            @Override
            public PlanEvidence find(String sqlDigest) {
                called[0] = true;
                return null;
            }
        };

        new PlanCorroborator(false, probe).evaluate(DIGEST);

        assertThat(called[0]).as("关闭态不该去查缓存（连一次都算多余的 I/O）").isFalse();
    }

    // ==================================================================
    // 四分支：只有 EFFECTIVE 降级
    // ==================================================================

    @Test
    @DisplayName("分支 1/4：EFFECTIVE → 降级，证据含访问类型与索引名")
    void effectiveDowngrades() {
        PlanCorroborator c = new PlanCorroborator(true, lookupReturning(effectiveEvidence()));

        PlanCorroborator.Decision d = c.evaluate(DIGEST);

        assertThat(d.downgradable()).isTrue();
        assertThat(d.evidence()).contains("索引有效");
        assertThat(d.evidence()).contains("RANGE");
        assertThat(d.evidence()).contains("idx_created");
    }

    @Test
    @DisplayName("分支 2/4：FULL_INDEX_SCAN → 不降级（扫整棵索引树仍可能慢）")
    void fullIndexScanDoesNotDowngrade() {
        PlanResult plan = new PlanResult(PlanResult.AccessType.INDEX,
                PlanResult.IndexUsage.FULL_INDEX_SCAN, "idx_created", "", 1000L, "Using index");
        PlanCorroborator c = new PlanCorroborator(true, lookupReturning(evidence(plan)));

        PlanCorroborator.Decision d = c.evaluate(DIGEST);

        assertThat(d.downgradable())
                .as("全索引扫描不是「索引有效定位」，保守起见不降级")
                .isFalse();
        assertThat(d.evidence()).contains("未使用索引定位");
    }

    @Test
    @DisplayName("分支 3/4：NONE（type=ALL）→ 不降级")
    void noneDoesNotDowngrade() {
        PlanResult plan = new PlanResult(PlanResult.AccessType.ALL,
                PlanResult.IndexUsage.NONE, null, "idx_created", 1000L, "");
        PlanCorroborator c = new PlanCorroborator(true, lookupReturning(evidence(plan)));

        assertThat(c.evaluate(DIGEST).downgradable())
                .as("全表扫描说明 WH006 是对的，绝不能降级")
                .isFalse();
    }

    @Test
    @DisplayName("分支 4/4：无证据（缓存未命中）→ 不降级")
    void noEvidenceDoesNotDowngrade() {
        PlanCorroborator c = new PlanCorroborator(true, lookupReturning(null));

        PlanCorroborator.Decision d = c.evaluate(DIGEST);

        assertThat(d.downgradable()).as("没有证据就不降级（fail-closed）").isFalse();
        assertThat(d.evidence()).contains("无计划证据");
    }

    // ==================================================================
    // fail-closed：异常输入一律不降级
    // ==================================================================

    @Test
    @DisplayName("sqlDigest 为 null 不降级")
    void nullDigestDoesNotDowngrade() {
        PlanCorroborator c = new PlanCorroborator(true, lookupReturning(effectiveEvidence()));

        assertThat(c.evaluate(null).downgradable()).isFalse();
    }

    @Test
    @DisplayName("lookup 为 null 不降级（未装配也能安全调用）")
    void nullLookupDoesNotDowngrade() {
        assertThat(new PlanCorroborator(true, null).evaluate(DIGEST).downgradable()).isFalse();
    }

    @Test
    @DisplayName("UNKNOWN 访问类型不降级（解析器容错出口不等于有效）")
    void unknownAccessTypeDoesNotDowngrade() {
        PlanResult plan = new PlanResult(PlanResult.AccessType.UNKNOWN,
                PlanResult.IndexUsage.NONE, null, null, 0L, "");
        PlanCorroborator c = new PlanCorroborator(true, lookupReturning(evidence(plan)));

        assertThat(c.evaluate(DIGEST).downgradable())
                .as("UNKNOWN 是解析器认不出的情况，不能当作有效")
                .isFalse();
    }

    // ==================================================================
    // 证据脱敏（REQ-E7：不含原始 SQL 与字面量）
    // ==================================================================

    @Test
    @DisplayName("证据只含元数据，不含 SQL 文本或字面量")
    void evidenceIsSanitized() {
        PlanResult plan = new PlanResult(PlanResult.AccessType.RANGE,
                PlanResult.IndexUsage.EFFECTIVE, "idx_created", "idx_created", 42L,
                // Extra 里刻意塞一段看起来像 SQL 的内容，确认它不会出现在证据里
                "Using where; SELECT * FROM secret_table WHERE pwd='123456'");
        PlanCorroborator c = new PlanCorroborator(true, lookupReturning(evidence(plan)));

        String evidence = c.evaluate(DIGEST).evidence();

        assertThat(evidence).doesNotContain("SELECT");
        assertThat(evidence).doesNotContain("secret_table");
        assertThat(evidence).doesNotContain("123456");
        assertThat(evidence).doesNotContain("pwd");
        // 该有的元数据仍然在
        assertThat(evidence).contains("RANGE").contains("idx_created").contains("42");
    }

    // ==================================================================
    // judge() 可直接用（纯判定，不依赖查询）
    // ==================================================================

    @Test
    @DisplayName("judge(null) 不降级且不抛异常")
    void judgeNullIsSafe() {
        PlanCorroborator c = new PlanCorroborator(true, null);

        assertThat(c.judge(null).downgradable()).isFalse();
    }

    @Test
    @DisplayName("judge 对 EFFECTIVE 计划给出可降级")
    void judgeEffectiveIsDowngradable() {
        PlanCorroborator c = new PlanCorroborator(true, null);

        assertThat(c.judge(effectiveEvidence()).downgradable()).isTrue();
    }

    // ==================================================================
    // 辅助
    // ==================================================================

    private static PlanEvidence effectiveEvidence() {
        PlanResult plan = new PlanResult(PlanResult.AccessType.RANGE,
                PlanResult.IndexUsage.EFFECTIVE, "idx_created", "idx_created", 42L, "Using where");
        return evidence(plan);
    }

    private static PlanEvidence evidence(PlanResult plan) {
        return new PlanEvidence(plan, 1_000L, DIGEST, 1);
    }

    private static PlanCorroborator.PlanLookup lookupReturning(final PlanEvidence evidence) {
        return new PlanCorroborator.PlanLookup() {
            @Override
            public PlanEvidence find(String sqlDigest) {
                return evidence;
            }
        };
    }
}
