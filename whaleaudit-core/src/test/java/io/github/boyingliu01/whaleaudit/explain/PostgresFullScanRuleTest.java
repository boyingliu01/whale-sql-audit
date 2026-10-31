package io.github.boyingliu01.whaleaudit.explain;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * PG 计划 → WH009 全表扫描判定的阈值矩阵（AC-015 / 设计 §5.3 末段）。
 *
 * <h3>为什么阈值矩阵要单独钉住</h3>
 * <p>WH009 是本项目唯一一条「靠执行计划产生告警」的规则，它的两个输入在 PG 侧
 * 都是新语义：{@code accessType} 由「有没有 Seq Scan」推出，
 * {@code estimatedRows} 只取 Seq Scan 节点 {@code Plan Rows} 的<b>最大值</b>。
 * 两个新语义各自都可能出错，而且错法相反：</p>
 * <ul>
 *   <li>取值过宽 → 小表被当成大表，<b>误报</b>；</li>
 *   <li>取值过窄 → 大表全扫被放过，<b>漏报</b>。</li>
 * </ul>
 * <p>因此矩阵必须把「阈值前一格 / 恰好等于阈值 / 超过阈值」「单 Seq Scan / 双 Seq Scan /
 * 缺行数 / 零行数」「全表扫 / 非全表扫 / 无证据」逐格写死，而不是只测一个「能告警」的 happy path。</p>
 *
 * <h3>与 MySQL 侧的关系</h3>
 * <p>判定器本身方言无关（{@link PlanRuleEvaluator}），MySQL 侧的阈值矩阵由
 * {@link PlanRuleEvaluatorTest} 守住；本类只钉 PG 计划形状喂进同一判定器后的行为，
 * 并额外锁住「MySQL 金样不变」（AC-016）。</p>
 */
@DisplayName("PG 全表扫描判定与 WH009 阈值矩阵（AC-015）")
class PostgresFullScanRuleTest { // NOPMD UseUtilityClass JUnit 测试类须可实例化且非 final

    /** 默认全表扫描告警行数阈值（跨方言共享）。 */
    private static final long THRESHOLD = ExplainConfig.DEFAULT_FULL_SCAN_ROWS_THRESHOLD;

    // ------------------------------------------------------------------
    // 辅助
    // ------------------------------------------------------------------

    /** 直接对一段 JSON 文本的 Plan 对象归一化。 */
    private static PlanResult normalizeJson(String planJson) {
        PgJsonValue root = PgPlanJsonParser.parse("[{\"Plan\":" + planJson + "}]");
        assertThat(root).as("构造的 JSON 必须可解析").isNotNull();
        return PostgresPlanNormalizer.normalize(root.items().get(0).member("Plan"));
    }

    /** 用真实夹具归一化（夹具取自 PG 14.24 实测输出）。 */
    private static PlanResult normalizeFixture(String fixtureName) {
        String text = PgPlanJsonParserTest.loadFixture(fixtureName);
        PgJsonValue root = PgPlanJsonParser.parse(text);
        assertThat(root).as("夹具 %s 必须是合法 JSON", fixtureName).isNotNull();
        PgJsonValue plan = root.items().get(0).member("Plan");
        assertThat(plan).as("夹具 %s 必须含 Plan 对象", fixtureName).isNotNull();
        return PostgresPlanNormalizer.normalize(plan);
    }

    /** 判定一条 PG 计划证据是否构成 WH009 违规。 */
    private static PlanRuleEvaluator.Decision evaluate(PlanResult plan) {
        PlanEvidence evidence = new PlanEvidence(plan, 1L, "sha256:pg-fullscan", 2);
        return new PlanRuleEvaluator(THRESHOLD).evaluate(evidence);
    }

    // ==================================================================
    // @Nested 内部类 —— 必须位于所有成员方法与字段之后（InnerTypeLastCheck）
    // ==================================================================

    @Nested
    @DisplayName("阈值矩阵：9999 不报 / 10000 报 / 更大也报")
    class ThresholdMatrix {

        @Test
        @DisplayName("估算行数 9999（阈值 - 1）→ 不告警")
        void justBelowThresholdDoesNotViolate() {
            PlanResult plan = normalizeJson(
                    "{\"Node Type\":\"Seq Scan\",\"Plan Rows\":9999,\"Relation Name\":\"orders\"}");

            assertThat(evaluate(plan).violated())
                    .as("小表全表扫描可接受，不能因为「全扫了」就告警")
                    .isFalse();
        }

        @Test
        @DisplayName("估算行数恰好等于阈值 10000 → 告警")
        void exactlyAtThresholdViolates() {
            PlanResult plan = normalizeJson(
                    "{\"Node Type\":\"Seq Scan\",\"Plan Rows\":10000,\"Relation Name\":\"orders\"}");

            assertThat(evaluate(plan).violated())
                    .as("阈值口径是「达到即告警」（>=），不是「超过才告警」")
                    .isTrue();
        }

        @Test
        @DisplayName("估算行数远大于阈值 → 告警")
        void farAboveThresholdViolates() {
            PlanResult plan = normalizeJson(
                    "{\"Node Type\":\"Seq Scan\",\"Plan Rows\":500000,\"Relation Name\":\"orders\"}");

            assertThat(evaluate(plan).violated()).isTrue();
        }
    }

    @Nested
    @DisplayName("行数来源：只取 Seq Scan 的最大值")
    class RowsSource {

        @Test
        @DisplayName("多个 Seq Scan 取 Plan Rows 最大值")
        void multipleSeqScansTakeMax() {
            PlanResult plan = normalizeJson(
                    "{\"Node Type\":\"Append\",\"Plans\":["
                            + "{\"Node Type\":\"Seq Scan\",\"Plan Rows\":100},"
                            + "{\"Node Type\":\"Seq Scan\",\"Plan Rows\":9999},"
                            + "{\"Node Type\":\"Seq Scan\",\"Plan Rows\":500}]}");

            assertThat(plan.estimatedRows()).isEqualTo(9999L);
            assertThat(evaluate(plan).violated())
                    .as("最大 Seq Scan 未达阈值 → 不告警（不能把小的那次当结论）")
                    .isFalse();
        }

        @Test
        @DisplayName("小 Seq Scan + 大 Seq Scan → 取大的那个并告警")
        void maxSeqScanDecides() {
            PlanResult plan = normalizeJson(
                    "{\"Node Type\":\"Append\",\"Plans\":["
                            + "{\"Node Type\":\"Seq Scan\",\"Plan Rows\":10},"
                            + "{\"Node Type\":\"Seq Scan\",\"Plan Rows\":20000}]}");

            assertThat(plan.estimatedRows()).isEqualTo(20000L);
            assertThat(evaluate(plan).violated()).isTrue();
        }

        @Test
        @DisplayName("Seq Scan 行数为 0 → 不告警")
        void zeroRowsDoesNotViolate() {
            PlanResult plan = normalizeJson(
                    "{\"Node Type\":\"Seq Scan\",\"Plan Rows\":0,\"Relation Name\":\"orders\"}");

            assertThat(evaluate(plan).violated())
                    .as("拿不到有效估算时天然保守不报")
                    .isFalse();
        }

        @Test
        @DisplayName("Seq Scan 缺 Plan Rows → 视为 0 → 不告警")
        void missingRowsDoesNotViolate() {
            PlanResult plan = normalizeJson(
                    "{\"Node Type\":\"Seq Scan\",\"Relation Name\":\"orders\"}");

            assertThat(plan.estimatedRows()).isZero();
            assertThat(evaluate(plan).violated()).isFalse();
        }

        @Test
        @DisplayName("只有索引扫描、无 Seq Scan → 行数为 0 且不是全表扫 → 不告警")
        void indexOnlyPlanDoesNotViolate() {
            PlanResult plan = normalizeJson(
                    "{\"Node Type\":\"Index Scan\",\"Plan Rows\":999999,\"Index Name\":\"idx_orders_customer\","
                            + "\"Index Cond\":\"(customer_id = 42)\"}");

            assertThat(plan.estimatedRows())
                    .as("索引节点的行数不参与 WH009 判定（只有 Seq Scan 贡献行数）")
                    .isZero();
            assertThat(evaluate(plan).violated()).isFalse();
        }
    }

    @Nested
    @DisplayName("边界形态：真实夹具 / 非全表扫 / 无证据 / 规则关闭")
    class BoundaryShapes {

        @Test
        @DisplayName("60 节点真实夹具（Seq Scan 12000 行）→ 告警")
        void sixtyNodeFixtureViolates() {
            PlanResult plan = normalizeFixture("plan-60-nodes.json");

            assertThat(plan.accessType()).isEqualTo(PlanResult.AccessType.ALL);
            assertThat(plan.estimatedRows()).isEqualTo(12000L);
            assertThat(evaluate(plan).violated())
                    .as("真实形状的大计划也要能触发，不能只对手写 JSON 生效")
                    .isTrue();
        }

        @Test
        @DisplayName("混合计划（Seq Scan + 索引定位）→ 仍按全表扫告警")
        void mixedPlanStillViolates() {
            PlanResult plan = normalizeFixture("plan-mixed-seq-index.json");

            assertThat(plan.accessType()).isEqualTo(PlanResult.AccessType.ALL);
            assertThat(evaluate(plan).violated())
                    .as("任一 Seq Scan 即视为全表扫路径存在，WH009 必须触发")
                    .isTrue();
        }

        @Test
        @DisplayName("无证据 → 不告警")
        void noEvidenceDoesNotViolate() {
            PlanRuleEvaluator.Decision decision = new PlanRuleEvaluator(THRESHOLD).evaluate(null);

            assertThat(decision.violated())
                    .as("没有计划证据就不推断，绝不误报")
                    .isFalse();
            assertThat(decision.evidenceText()).contains("无计划证据");
        }

        @Test
        @DisplayName("规则关闭 → 不告警")
        void disabledRuleDoesNotViolate() {
            PlanResult plan = normalizeJson(
                    "{\"Node Type\":\"Seq Scan\",\"Plan Rows\":500000,\"Relation Name\":\"orders\"}");
            PlanEvidence evidence = new PlanEvidence(plan, 1L, "sha256:pg-fullscan", 2);

            PlanRuleEvaluator.Decision decision = new PlanRuleEvaluator(false, THRESHOLD).evaluate(evidence);

            assertThat(decision.violated())
                    .as("WH009 默认关闭，关闭态必须零产出")
                    .isFalse();
        }

        @Test
        @DisplayName("告警证据串不含 SQL / 字面量 / 表名")
        void violationEvidenceCarriesNoUserData() {
            PlanResult plan = normalizeJson(
                    "{\"Node Type\":\"Seq Scan\",\"Plan Rows\":500000,\"Relation Name\":\"ledger\","
                            + "\"Filter\":\"(status = 'PAID'::text)\"}");

            String evidenceText = evaluate(plan).evidenceText();

            assertThat(evidenceText).doesNotContain("PAID").doesNotContain("ledger").doesNotContain("status");
            assertThat(evidenceText).contains("type=ALL").contains("rows=500000");
        }
    }

    @Nested
    @DisplayName("MySQL 金样不变（AC-016）")
    class MySqlGoldenUnchanged {

        @Test
        @DisplayName("MySQL 形状的计划结论不受 PG 支持影响")
        void mysqlShapedPlanBehavesAsBefore() {
            PlanResult mysql = PlanResult.of(PlanResult.AccessType.ALL, PlanResult.IndexUsage.NONE,
                    null, null, 500000L, null);

            PlanRuleEvaluator.Decision decision = new PlanRuleEvaluator(THRESHOLD)
                    .evaluate(new PlanEvidence(mysql, 1L, "sha256:mysql", 1));

            assertThat(decision.violated())
                    .as("MySQL 侧 type=ALL 的判定口径必须与 PG 支持前完全一致")
                    .isTrue();
        }

        @Test
        @DisplayName("MySQL 的索引定位形态仍然降级 WH006")
        void mysqlEffectiveStillDowngrades() {
            PlanResult mysql = PlanResult.of(PlanResult.AccessType.RANGE, PlanResult.IndexUsage.EFFECTIVE,
                    "idx_created", "idx_created", 3L, null);

            PlanCorroborator.Decision decision = new PlanCorroborator(true, null)
                    .judge(new PlanEvidence(mysql, 1L, "sha256:mysql", 1));

            assertThat(decision.downgradable())
                    .as("PG 支持不得改变 MySQL 的降级口径")
                    .isTrue();
        }

        @Test
        @DisplayName("MySQL 的全索引扫描形态既不降级也不触发 WH009")
        void mysqlFullIndexScanStaysConservative() {
            PlanResult mysql = PlanResult.of(PlanResult.AccessType.INDEX, PlanResult.IndexUsage.FULL_INDEX_SCAN,
                    "idx_created", "idx_created", 500000L, "Using index");

            PlanCorroborator.Decision corroboration = new PlanCorroborator(true, null)
                    .judge(new PlanEvidence(mysql, 1L, "sha256:mysql", 1));
            PlanRuleEvaluator.Decision rule = new PlanRuleEvaluator(THRESHOLD)
                    .evaluate(new PlanEvidence(mysql, 1L, "sha256:mysql", 1));

            assertThat(corroboration.downgradable())
                    .as("全索引扫不是「索引有效定位」，MySQL 侧口径不得被 PG 支持改动")
                    .isFalse();
            assertThat(rule.violated())
                    .as("全索引扫的 accessType 不是 ALL，WH009 不得误报")
                    .isFalse();
        }
    }
}
