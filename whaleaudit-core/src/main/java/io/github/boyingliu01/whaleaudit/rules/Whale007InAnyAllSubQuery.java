package io.github.boyingliu01.whaleaudit.rules;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.ast.SQLExpr;
import com.alibaba.druid.sql.ast.SQLObject;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.ast.expr.SQLAllExpr;
import com.alibaba.druid.sql.ast.expr.SQLAnyExpr;
import com.alibaba.druid.sql.ast.expr.SQLBinaryOpExpr;
import com.alibaba.druid.sql.ast.expr.SQLInSubQueryExpr;
import com.alibaba.druid.sql.ast.expr.SQLSomeExpr;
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
 * WH007 IN/ANY/ALL 子查询。
 *
 * <p>判定口径（设计 §4）：WHERE 中 {@code expr IN (SELECT ...)}（含 NOT IN，
 * {@link SQLInSubQueryExpr}）与 PG 形态 {@code expr = ANY(SELECT ...)}/{@code expr &lt;&gt; ALL(SELECT ...)}
 * （{@link SQLAnyExpr}/{@link SQLAllExpr}，亦覆盖 SOME）判违规——关联子查询可能逐行执行。
 * {@code EXISTS / NOT EXISTS}（SQLExistsExpr）排除不判；{@code = ANY(数组字面量)}
 * 在 Druid 中解析为普通函数调用（非子查询）自然不判；{@code IN (1,2,3)} 值列表
 * （SQLInListExpr）不判。</p>
 */
public class Whale007InAnyAllSubQuery implements WhaleRule {

    public static final String ID = "WH007";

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
            void onExpr(SQLExpr e) {
                if (e instanceof SQLInSubQueryExpr) {
                    addInSubQueryViolation(violations, (SQLInSubQueryExpr) e, cfg, dbType);
                } else if (e instanceof SQLBinaryOpExpr) {
                    addAnyAllSomeViolation(violations, (SQLBinaryOpExpr) e, cfg, dbType);
                }
                // EXISTS / NOT EXISTS（SQLExistsExpr）排除不判
            }
        });
        return violations;
    }

    /** IN 子查询（含 NOT IN）：仅当子查询非空时记违规 */
    private static void addInSubQueryViolation(List<Violation> out, SQLInSubQueryExpr in, RuleConfig cfg, DbType dbType) {
        if (in.getSubQuery() == null) {
            return;
        }
        out.add(Violation.builder()
                .ruleId(ID)
                .level(cfg.getLevel())
                .dbType(dbType)
                .violationDesc(in.isNot() ? "NOT IN 子查询" : "IN 子查询")
                .build());
    }

    /** PG 形态 {@code = ANY / <> ALL / SOME(子查询)}：右操作数为子查询承载节点即记违规 */
    private static void addAnyAllSomeViolation(List<Violation> out, SQLBinaryOpExpr e, RuleConfig cfg, DbType dbType) {
        SQLExpr right = e.getRight();
        if (right instanceof SQLAnyExpr && ((SQLAnyExpr) right).getSubQuery() != null) {
            out.add(Violation.builder()
                    .ruleId(ID).level(cfg.getLevel()).dbType(dbType)
                    .violationDesc("ANY 子查询").build());
        } else if (right instanceof SQLAllExpr && ((SQLAllExpr) right).getSubQuery() != null) {
            out.add(Violation.builder()
                    .ruleId(ID).level(cfg.getLevel()).dbType(dbType)
                    .violationDesc("ALL 子查询").build());
        } else if (right instanceof SQLSomeExpr && ((SQLSomeExpr) right).getSubQuery() != null) {
            out.add(Violation.builder()
                    .ruleId(ID).level(cfg.getLevel()).dbType(dbType)
                    .violationDesc("SOME 子查询").build());
        }
    }
}
