package io.github.boyingliu01.whaleaudit.rules;

import com.alibaba.druid.sql.ast.SQLExpr;
import com.alibaba.druid.sql.ast.SQLOrderBy;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.ast.expr.SQLAllExpr;
import com.alibaba.druid.sql.ast.expr.SQLAnyExpr;
import com.alibaba.druid.sql.ast.expr.SQLArrayExpr;
import com.alibaba.druid.sql.ast.expr.SQLBetweenExpr;
import com.alibaba.druid.sql.ast.expr.SQLBinaryOpExpr;
import com.alibaba.druid.sql.ast.expr.SQLBinaryOpExprGroup;
import com.alibaba.druid.sql.ast.expr.SQLCaseExpr;
import com.alibaba.druid.sql.ast.expr.SQLCastExpr;
import com.alibaba.druid.sql.ast.expr.SQLExistsExpr;
import com.alibaba.druid.sql.ast.expr.SQLInListExpr;
import com.alibaba.druid.sql.ast.expr.SQLIdentifierExpr;
import com.alibaba.druid.sql.ast.expr.SQLInSubQueryExpr;
import com.alibaba.druid.sql.ast.expr.SQLIntervalExpr;
import com.alibaba.druid.sql.ast.expr.SQLMethodInvokeExpr;
import com.alibaba.druid.sql.ast.expr.SQLPropertyExpr;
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
import com.alibaba.druid.sql.ast.statement.SQLSelectItem;
import com.alibaba.druid.sql.ast.statement.SQLSelectOrderByItem;
import com.alibaba.druid.sql.ast.statement.SQLSelectQuery;
import com.alibaba.druid.sql.ast.statement.SQLSelectQueryBlock;
import com.alibaba.druid.sql.ast.statement.SQLSelectStatement;
import com.alibaba.druid.sql.ast.statement.SQLSubqueryTableSource;
import com.alibaba.druid.sql.ast.statement.SQLTableSource;
import com.alibaba.druid.sql.ast.statement.SQLUnionQuery;
import com.alibaba.druid.sql.ast.statement.SQLUnionQueryTableSource;
import com.alibaba.druid.sql.ast.statement.SQLUpdateSetItem;
import com.alibaba.druid.sql.ast.statement.SQLUpdateStatement;
import com.alibaba.druid.sql.ast.statement.SQLWithSubqueryClause;
import com.alibaba.druid.sql.dialect.postgresql.ast.stmt.PGInsertStatement;

import io.github.boyingliu01.whaleaudit.rules.RuleSupport.Walker;

import java.util.List;

/**
 * 规则包的 AST 遍历骨架：注册表声明 + 分发循环 + 每个锚点类型的处置动作。
 *
 * <h3>一、为什么从 {@link RuleSupport} 拆出来</h3>
 * <p>{@code RuleSupport} 原来同时承担三件事：① 构建 {@code Violation} 的便捷方法；
 * ② DML 节点类型集合等常量；③ 全部注册条目与它们对应的 {@code handleXxx} 处置动作。
 * ③ 与 ①② 的变化理由完全不同：①② 跟着「违规对象长什么样」变，
 * ③ 跟着「Druid AST 有哪些节点、怎么下钻」变。把它们放在同一个类里，
 * 每次 Druid 升级新增节点时都要动那个同时也装着规则公共 API 的文件，
 * 于是「加一个节点」这种纯遍历改动，看起来像「改规则契约」。</p>
 *
 * <h3>二、注册表为什么必须是静态 final 字段</h3>
 * <p>{@link DispatchRegistry} 是不可变分发表，构建一次即固定。若改成每次遍历新建，
 * 每条 SQL 都要重建全部条目；更重要的是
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
            entry(SQLInsertStatement.class, null, (root, w, ctx) -> handleInsertStatement((SQLInsertStatement) root, w)),
            entry(SQLUpdateStatement.class, null, AstWalker::handleUpdateStatement),
            entry(SQLDeleteStatement.class, null, AstWalker::handleDeleteStatement),
            entry(SQLMergeStatement.class, null, AstWalker::handleMergeStatement));

    /** 查询节点分发（镜像原 walkQueryNode 分支序） */
    static final DispatchRegistry<SQLSelectQuery> QUERY_DISPATCH = DispatchRegistry.of(
            entry(SQLSelectQueryBlock.class, null, AstWalker::handleSelectQueryBlock),
            entry(SQLUnionQuery.class, null, AstWalker::handleUnionQuery));

    /** 表源分发（镜像原 walkTableSource 分支序；第 4 条为 C5 谓词型复合条目——已知叶/LATERAL 表源） */
    static final DispatchRegistry<SQLTableSource> TABLE_SOURCE_DISPATCH = DispatchRegistry.of(
            entry(SQLJoinTableSource.class, null, AstWalker::handleJoinTableSource),
            entry(SQLSubqueryTableSource.class, null, (ts, w, ctx) -> RuleSupport.walkQuery(((SQLSubqueryTableSource) ts).getSelect(), w)),
            entry(SQLUnionQueryTableSource.class, null, (ts, w, ctx) -> RuleSupport.walkQueryNode(((SQLUnionQueryTableSource) ts).getUnion(), w)),
            entry(SQLExprTableSource.class, AstWalker::isKnownLeafOrLateralTableSource, (ts, w, ctx) -> handleExprTableSource((SQLExprTableSource) ts, w)));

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
            entry(SQLIntervalExpr.class, null, AstWalker::handleIntervalExpr),
            // expr 段4：PG 数组字面量（容器，元素按表达式下钻）
            entry(SQLArrayExpr.class, null, (e, w, ctx) -> handleArrayExpr((SQLArrayExpr) e, w, ctx)));

    /**
     * 条目工厂：使声明块每个 entry(...) 物理单行（C7），N 由调用处目标类型推断。
     *
     * <p>必须出现在上面的声明块之前（Java 静态方法无前向引用限制）。</p>
     */
    private static <N> DispatchRegistry.Entry<N> entry(Class<? extends N> anchor, // NOPMD UnusedPrivateMethod 方法引用注册 // NOPMD UnusedFormalParameter 签名对齐接口
            java.util.function.Predicate<N> guard, DispatchRegistry.Handler<N> handler) {
        return new DispatchRegistry.Entry<N>(anchor, guard, handler);
    }

    // ==================== 表源已知叶子/ LATERAL 判定（谓词条目 guard，C5） ====================

    /**
     * 表源路径的已知叶子判定（谓词条目 guard，C5）：已知叶子与
     * {@link SQLExprTableSource#getTableName()} 的非空域精确一致（Druid 1.2.25 仅
     * SQLIdentifierExpr/SQLPropertyExpr 返回非 null 表名）；LATERAL 函数包装（PG）
     * 是合法容器，须下钻其参数而不是按未知节点计数。刻意不放宽到 SQLName：
     * 其余实现 getTableName() 返回 null，会复活"骨架认为已知、规则拿不到表名"的口径分裂。
     * 复杂 expr 形态（非 LATERAL 的表值函数，如 {@code FROM generate_series(...)}）仍计 unknown。
     * 注：体内 {@code ts instanceof SQLExprTableSource} 与条目 anchor 语义重叠——
     * 保留为谓词自洽性防御（本方法可独立于注册表复用），非死代码，勿删。
     */
    private static boolean isKnownLeafOrLateralTableSource(SQLTableSource ts) { // NOPMD UnusedPrivateMethod 方法引用注册 // NOPMD UnusedFormalParameter 签名对齐接口
        if (!(ts instanceof SQLExprTableSource)) {
            return false;
        }
        SQLExpr expr = ((SQLExprTableSource) ts).getExpr();
        return expr instanceof SQLIdentifierExpr
                || expr instanceof SQLPropertyExpr
                || isLateralTableSource(ts);
    }

    /**
     * PG {@code JOIN LATERAL (...)} 的精确形状判定：表源为 {@link SQLExprTableSource}
     * 且其 expr 为 methodName 等于 {@code "LATERAL"} 的 {@link SQLMethodInvokeExpr}。
     *
     * <p><b>为什么必须是这个精确形状</b>：WH003 只豁免该形态下的 {@code ON true}
     * （LATERAL 子查询通常在外层 WHERE 里关联，ON true 是惯用占位）。若放宽到
     * "任意右侧子查询 + ON true"，{@code JOIN b ON true} 这类真实缺失连接条件
     * 会被静默放过。包私有供 WH003 复用同一判定，避免两处口径漂移。</p>
     *
     * <p><b>版本兼容性</b>：本判定依赖 Druid 1.2.25–1.2.28（本仓 0.8.0 起 {@code druid.version}
     * 为 1.2.28）把 {@code JOIN LATERAL (...)} 解析成「{@link SQLExprTableSource} 装
     * {@link SQLMethodInvokeExpr} 且 methodName = {@code LATERAL}」这一形状。
     * Druid 若改动该形状，本方法会静默失效——表现为 LATERAL 的 {@code ON true}
     * 不再被豁免（重新命中 WH003，方向是<b>误报</b>，不是漏报）。
     * 该形状前提由 {@code PostgresTraversalTest} 的 LATERAL 用例与
     * {@code Whale003MissingJoinConditionTest} 的 LATERAL 豁免用例共同固化，
     * 两者都是 {@code mvn verify} 的常规单元测试。</p>
     */
    static boolean isLateralTableSource(SQLTableSource ts) {
        if (!(ts instanceof SQLExprTableSource)) {
            return false;
        }
        SQLExpr expr = ((SQLExprTableSource) ts).getExpr();
        return expr instanceof SQLMethodInvokeExpr
                && "LATERAL".equals(((SQLMethodInvokeExpr) expr).getMethodName());
    }

    // ==================== 注册条目处置动作（具名 handler，anchor 匹配后安全下 cast） ====================

    private static void handleUpdateStatement(SQLStatement root, Walker w, Walker.ExprContext ctx) { // NOPMD UnusedPrivateMethod 方法引用注册 // NOPMD UnusedFormalParameter 签名对齐接口
        SQLUpdateStatement u = (SQLUpdateStatement) root;
        w.onDmlStatement(root);
        walkDmlWithClause(u.getWith(), w);
        RuleSupport.walkTableSource(u.getTableSource(), w);
        // PG UPDATE ... FROM s：s 与目标表并列参与过滤，子查询/函数包裹列都要进入规则
        RuleSupport.walkTableSource(u.getFrom(), w);
        walkUpdateSetItems(u.getItems(), w);
        RuleSupport.walkExpr(u.getWhere(), w, Walker.ExprContext.WHERE);
        walkReturning(u.getReturning(), w);
    }

    private static void handleDeleteStatement(SQLStatement root, Walker w, Walker.ExprContext ctx) { // NOPMD UnusedPrivateMethod 方法引用注册 // NOPMD UnusedFormalParameter 签名对齐接口
        SQLDeleteStatement d = (SQLDeleteStatement) root;
        w.onDmlStatement(root);
        walkDmlWithClause(d.getWith(), w);
        RuleSupport.walkTableSource(d.getTableSource(), w);
        // PG DELETE ... USING s：新增下钻点（getFrom() 在 PG 为 null，MySQL 多表删除不在此扩展）
        RuleSupport.walkTableSource(d.getUsing(), w);
        RuleSupport.walkExpr(d.getWhere(), w, Walker.ExprContext.WHERE);
    }

    /**
     * INSERT 的遍历：WITH（CTE 附着于 DML）、INSERT-SELECT 查询体、PG
     * {@code ON CONFLICT} 的目标列/DO UPDATE SET/WHERE 与 RETURNING。
     *
     * <p>由注册条目 lambda 直调（非方法引用），故不需要 UnusedPrivateMethod 豁免标记。</p>
     */
    private static void handleInsertStatement(SQLInsertStatement ins, Walker w) {
        walkDmlWithClause(ins.getWith(), w);
        RuleSupport.walkQuery(ins.getQuery(), w);
        if (ins instanceof PGInsertStatement) {
            handlePgInsertClause((PGInsertStatement) ins, w);
        }
    }

    /**
     * DML 上挂着的 WITH 子句（{@code WITH ... UPDATE/DELETE/INSERT}）：<b>只在 PG 方言下钻</b>。
     *
     * <p><b>为什么方言为门</b>：MySQL 8.0 也支持 {@code WITH ... UPDATE} 与
     * {@code WITH ... INSERT ... SELECT}，一旦对所有方言下钻，CTE 体里的
     * {@code SELECT *} 就会新增一条 WH002 —— 实测同一批 SQL 在 0.6.1 与本分支的
     * 判定结果不同（{@code WITH c AS (SELECT * FROM t) UPDATE t SET ...}：
     * 旧版只报 WH001，本分支会多报 WH002），违反「MySQL 零回归」。
     * PG 侧的下钻是 REQ-002 明确要求的能力，故按方言打开。</p>
     */
    private static void walkDmlWithClause(SQLWithSubqueryClause with, Walker w) {
        if (!w.isPostgresqlDialect()) {
            return;
        }
        RuleSupport.walkWithClause(with, w);
    }

    /**
     * UPDATE 的 SET 赋值项：<b>只在 PG 方言下钻</b>。
     *
     * <p><b>为什么方言为门</b>：SET 值里可以藏子查询（{@code SET c = (SELECT ...)}），
     * 下钻后 MySQL 侧会多出 WH002（裸 *）、WH007（IN 子查询）、WH006（函数包裹列）
     * 三类判定，与 0.6.1 的结论不一致（实测差分）。UPDATE 的 SET 值不是
     * REQ-002 要求补齐的下钻点（该要求针对的是 PG 的 ON CONFLICT DO UPDATE SET），
     * 故按方言打开，把 MySQL 的判定结论完整还回 0.6.1。</p>
     */
    private static void walkUpdateSetItems(List<SQLUpdateSetItem> items, Walker w) {
        if (!w.isPostgresqlDialect()) {
            return;
        }
        walkSetItems(items, w);
    }

    /**
     * PG INSERT 专属子句（{@code ON CONFLICT} / RETURNING）。
     *
     * <p>ON CONFLICT 的两处 WHERE 都按 WHERE 语义遍历：{@code ON CONFLICT ... WHERE}
     * 是索引谓词、{@code DO UPDATE SET ... WHERE} 是更新过滤，二者都是函数包裹列的
     * 索引失效点（WH006 只认 WHERE 上下文）。目标列与 SET 值按普通表达式下钻。
     * 三个列表 accessor 在非冲突语句上返回 null（实测 1.2.25），逐项判空。</p>
     */
    private static void handlePgInsertClause(PGInsertStatement ins, Walker w) {
        walkEach(ins.getOnConflictTarget(), w, Walker.ExprContext.OTHER);
        walkSetItems(ins.getOnConflictUpdateSetItems(), w);
        RuleSupport.walkExpr(ins.getOnConflictWhere(), w, Walker.ExprContext.WHERE);
        RuleSupport.walkExpr(ins.getOnConflictUpdateWhere(), w, Walker.ExprContext.WHERE);
        RuleSupport.walkExpr(ins.getReturning(), w, Walker.ExprContext.OTHER);
    }

    /**
     * SET 赋值项的值表达式：按普通表达式下钻。
     *
     * <p>UPDATE 的 SET 与 PG 的 {@code ON CONFLICT DO UPDATE SET} 是同一形态，
     * 复用同一遍历，避免两处各写一遍导致口径漂移。列表可能为 null
     * （DO NOTHING 时无冲突更新项），逐项判空。</p>
     */
    private static void walkSetItems(List<SQLUpdateSetItem> items, Walker w) {
        if (items == null) {
            return;
        }
        for (SQLUpdateSetItem item : items) {
            RuleSupport.walkExpr(item.getValue(), w, Walker.ExprContext.OTHER);
        }
    }

    private static void walkReturning(List<SQLExpr> returning, Walker w) {
        walkEach(returning, w, Walker.ExprContext.OTHER);
    }

    private static void walkEach(List<SQLExpr> exprs, Walker w, Walker.ExprContext ctx) {
        if (exprs == null) {
            return;
        }
        for (SQLExpr e : exprs) {
            RuleSupport.walkExpr(e, w, ctx);
        }
    }

    private static void handleExprTableSource(SQLExprTableSource ts, Walker w) {
        // 已知叶表源（FROM t / FROM db.t）：onTableSource 已交给规则，无需下钻，不计 unknown（G4）。
        // LATERAL 包装是容器：遍历其 owner 与参数，SQLQueryExpr 内的子查询由此进入规则。
        if (!isLateralTableSource(ts)) {
            return;
        }
        SQLMethodInvokeExpr lateral = (SQLMethodInvokeExpr) ts.getExpr();
        RuleSupport.walkExpr(lateral.getOwner(), w, Walker.ExprContext.OTHER);
        for (SQLExpr arg : lateral.getArguments()) {
            RuleSupport.walkExpr(arg, w, Walker.ExprContext.OTHER);
        }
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
        walkGroupBy(b.getGroupBy(), w);
        walkProjectionAndSort(b, w);
    }

    /** GROUP BY：先走 HAVING（谓词上下文），再走各分组表达式。 */
    private static void walkGroupBy(SQLSelectGroupByClause groupBy, Walker w) {
        if (groupBy == null) {
            return;
        }
        RuleSupport.walkExpr(groupBy.getHaving(), w, Walker.ExprContext.HAVING);
        for (SQLExpr item : groupBy.getItems()) {
            RuleSupport.walkExpr(item, w);
        }
    }

    /**
     * 下钻投影列表 / GROUP BY / ORDER BY 中的表达式（WH002 规范对齐 F1 + DR-006）。
     *
     * <p>这三处此前都不被遍历，投影列表里的标量子查询因此完全静默
     * （{@code SELECT (SELECT * FROM E) FROM T} 实测 0 命中，应 1）。事故 SQL 的 20+ 个
     * 标量相关子查询全在投影列表里，正是这条盲区让规则漏检。</p>
     *
     * <p>从 {@code handleSelectQueryBlock} 拆出，使该方法的入参整理与分派保持在可读复杂度内。
     * 每个表达式只遍历一次；表达式内的查询块由 EXPR_DISPATCH 递归覆盖（标量子查询、CASE 分支、
     * 函数实参）。AST 是树、每个节点唯一父节点，故不会与 FROM/WHERE 路径重复访问同一查询块。</p>
     */
    private static void walkProjectionAndSort(SQLSelectQueryBlock b, Walker w) {
        walkSelectList(b, w);
        walkOrderBy(b, w);
    }

    private static void walkSelectList(SQLSelectQueryBlock b, Walker w) {
        for (SQLSelectItem item : b.getSelectList()) {
            RuleSupport.walkExpr(item.getExpr(), w);
        }
    }

    /** 下钻 ORDER BY 项中的表达式（如 {@code ORDER BY (SELECT ...)}）。 */
    private static void walkOrderBy(SQLSelectQueryBlock b, Walker w) {
        SQLOrderBy orderBy = b.getOrderBy();
        if (orderBy == null) {
            return;
        }
        for (SQLSelectOrderByItem item : orderBy.getItems()) {
            RuleSupport.walkExpr(item.getExpr(), w);
        }
    }

    private static void handleUnionQuery(SQLSelectQuery q, Walker w, Walker.ExprContext ctx) { // NOPMD UnusedPrivateMethod 方法引用注册 // NOPMD UnusedFormalParameter 签名对齐接口
        SQLUnionQuery u = (SQLUnionQuery) q;
        RuleSupport.walkQueryNode(u.getLeft(), w);
        RuleSupport.walkQueryNode(u.getRight(), w);
        walkUnionOrderBy(u, w);
    }

    /**
     * UNION 自身的 ORDER BY（如 {@code (SELECT ..) UNION (SELECT ..) ORDER BY (SELECT ...)}）。
     *
     * <p>UNION 的排序项挂在 {@link SQLUnionQuery#getOrderBy()} 上，不在任一分支的查询块里；
     * 只走 left/right 会让其中的子查询整片不可见（FC-02）。</p>
     */
    private static void walkUnionOrderBy(SQLUnionQuery u, Walker w) {
        SQLOrderBy orderBy = u.getOrderBy();
        if (orderBy == null) {
            return;
        }
        for (SQLSelectOrderByItem item : orderBy.getItems()) {
            RuleSupport.walkExpr(item.getExpr(), w);
        }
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

    private static void handleArrayExpr(SQLArrayExpr e, Walker w, Walker.ExprContext ctx) {
        // PG ARRAY[...] 是合法容器：元素按表达式下钻（AC-004，不计 unknown）。
        // getExpr() 是 ARRAY 关键字标识符（已知叶子），一并走以保持容器自洽。
        RuleSupport.walkExpr(e.getExpr(), w, ctx);
        for (SQLExpr value : e.getValues()) {
            RuleSupport.walkExpr(value, w, ctx);
        }
    }

}
