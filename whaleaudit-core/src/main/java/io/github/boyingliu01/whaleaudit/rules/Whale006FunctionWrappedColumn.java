package io.github.boyingliu01.whaleaudit.rules;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.ast.SQLExpr;
import com.alibaba.druid.sql.ast.SQLObject;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.ast.expr.SQLAggregateExpr;
import com.alibaba.druid.sql.ast.expr.SQLIdentifierExpr;
import com.alibaba.druid.sql.ast.expr.SQLMethodInvokeExpr;
import com.alibaba.druid.sql.ast.expr.SQLPropertyExpr;
import io.github.boyingliu01.whaleaudit.api.RuleConfig;
import io.github.boyingliu01.whaleaudit.api.WhaleRule;
import io.github.boyingliu01.whaleaudit.api.Violation;

import java.util.ArrayList;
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
        return RuleSupport.allDmlStatementTypes();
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
                if (hasColumnArgument(m)) {
                    violations.add(RuleSupport.violation(ID, cfg, dbType,
                            "WHERE 条件中列被函数 " + m.getMethodName() + "() 包裹，索引失效"));
                }
            }
        });
        return violations;
    }

    /**
     * 函数调用的参数中是否含裸列引用。
     *
     * <p>从 {@code onExpr} 内联循环中抽出（消除 clean-code.deep-nesting 告警，
     * 嵌套层级由 5 降至 4）。语义要点：<b>任一</b>参数是列即视为包裹，
     * 上层只在命中时上报一次（原 {@code return} 的"每个函数调用只报一次"语义不变）。</p>
     *
     * @param m 函数调用表达式
     * @return 参数中存在 {@link SQLIdentifierExpr} 或 {@link SQLPropertyExpr} 时返回 {@code true}
     */
    private static boolean hasColumnArgument(SQLMethodInvokeExpr m) {
        for (SQLExpr arg : m.getArguments()) {
            if (arg instanceof SQLIdentifierExpr || arg instanceof SQLPropertyExpr) {
                return true;
            }
        }
        return false;
    }
}
