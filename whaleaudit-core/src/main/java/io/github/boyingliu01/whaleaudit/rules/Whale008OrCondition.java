package io.github.boyingliu01.whaleaudit.rules;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.ast.SQLExpr;
import com.alibaba.druid.sql.ast.SQLObject;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.ast.expr.SQLBinaryOpExpr;
import com.alibaba.druid.sql.ast.expr.SQLBinaryOpExprGroup;
import com.alibaba.druid.sql.ast.expr.SQLBinaryOperator;
import io.github.boyingliu01.whaleaudit.api.RuleConfig;
import io.github.boyingliu01.whaleaudit.api.WhaleRule;
import io.github.boyingliu01.whaleaudit.api.Violation;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * WH008 OR 连接条件。
 *
 * <p>判定口径（设计 §4）：WHERE 中出现 {@code OR}（{@link SQLBinaryOperator#BooleanOr}，
 * 含 {@link SQLBinaryOpExprGroup} 的 OR 组）判违规。<b>默认 off</b>（enabled 由
 * RuleConfigLoader 默认级别表控制：WH008 默认 ViolationLevel.OFF），配置键
 * {@code whale.audit.rule.WH008.level} + {@code whale.audit.rule.WH008.enabled}
 * 显式启用（治理团队确认后）。规则启用与否的调度在配置层/Filter 层（批次 C），
 * 本类只做纯判定。</p>
 */
public class Whale008OrCondition implements WhaleRule {

    public static final String ID = "WH008";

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
                if (e instanceof SQLBinaryOpExpr
                        && ((SQLBinaryOpExpr) e).getOperator() == SQLBinaryOperator.BooleanOr) {
                    violations.add(RuleSupport.violation(ID, cfg, dbType, "WHERE 条件使用 OR 连接，可能无法命中索引"));
                } else if (e instanceof SQLBinaryOpExprGroup
                        && ((SQLBinaryOpExprGroup) e).getOperator() == SQLBinaryOperator.BooleanOr) {
                    violations.add(RuleSupport.violation(ID, cfg, dbType, "WHERE 条件使用 OR 组连接，可能无法命中索引"));
                }
            }
        });
        return violations;
    }
}
