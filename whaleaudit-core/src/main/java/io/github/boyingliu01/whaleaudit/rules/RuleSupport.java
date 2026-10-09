package io.github.boyingliu01.whaleaudit.rules;

import com.alibaba.druid.sql.ast.SQLExpr;
import com.alibaba.druid.sql.ast.SQLObject;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.ast.expr.SQLAnyExpr;
import com.alibaba.druid.sql.ast.expr.SQLAllExpr;
import com.alibaba.druid.sql.ast.expr.SQLBetweenExpr;
import com.alibaba.druid.sql.ast.expr.SQLBinaryOpExpr;
import com.alibaba.druid.sql.ast.expr.SQLBinaryOpExprGroup;
import com.alibaba.druid.sql.ast.expr.SQLCastExpr;
import com.alibaba.druid.sql.ast.expr.SQLCaseExpr;
import com.alibaba.druid.sql.ast.expr.SQLExistsExpr;
import com.alibaba.druid.sql.ast.expr.SQLInListExpr;
import com.alibaba.druid.sql.ast.expr.SQLInSubQueryExpr;
import com.alibaba.druid.sql.ast.expr.SQLMethodInvokeExpr;
import com.alibaba.druid.sql.ast.expr.SQLNotExpr;
import com.alibaba.druid.sql.ast.expr.SQLQueryExpr;
import com.alibaba.druid.sql.ast.expr.SQLSomeExpr;
import com.alibaba.druid.sql.ast.expr.SQLUnaryExpr;
import com.alibaba.druid.sql.ast.statement.SQLDeleteStatement;
import com.alibaba.druid.sql.ast.statement.SQLExprTableSource;
import com.alibaba.druid.sql.ast.statement.SQLInsertStatement;
import com.alibaba.druid.sql.ast.statement.SQLJoinTableSource;
import com.alibaba.druid.sql.ast.statement.SQLSelect;
import com.alibaba.druid.sql.ast.statement.SQLSelectGroupByClause;
import com.alibaba.druid.sql.ast.statement.SQLSelectQuery;
import com.alibaba.druid.sql.ast.statement.SQLSelectQueryBlock;
import com.alibaba.druid.sql.ast.statement.SQLSelectStatement;
import com.alibaba.druid.sql.ast.statement.SQLSubqueryTableSource;
import com.alibaba.druid.sql.ast.statement.SQLTableSource;
import com.alibaba.druid.sql.ast.statement.SQLUnionQuery;
import com.alibaba.druid.sql.ast.statement.SQLUnionQueryTableSource;
import com.alibaba.druid.sql.ast.statement.SQLUpdateStatement;

import java.util.List;

/**
 * 规则包内共享的 AST 遍历辅助（同包访问，不构成规则间依赖）。
 *
 * <p>采用 instanceof 白名单式手工遍历而非 SQLASTVisitor：Druid 1.2.25 中
 * Oracle 方言节点（如 OracleSelectQueryBlock）的 accept0 会把 visitor 强转为
 * OracleASTVisitor，通用 visitor 会抛 ClassCastException；手工遍历对方言安全，
 * 且未识别的容器节点不下降（宁可漏判走观测，不可误判）。</p>
 */
final class RuleSupport {

    private RuleSupport() {
    }

    /**
     * 遍历一条语句：SELECT 的 query、INSERT-SELECT 的查询体、UPDATE/DELETE 的
     * 目标表与 WHERE。SELECT 列表表达式不进入 onExpr（WH002 自行扫描 select items）。
     */
    static void walkStatement(SQLStatement root, Walker w) {
        if (root instanceof SQLSelectStatement) {
            walkQuery(((SQLSelectStatement) root).getSelect(), w);
        } else if (root instanceof SQLInsertStatement) {
            walkQuery(((SQLInsertStatement) root).getQuery(), w);
        } else if (root instanceof SQLUpdateStatement) {
            SQLUpdateStatement u = (SQLUpdateStatement) root;
            walkTableSource(u.getTableSource(), w);
            walkExpr(u.getWhere(), w, Walker.ExprContext.WHERE);
        } else if (root instanceof SQLDeleteStatement) {
            SQLDeleteStatement d = (SQLDeleteStatement) root;
            walkTableSource(d.getTableSource(), w);
            walkExpr(d.getWhere(), w, Walker.ExprContext.WHERE);
        } else {
            // 未识别的语句根（DDL/方言语句等）：规则不下钻，计入覆盖审计（G4）
            RuleAuditHook.notifyUnknownNode(root.getClass());
        }
    }

    static void walkQuery(SQLSelect select, Walker w) {
        if (select == null) {
            return;
        }
        walkQueryNode(select.getQuery(), w);
    }

    static void walkQueryNode(SQLSelectQuery q, Walker w) {
        if (q == null) {
            return;
        }
        if (q instanceof SQLSelectQueryBlock) {
            SQLSelectQueryBlock b = (SQLSelectQueryBlock) q;
            w.onQueryBlock(b);
            walkTableSource(b.getFrom(), w);
            walkExpr(b.getWhere(), w, Walker.ExprContext.WHERE);
            SQLSelectGroupByClause groupBy = b.getGroupBy();
            if (groupBy != null) {
                walkExpr(groupBy.getHaving(), w, Walker.ExprContext.HAVING);
            }
        } else if (q instanceof SQLUnionQuery) {
            SQLUnionQuery u = (SQLUnionQuery) q;
            walkQueryNode(u.getLeft(), w);
            walkQueryNode(u.getRight(), w);
        } else {
            // 未识别的查询节点：不下降，计入覆盖审计（G4）
            RuleAuditHook.notifyUnknownNode(q.getClass());
        }
    }

    static void walkTableSource(SQLTableSource ts, Walker w) {
        if (ts == null) {
            return;
        }
        w.onTableSource(ts);
        if (ts instanceof SQLJoinTableSource) {
            SQLJoinTableSource j = (SQLJoinTableSource) ts;
            walkTableSource(j.getLeft(), w);
            walkTableSource(j.getRight(), w);
            walkExpr(j.getCondition(), w, Walker.ExprContext.ON);
        } else if (ts instanceof SQLSubqueryTableSource) {
            walkQuery(((SQLSubqueryTableSource) ts).getSelect(), w);
        } else if (ts instanceof SQLUnionQueryTableSource) {
            walkQueryNode(((SQLUnionQueryTableSource) ts).getUnion(), w);
        } else {
            // 未识别的表源：不下降，计入覆盖审计（G4）
            RuleAuditHook.notifyUnknownNode(ts.getClass());
        }
    }

    /**
     * 深度遍历表达式树（含子查询），对方言节点（OracleOuterExpr/OracleSysdateExpr/
     * PGTypeCastExpr 等）按叶子处理——它们不持有需要下降的子结构（或其子结构是列引用）。
     * 默认上下文为 OTHER；WHERE/HAVING/ON 入口由遍历骨架显式指定并向下传递（F4）。
     */
    static void walkExpr(SQLExpr e, Walker w) {
        walkExpr(e, w, Walker.ExprContext.OTHER);
    }

    private static void walkExpr(SQLExpr e, Walker w, Walker.ExprContext ctx) {
        if (e == null) {
            return;
        }
        Walker.ExprContext prev = w.exprContext;
        w.exprContext = ctx;
        try {
            w.onExpr(e);
            walkExprChildren(e, w, ctx);
        } finally {
            w.exprContext = prev;
        }
    }

    /** 按节点类型下钻（第 1 段）：二元/一元/IN 系；未命中交给子查询承载节点段 */
    private static void walkExprChildren(SQLExpr e, Walker w, Walker.ExprContext ctx) {
        if (e instanceof SQLBinaryOpExpr) {
            // SQLBinaryOpExprGroup 与 SQLBinaryOpExpr 均直接继承 SQLExprImpl（兄弟节点，分支互斥）；
            // 顺序不敏感，沿用原实现排列以免语义漂移
            SQLBinaryOpExpr b = (SQLBinaryOpExpr) e;
            walkExpr(b.getLeft(), w, ctx);
            walkExpr(b.getRight(), w, ctx);
            return;
        }
        if (e instanceof SQLBinaryOpExprGroup) {
            for (SQLExpr item : ((SQLBinaryOpExprGroup) e).getItems()) {
                walkExpr(item, w, ctx);
            }
            return;
        }
        if (e instanceof SQLUnaryExpr) {
            walkExpr(((SQLUnaryExpr) e).getExpr(), w, ctx);
            return;
        }
        if (e instanceof SQLNotExpr) {
            walkExpr(((SQLNotExpr) e).getExpr(), w, ctx);
            return;
        }
        if (e instanceof SQLInSubQueryExpr) {
            SQLInSubQueryExpr in = (SQLInSubQueryExpr) e;
            walkExpr(in.getExpr(), w, ctx);
            walkQuery(in.getSubQuery(), w);
            return;
        }
        if (e instanceof SQLInListExpr) {
            SQLInListExpr in = (SQLInListExpr) e;
            walkExpr(in.getExpr(), w, ctx);
            for (SQLExpr t : in.getTargetList()) {
                walkExpr(t, w, ctx);
            }
            return;
        }
        walkSubQueryBearingExpr(e, w, ctx);
    }

    /** 按节点类型下钻（第 2 段）：EXISTS/ANY/ALL/SOME/标量子查询/函数调用 */
    private static void walkSubQueryBearingExpr(SQLExpr e, Walker w, Walker.ExprContext ctx) {
        if (e instanceof SQLExistsExpr) {
            walkQuery(((SQLExistsExpr) e).getSubQuery(), w);
            return;
        }
        if (e instanceof SQLAnyExpr) {
            walkQuery(((SQLAnyExpr) e).getSubQuery(), w);
            return;
        }
        if (e instanceof SQLAllExpr) {
            walkQuery(((SQLAllExpr) e).getSubQuery(), w);
            return;
        }
        if (e instanceof SQLSomeExpr) {
            walkQuery(((SQLSomeExpr) e).getSubQuery(), w);
            return;
        }
        if (e instanceof SQLQueryExpr) {
            walkQuery(((SQLQueryExpr) e).getSubQuery(), w);
            return;
        }
        if (e instanceof SQLMethodInvokeExpr) {
            SQLMethodInvokeExpr m = (SQLMethodInvokeExpr) e;
            walkExpr(m.getOwner(), w, ctx);
            for (SQLExpr p : m.getArguments()) {
                walkExpr(p, w, ctx);
            }
            return;
        }
        walkTailExpr(e, w, ctx);
    }

    /** 按节点类型下钻（第 3 段）：CASE/BETWEEN/CAST；其余未知容器节点计入覆盖审计（G4） */
    private static void walkTailExpr(SQLExpr e, Walker w, Walker.ExprContext ctx) {
        if (e instanceof SQLCaseExpr) {
            SQLCaseExpr c = (SQLCaseExpr) e;
            walkExpr(c.getValueExpr(), w, ctx);
            for (SQLCaseExpr.Item item : c.getItems()) {
                walkExpr(item.getConditionExpr(), w, ctx);
                walkExpr(item.getValueExpr(), w, ctx);
            }
            walkExpr(c.getElseExpr(), w, ctx);
            return;
        }
        if (e instanceof SQLBetweenExpr) {
            SQLBetweenExpr b = (SQLBetweenExpr) e;
            walkExpr(b.getTestExpr(), w, ctx);
            walkExpr(b.getBeginExpr(), w, ctx);
            walkExpr(b.getEndExpr(), w, ctx);
            return;
        }
        if (e instanceof SQLCastExpr) {
            walkExpr(((SQLCastExpr) e).getExpr(), w, ctx);
            return;
        }
        if (!isKnownLeaf(e)) {
            // 未识别的容器节点：不下降（宁可漏判走观测），计入覆盖审计（G4）。
            // 已知叶子（字面量/列引用/占位符等）本就无需下钻，不计。
            RuleAuditHook.notifyUnknownNode(e.getClass());
        }
    }

    /** walkExpr 已知叶子白名单：这些类型本就按叶子处理，不算未知节点 */
    private static boolean isKnownLeaf(SQLExpr e) {
        return e instanceof com.alibaba.druid.sql.ast.expr.SQLLiteralExpr
                || e instanceof com.alibaba.druid.sql.ast.expr.SQLIdentifierExpr
                || e instanceof com.alibaba.druid.sql.ast.expr.SQLPropertyExpr
                || e instanceof com.alibaba.druid.sql.ast.expr.SQLVariantRefExpr
                || e instanceof com.alibaba.druid.sql.ast.expr.SQLAllColumnExpr
                || e instanceof com.alibaba.druid.sql.ast.expr.SQLDefaultExpr
                || e instanceof com.alibaba.druid.sql.ast.expr.SQLBooleanExpr
                || e instanceof com.alibaba.druid.sql.dialect.oracle.ast.expr.OracleOuterExpr;
    }

    /** 递归收集目标表名（UPDATE/DELETE 白名单判定用）；子查询内的表不收集 */
    static void collectTableNames(SQLTableSource ts, List<String> out) {
        if (ts == null) {
            return;
        }
        if (ts instanceof SQLExprTableSource) {
            String name = ((SQLExprTableSource) ts).getTableName();
            if (name != null && !name.isEmpty()) {
                out.add(name);
            }
        } else if (ts instanceof SQLJoinTableSource) {
            SQLJoinTableSource j = (SQLJoinTableSource) ts;
            collectTableNames(j.getLeft(), out);
            collectTableNames(j.getRight(), out);
        }
    }

    /** 便捷重载：walk SQLObject null 安全（walkExpr/walkQueryNode 对 null 均安全，此处仅为可读性） */
    static void walkObject(SQLObject o, Walker w) {
        if (o == null) {
            return;
        }
        if (o instanceof SQLStatement) {
            walkStatement((SQLStatement) o, w);
        } else if (o instanceof SQLSelectQuery) {
            walkQueryNode((SQLSelectQuery) o, w);
        } else if (o instanceof SQLExpr) {
            walkExpr((SQLExpr) o, w);
        } else {
            // 未识别的节点类型：计入覆盖审计（G4）
            RuleAuditHook.notifyUnknownNode(o.getClass());
        }
    }

    /** SQLLimit 是否为字面量整数 */
    static Long literalValue(SQLExpr e) {
        if (e instanceof com.alibaba.druid.sql.ast.expr.SQLIntegerExpr) {
            return ((com.alibaba.druid.sql.ast.expr.SQLIntegerExpr) e).getNumber().longValue();
        }
        return null;
    }

    /** 遍历回调：默认全部空实现，规则按需覆写 */
    static class Walker {

        /** 当前表达式上下文：walkExpr 进入回调前设置、退出后恢复 */
        private ExprContext exprContext = ExprContext.OTHER;

        final ExprContext currentExprContext() {
            return exprContext;
        }

        void onQueryBlock(SQLSelectQueryBlock block) {
            // no-op：默认空实现，规则按需覆写
        }

        void onTableSource(SQLTableSource ts) {
            // no-op：默认空实现，规则按需覆写
        }

        void onExpr(SQLExpr e) {
            // no-op：默认空实现，规则按需覆写
        }

        /**
         * 表达式上下文（F4）：标识当前遍历表达式所处的子句位置，
         * 供规则收紧判定边界（如 WH006 只判 WHERE 上下文）。
         */
        enum ExprContext {
            WHERE, HAVING, ON, OTHER
        }
    }
}
