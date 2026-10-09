package io.github.boyingliu01.whaleaudit.rules;

/*
 * ═══════════════════════════════════════════════════════════════════════════
 * 【形态门禁声明（G4 REQ-12 配套）】
 *
 * 本规则基于 Druid AST 结构形态检查：只判断 LIKE 模式串的"字面量形态"，
 * 绑定变量（? / #{param}）的实际值不参与检查，也不可能参与检查。
 * 因此本规则是"形态门禁"，不是值级注入防护——值级注入风险由 wall 的
 * 注入检测（恒真/UNION/注释注入）与线下审查旁路承接。
 * ═══════════════════════════════════════════════════════════════════════════
 */

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.ast.SQLObject;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.ast.expr.SQLBinaryOpExpr;
import com.alibaba.druid.sql.ast.expr.SQLBinaryOperator;
import com.alibaba.druid.sql.ast.expr.SQLTextLiteralExpr;
import com.alibaba.druid.sql.ast.statement.SQLDeleteStatement;
import com.alibaba.druid.sql.ast.statement.SQLInsertStatement;
import com.alibaba.druid.sql.ast.statement.SQLSelectStatement;
import com.alibaba.druid.sql.ast.statement.SQLUpdateStatement;
import io.github.boyingliu01.whaleaudit.api.RuleConfig;
import io.github.boyingliu01.whaleaudit.api.WhaleRule;
import io.github.boyingliu01.whaleaudit.api.Violation;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

/**
 * WH004 LIKE 前置通配符。
 *
 * <p>判定口径（设计 §4）：仅当 LIKE/NOT LIKE/ILIKE/NOT ILIKE 的模式串为
 * <b>字面量</b>且以 {@code %} 或 {@code _} 开头时判违规；
 * {@code ?} 占位符开头（绑定变量）不判——绑定变量值不参与检查（见类头部形态门禁声明）。
 * RLIKE（正则语义，% 不是通配符）不判。</p>
 */
public class Whale004LikeLeadingWildcard implements WhaleRule {

    public static final String ID = "WH004";

    @Override
    public String id() {
        return ID;
    }

    @Override
    public Set<Class<? extends SQLObject>> nodeTypes() {
        return new java.util.LinkedHashSet<Class<? extends SQLObject>>(
                Arrays.<Class<? extends SQLObject>>asList(
                        SQLSelectStatement.class, SQLInsertStatement.class,
                        SQLUpdateStatement.class, SQLDeleteStatement.class));
    }

    @Override
    public List<Violation> check(SQLStatement root, DbType dbType, RuleConfig cfg) {
        final List<Violation> violations = new ArrayList<Violation>();
        RuleSupport.walkStatement(root, new RuleSupport.Walker() {
            @Override
            void onExpr(com.alibaba.druid.sql.ast.SQLExpr e) {
                if (!(e instanceof SQLBinaryOpExpr)) {
                    return;
                }
                SQLBinaryOpExpr b = (SQLBinaryOpExpr) e;
                if (!isLikeOperator(b.getOperator())) {
                    return;
                }
                // ? 占位符开头不判；非字面量（表达式拼接）不判
                if (!(b.getRight() instanceof SQLTextLiteralExpr)) {
                    return;
                }
                String text = ((SQLTextLiteralExpr) b.getRight()).getText();
                if (text != null && !text.isEmpty()
                        && (text.charAt(0) == '%' || text.charAt(0) == '_')) {
                    violations.add(Violation.builder()
                            .ruleId(ID)
                            .level(cfg.getLevel())
                            .dbType(dbType)
                            .violationDesc("LIKE 模式串以前置通配符 '" + text.charAt(0) + "' 开头，无法命中索引")
                            .build());
                }
            }
        });
        return violations;
    }

    private static boolean isLikeOperator(SQLBinaryOperator op) {
        return op == SQLBinaryOperator.Like
                || op == SQLBinaryOperator.NotLike
                || op == SQLBinaryOperator.ILike
                || op == SQLBinaryOperator.NotILike;
    }
}
