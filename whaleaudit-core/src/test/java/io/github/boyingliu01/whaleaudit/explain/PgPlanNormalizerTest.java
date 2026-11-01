package io.github.boyingliu01.whaleaudit.explain;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link PostgresPlanNormalizer} 的单元测试（AC-010 的映射部分 / 设计 §5.3）。
 *
 * <p><b>为什么用真实夹具而不是手写 JSON</b>：本类要判定的是「PG 计划树的形状」，
 * 手写的 JSON 很容易写成「理想形状」——而真实计划里，容器节点（
 * {@code Hash Join} / {@code Gather} / {@code Subquery Scan} / {@code CTE Scan}）
 * 会把真正的扫描节点埋在任意深度。若用理想形状做测试，遍历逻辑一旦漏掉某类容器，
 * 测试依然全绿，直到生产环境才暴露。因此夹具全部来自 PG 14.24 实测输出。</p>
 *
 * <p><b>唯一例外</b>是 60 节点夹具：真实计划不会长成那个形状，它由真实 nested-loop 计划
 * 按固定规则扩展而成，用途是把「大计划」这一维度压到可测范围。</p>
 */
@DisplayName("PG 计划归一化（设计 §5.3）")
class PgPlanNormalizerTest { // NOPMD UseUtilityClass JUnit 测试类须可实例化且非 final

    // ------------------------------------------------------------------
    // 辅助
    // ------------------------------------------------------------------

    /** 读夹具 → 取出根数组第 0 项的 Plan 对象 → 归一化。 */
    private static PlanResult normalizeFixture(String fixtureName) {
        String text = PgPlanJsonParserTest.loadFixture(fixtureName);
        PgJsonValue root = PgPlanJsonParser.parse(text);
        assertThat(root).as("夹具 %s 必须是合法 JSON", fixtureName).isNotNull();
        PgJsonValue plan = root.items().get(0).member("Plan");
        assertThat(plan).as("夹具 %s 必须含 Plan 对象", fixtureName).isNotNull();
        PlanResult result = PostgresPlanNormalizer.normalize(plan);
        assertThat(result).as("夹具 %s 必须能正常归一化", fixtureName).isNotNull();
        return result;
    }

    /** 直接对一段 JSON 文本的 Plan 对象归一化（用于构造边界形状）。 */
    private static PlanResult normalizeJson(String planJson) {
        PgJsonValue root = PgPlanJsonParser.parse("[{\"Plan\":" + planJson + "}]");
        assertThat(root).isNotNull();
        return PostgresPlanNormalizer.normalize(root.items().get(0).member("Plan"));
    }

    // ==================================================================
    // @Nested 内部类 —— 必须位于所有成员方法与字段之后（InnerTypeLastCheck）
    // ==================================================================

    @Nested
    @DisplayName("三类扫描节点的判定贡献")
    class ScanNodeContributions {

        @Test
        @DisplayName("Seq Scan → accessType=ALL、indexUsage=NONE、estimatedRows=该节点 Plan Rows")
        void seqScanIsFullTableScan() {
            PlanResult result = normalizeJson(
                    "{\"Node Type\":\"Seq Scan\",\"Plan Rows\":12345,\"Relation Name\":\"orders\"}");

            assertThat(result.accessType()).isEqualTo(PlanResult.AccessType.ALL);
            assertThat(result.indexUsage()).isEqualTo(PlanResult.IndexUsage.NONE);
            assertThat(result.estimatedRows()).isEqualTo(12345L);
            assertThat(result.usedKey()).isNull();
        }

        @Test
        @DisplayName("Parallel Seq Scan 与 Seq Scan 同等对待")
        void parallelSeqScanIsAlsoFullTableScan() {
            PlanResult result = normalizeJson(
                    "{\"Node Type\":\"Parallel Seq Scan\",\"Plan Rows\":777}");

            assertThat(result.accessType()).isEqualTo(PlanResult.AccessType.ALL);
            assertThat(result.indexUsage()).isEqualTo(PlanResult.IndexUsage.NONE);
            assertThat(result.estimatedRows()).isEqualTo(777L);
        }

        @Test
        @DisplayName("带 Index Cond 的 Index Scan → indexUsage=EFFECTIVE、usedKey=索引名")
        void indexScanWithIndexCondIsEffective() {
            PlanResult result = normalizeJson(
                    "{\"Node Type\":\"Index Scan\",\"Plan Rows\":10,\"Index Name\":\"idx_orders_customer\","
                            + "\"Index Cond\":\"(customer_id = 42)\"}");

            assertThat(result.indexUsage()).isEqualTo(PlanResult.IndexUsage.EFFECTIVE);
            assertThat(result.accessType()).isEqualTo(PlanResult.AccessType.UNKNOWN);
            assertThat(result.usedKey()).isEqualTo("idx_orders_customer");
            assertThat(result.possibleKeys()).isEqualTo("idx_orders_customer");
        }

        @Test
        @DisplayName("无 Index Cond 的 Index Scan → indexUsage=FULL_INDEX_SCAN（有索引但没定位）")
        void indexScanWithoutIndexCondIsFullIndexScan() {
            PlanResult result = normalizeJson(
                    "{\"Node Type\":\"Index Scan\",\"Plan Rows\":10,\"Index Name\":\"idx_orders_customer\"}");

            assertThat(result.indexUsage()).isEqualTo(PlanResult.IndexUsage.FULL_INDEX_SCAN);
            assertThat(result.usedKey()).isNull();
            assertThat(result.possibleKeys()).isEqualTo("idx_orders_customer");
        }

        @Test
        @DisplayName("Bitmap Index Scan 带 Index Cond → EFFECTIVE（同样算索引定位）")
        void bitmapIndexScanWithIndexCondIsEffective() {
            PlanResult result = normalizeJson(
                    "{\"Node Type\":\"Bitmap Index Scan\",\"Plan Rows\":10,\"Index Name\":\"idx_orders_customer\","
                            + "\"Index Cond\":\"(customer_id = 42)\"}");

            assertThat(result.indexUsage()).isEqualTo(PlanResult.IndexUsage.EFFECTIVE);
            assertThat(result.usedKey()).isEqualTo("idx_orders_customer");
        }

        @Test
        @DisplayName("Index Only Scan 带 Index Cond → EFFECTIVE")
        void indexOnlyScanWithIndexCondIsEffective() {
            PlanResult result = normalizeJson(
                    "{\"Node Type\":\"Index Only Scan\",\"Plan Rows\":3,\"Index Name\":\"orders_pkey\","
                            + "\"Index Cond\":\"(id = 1)\"}");

            assertThat(result.indexUsage()).isEqualTo(PlanResult.IndexUsage.EFFECTIVE);
            assertThat(result.usedKey()).isEqualTo("orders_pkey");
        }

        @Test
        @DisplayName("索引节点缺 Index Name → 不算索引节点（NONE）")
        void indexNodeWithoutNameIsIgnored() {
            PlanResult result = normalizeJson(
                    "{\"Node Type\":\"Index Scan\",\"Plan Rows\":10,\"Index Cond\":\"(customer_id = 42)\"}");

            assertThat(result.indexUsage()).isEqualTo(PlanResult.IndexUsage.NONE);
            assertThat(result.usedKey()).isNull();
            assertThat(result.possibleKeys()).isNull();
        }
    }

    @Nested
    @DisplayName("容器节点必须被下钻（中性容器，不贡献判定）")
    class ContainerDrillDown {

        @Test
        @DisplayName("Hash Join 下的 Seq Scan 被访问（真实夹具）")
        void hashJoinChildrenAreVisited() {
            PlanResult result = normalizeFixture("plan-hash-join.json");

            assertThat(result.accessType()).isEqualTo(PlanResult.AccessType.ALL);
            assertThat(result.indexUsage()).isEqualTo(PlanResult.IndexUsage.NONE);
            assertThat(result.estimatedRows()).isGreaterThan(0L);
            assertThat(result.extra()).contains("Seq Scan").contains("Hash Join");
        }

        @Test
        @DisplayName("Merge Join 下的 Index Scan 被访问（真实夹具）")
        void mergeJoinChildrenAreVisited() {
            PlanResult result = normalizeFixture("plan-merge-join.json");

            assertThat(result.extra()).contains("Merge Join");
            // 该计划无 Seq Scan → 有索引节点即 FULL_INDEX_SCAN 或 EFFECTIVE
            assertThat(result.indexUsage()).isIn(PlanResult.IndexUsage.FULL_INDEX_SCAN,
                    PlanResult.IndexUsage.EFFECTIVE);
        }

        @Test
        @DisplayName("Gather 下的子计划被访问（真实夹具）")
        void gatherChildrenAreVisited() {
            PlanResult result = normalizeFixture("plan-gather.json");

            assertThat(result.extra()).contains("Gather");
            assertThat(result.accessType()).isEqualTo(PlanResult.AccessType.ALL);
        }

        @Test
        @DisplayName("Subquery Scan 下的子计划被访问（真实夹具）")
        void subqueryScanChildrenAreVisited() {
            PlanResult result = normalizeFixture("plan-subquery-scan.json");

            assertThat(result.extra()).contains("Subquery Scan");
            assertThat(result.estimatedRows()).isGreaterThan(0L);
        }

        @Test
        @DisplayName("CTE Scan 下的子计划被访问（真实夹具）")
        void cteScanChildrenAreVisited() {
            PlanResult result = normalizeFixture("plan-cte-scan.json");

            assertThat(result.extra()).contains("CTE Scan").contains("Index Scan");
            // 该计划无 Seq Scan → estimatedRows 按设计取 0（只有 Seq Scan 贡献行数）
            assertThat(result.estimatedRows()).isZero();
            // 有索引节点 → FULL_INDEX_SCAN 或 EFFECTIVE（取决于是否有 Index Cond）
            assertThat(result.indexUsage()).isIn(PlanResult.IndexUsage.FULL_INDEX_SCAN,
                    PlanResult.IndexUsage.EFFECTIVE);
        }

        @Test
        @DisplayName("未知 Node Type 视为中性容器：仍递归子节点（不被丢弃）")
        void unknownNodeTypeIsNeutralContainer() {
            PlanResult result = normalizeJson(
                    "{\"Node Type\":\"Some Future Node Type\",\"Plans\":["
                            + "{\"Node Type\":\"Seq Scan\",\"Plan Rows\":42}]}");

            assertThat(result.accessType()).isEqualTo(PlanResult.AccessType.ALL);
            assertThat(result.estimatedRows()).isEqualTo(42L);
        }
    }

    @Nested
    @DisplayName("保守口径：任一 Seq Scan → NONE（MC-02 混合计划语义）")
    class MixedPlanConservatism {

        @Test
        @DisplayName("Seq Scan + 带 Index Cond 的 Index Scan 共存 → indexUsage=NONE、accessType=ALL（真实夹具）")
        void mixedPlanIsNone() {
            PlanResult result = normalizeFixture("plan-mixed-seq-index.json");

            assertThat(result.indexUsage()).isEqualTo(PlanResult.IndexUsage.NONE);
            assertThat(result.accessType()).isEqualTo(PlanResult.AccessType.ALL);
            // 索引名仍作为证据保留（供人工复核），只是不构成「索引有效」
            assertThat(result.possibleKeys()).contains("orders_pkey");
        }

        @Test
        @DisplayName("混合计划里 estimatedRows 取 Seq Scan 的行数（不取索引节点行数）")
        void mixedPlanRowsComeFromSeqScan() {
            PlanResult result = normalizeJson(
                    "{\"Node Type\":\"Append\",\"Plans\":["
                            + "{\"Node Type\":\"Index Scan\",\"Plan Rows\":5,\"Index Name\":\"idx_a\","
                            + "\"Index Cond\":\"(id = 1)\"},"
                            + "{\"Node Type\":\"Seq Scan\",\"Plan Rows\":8888}]}");

            assertThat(result.estimatedRows()).isEqualTo(8888L);
        }

        @Test
        @DisplayName("多个 Seq Scan 取 Plan Rows 最大值")
        void multipleSeqScansTakeMax() {
            PlanResult result = normalizeJson(
                    "{\"Node Type\":\"Append\",\"Plans\":["
                            + "{\"Node Type\":\"Seq Scan\",\"Plan Rows\":100},"
                            + "{\"Node Type\":\"Seq Scan\",\"Plan Rows\":9999},"
                            + "{\"Node Type\":\"Seq Scan\",\"Plan Rows\":500}]}");

            assertThat(result.estimatedRows()).isEqualTo(9999L);
        }
    }

    @Nested
    @DisplayName("证据聚合：usedKey / possibleKeys 的截断、去重与上限")
    class EvidenceAggregation {

        @Test
        @DisplayName("usedKey 取遍历序中的首个有效索引（不是最后一个）")
        void usedKeyIsFirstEffectiveIndex() {
            PlanResult result = normalizeJson(
                    "{\"Node Type\":\"Append\",\"Plans\":["
                            + "{\"Node Type\":\"Index Scan\",\"Plan Rows\":5,\"Index Name\":\"idx_first\","
                            + "\"Index Cond\":\"(a = 1)\"},"
                            + "{\"Node Type\":\"Index Scan\",\"Plan Rows\":5,\"Index Name\":\"idx_second\","
                            + "\"Index Cond\":\"(b = 2)\"}]}");

            assertThat(result.usedKey()).isEqualTo("idx_first");
            assertThat(result.possibleKeys()).isEqualTo("idx_first,idx_second");
        }

        @Test
        @DisplayName("possibleKeys 去重（保留首次）")
        void possibleKeysAreDeduped() {
            PlanResult result = normalizeJson(
                    "{\"Node Type\":\"Append\",\"Plans\":["
                            + "{\"Node Type\":\"Index Scan\",\"Plan Rows\":5,\"Index Name\":\"idx_a\","
                            + "\"Index Cond\":\"(a = 1)\"},"
                            + "{\"Node Type\":\"Index Scan\",\"Plan Rows\":5,\"Index Name\":\"idx_a\","
                            + "\"Index Cond\":\"(a = 1)\"}]}");

            assertThat(result.possibleKeys()).isEqualTo("idx_a");
        }

        @Test
        @DisplayName("possibleKeys 最多 8 个")
        void possibleKeysAreCappedAtEight() {
            StringBuilder sb = new StringBuilder("{\"Node Type\":\"Append\",\"Plans\":[");
            for (int i = 0; i < 12; i++) {
                if (i > 0) {
                    sb.append(',');
                }
                sb.append("{\"Node Type\":\"Index Scan\",\"Plan Rows\":5,\"Index Name\":\"idx_")
                        .append(i).append("\",\"Index Cond\":\"(a = ").append(i).append(")\"}");
            }
            sb.append("]}");

            PlanResult result = normalizeJson(sb.toString());

            assertThat(result.possibleKeys().split(",")).hasSize(8);
            assertThat(result.possibleKeys()).startsWith("idx_0,").doesNotContain("idx_8");
        }

        @Test
        @DisplayName("索引名单项超过 64 字符被截断")
        void longIndexNameIsTruncated() {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 80; i++) {
                sb.append('x');
            }
            String longName = sb.toString();

            PlanResult result = normalizeJson(
                    "{\"Node Type\":\"Index Scan\",\"Plan Rows\":5,\"Index Name\":\"" + longName
                            + "\",\"Index Cond\":\"(a = 1)\"}");

            assertThat(result.usedKey()).hasSize(PostgresPlanNormalizer.MAX_INDEX_NAME_LENGTH);
            assertThat(result.possibleKeys()).hasSize(PostgresPlanNormalizer.MAX_INDEX_NAME_LENGTH);
        }

        @Test
        @DisplayName("前 64 字符相同的两个索引名截断后合并为一个（去重在截断之后）")
        void truncatedNamesDedupeTogether() {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 64; i++) {
                sb.append('x');
            }
            String prefix = sb.toString();

            PlanResult result = normalizeJson(
                    "{\"Node Type\":\"Append\",\"Plans\":["
                            + "{\"Node Type\":\"Index Scan\",\"Plan Rows\":5,\"Index Name\":\"" + prefix + "aaa\","
                            + "\"Index Cond\":\"(a = 1)\"},"
                            + "{\"Node Type\":\"Index Scan\",\"Plan Rows\":5,\"Index Name\":\"" + prefix + "bbb\","
                            + "\"Index Cond\":\"(b = 2)\"}]}");

            assertThat(result.possibleKeys().split(",")).hasSize(1);
        }

        @Test
        @DisplayName("extra 是节点类型直方图，且不含 SQL / 字面量 / Index Cond 内容")
        void extraIsNodeTypeHistogram() {
            PlanResult result = normalizeJson(
                    "{\"Node Type\":\"Seq Scan\",\"Plan Rows\":10,\"Relation Name\":\"orders\","
                            + "\"Filter\":\"(status = 'PAID'::text)\"}");

            assertThat(result.extra()).isEqualTo("Seq Scan x1");
            assertThat(result.extra()).doesNotContain("PAID").doesNotContain("orders");
        }
    }

    @Nested
    @DisplayName("类型不符 → 整份计划作废（返回 null，由调用方转 unknown）")
    class TypeMismatchInvalidatesWholePlan {

        @Test
        @DisplayName("Plan Rows 为字符串 → null")
        void planRowsAsString() {
            assertThat(normalizeJson("{\"Node Type\":\"Seq Scan\",\"Plan Rows\":\"abc\"}")).isNull();
        }

        @Test
        @DisplayName("Plan Rows 为小数 → null")
        void planRowsAsDecimal() {
            assertThat(normalizeJson("{\"Node Type\":\"Seq Scan\",\"Plan Rows\":1.5}")).isNull();
        }

        @Test
        @DisplayName("Plan Rows 越界（超出 long）→ null：不是 0 行，是读不出来")
        void planRowsOverflowsLong() {
            assertThat(normalizeJson(
                    "{\"Node Type\":\"Seq Scan\",\"Plan Rows\":99999999999999999999}")).isNull();
        }

        @Test
        @DisplayName("Index Cond 存在但不是字符串 → null（不得静默当作「无 Cond」）")
        void indexCondNotString() {
            assertThat(normalizeJson("{\"Node Type\":\"Index Scan\",\"Plan Rows\":10,"
                    + "\"Index Name\":\"idx_orders_customer\",\"Index Cond\":42}")).isNull();
        }

        @Test
        @DisplayName("Index Cond 为 null（JSON null）→ 整份计划作废")
        void indexCondIsJsonNull() {
            assertThat(normalizeJson("{\"Node Type\":\"Index Scan\",\"Plan Rows\":10,"
                    + "\"Index Name\":\"idx_orders_customer\",\"Index Cond\":null}")).isNull();
        }

        @Test
        @DisplayName("Node Type 缺失 → null")
        void nodeTypeMissing() {
            assertThat(normalizeJson("{\"Plan Rows\":10}")).isNull();
        }

        @Test
        @DisplayName("Node Type 不是字符串 → null")
        void nodeTypeNotString() {
            assertThat(normalizeJson("{\"Node Type\":123,\"Plan Rows\":10}")).isNull();
        }

        @Test
        @DisplayName("Plan 对象不是对象 → null")
        void planIsNotObject() {
            assertThat(normalizeJson("[1,2]")).isNull();
        }

        @Test
        @DisplayName("null Plan → null")
        void nullPlan() {
            assertThat(PostgresPlanNormalizer.normalize(null)).isNull();
        }
    }

    @Nested
    @DisplayName("大计划夹具：60 节点 / 深度 6")
    class LargeFixture {

        @Test
        @DisplayName("60 节点夹具被完整遍历，直方图反映全部节点类型")
        void sixtyNodeFixtureIsFullyTraversed() {
            PlanResult result = normalizeFixture("plan-60-nodes.json");

            // 该夹具含一个 Seq Scan → 保守判 NONE / ALL
            assertThat(result.indexUsage()).isEqualTo(PlanResult.IndexUsage.NONE);
            assertThat(result.accessType()).isEqualTo(PlanResult.AccessType.ALL);
            // 直方图里应出现多个类型，且总节点数与夹具一致（60）
            int total = 0;
            for (String part : result.extra().split("; ")) {
                total += Integer.parseInt(part.substring(part.lastIndexOf(' ') + 1).substring(1));
            }
            assertThat(total).isEqualTo(60);
        }

        @Test
        @DisplayName("60 节点夹具的 estimatedRows 取 Seq Scan 的最大 Plan Rows")
        void sixtyNodeFixtureRowsFromSeqScan() {
            PlanResult result = normalizeFixture("plan-60-nodes.json");

            assertThat(result.estimatedRows()).isEqualTo(12000L);
        }
    }
}
