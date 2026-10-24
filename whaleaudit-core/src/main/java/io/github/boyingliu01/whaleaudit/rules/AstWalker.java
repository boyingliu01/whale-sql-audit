package io.github.boyingliu01.whaleaudit.rules;

import com.alibaba.druid.sql.ast.SQLExpr;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.ast.expr.SQLAllExpr;
import com.alibaba.druid.sql.ast.expr.SQLAnyExpr;
import com.alibaba.druid.sql.ast.expr.SQLBetweenExpr;
import com.alibaba.druid.sql.ast.expr.SQLBinaryOpExpr;
import com.alibaba.druid.sql.ast.expr.SQLBinaryOpExprGroup;
import com.alibaba.druid.sql.ast.expr.SQLCaseExpr;
import com.alibaba.druid.sql.ast.expr.SQLCastExpr;
import com.alibaba.druid.sql.ast.expr.SQLExistsExpr;
import com.alibaba.druid.sql.ast.expr.SQLInListExpr;
import com.alibaba.druid.sql.ast.expr.SQLInSubQueryExpr;
import com.alibaba.druid.sql.ast.expr.SQLIntervalExpr;
import com.alibaba.druid.sql.ast.expr.SQLMethodInvokeExpr;
import com.alibaba.druid.sql.ast.expr.SQLNotExpr;
import com.alibaba.druid.sql.ast.expr.SQLQueryExpr;
import com.alibaba.druid.sql.ast.expr.SQLSomeExpr;
import com.alibaba.druid.sql.ast.expr.SQLUnaryExpr;
import com.alibaba.druid.sql.ast.statement.SQLDeleteStatement;
import com.alibaba.druid.sql.ast.statement.SQLExprTableSource;
import com.alibaba.druid.sql.ast.statement.SQLInsertStatement;
import com.alibaba.druid.sql.ast.statement.SQLJoinTableSource;
import com.alibaba.druid.sql.ast.statement.SQLMergeStatement;
import com.alibaba.druid.sql.ast.statement.SQLSelectGroupByClause;
import com.alibaba.druid.sql.ast.statement.SQLSelectQuery;
import com.alibaba.druid.sql.ast.statement.SQLSelectQueryBlock;
import com.alibaba.druid.sql.ast.statement.SQLSelectStatement;
import com.alibaba.druid.sql.ast.statement.SQLSubqueryTableSource;
import com.alibaba.druid.sql.ast.statement.SQLTableSource;
import com.alibaba.druid.sql.ast.statement.SQLUnionQuery;
import com.alibaba.druid.sql.ast.statement.SQLUnionQueryTableSource;
import com.alibaba.druid.sql.ast.statement.SQLUpdateSetItem;
import com.alibaba.druid.sql.ast.statement.SQLUpdateStatement;

import io.github.boyingliu01.whaleaudit.rules.RuleSupport.Walker;

/**
 * 规则包的 AST 遍历骨架：注册表声明 + 分发循环 + 每个锚点类型的处置动作。
 *
 * <h3>一、为什么从 {@link RuleSupport} 拆出来</h3>
 * <p>{@code RuleSupport} 原来同时承担三件事：① 构建 {@code Violation} 的便捷方法；
 * ② DML 节点类型集合等常量；③ 整整 20 个注册条目加 20 个 {@code handleXxx} 处置动作。
 * ③ 与 ①② 的变化理由完全不同：①② 跟着「违规对象长什么样」变，
 * ③ 跟着「Druid AST 有哪些节点、怎么下钻」变。把它们放在同一个类里，
 * 每次 Druid 升级新增节点时都要动那个同时也装着规则公共 API 的文件，
 * 于是「加一个节点」这种纯遍历改动，看起来像「改规则契约」。</p>
 *
 * <h3>二、注册表为什么必须是静态 final 字段</h3>
 * <p>{@link DispatchRegistry} 是不可变分发表，构建一次即固定。若改成每次遍历新建，
 * 每条 SQL 都要重建 20 个条目；更重要的是
 * {@code DispatchRegistryInvariantTest} / {@code RuleSupportDispatchStructureTest}
 * 直接读这些字段校验「一锚点一声明块、一条目一行」的结构契约 ——
 * 它们是<b>静态可读</b>的契约载体，不能藏在方法里。</p>
 *
 * <h3>三、为什么手写遍历而不是 SQLASTVisitor</h3>
 * <p>Druid 1.2.25 中 Oracle 方言节点（如 {@code OracleSelectQueryBlock}）的
 * {@code accept0} 会把 visitor 强转为 {@code OracleASTVisitor}，通用 visitor 会抛
 * {@code ClassCastException}；手工遍历对方言安全，且未识别的容器节点<b>不下降</b>
 * （宁可漏判走观测计数，不可误判）。注册表条目按锚定类型 {@code isInstance} 匹配，
 * 方言子类命中父类型处置。</p>
 */
final class AstWalker {

    private AstWalker() {
    }

    // ==================== 注册表声明（C7 契约：一锚点一声明块，一条目一行） ====================

    /** 语句根分发（注册序镜像原 walkStatement instanceof 分支序，C4a） */
    static final DispatchRegistry<SQLStatement> STATEMENT_DISPATCH = DispatchRegistry.of(
            entry(SQLSelectStatement.class, null, (root, w, ctx) -> RuleSupport.walkQuery(((SQLSelectStatement) root).getSelect(), w)),
            entry(SQLInsertStatement.class, null, (root, w, ctx) -> RuleSupport.walkQuery(((SQLInsertStatement) root).getQuery(), w)),
            entry(SQLUpdateStatement.class, null, AstWalker::handleUpdateStatement),
            entry(SQLDeleteStatement.class, null, AstWalker::handleDeleteStatement),
            entry(SQLMergeStatement.class, null, AstWalker::handleMergeStatement));

    /** 查询节点分发（镜像原 walkQueryNode 分支序） */
    static final DispatchRegistry<SQLSelectQuery> QUERY_DISPATCH = DispatchRegistry.of(
            entry(SQLSelectQueryBlock.class, null, AstWalker::handleSelectQueryBlock),
            entry(SQLUnionQuery.class, null, AstWalker::handleUnionQuery));

    /** 表源分发（镜像原 walkTableSource 分支序；第 4 条为 C5 谓词型复合条目——已知叶表源） */
    static final DispatchRegistry<SQLTableSource> TABLE_SOURCE_DISPATCH = DispatchRegistry.of(
            entry(SQLJoinTableSource.class, null, AstWalker::handleJoinTableSource),
            entry(SQLSubqueryTableSource.class, null, (ts, w, ctx) -> RuleSupport.walkQuery(((SQLSubqueryTableSource) ts).getSelect(), w)),
            entry(SQLUnionQueryTableSource.class, null, (ts, w, ctx) -> RuleSupport.walkQueryNode(((SQLUnionQueryTableSource) ts).getUnion(), w)),
            entry(SQLExprTableSource.class, AstWalker::isKnownLeafTableSource, AstWalker::handleKnownLeafTableSource));

    /**
     * 表达式容器分发（expr 三段合一：段1→段2→段3 的注册序镜像原
     * walkExprChildren→walkSubQueryBearingExpr→walkTailExpr 分支序，C4a）。
     */
    static final DispatchRegistry<SQLExpr> EXPR_DISPATCH = DispatchRegistry.of(
            // expr 段1：二元/一元/IN 系
            entry(SQLBinaryOpExpr.class, null, AstWalker::handleBinaryOpExpr),
            entry(SQLBinaryOpExprGroup.class, null, AstWalker::handleBinaryOpExprGroup),
            entry(SQLUnaryExpr.class, null, AstWalker::handleUnaryExpr),
            entry(SQLNotExpr.class, null, AstWalker::handleNotExpr),
            entry(SQLInSubQueryExpr.class, null, AstWalker::handleInSubQueryExpr),
            entry(SQLInListExpr.class, null, AstWalker::handleInListExpr),
            // expr 段2：EXISTS/ANY/ALL/SOME/标量子查询/函数调用
            entry(SQLExistsExpr.class, null, AstWalker::handleExistsExpr),
            entry(SQLAnyExpr.class, null, AstWalker::handleAnyExpr),
            entry(SQLAllExpr.class, null, AstWalker::handleAllExpr),
            entry(SQLSomeExpr.class, null, AstWalker::handleSomeExpr),
            entry(SQLQueryExpr.class, null, AstWalker::handleQueryExpr),
            entry(SQLMethodInvokeExpr.class, null, AstWalker::handleMethodInvokeExpr),
            // expr 段3：CASE/BETWEEN/CAST/INTERVAL
            entry(SQLCaseExpr.class, null, AstWalker::handleCaseExpr),
            entry(SQLBetweenExpr.class, null, AstWalker::handleBetweenExpr),
            entry(SQLCastExpr.class, null, (e, w, ctx) -> RuleSupport.walkExpr(((SQLCastExpr) e).getExpr(), w, ctx)),
            entry(SQLIntervalExpr.class, null, AstWalker::handleIntervalExpr));

    /**
     * 条目工厂：使声明块每个 entry(...) 物理单行（C7），N 由调用处目标类型推断。
     *
     * <p>必须出现在上面的声明块之前（Java 静态方法无前向引用限制）。</p>
     */
    private static <N> DispatchRegistry.Entry<N> entry(Class<? extends N> anchor, // NOPMD UnusedPrivateMethod 方法引用注册 // NOPMD UnusedFormalParameter 签名对齐接口
            java.util.function.Predicate<N> guard, DispatchRegistry.Handler<N> handler) {
        return new DispatchRegistry.Entry<N>(anchor, guard, handler);
    }

    // ==================== 表源已知叶子判定（谓词条目 guard，C5） ====================

    /**
     * 表源路径的已知叶子判定（谓词条目 guard，C5）：与 {@link SQLExprTableSource#getTableName()}
     * 的非空域精确一致（Druid 1.2.25 仅 SQLIdentifierExpr/SQLPropertyExpr 返回非 null 表名）。
     * 刻意不放宽到 SQLName：其余实现 getTableName() 返回 null，会复活
     * "骨架认为已知、规则拿不到表名"的口径分裂。复杂 expr 形态（表值函数等）仍计 unknown。
     * 注：体内 {@code ts instanceof SQLExprTableSource} 与条目 anchor 语义重叠——
     * 保留为谓词自洽性防御（本方法可独立于注册表复用），非死代码，勿删。
     */
    private static boolean isKnownLeafTableSource(SQLTableSource ts) { // NOPMD UnusedPrivateMethod 方法引用注册 // NOPMD UnusedFormalParameter 签名对齐接口
        if (!(ts instanceof SQLExprTableSource)) {
            return false;
        }
        SQLExpr expr = ((SQLExprTableSource) ts).getExpr();
        return expr instanceof com.alibaba.druid.sql.ast.expr.SQLIdentifierExpr
                || expr instanceof com.alibaba.druid.sql.ast.expr.SQLPropertyExpr;
    }

    // ==================== 注册条目处置动作（具名 handler，anchor 匹配后安全下 cast） ====================

    private static void handleUpdateStatement(SQLStatement root, Walker w, Walker.ExprContext ctx) { // NOPMD UnusedPrivateMethod 方法引用注册 // NOPMD UnusedFormalParameter 签名对齐接口
        SQLUpdateStatement u = (SQLUpdateStatement) root;
        w.onDmlStatement(root);
        RuleSupport.walkTableSource(u.getTableSource(), w);
        RuleSupport.walkExpr(u.getWhere(), w, Walker.ExprContext.WHERE);
    }

    private static void handleDeleteStatement(SQLStatement root, Walker w, Walker.ExprContext ctx) { // NOPMD UnusedPrivateMethod 方法引用注册 // NOPMD UnusedFormalParameter 签名对齐接口
        SQLDeleteStatement d = (SQLDeleteStatement) root;
        w.onDmlStatement(root);
        RuleSupport.walkTableSource(d.getTableSource(), w);
        RuleSupport.walkExpr(d.getWhere(), w, Walker.ExprContext.WHERE);
    }

    /**
     * 遍历 {@code MERGE INTO ... USING ... ON ... WHEN ...} 的各组成部分。
     *
     * <p><b>为什么需要它</b>：MERGE 此前完全不在分发表里，于是
     * {@code MERGE INTO u USING (SELECT * FROM t) s ON (...)} 里的裸 {@code SELECT *}
     * 八条规则全部零命中——只留下一个 unknownNodes 计数，属"规则静默放过"。
     * 补上后 USING 一侧的子查询会被正式遍历，WH002 等规则能看到它。</p>
     *
     * <p><b>为什么不下钻 INTO 目标表</b>：{@code MERGE INTO u} 的 {@code u} 只出现在
     * INTO 位置，不构成投影或过滤条件；把它当普通表源走一遍不会产生额外判定，
     * 反而会让 WH001 之类按"目标表"语义的规则误判。故只走 USING 与 ON。</p>
     *
     * <p><b>为什么不调 {@code onDmlStatement}</b>：MERGE 是"有条件的写入"，
     * 其 ON/WHEN 条件本身就是它的过滤语义，不存在"无 WHERE"的形态；
     * 让 WH001 把它当 UPDATE/DELETE 判定会造成误报。若将来需要针对 MERGE 的
     * 专门规则，应新增独立回调而不是复用 DML 回调。</p>
     *
     * <p><b>WHEN 分支为什么也要走</b>：{@code WHEN MATCHED THEN UPDATE SET u.a = 函数(s.a)}
     * 的赋值表达式里可能藏函数包裹列等形态，WH006 需要看到它。{@code WhenUpdate.getItems()}
     * 是赋值项列表，逐项走表达式即可；{@code WhenDelete} 无表达式（其 {@code getWhere()}
     * 已由基类提供），{@code WhenInsert} 的 values 仅字面量/占位符，无须额外下钻。</p>
     */
    private static void handleMergeStatement(SQLStatement root, Walker w, Walker.ExprContext ctx) { // NOPMD UnusedPrivateMethod 方法引用注册 // NOPMD UnusedFormalParameter 签名对齐接口
        SQLMergeStatement m = (SQLMergeStatement) root;
        RuleSupport.walkTableSource(m.getUsing(), w);
        RuleSupport.walkExpr(m.getOn(), w, Walker.ExprContext.WHERE);
        for (SQLMergeStatement.When when : m.getWhens()) {
            RuleSupport.walkExpr(when.getWhere(), w, Walker.ExprContext.WHERE);
            if (when instanceof SQLMergeStatement.WhenUpdate) {
                for (SQLUpdateSetItem item : ((SQLMergeStatement.WhenUpdate) when).getItems()) {
                    RuleSupport.walkExpr(item.getValue(), w, Walker.ExprContext.OTHER);
                }
            }
        }
    }

    private static void handleSelectQueryBlock(SQLSelectQuery q, Walker w, Walker.ExprContext ctx) { // NOPMD UnusedPrivateMethod 方法引用注册 // NOPMD UnusedFormalParameter 签名对齐接口
        SQLSelectQueryBlock b = (SQLSelectQueryBlock) q;
        w.onQueryBlock(b);
        RuleSupport.walkTableSource(b.getFrom(), w);
        RuleSupport.walkExpr(b.getWhere(), w, Walker.ExprContext.WHERE);
        SQLSelectGroupByClause groupBy = b.getGroupBy();
        if (groupBy != null) {
            RuleSupport.walkExpr(groupBy.getHaving(), w, Walker.ExprContext.HAVING);
        }
    }

    private static void handleUnionQuery(SQLSelectQuery q, Walker w, Walker.ExprContext ctx) { // NOPMD UnusedPrivateMethod 方法引用注册 // NOPMD UnusedFormalParameter 签名对齐接口
        SQLUnionQuery u = (SQLUnionQuery) q;
        RuleSupport.walkQueryNode(u.getLeft(), w);
        RuleSupport.walkQueryNode(u.getRight(), w);
    }

    private static void handleJoinTableSource(SQLTableSource ts, Walker w, Walker.ExprContext ctx) { // NOPMD UnusedPrivateMethod 方法引用注册 // NOPMD UnusedFormalParameter 签名对齐接口
        SQLJoinTableSource j = (SQLJoinTableSource) ts;
        RuleSupport.walkTableSource(j.getLeft(), w);
        RuleSupport.walkTableSource(j.getRight(), w);
        RuleSupport.walkExpr(j.getCondition(), w, Walker.ExprContext.ON);
    }

    private static void handleKnownLeafTableSource(SQLTableSource ts, Walker w, Walker.ExprContext ctx) { // NOPMD UnusedPrivateMethod 方法引用注册 // NOPMD UnusedFormalParameter 签名对齐接口
        // 已知叶表源（FROM t / FROM db.t）：onTableSource 已交给规则，无需下钻，不计 unknown（G4）
    }

    private static void handleBinaryOpExpr(SQLExpr e, Walker w, Walker.ExprContext ctx) { // NOPMD UnusedPrivateMethod 方法引用注册 // NOPMD UnusedFormalParameter 签名对齐接口
        SQLBinaryOpExpr b = (SQLBinaryOpExpr) e;
        RuleSupport.walkExpr(b.getLeft(), w, ctx);
        RuleSupport.walkExpr(b.getRight(), w, ctx);
    }

    private static void handleBinaryOpExprGroup(SQLExpr e, Walker w, Walker.ExprContext ctx) { // NOPMD UnusedPrivateMethod 方法引用注册 // NOPMD UnusedFormalParameter 签名对齐接口
        // SQLBinaryOpExprGroup 与 SQLBinaryOpExpr 均直接继承 SQLExprImpl（兄弟节点，分支互斥）；
        // 注册序沿用原实现排列以免语义漂移
        for (SQLExpr item : ((SQLBinaryOpExprGroup) e).getItems()) {
            RuleSupport.walkExpr(item, w, ctx);
        }
    }

    private static void handleUnaryExpr(SQLExpr e, Walker w, Walker.ExprContext ctx) { // NOPMD UnusedPrivateMethod 方法引用注册 // NOPMD UnusedFormalParameter 签名对齐接口
        RuleSupport.walkExpr(((SQLUnaryExpr) e).getExpr(), w, ctx);
    }

    private static void handleNotExpr(SQLExpr e, Walker w, Walker.ExprContext ctx) { // NOPMD UnusedPrivateMethod 方法引用注册 // NOPMD UnusedFormalParameter 签名对齐接口
        RuleSupport.walkExpr(((SQLNotExpr) e).getExpr(), w, ctx);
    }

    private static void handleInSubQueryExpr(SQLExpr e, Walker w, Walker.ExprContext ctx) { // NOPMD UnusedPrivateMethod 方法引用注册 // NOPMD UnusedFormalParameter 签名对齐接口
        SQLInSubQueryExpr in = (SQLInSubQueryExpr) e;
        RuleSupport.walkExpr(in.getExpr(), w, ctx);
        RuleSupport.walkQuery(in.getSubQuery(), w);
    }

    private static void handleInListExpr(SQLExpr e, Walker w, Walker.ExprContext ctx) { // NOPMD UnusedPrivateMethod 方法引用注册 // NOPMD UnusedFormalParameter 签名对齐接口
        SQLInListExpr in = (SQLInListExpr) e;
        RuleSupport.walkExpr(in.getExpr(), w, ctx);
        for (SQLExpr t : in.getTargetList()) {
            RuleSupport.walkExpr(t, w, ctx);
        }
    }

    private static void handleExistsExpr(SQLExpr e, Walker w, Walker.ExprContext ctx) { // NOPMD UnusedPrivateMethod 方法引用注册 // NOPMD UnusedFormalParameter 签名对齐接口
        RuleSupport.walkQuery(((SQLExistsExpr) e).getSubQuery(), w);
    }

    private static void handleAnyExpr(SQLExpr e, Walker w, Walker.ExprContext ctx) { // NOPMD UnusedPrivateMethod 方法引用注册 // NOPMD UnusedFormalParameter 签名对齐接口
        RuleSupport.walkQuery(((SQLAnyExpr) e).getSubQuery(), w);
    }

    private static void handleAllExpr(SQLExpr e, Walker w, Walker.ExprContext ctx) { // NOPMD UnusedPrivateMethod 方法引用注册 // NOPMD UnusedFormalParameter 签名对齐接口
        RuleSupport.walkQuery(((SQLAllExpr) e).getSubQuery(), w);
    }

    private static void handleSomeExpr(SQLExpr e, Walker w, Walker.ExprContext ctx) { // NOPMD UnusedPrivateMethod 方法引用注册 // NOPMD UnusedFormalParameter 签名对齐接口
        RuleSupport.walkQuery(((SQLSomeExpr) e).getSubQuery(), w);
    }

    private static void handleQueryExpr(SQLExpr e, Walker w, Walker.ExprContext ctx) { // NOPMD UnusedPrivateMethod 方法引用注册 // NOPMD UnusedFormalParameter 签名对齐接口
        RuleSupport.walkQuery(((SQLQueryExpr) e).getSubQuery(), w);
    }

    private static void handleMethodInvokeExpr(SQLExpr e, Walker w, Walker.ExprContext ctx) { // NOPMD UnusedPrivateMethod 方法引用注册 // NOPMD UnusedFormalParameter 签名对齐接口
        SQLMethodInvokeExpr m = (SQLMethodInvokeExpr) e;
        RuleSupport.walkExpr(m.getOwner(), w, ctx);
        for (SQLExpr p : m.getArguments()) {
            RuleSupport.walkExpr(p, w, ctx);
        }
    }

    private static void handleCaseExpr(SQLExpr e, Walker w, Walker.ExprContext ctx) { // NOPMD UnusedPrivateMethod 方法引用注册 // NOPMD UnusedFormalParameter 签名对齐接口
        SQLCaseExpr c = (SQLCaseExpr) e;
        RuleSupport.walkExpr(c.getValueExpr(), w, ctx);
        for (SQLCaseExpr.Item item : c.getItems()) {
            RuleSupport.walkExpr(item.getConditionExpr(), w, ctx);
            RuleSupport.walkExpr(item.getValueExpr(), w, ctx);
        }
        RuleSupport.walkExpr(c.getElseExpr(), w, ctx);
    }

    private static void handleBetweenExpr(SQLExpr e, Walker w, Walker.ExprContext ctx) { // NOPMD UnusedPrivateMethod 方法引用注册 // NOPMD UnusedFormalParameter 签名对齐接口
        SQLBetweenExpr b = (SQLBetweenExpr) e;
        RuleSupport.walkExpr(b.getTestExpr(), w, ctx);
        RuleSupport.walkExpr(b.getBeginExpr(), w, ctx);
        RuleSupport.walkExpr(b.getEndExpr(), w, ctx);
    }

    private static void handleIntervalExpr(SQLExpr e, Walker w, Walker.ExprContext ctx) { // NOPMD UnusedPrivateMethod 方法引用注册 // NOPMD UnusedFormalParameter 签名对齐接口
        // INTERVAL 是合法容器（issue #4）：下钻值子表达式，unit 不含可检查结构。
        // ctx 原样透传——INTERVAL 值是外层谓词的一部分，不改变 WHERE/HAVING/ON 语义。
        RuleSupport.walkExpr(((SQLIntervalExpr) e).getValue(), w, ctx);
    }

}
