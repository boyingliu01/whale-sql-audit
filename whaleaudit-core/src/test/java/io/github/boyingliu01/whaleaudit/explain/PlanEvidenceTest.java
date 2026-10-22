package io.github.boyingliu01.whaleaudit.explain;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link PlanEvidence} 与 {@link PlanCache#planKey(String, String, String, String)} 的单元测试
 * （REQ-E3 验收的前三条）。
 *
 * <p><b>为什么 {@code sqlDigest} 要单独测</b>：它是 HC-3 的落点 —— 计划缓存<b>不得</b>复用
 * {@code SqlFingerprints} 的参数化指纹（spike §5 实测：同一指纹会归并掉字面量，从而把
 * 两条计划完全不同的 SQL 混成一个键）。因此这里用两条只差字面量的 SQL 断言
 * <b>键必须不同</b>，用两条只差空白/换行的 SQL 断言<b>键必须相同</b>。</p>
 *
 * <p><b>为什么还要测「换行与制表符」</b>：生产里的 SQL 常由多段字符串拼接而成，
 * {@code \n} 与 {@code \t} 都是 {@link Character#isWhitespace(char)} 认定的空白；
 * 只折叠空格会让「同一段 SQL 在不同格式化器下得到不同键」，缓存命中率被无谓拉低。</p>
 */
@DisplayName("计划证据与计划键（REQ-E3）")
class PlanEvidenceTest { // NOPMD UseUtilityClass JUnit 测试类须可实例化且非 final

    /** 一条「走索引」的计划（EFFECTIVE，唯一允许降级 WH006 的形态）。 */
    static final PlanResult EFFECTIVE_PLAN = new PlanResult(
            PlanResult.AccessType.RANGE, PlanResult.IndexUsage.EFFECTIVE,
            "idx_created", "idx_created", 42L, "Using index condition");

    /** 一条「全表扫」的计划（NONE，永不降级）。 */
    static final PlanResult FULL_SCAN_PLAN = new PlanResult(
            PlanResult.AccessType.ALL, PlanResult.IndexUsage.NONE,
            null, "idx_created", 100000L, "Using where");

    @Test
    @DisplayName("PlanEvidence 的不变量：null 计划落成 unknown()、采样数不为负、入口固定时钟")
    void evidenceNormalizesValuesAndSnapshotsClock() {
        PlanEvidence evidence = PlanEvidence.of(null, "sha256:abc", NanoClock.SYSTEM);

        assertThat(evidence.plan()).isNotNull();
        assertThat(evidence.plan().accessType()).isEqualTo(PlanResult.AccessType.UNKNOWN);
        assertThat(evidence.plan().indexUsage()).isEqualTo(PlanResult.IndexUsage.NONE);
        assertThat(evidence.sqlDigest()).isEqualTo("sha256:abc");
        assertThat(evidence.sampleCount()).isEqualTo(1);
        assertThat(evidence.observedAtNanos()).isPositive();
    }

    @Test
    @DisplayName("sampleCount 非法值一律收敛为 1（证据至少要说明「采样过」）")
    void illegalSampleCountFallsBackToOne() {
        assertThat(new PlanEvidence(FULL_SCAN_PLAN, 7L, "sha256:a", 0).sampleCount()).isEqualTo(1);
        assertThat(new PlanEvidence(FULL_SCAN_PLAN, 7L, "sha256:a", -3).sampleCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("withPlan 返回新实例且不可变更新，原实例保持不变")
    void withPlanDoesNotMutateOriginal() {
        PlanEvidence original = new PlanEvidence(FULL_SCAN_PLAN, 1_000L, "sha256:a", 3);

        PlanEvidence replaced = original.withPlan(EFFECTIVE_PLAN);
        PlanEvidence resampled = original.withSampleCount(9);

        assertThat(original.plan()).isSameAs(FULL_SCAN_PLAN);
        assertThat(original.sampleCount()).isEqualTo(3);
        assertThat(replaced.plan()).isSameAs(EFFECTIVE_PLAN);
        assertThat(replaced.sampleCount()).isEqualTo(3);
        assertThat(replaced.observedAtNanos()).isEqualTo(1_000L);
        assertThat(resampled.sampleCount()).isEqualTo(9);
        assertThat(resampled.plan()).isSameAs(FULL_SCAN_PLAN);
    }

    @Test
    @DisplayName("withSampleCount 非法值收敛为 1，不产生 0/负数的证据")
    void withSampleCountRejectsIllegalValue() {
        PlanEvidence evidence = new PlanEvidence(EFFECTIVE_PLAN, 5L, "sha256:a", 2);

        assertThat(evidence.withSampleCount(0).sampleCount()).isEqualTo(1);
        assertThat(evidence.withSampleCount(-1).sampleCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("sqlDigest：空白折叠归一，字面量原样保留（HC-3）")
    void sqlDigestFoldsWhitespaceAndKeepsLiterals() {
        String one = PlanCache.sqlDigest("SELECT  *\n  FROM t\nWHERE id = 1");
        String sameSpacing = PlanCache.sqlDigest("  SELECT *\tFROM t WHERE id = 1\n");
        String otherLiteral = PlanCache.sqlDigest("SELECT * FROM t WHERE id = 2");

        assertThat(one).startsWith("sha256:");
        assertThat(one).hasSize("sha256:".length() + 64);
        assertThat(sameSpacing).isEqualTo(one);
        // HC-3：仅字面量不同必须得到不同摘要 —— 参数化指纹在这里会把两者归并
        assertThat(otherLiteral).isNotEqualTo(one);
    }

    @Test
    @DisplayName("planKey = dbType|sqlDigest|schemaVersion|configVersion，且大小写敏感、空段可辨")
    void planKeyIsConcatenationOfFourSegments() {
        String key = PlanCache.planKey("mysql", "sha256:abc", "v1", "c1");

        assertThat(key).isEqualTo("mysql|sha256:abc|v1|c1");
        // 大小写敏感：不同库类型绝不能撞到同一个计划键
        assertThat(PlanCache.planKey("MySQL", "sha256:abc", "v1", "c1")).isNotEqualTo(key);
        // 段内允许出现分隔符也不影响可辨性：schemaVersion/configVersion 是区段而非自由文本
        assertThat(PlanCache.planKey("mysql", "sha256:abc", "v1", "c2")).isNotEqualTo(key);
    }

    @Test
    @DisplayName("planKey 缺失段收敛为空串（不产生 'null' 这种会与他人撞车的段）")
    void planKeyTreatsNullSegmentAsEmpty() {
        assertThat(PlanCache.planKey(null, null, null, null)).isEqualTo("|||");
        assertThat(PlanCache.planKey("mysql", "sha256:abc", null, "c1")).isEqualTo("mysql|sha256:abc||c1");
    }

    @Test
    @DisplayName("toString 不自带换行（日志注入面为零）")
    void toStringHasNoLineBreaks() {
        PlanEvidence evidence = new PlanEvidence(EFFECTIVE_PLAN, 1L, "sha256:a\r\nb", 1);

        assertThat(evidence.toString()).doesNotContain("\r").doesNotContain("\n");
    }
}
