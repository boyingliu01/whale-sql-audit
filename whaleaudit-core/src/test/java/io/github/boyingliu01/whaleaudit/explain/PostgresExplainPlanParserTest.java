package io.github.boyingliu01.whaleaudit.explain;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.sql.ResultSet;
import java.sql.SQLException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * {@link PostgresExplainPlanParser} 的单元测试（AC-010 的 JDBC 边界部分）。
 *
 * <p><b>被测边界</b>：本类只做「取第一列文本 → JSON 解析 → 取 Plan → 归一化」的搬运。
 * 因此测试要覆盖的是<b>搬运链路上的每个断点</b>：根不是数组、数组为空、
 * 首项不是对象、{@code Plan} 缺失、{@code Plan} 类型不对、文本为空、文本非法 JSON、
 * 驱动层抛异常 —— 每一处都必须收敛到同一个结果：<b>{@code unknown()}</b>。</p>
 *
 * <p><b>为什么这些断点必须全部收敛到同一个值</b>：下游（WH006 佐证 / WH009）
 * 只认「有证据」与「没证据」两种状态。若某些断点产出 {@code NONE}（=有证据说明没走索引），
 * 就会凭空造出「没走索引」的结论——那是比「没证据」严重得多的错误方向。</p>
 */
@DisplayName("PG EXPLAIN 结果集解析（JDBC 边界）")
class PostgresExplainPlanParserTest { // NOPMD UseUtilityClass JUnit 测试类须可实例化且非 final

    /** 被测解析器（无状态）。 */
    private final PostgresExplainPlanParser parser = new PostgresExplainPlanParser();

    // ------------------------------------------------------------------
    // 辅助
    // ------------------------------------------------------------------

    /**
     * 只支持 {@code getString(int)} 的 {@link ResultSet} 桩（动态代理，不引入 mock 框架）。
     *
     * <p>{@code next()} 由调用方（采集层）负责定位行，本桩一律返回 true，
     * 以便把「解析器是否自行定位行」与「解析内容」两件事分开验证。</p>
     */
    private static ResultSet resultSetWithText(String text) {
        return (ResultSet) Proxy.newProxyInstance(
                PostgresExplainPlanParserTest.class.getClassLoader(),
                new Class<?>[] {ResultSet.class},
                (proxy, method, args) -> {
                    if ("getString".equals(method.getName()) && args != null && args.length == 1) {
                        return text;
                    }
                    if ("next".equals(method.getName())) {
                        return Boolean.TRUE;
                    }
                    return null;
                });
    }

    /** 每次访问都抛 {@link SQLException} 的结果集桩（模拟驱动层故障）。 */
    private static ResultSet throwingResultSet() {
        return (ResultSet) Proxy.newProxyInstance(
                PostgresExplainPlanParserTest.class.getClassLoader(),
                new Class<?>[] {ResultSet.class},
                (proxy, method, args) -> {
                    throw new SQLException("模拟驱动层故障：" + method.getName());
                });
    }

    /**
     * 断言「没有计划证据」。
     *
     * <p>逐字段断言而非 {@code isEqualTo(PlanResult.unknown())}：{@link PlanResult} 没有覆写
     * {@code equals}，按对象相等比较的是引用，会把「字段相同但不是同一实例」误判为失败。</p>
     */
    private static void assertUnknown(PlanResult result) {
        assertThat(result.accessType()).isEqualTo(PlanResult.AccessType.UNKNOWN);
        assertThat(result.indexUsage()).isEqualTo(PlanResult.IndexUsage.NONE);
        assertThat(result.usedKey()).isNull();
        assertThat(result.possibleKeys()).isNull();
        assertThat(result.estimatedRows()).isZero();
        assertThat(result.extra()).isNull();
    }

    // ==================================================================
    // @Nested 内部类 —— 必须位于所有成员方法与字段之后（InnerTypeLastCheck）
    // ==================================================================

    @Nested
    @DisplayName("正常链路：真实夹具 → 计划结论")
    class HappyPath {

        @Test
        @DisplayName("Hash Join 夹具 → accessType=ALL、indexUsage=NONE")
        void hashJoinFixture() {
            PlanResult result = parser.parse(resultSetWithText(
                    PgPlanJsonParserTest.loadFixture("plan-hash-join.json")));

            assertThat(result.accessType()).isEqualTo(PlanResult.AccessType.ALL);
            assertThat(result.indexUsage()).isEqualTo(PlanResult.IndexUsage.NONE);
            assertThat(result.extra()).contains("Hash Join");
        }

        @Test
        @DisplayName("混合夹具（Seq Scan + Index Cond）→ NONE / ALL（保守口径）")
        void mixedFixture() {
            PlanResult result = parser.parse(resultSetWithText(
                    PgPlanJsonParserTest.loadFixture("plan-mixed-seq-index.json")));

            assertThat(result.indexUsage()).isEqualTo(PlanResult.IndexUsage.NONE);
            assertThat(result.accessType()).isEqualTo(PlanResult.AccessType.ALL);
        }

        @Test
        @DisplayName("60 节点夹具 → 完整遍历，estimatedRows 取 Seq Scan 最大值")
        void largeFixture() {
            PlanResult result = parser.parse(resultSetWithText(
                    PgPlanJsonParserTest.loadFixture("plan-60-nodes.json")));

            assertThat(result.estimatedRows()).isEqualTo(12000L);
            assertThat(result.extra()).contains("Nested Loop");
        }
    }

    @Nested
    @DisplayName("搬运链路上的每个断点都收敛到 unknown（不得造出「没走索引」的假证据）")
    class BrokenLinksAllDegradeToUnknown {

        @Test
        @DisplayName("根不是数组 → unknown")
        void rootIsNotArray() {
            assertUnknown(parser.parseText("{\"Plan\":{}}"));
        }

        @Test
        @DisplayName("根数组为空 → unknown")
        void rootArrayIsEmpty() {
            assertUnknown(parser.parseText("[]"));
        }

        @Test
        @DisplayName("首项不是对象 → unknown")
        void firstElementIsNotObject() {
            assertUnknown(parser.parseText("[1,2]"));
        }

        @Test
        @DisplayName("缺少 Plan 成员 → unknown")
        void planMemberMissing() {
            assertUnknown(parser.parseText("[{\"Planning Time\":1.0}]"));
        }

        @Test
        @DisplayName("Plan 不是对象 → unknown")
        void planIsNotObject() {
            assertUnknown(parser.parseText("[{\"Plan\":\"x\"}]"));
        }

        @Test
        @DisplayName("Plan 为 JSON null → unknown")
        void planIsJsonNull() {
            assertUnknown(parser.parseText("[{\"Plan\":null}]"));
        }

        @Test
        @DisplayName("文本为 null / 空串 / 纯空白 → unknown")
        void textIsBlank() {
            assertUnknown(parser.parseText(null));
            assertUnknown(parser.parseText(""));
            assertUnknown(parser.parseText("   \n "));
        }

        @Test
        @DisplayName("文本不是合法 JSON → unknown")
        void textIsNotJson() {
            assertUnknown(parser.parseText("{not json"));
        }

        @Test
        @DisplayName("Plan 内部字段类型不符 → unknown")
        void planFieldTypeMismatch() {
            assertUnknown(parser.parseText("[{\"Plan\":{\"Node Type\":\"Seq Scan\",\"Plan Rows\":\"abc\"}}]"));
        }
    }

    @Nested
    @DisplayName("fail-open：驱动层异常与 null 入参都不得外溢")
    class FailOpen {

        @Test
        @DisplayName("ResultSet 抛 SQLException → unknown，不抛异常")
        void sqlExceptionDegradesToUnknown() {
            assertThatCode(() -> parser.parse(throwingResultSet())).doesNotThrowAnyException();
            assertUnknown(parser.parse(throwingResultSet()));
        }

        @Test
        @DisplayName("null ResultSet → unknown，不抛 NPE")
        void nullResultSetDegradesToUnknown() {
            assertUnknown(parser.parse((ResultSet) null));
        }
    }

    @Nested
    @DisplayName("PlanParser 抽象边界（设计 ADR-002）")
    class ParserContract {

        @Test
        @DisplayName("MySQL 与 PG 两个解析器都实现同一个 PlanParser 接口")
        void bothDialectsShareTheInterface() {
            assertThat(new ExplainPlanParser()).isInstanceOf(PlanParser.class);
            assertThat(new PostgresExplainPlanParser()).isInstanceOf(PlanParser.class);
        }

        @Test
        @DisplayName("PlanParser 只有一个抽象方法，且不暴露任何 Druid 类型")
        void interfaceStaysMinimal() {
            java.lang.reflect.Method[] methods = PlanParser.class.getDeclaredMethods();

            assertThat(methods).hasSize(1);
            assertThat(methods[0].getName()).isEqualTo("parse");
            assertThat(methods[0].getReturnType().getName()).isEqualTo(
                    "io.github.boyingliu01.whaleaudit.explain.PlanResult");
        }
    }
}
