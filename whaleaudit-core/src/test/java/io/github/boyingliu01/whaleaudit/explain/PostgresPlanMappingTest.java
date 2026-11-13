package io.github.boyingliu01.whaleaudit.explain;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * PG 计划 → WH006 佐证证据的映射矩阵（AC-014 / 设计 §5.3 + §5.1）。
 *
 * <h3>为什么这一层要单独测</h3>
 * <p>{@link PgPlanNormalizerTest} 守的是「PG 计划树怎么被读」；本类守的是
 * 「读出来的结论怎么变成 WH006 的降级判定」。两者之间隔着一层口径转换：
 * PG 的 {@code Index Cond} 存在性 → {@link PlanResult.IndexUsage} 三值 →
 * {@link PlanCorroborator} 的降级与否。转换层最容易出的错不是「读不出来」，
 * 而是<b>读出来却判反</b>——把「有索引但没定位」当成「索引有效」，
 * 于是真实存在的索引失效被降级成 INFO，静音掉一次真实的告警。</p>
 *
 * <h3>口径与方言无关，但输入形状是 PG 的</h3>
 * <p>降级判定本身（{@code EFFECTIVE} 才降级）由 MySQL 与 PG 共用；
 * 真正随方言变化的是「什么样的 PG 计划会落到哪个三值」——这正是本类用
 * PG 计划树逐个钉住的原因。MySQL 侧的四分支由 {@link PlanCorroboratorTest} 守住。</p>
 */
@DisplayName("PG 计划映射与 WH006 佐证证据（AC-014）")
class PostgresPlanMappingTest { // NOPMD UseUtilityClass JUnit 测试类须可实例化且非 final

    /** 计划缓存键（内容摘要）在测试里只是一个稳定标识。 */
    private static final String DIGEST = "sha256:pg-mapping";

    // ------------------------------------------------------------------
    // 辅助
    // ------------------------------------------------------------------

    /** 直接对一段 JSON 文本的 Plan 对象归一化。 */
    private static PlanResult normalizeJson(String planJson) {
        PgJsonValue root = PgPlanJsonParser.parse("[{\"Plan\":" + planJson + "}]");
        assertThat(root).as("构造的 JSON 必须可解析").isNotNull();
        return PostgresPlanNormalizer.normalize(root.items().get(0).member("Plan"));
    }

    /** 把计划结果包成一条计划证据。 */
    private static PlanEvidence evidence(PlanResult plan) {
        return new PlanEvidence(plan, 1L, DIGEST, 3);
    }

    /** 按计划结果判定降级（走佐证器的纯判定入口）。 */
    private static PlanCorroborator.Decision judge(PlanResult plan) {
        return new PlanCorroborator(true, null).judge(evidence(plan));
    }

    // ==================================================================
    // @Nested 内部类 —— 必须位于所有成员方法与字段之后（InnerTypeLastCheck）
    // ==================================================================

    @Nested
    @DisplayName("WH006 证据矩阵：只有索引被用于定位才降级")
    class Wh006EvidenceMatrix {

        @Test
        @DisplayName("PG Seq Scan → indexUsage=NONE → 不降级")
        void seqScanDoesNotDowngrade() {
            PlanResult plan = normalizeJson(
                    "{\"Node Type\":\"Seq Scan\",\"Plan Rows\":12345,\"Relation Name\":\"orders\"}");

            PlanCorroborator.Decision decision = judge(plan);

            assertThat(decision.downgradable())
                    .as("PG 全表扫描说明索引没被用上，WH006 判定成立，不得降级")
                    .isFalse();
            assertThat(decision.evidence()).contains("indexUsage=NONE");
        }

        @Test
        @DisplayName("PG Index Scan + Index Cond → EFFECTIVE → 降级")
        void indexScanWithCondDowngrades() {
            PlanResult plan = normalizeJson(
                    "{\"Node Type\":\"Index Scan\",\"Plan Rows\":10,\"Index Name\":\"idx_orders_customer\","
                            + "\"Index Cond\":\"(customer_id = 42)\"}");

            PlanCorroborator.Decision decision = judge(plan);

            assertThat(decision.downgradable())
                    .as("PG 用索引条件定位到具体行，WH006 这次是误报，应降级")
                    .isTrue();
            assertThat(decision.evidence()).contains("indexUsage=EFFECTIVE").contains("idx_orders_customer");
        }

        @Test
        @DisplayName("PG Bitmap Index Scan + Index Cond → EFFECTIVE → 降级")
        void bitmapIndexScanWithCondDowngrades() {
            PlanResult plan = normalizeJson(
                    "{\"Node Type\":\"Bitmap Index Scan\",\"Plan Rows\":10,\"Index Name\":\"idx_orders_customer\","
                            + "\"Index Cond\":\"(customer_id = 42)\"}");

            assertThat(judge(plan).downgradable())
                    .as("位图索引同样是索引定位")
                    .isTrue();
        }

        @Test
        @DisplayName("PG Index Scan 无 Index Cond → FULL_INDEX_SCAN → 不降级")
        void indexScanWithoutCondDoesNotDowngrade() {
            PlanResult plan = normalizeJson(
                    "{\"Node Type\":\"Index Scan\",\"Plan Rows\":10,\"Index Name\":\"idx_orders_customer\"}");

            PlanCorroborator.Decision decision = judge(plan);

            assertThat(decision.downgradable())
                    .as("扫整棵索引树不等于索引定位，保守不降级")
                    .isFalse();
            assertThat(decision.evidence()).contains("indexUsage=FULL_INDEX_SCAN");
        }

        @Test
        @DisplayName("PG 混合计划（Seq Scan + 带 Index Cond 的 Index Scan）→ NONE → 不降级")
        void mixedPlanDoesNotDowngrade() {
            PlanResult plan = normalizeJson(
                    "{\"Node Type\":\"Nested Loop\",\"Plans\":["
                            + "{\"Node Type\":\"Index Scan\",\"Plan Rows\":5,\"Index Name\":\"idx_orders_customer\","
                            + "\"Index Cond\":\"(customer_id = 42)\"},"
                            + "{\"Node Type\":\"Seq Scan\",\"Plan Rows\":8888}]}");

            PlanCorroborator.Decision decision = judge(plan);

            assertThat(decision.downgradable())
                    .as("任一全表扫描路径存在就不能断言「索引有效」，这是跨方言一致的保守口径")
                    .isFalse();
            assertThat(decision.evidence()).contains("indexUsage=NONE");
        }

        @Test
        @DisplayName("无证据 → 不降级（fail-closed）")
        void noEvidenceDoesNotDowngrade() {
            PlanCorroborator.Decision decision = new PlanCorroborator(true, null).judge(null);

            assertThat(decision.downgradable())
                    .as("拿不到证据就不降级：最坏结果是少降级，绝不是漏报")
                    .isFalse();
            assertThat(decision.evidence()).contains("无计划证据");
        }

        @Test
        @DisplayName("计划形状不符（unknown）→ 不降级")
        void unknownPlanDoesNotDowngrade() {
            PlanCorroborator.Decision decision = judge(PlanResult.unknown());

            assertThat(decision.downgradable())
                    .as("读不出计划的场景必须保全原判定")
                    .isFalse();
        }

        @Test
        @DisplayName("经由缓存查询入口判定，结果与纯判定一致（接线完整）")
        void evaluatePathMatchesJudgePath() {
            PlanResult plan = normalizeJson(
                    "{\"Node Type\":\"Index Scan\",\"Plan Rows\":10,\"Index Name\":\"idx_orders_customer\","
                            + "\"Index Cond\":\"(customer_id = 42)\"}");
            PlanCorroborator corroborator = new PlanCorroborator(true, digest -> evidence(plan));

            assertThat(corroborator.evaluate(DIGEST).downgradable())
                    .as("生产路径走缓存查询入口，判定口径必须与纯判定一致")
                    .isTrue();
        }

        @Test
        @DisplayName("悲观记忆命中 → 即使计划 EFFECTIVE 也不降级")
        void pessimisticMemoryBlocksDowngrade() {
            PlanResult plan = normalizeJson(
                    "{\"Node Type\":\"Index Scan\",\"Plan Rows\":10,\"Index Name\":\"idx_orders_customer\","
                            + "\"Index Cond\":\"(customer_id = 42)\"}");
            PlanCorroborator corroborator = new PlanCorroborator(true, digest -> evidence(plan),
                    digest -> true);

            PlanCorroborator.Decision decision = corroborator.evaluate(DIGEST);

            assertThat(decision.downgradable())
                    .as("曾观测到坏计划的 SQL，一次漂亮计划不得清除悲观记忆")
                    .isFalse();
            assertThat(decision.evidence()).contains("负向记忆");
        }
    }

    @Nested
    @DisplayName("证据聚合边界：截断、去重与上限")
    class EvidenceAggregationBoundaries {

        @Test
        @DisplayName("索引名超过 64 字符被截断（佐证证据里也是截断后的名字）")
        void longIndexNameIsTruncated() {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 80; i++) {
                sb.append('x');
            }
            String longName = sb.toString();
            PlanResult plan = normalizeJson(
                    "{\"Node Type\":\"Index Scan\",\"Plan Rows\":5,\"Index Name\":\"" + longName
                            + "\",\"Index Cond\":\"(a = 1)\"}");

            assertThat(plan.usedKey()).hasSize(PostgresPlanNormalizer.MAX_INDEX_NAME_LENGTH);
            assertThat(plan.possibleKeys()).hasSize(PostgresPlanNormalizer.MAX_INDEX_NAME_LENGTH);
            assertThat(judge(plan).evidence())
                    .as("佐证证据里的索引名与计划结论必须是同一个（截断后的）名字")
                    .contains(plan.usedKey());
        }

        @Test
        @DisplayName("候选索引上限 8 个，且保留遍历序首次出现")
        void possibleKeysAreCappedAndOrdered() {
            StringBuilder sb = new StringBuilder("{\"Node Type\":\"Append\",\"Plans\":[");
            for (int i = 0; i < 12; i++) {
                if (i > 0) {
                    sb.append(',');
                }
                sb.append("{\"Node Type\":\"Index Scan\",\"Plan Rows\":5,\"Index Name\":\"idx_")
                        .append(i).append("\",\"Index Cond\":\"(a = ").append(i).append(")\"}");
            }
            sb.append("]}");
            PlanResult plan = normalizeJson(sb.toString());

            assertThat(plan.possibleKeys().split(",")).hasSize(8);
            assertThat(plan.possibleKeys()).startsWith("idx_0,").doesNotContain("idx_8");
            assertThat(plan.usedKey()).as("首个有效索引节点").isEqualTo("idx_0");
        }

        @Test
        @DisplayName("前 64 字符相同、第 65 位不同的两个索引名 → 截断后合并为一个")
        void truncatedNamesDedupeTogether() {
            StringBuilder prefix = new StringBuilder();
            for (int i = 0; i < 64; i++) {
                prefix.append('x');
            }
            String head = prefix.toString();
            PlanResult plan = normalizeJson(
                    "{\"Node Type\":\"Append\",\"Plans\":["
                            + "{\"Node Type\":\"Index Scan\",\"Plan Rows\":5,\"Index Name\":\"" + head + "aaa\","
                            + "\"Index Cond\":\"(a = 1)\"},"
                            + "{\"Node Type\":\"Index Scan\",\"Plan Rows\":5,\"Index Name\":\"" + head + "bbb\","
                            + "\"Index Cond\":\"(b = 2)\"}]}");

            assertThat(plan.possibleKeys().split(","))
                    .as("去重发生在截断之后：截断后同名即视为同一个索引")
                    .hasSize(1);
        }
    }

    @Nested
    @DisplayName("证据脱敏：PG 计划的索引条件与字面量不得外泄")
    class EvidenceDesensitization {

        @Test
        @DisplayName("佐证证据不含 Index Cond 内容 / 表名 / 字面量")
        void evidenceCarriesNoUserData() {
            PlanResult plan = normalizeJson(
                    "{\"Node Type\":\"Index Scan\",\"Plan Rows\":10,\"Relation Name\":\"ledger\","
                            + "\"Index Name\":\"idx_orders_customer\",\"Index Cond\":\"(customer_id = 42)\"}");

            String evidence = judge(plan).evidence();

            assertThat(evidence).doesNotContain("customer_id").doesNotContain("42").doesNotContain("ledger");
            assertThat(evidence).contains("idx_orders_customer");
        }
    }
}
