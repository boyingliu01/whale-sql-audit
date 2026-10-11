package io.github.boyingliu01.whaleaudit.rules;

import org.junit.jupiter.api.Test;

import com.alibaba.druid.sql.ast.SQLExpr;
import com.alibaba.druid.sql.ast.SQLObject;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.ast.statement.SQLSelectQuery;
import com.alibaba.druid.sql.ast.statement.SQLTableSource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * DispatchRegistry 注册不变量守卫（sprint-20261010-08 / issue #8 AC-7 + 反 catch-all）。
 *
 * <p>口径（需求 v4 C4(b) 三段）：
 * (b-i)  每注册表条目锚定类型两两无祖先-后代关系（first-match 等价性前提）；
 * (b-ii) 条目锚点 × KNOWN_LEAF_TYPES 交叉方向两两无 isAssignableFrom 关系
 *        （first-match 与 else 守卫交界的漂移防护；现网成立——16 expr 锚点 × 8
 *        白名单类型共 128 对经 javap @ druid 1.2.25 实证无继承关系）；
 * (b-iii) 白名单内部不做两两比对（SQLLiteralExpr 为接口，其 isInstance 语义覆盖
 *        实现类正是叶判定机制本身，属设计豁免）。
 * 另含反 catch-all 断言：条目锚点不得覆盖注册表元素根类型（catch-all 与 first-match
 * 排序交互会引入漂移面，需求 C6）。</p>
 *
 * <p>包私有可见性依赖：RuleSupport 四注册表与 KNOWN_LEAF_TYPES 为包私有
 * （D1.3，MetricsDocConsistencyTest 锚点不受影响）。未来若确需引入「父类条目
 * 覆盖多子类」的合理重构，属契约演进，须显式豁免本守卫并记录理由，不得静默修改。</p>
 */
class DispatchRegistryInvariantTest {

    @Test
    void statementRegistryAnchorsArePairwiseUnrelated() {
        assertPairwiseUnrelated(RuleSupport.STATEMENT_DISPATCH.anchors());
    }

    @Test
    void queryRegistryAnchorsArePairwiseUnrelated() {
        assertPairwiseUnrelated(RuleSupport.QUERY_DISPATCH.anchors());
    }

    @Test
    void tableSourceRegistryAnchorsArePairwiseUnrelated() {
        assertPairwiseUnrelated(RuleSupport.TABLE_SOURCE_DISPATCH.anchors());
    }

    @Test
    void exprRegistryAnchorsArePairwiseUnrelated() {
        assertPairwiseUnrelated(RuleSupport.EXPR_DISPATCH.anchors());
    }

    @Test
    void exprAnchorsAreUnrelatedToKnownLeafTypes() {
        // (b-ii) 交叉方向：条目锚点不得是白名单类型的子类或父类。
        // 豁免说明：仅 EXPR_DISPATCH 参与本断言——else 守卫（isKnownLeaf）只存在于
        // expr 分发路径，statement/queryNode/tableSource 的类型域与叶子白名单（均为
        // SQLExpr 层级）天然不相交，交叉检查无判定意义。
        List<Class<? extends SQLExpr>> anchors = RuleSupport.EXPR_DISPATCH.anchors();
        for (Class<? extends SQLExpr> anchor : anchors) {
            for (Class<? extends SQLObject> leaf : RuleSupport.KNOWN_LEAF_TYPES) {
                assertThat(anchor.isAssignableFrom(leaf) || leaf.isAssignableFrom(anchor))
                        .as("expr 条目锚点 %s 与已知叶子白名单类型 %s 存在祖先-后代关系"
                                        + "（first-match 与 else 守卫交界漂移，C4(b-ii) 违例）",
                                anchor.getName(), leaf.getName())
                        .isFalse();
            }
        }
    }

    @Test
    void noCatchAllEntryInAnyRegistry() {
        // 反 catch-all（需求 C6）：覆盖全表的锚点必然 isAssignableFrom(元素根类型) 为真
        assertNoCatchAll(RuleSupport.STATEMENT_DISPATCH.anchors(), SQLStatement.class);
        assertNoCatchAll(RuleSupport.QUERY_DISPATCH.anchors(), SQLSelectQuery.class);
        assertNoCatchAll(RuleSupport.TABLE_SOURCE_DISPATCH.anchors(), SQLTableSource.class);
        assertNoCatchAll(RuleSupport.EXPR_DISPATCH.anchors(), SQLExpr.class);
    }

    private static <T> void assertPairwiseUnrelated(List<Class<? extends T>> anchors) {
        assertThat(anchors).as("注册表不得为空").isNotEmpty();
        for (int i = 0; i < anchors.size(); i++) {
            for (int j = i + 1; j < anchors.size(); j++) {
                Class<? extends T> a = anchors.get(i);
                Class<? extends T> b = anchors.get(j);
                assertThat(a.isAssignableFrom(b) || b.isAssignableFrom(a))
                        .as("注册条目锚定类型 %s 与 %s 存在祖先-后代关系"
                                        + "（first-match 注册序成为承载语义，C4(b-i) 违例）",
                                a.getName(), b.getName())
                        .isFalse();
            }
        }
    }

    private static <T> void assertNoCatchAll(List<Class<? extends T>> anchors, Class<T> rootType) {
        for (Class<? extends T> anchor : anchors) {
            assertThat(anchor.isAssignableFrom(rootType))
                    .as("注册条目锚点 %s 覆盖了注册表元素根类型 %s——catch-all 条目被禁止"
                                    + "（兜底必须是分发循环 else 默认动作，需求 C6）",
                            anchor.getName(), rootType.getName())
                    .isFalse();
        }
    }
}
