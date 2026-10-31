package io.github.boyingliu01.whaleaudit.rules;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.ast.SQLExpr;
import com.alibaba.druid.sql.ast.SQLObject;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.ast.expr.SQLBooleanExpr;
import com.alibaba.druid.sql.ast.statement.SQLJoinTableSource;
import com.alibaba.druid.sql.ast.statement.SQLSelectStatement;
import com.alibaba.druid.sql.ast.statement.SQLTableSource;
import com.alibaba.druid.sql.ast.statement.SQLUpdateStatement;
import io.github.boyingliu01.whaleaudit.api.RuleConfig;
import io.github.boyingliu01.whaleaudit.api.WhaleRule;
import io.github.boyingliu01.whaleaudit.api.Violation;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/**
 * WH003 JOIN 缺显式 ON（设计建议 error(先 shadow)，MVP 落地先 warn，shadow 语义由配置层控制）。
 *
 * <p>豁免口径（设计 §4）：NATURAL JOIN（JoinType 以 NATURAL 开头）、JOIN…USING
 * （using 列表非空）、CROSS JOIN、逗号连接（JoinType.COMMA）、STRAIGHT_JOIN；
 * 带 ON 条件（condition 非空）的 JOIN 自然豁免。逗号连接豁免后 {@code FROM a, b}
 * 笛卡尔积暂免检（治理团队确认后的候选规则）。</p>
 *
 * <p>方言说明（PG）：设计文档称"PG 下 JOIN 缺 ON 是语法错误解析即失败走放行"，
 * 但经 Druid 1.2.25 实测 {@code SELECT * FROM a JOIN b}（PG 方言）可正常解析且
 * condition 为 null，故本规则对 MySQL/PG/Oracle 三方言统一生效。恒真条件
 * {@code ON true} 按"缺 ON"判定——唯一例外是 PG 的精确 LATERAL 形状
 * （{@code JOIN LATERAL (...) x ON true}），其 ON true 是惯用占位，由
 * {@link AstWalker#isLateralTableSource} 判定后豁免；非 LATERAL 的
 * {@code JOIN b ON true} 仍命中。</p>
 */
public class Whale003MissingJoinCondition implements WhaleRule {

    public static final String ID = "WH003";

    @Override
    public String id() {
        return ID;
    }

    @Override
    public Set<Class<? extends SQLObject>> nodeTypes() {
        // MySQL 多表 UPDATE 也以 JOIN/COMMA 表源表达
        return new java.util.LinkedHashSet<Class<? extends SQLObject>>(
                Arrays.<Class<? extends SQLObject>>asList(
                        SQLSelectStatement.class, SQLUpdateStatement.class));
    }

    @Override
    public List<Violation> check(SQLStatement root, DbType dbType, RuleConfig cfg) {
        final List<Violation> violations = new ArrayList<Violation>();
        RuleSupport.walkStatement(root, new RuleSupport.Walker(dbType) {
            @Override
            void onTableSource(SQLTableSource ts) {
                if (!(ts instanceof SQLJoinTableSource)) {
                    return;
                }
                SQLJoinTableSource join = (SQLJoinTableSource) ts;
                if (isExempt(join)) {
                    return;
                }
                violations.add(RuleSupport.violation(ID, cfg, dbType, "JOIN 缺少显式 ON 连接条件（joinType=" + join.getJoinType() + "）"));
            }
        });
        return violations;
    }

    /**
     * 结构性豁免的连接类型（设计 §4 口径）。
     *
     * <p>用集合而非 {@code ||} 链表达：豁免类型是"事实清单"，不是逻辑推导，
     * 链式比较每次新增类型都要改判定结构，集合只需追加一项。</p>
     */
    private static final Set<SQLJoinTableSource.JoinType> EXEMPT_JOIN_TYPES =
            Collections.unmodifiableSet(EnumSet.of(
                    SQLJoinTableSource.JoinType.COMMA,
                    SQLJoinTableSource.JoinType.CROSS_JOIN,
                    SQLJoinTableSource.JoinType.STRAIGHT_JOIN,
                    SQLJoinTableSource.JoinType.CROSS_APPLY,
                    SQLJoinTableSource.JoinType.OUTER_APPLY));

    private static boolean isExempt(SQLJoinTableSource join) {
        if (isExemptJoinType(join.getJoinType())) {
            return true;
        }
        // JOIN ... USING (col) 无 ON，属显式声明形态
        if (!join.getUsing().isEmpty()) {
            return true;
        }
        SQLExpr condition = join.getCondition();
        if (condition == null) {
            return false;
        }
        // PG JOIN LATERAL (...) x ON true：LATERAL 子查询在外层 WHERE 里关联，
        // ON true 是惯用占位而非"缺失连接条件"；豁免严格限定在 LATERAL 精确形状。
        if (AstWalker.isLateralTableSource(join.getRight())) {
            return true;
        }
        // 带显式 ON 条件；但恒真条件不算连接条件（见 isTrivialCondition）
        return !isTrivialCondition(condition);
    }

    /** 豁免的连接类型：结构性豁免类型，或 NATURAL 前缀的变体。 */
    private static boolean isExemptJoinType(SQLJoinTableSource.JoinType t) {
        return EXEMPT_JOIN_TYPES.contains(t) || t.name().startsWith("NATURAL");
    }

    /**
     * 判断 ON 条件是恒真常量。
     *
     * <p><b>为什么需要</b>：PG 的 {@code JOIN LATERAL (...) s ON true} 是最常见的
     * LATERAL 写法（LATERAL 子查询自身已在 WHERE 里引用外层列，ON 只需占位）。
     * 但 Druid 把 {@code ON true} 解析成一个非 null 的 condition，原实现据此判为
     * "有显式 ON"而豁免。从优化器视角看 {@code ON true} 与没有连接条件等价：
     * 它退化成笛卡尔积，正是 WH003 要抓的形态。故恒真条件应视为缺 ON。</p>
     *
     * <p>LATERAL 是唯一例外（{@link AstWalker#isLateralTableSource}）：该形态的
     * {@code ON true} 由 {@link #isExempt} 在进入本判定前豁免。非 LATERAL 的
     * {@code JOIN b ON true} 仍按恒真处理。</p>
     *
     * <p>只处理明确的布尔字面量（true/1=1 这类不在此列——{@code 1=1} 是表达式树，
     * 保守起见不猜）。</p>
     */
    private static boolean isTrivialCondition(SQLExpr condition) {
        if (condition instanceof SQLBooleanExpr) {
            return Boolean.TRUE.equals(((SQLBooleanExpr) condition).getValue());
        }
        return false;
    }
}
