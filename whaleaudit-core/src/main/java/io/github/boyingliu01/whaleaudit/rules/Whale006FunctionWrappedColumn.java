package io.github.boyingliu01.whaleaudit.rules;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.ast.SQLExpr;
import com.alibaba.druid.sql.ast.SQLObject;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.ast.expr.SQLAggregateExpr;
import com.alibaba.druid.sql.ast.expr.SQLIdentifierExpr;
import com.alibaba.druid.sql.ast.expr.SQLMethodInvokeExpr;
import com.alibaba.druid.sql.ast.expr.SQLPropertyExpr;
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
 * WH006 函数包裹 WHERE 列。
 *
 * <p>判定口径（设计 §4）：WHERE 条件中函数调用（含聚合，{@link SQLMethodInvokeExpr}
 * 及其子类 {@link SQLAggregateExpr}）的<b>直接参数</b>为列引用
 * （{@link SQLIdentifierExpr}/{@link SQLPropertyExpr}）时判违规——函数包裹导致列上
 * 索引失效。嵌套函数只报最内层直接包裹者一处。仅判定 WHERE 上下文（F4）：
 * HAVING（如 {@code HAVING COUNT(id) > 1}）与 JOIN ON（如 {@code ON UPPER(u.b) = ?}）
 * 中的聚合/函数不参与索引选择，不判。UPDATE/DELETE 的 WHERE 同属 WHERE 上下文仍判。</p>
 *
 * <p>豁免与边界：无参函数（{@code NOW()} / Oracle {@code SYSDATE}→OracleSysdateExpr）
 * 不含列参数不判；Oracle {@code (+)} 外连接（OracleOuterExpr 包裹，非函数）不判；
 * CAST / PG {@code ::} 强转（形态为 cast 非函数调用）不判——隐式/显式类型转换问题
 * 延后（DR-003），本规则不越界。</p>
 */
public class Whale006FunctionWrappedColumn implements WhaleRule {

    public static final String ID = "WH006";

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
                // F4：仅 WHERE 上下文判定——HAVING/JOIN ON 中的聚合与函数不参与索引选择
                if (currentExprContext() != RuleSupport.Walker.ExprContext.WHERE) {
                    return;
                }
                if (!(e instanceof SQLMethodInvokeExpr)) {
                    // CAST / PGTypeCastExpr / OracleOuterExpr 等均非函数调用，不判
                    return;
                }
                SQLMethodInvokeExpr m = (SQLMethodInvokeExpr) e;
                for (SQLExpr arg : m.getArguments()) {
                    if (arg instanceof SQLIdentifierExpr || arg instanceof SQLPropertyExpr) {
                        violations.add(Violation.builder()
                                .ruleId(ID)
                                .level(cfg.getLevel())
                                .dbType(dbType)
                                .violationDesc("WHERE 条件中列被函数 " + m.getMethodName() + "() 包裹，索引失效")
                                .build());
                        return; // 每个函数调用只报一次
                    }
                }
            }
        });
        return violations;
    }
}
