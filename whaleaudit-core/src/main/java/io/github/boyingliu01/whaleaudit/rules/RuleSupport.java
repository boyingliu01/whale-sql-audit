package io.github.boyingliu01.whaleaudit.rules;

import com.alibaba.druid.DbType;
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
import com.alibaba.druid.sql.ast.expr.SQLIntervalExpr;
import com.alibaba.druid.sql.ast.expr.SQLIntegerExpr;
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
import com.alibaba.druid.sql.ast.statement.SQLSelect;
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
import com.alibaba.druid.sql.ast.statement.SQLWithSubqueryClause;
import com.alibaba.druid.sql.dialect.postgresql.ast.expr.PGTypeCastExpr;
import io.github.boyingliu01.whaleaudit.api.RuleConfig;
import io.github.boyingliu01.whaleaudit.api.Violation;
import io.github.boyingliu01.whaleaudit.api.ViolationLevel;

import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 规则包内共享的 AST 遍历辅助（同包访问，不构成规则间依赖）。
 *
 * <p>采用注册表式手工遍历（{@link DispatchRegistry} first-match）而非 SQLASTVisitor：
 * Druid 1.2.25 中 Oracle 方言节点（如 OracleSelectQueryBlock）的 accept0 会把 visitor
 * 强转为 OracleASTVisitor，通用 visitor 会抛 ClassCastException；手工遍历对方言安全，
 * 且未识别的容器节点不下降（宁可漏判走观测，不可误判）。注册表条目按锚定类型
 * {@code isInstance} 匹配，方言子类（OracleSelectQueryBlock extends SQLSelectQueryBlock
 * 等，javap @ 1.2.25 实证）命中父类型处置。</p>
 *
 * <p>覆盖审计口径（unknownNodes 指标，文档见 docs/whaleaudit-使用手册.md §6.2.1）：
 * 已知叶子（{@link #KNOWN_LEAF_TYPES}）与已知叶表源（FROM t / FROM db.t，谓词条目）
 * 不计；合法容器经注册表下钻后不计；其余未识别容器「不下降、只计数」（分发循环
 * else 默认动作，兜底不实现为注册条目）。分类表与白名单由 MetricsDocConsistencyTest
 * 双向锁定，改白名单必须同步手册。</p>
 */
final class RuleSupport {

    private RuleSupport() {
    }

    // ==================== 注册表声明（C7 契约：一锚点一声明块，一条目一行） ====================

    /** 语句根分发（注册序镜像原 walkStatement instanceof 分支序，C4a） */
    static final DispatchRegistry<SQLStatement> STATEMENT_DISPATCH = DispatchRegistry.of(
            entry(SQLSelectStatement.class, null, (root, w, ctx) -> walkQuery(((SQLSelectStatement) root).getSelect(), w)),
            entry(SQLInsertStatement.class, null, (root, w, ctx) -> walkQuery(((SQLInsertStatement) root).getQuery(), w)),
            entry(SQLUpdateStatement.class, null, RuleSupport::handleUpdateStatement),
            entry(SQLDeleteStatement.class, null, RuleSupport::handleDeleteStatement),
            entry(SQLMergeStatement.class, null, RuleSupport::handleMergeStatement));

    /** 查询节点分发（镜像原 walkQueryNode 分支序） */
    static final DispatchRegistry<SQLSelectQuery> QUERY_DISPATCH = DispatchRegistry.of(
            entry(SQLSelectQueryBlock.class, null, RuleSupport::handleSelectQueryBlock),
            entry(SQLUnionQuery.class, null, RuleSupport::handleUnionQuery));

    /** 表源分发（镜像原 walkTableSource 分支序；第 4 条为 C5 谓词型复合条目——已知叶表源） */
    static final DispatchRegistry<SQLTableSource> TABLE_SOURCE_DISPATCH = DispatchRegistry.of(
            entry(SQLJoinTableSource.class, null, RuleSupport::handleJoinTableSource),
            entry(SQLSubqueryTableSource.class, null, (ts, w, ctx) -> walkQuery(((SQLSubqueryTableSource) ts).getSelect(), w)),
            entry(SQLUnionQueryTableSource.class, null, (ts, w, ctx) -> walkQueryNode(((SQLUnionQueryTableSource) ts).getUnion(), w)),
            entry(SQLExprTableSource.class, RuleSupport::isKnownLeafTableSource, RuleSupport::handleKnownLeafTableSource));

    /**
     * 表达式容器分发（expr 三段合一：段1→段2→段3 的注册序镜像原
     * walkExprChildren→walkSubQueryBearingExpr→walkTailExpr 分支序，C4a）。
     */
    static final DispatchRegistry<SQLExpr> EXPR_DISPATCH = DispatchRegistry.of(
            // expr 段1：二元/一元/IN 系
            entry(SQLBinaryOpExpr.class, null, RuleSupport::handleBinaryOpExpr),
            entry(SQLBinaryOpExprGroup.class, null, RuleSupport::handleBinaryOpExprGroup),
            entry(SQLUnaryExpr.class, null, RuleSupport::handleUnaryExpr),
            entry(SQLNotExpr.class, null, RuleSupport::handleNotExpr),
            entry(SQLInSubQueryExpr.class, null, RuleSupport::handleInSubQueryExpr),
            entry(SQLInListExpr.class, null, RuleSupport::handleInListExpr),
            // expr 段2：EXISTS/ANY/ALL/SOME/标量子查询/函数调用
            entry(SQLExistsExpr.class, null, RuleSupport::handleExistsExpr),
            entry(SQLAnyExpr.class, null, RuleSupport::handleAnyExpr),
            entry(SQLAllExpr.class, null, RuleSupport::handleAllExpr),
            entry(SQLSomeExpr.class, null, RuleSupport::handleSomeExpr),
            entry(SQLQueryExpr.class, null, RuleSupport::handleQueryExpr),
            entry(SQLMethodInvokeExpr.class, null, RuleSupport::handleMethodInvokeExpr),
            // expr 段3：CASE/BETWEEN/CAST/INTERVAL
            entry(SQLCaseExpr.class, null, RuleSupport::handleCaseExpr),
            entry(SQLBetweenExpr.class, null, RuleSupport::handleBetweenExpr),
            entry(SQLCastExpr.class, null, (e, w, ctx) -> walkExpr(((SQLCastExpr) e).getExpr(), w, ctx)),
            entry(SQLIntervalExpr.class, null, RuleSupport::handleIntervalExpr));

    // ==================== 规则骨架复用（构建违规 / 常用节点类型集合） ====================

    /**
     * 构建一条违规：规则只需给出 {@code ruleId} 与描述，{@code level} 取自规则配置、
     * {@code dbType} 取自当前解析方言。
     *
     * <p><b>为什么抽出来</b>：抽取前每个规则的每个命中点都重复同一段
     * {@code Violation.builder().ruleId(ID).level(cfg.getLevel()).dbType(dbType).violationDesc(...).build()}
     * 四行链式调用——Gate 2（jscpd）在此查出 10 对生产代码克隆，另有多处同构片段未达克隆阈值。
     * 一旦将来 Violation 增加必填字段，改动点会遍布所有规则；收拢到一处后规则只表达"判什么"。</p>
     *
     * @param ruleId 规则编号（各规则的 {@code ID} 常量）
     * @param cfg    当前规则配置，提供告警级别
     * @param dbType 解析所用方言
     * @param desc   违规描述
     * @return 构建好的违规
     */
    static Violation violation(String ruleId, RuleConfig cfg, DbType dbType, String desc) {
        return Violation.builder()
                .ruleId(ruleId)
                .level(cfg.getLevel())
                .dbType(dbType)
                .violationDesc(desc)
                .build();
    }

    /**
     * 同 {@link #violation}，但级别由调用方显式给出。
     *
     * <p>WH005（深分页）按阈值分档取级别（与规则配置的默认级别不同），因此需要此重载。</p>
     *
     * @param ruleId 规则编号
     * @param level  告警级别（调用方已解析）
     * @param dbType 解析所用方言
     * @param desc   违规描述
     * @return 构建好的违规
     */
    static Violation violationWithLevel(String ruleId, ViolationLevel level,
            DbType dbType, String desc) {
        return Violation.builder()
                .ruleId(ruleId)
                .level(level)
                .dbType(dbType)
                .violationDesc(desc)
                .build();
    }

    /**
     * 同 {@link #violation}，但额外带上「涉及的表」清单。
     *
     * <p>WH001（无 WHERE 的 UPDATE/DELETE）需要在违规里附带目标表，供治理台展示与排查。</p>
     *
     * @param ruleId 规则编号
     * @param cfg    当前规则配置
     * @param dbType 解析所用方言
     * @param tables 涉及的表名清单
     * @param desc   违规描述
     * @return 构建好的违规
     */
    static Violation violationWithTables(String ruleId, RuleConfig cfg, DbType dbType,
            List<String> tables, String desc) {
        return Violation.builder()
                .ruleId(ruleId)
                .level(cfg.getLevel())
                .dbType(dbType)
                .tables(tables)
                .violationDesc(desc)
                .build();
    }

    /**
     * "全部 DML 语句根"的节点类型集合：SELECT / INSERT / UPDATE / DELETE。
     *
     * <p>WH004 / WH006 / WH007 / WH008 四个规则的 {@code nodeTypes()} 原本逐字重复同一段
     * 4 元素 {@code LinkedHashSet} 构造（共 276 字符 × 4 处），抽取后规则只剩一行委托。
     * 用 {@code LinkedHashSet} 而非 {@code Set.of} 是为了保持既有的迭代顺序语义不变。</p>
     *
     * @return 新的、可变的节点类型集合
     */
    static Set<Class<? extends SQLObject>> allDmlStatementTypes() {
        return new LinkedHashSet<Class<? extends SQLObject>>(
                Arrays.<Class<? extends SQLObject>>asList(
                        SQLSelectStatement.class, SQLInsertStatement.class,
                        SQLUpdateStatement.class, SQLDeleteStatement.class));
    }

    // ==================== 遍历入口与分发循环（兜底 = else 默认动作，非注册条目） ====================

    /**
     * 遍历一条语句：SELECT 的 query、INSERT-SELECT 的查询体、UPDATE/DELETE 的
     * 目标表与 WHERE。SELECT 列表表达式不进入 onExpr（WH002 自行扫描 select items）。
     */
    static void walkStatement(SQLStatement root, Walker w) {
        if (root == null) {
            return;
        }
        if (!STATEMENT_DISPATCH.dispatch(root, w, Walker.ExprContext.OTHER)) {
            // 未识别的语句根（DDL/方言语句等）：规则不下钻，计入覆盖审计（G4）
            RuleAuditHook.notifyUnknownNode(root.getClass());
        }
    }

    static void walkQuery(SQLSelect select, Walker w) {
        if (select == null) {
            return;
        }
        walkWithSubQuery(select, w);
        walkQueryNode(select.getQuery(), w);
    }

    /**
     * 下钻 CTE（{@code WITH ... AS (...)}）的每个子查询定义。
     *
     * <p><b>为什么必须在这里下钻</b>：Druid 把 WITH 子句挂在 {@link SQLSelect#getWithSubQuery()}
     * 上，而 {@code SQLSelectQuery} 一侧完全看不到它。遍历骨架原先只走 {@code select.getQuery()}，
     * 于是 {@code WITH x AS (SELECT * FROM t) SELECT id FROM x} 里的 CTE 体既不被规则判定、
     * 也不产生 unknownNodes 计数——属于"静默漏判"（规则以为检查过了，实际从未执行）。
     * 挂在 {@code walkQuery} 入口可以覆盖全部形态：SELECT 根、INSERT-SELECT 的查询体、
     * 子查询表源、IN/EXISTS 子查询、UNION 分支等，因为所有 SELECT 都经由这里进入。</p>
     *
     * <p><b>两种 CTE 条目</b>（实测 Druid 1.2.25）：</p>
     * <ul>
     *   <li>查询型 {@code WITH x AS (SELECT ...)} → {@link SQLWithSubqueryClause.Entry#getSubQuery()}
     *       非 null，递归 {@link #walkQuery}；嵌套 WITH 由递归自然处理。</li>
     *   <li>数据修改型（PG）{@code WITH x AS (DELETE ...)} → {@code getSubQuery()} 为 <b>null</b>，
     *       语句在 {@link SQLWithSubqueryClause.Entry#getReturningStatement()} 上。必须单独走
     *       {@link #walkStatement}，否则 {@code WITH x AS (DELETE FROM t)} 的 WH001 仍然漏判。</li>
     * </ul>
     */
    private static void walkWithSubQuery(SQLSelect select, Walker w) {
        SQLWithSubqueryClause with = select.getWithSubQuery();
        if (with == null) {
            return;
        }
        for (SQLWithSubqueryClause.Entry entry : with.getEntries()) {
            walkQuery(entry.getSubQuery(), w);
            walkStatement(entry.getReturningStatement(), w);
        }
    }

    static void walkQueryNode(SQLSelectQuery q, Walker w) {
        if (q == null) {
            return;
        }
        if (!QUERY_DISPATCH.dispatch(q, w, Walker.ExprContext.OTHER)) {
            // 未识别的查询节点：不下降，计入覆盖审计（G4）
            RuleAuditHook.notifyUnknownNode(q.getClass());
        }
    }

    static void walkTableSource(SQLTableSource ts, Walker w) {
        if (ts == null) {
            return;
        }
        w.onTableSource(ts);
        if (!TABLE_SOURCE_DISPATCH.dispatch(ts, w, Walker.ExprContext.OTHER)) {
            // 未识别的表源：不下降，计入覆盖审计（G4）
            RuleAuditHook.notifyUnknownNode(ts.getClass());
        }
    }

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

    /** expr 统一分发：注册表首中即断；未命中时已知叶子不计，其余容器不下降只计数（G4）。 */
    private static void walkExprChildren(SQLExpr e, Walker w, Walker.ExprContext ctx) {
        if (!EXPR_DISPATCH.dispatch(e, w, ctx) && !isKnownLeaf(e)) {
            // 未识别的容器节点：不下降（宁可漏判走观测），计入覆盖审计（G4）。
            // 已知叶子（字面量/列引用/占位符等）本就无需下钻，不计。
            RuleAuditHook.notifyUnknownNode(e.getClass());
        }
    }

    // ==================== 注册条目处置动作（具名 handler，anchor 匹配后安全下 cast） ====================

    private static void handleUpdateStatement(SQLStatement root, Walker w, Walker.ExprContext ctx) { // NOPMD UnusedPrivateMethod 方法引用注册 // NOPMD UnusedFormalParameter 签名对齐接口
        SQLUpdateStatement u = (SQLUpdateStatement) root;
        w.onDmlStatement(root);
        walkTableSource(u.getTableSource(), w);
        walkExpr(u.getWhere(), w, Walker.ExprContext.WHERE);
    }

    private static void handleDeleteStatement(SQLStatement root, Walker w, Walker.ExprContext ctx) { // NOPMD UnusedPrivateMethod 方法引用注册 // NOPMD UnusedFormalParameter 签名对齐接口
        SQLDeleteStatement d = (SQLDeleteStatement) root;
        w.onDmlStatement(root);
        walkTableSource(d.getTableSource(), w);
        walkExpr(d.getWhere(), w, Walker.ExprContext.WHERE);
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
        walkTableSource(m.getUsing(), w);
        walkExpr(m.getOn(), w, Walker.ExprContext.WHERE);
        for (SQLMergeStatement.When when : m.getWhens()) {
            walkExpr(when.getWhere(), w, Walker.ExprContext.WHERE);
            if (when instanceof SQLMergeStatement.WhenUpdate) {
                for (SQLUpdateSetItem item : ((SQLMergeStatement.WhenUpdate) when).getItems()) {
                    walkExpr(item.getValue(), w, Walker.ExprContext.OTHER);
                }
            }
        }
    }

    private static void handleSelectQueryBlock(SQLSelectQuery q, Walker w, Walker.ExprContext ctx) { // NOPMD UnusedPrivateMethod 方法引用注册 // NOPMD UnusedFormalParameter 签名对齐接口
        SQLSelectQueryBlock b = (SQLSelectQueryBlock) q;
        w.onQueryBlock(b);
        walkTableSource(b.getFrom(), w);
        walkExpr(b.getWhere(), w, Walker.ExprContext.WHERE);
        SQLSelectGroupByClause groupBy = b.getGroupBy();
        if (groupBy != null) {
            walkExpr(groupBy.getHaving(), w, Walker.ExprContext.HAVING);
        }
    }

    private static void handleUnionQuery(SQLSelectQuery q, Walker w, Walker.ExprContext ctx) { // NOPMD UnusedPrivateMethod 方法引用注册 // NOPMD UnusedFormalParameter 签名对齐接口
        SQLUnionQuery u = (SQLUnionQuery) q;
        walkQueryNode(u.getLeft(), w);
        walkQueryNode(u.getRight(), w);
    }

    private static void handleJoinTableSource(SQLTableSource ts, Walker w, Walker.ExprContext ctx) { // NOPMD UnusedPrivateMethod 方法引用注册 // NOPMD UnusedFormalParameter 签名对齐接口
        SQLJoinTableSource j = (SQLJoinTableSource) ts;
        walkTableSource(j.getLeft(), w);
        walkTableSource(j.getRight(), w);
        walkExpr(j.getCondition(), w, Walker.ExprContext.ON);
    }

    private static void handleKnownLeafTableSource(SQLTableSource ts, Walker w, Walker.ExprContext ctx) { // NOPMD UnusedPrivateMethod 方法引用注册 // NOPMD UnusedFormalParameter 签名对齐接口
        // 已知叶表源（FROM t / FROM db.t）：onTableSource 已交给规则，无需下钻，不计 unknown（G4）
    }

    private static void handleBinaryOpExpr(SQLExpr e, Walker w, Walker.ExprContext ctx) { // NOPMD UnusedPrivateMethod 方法引用注册 // NOPMD UnusedFormalParameter 签名对齐接口
        SQLBinaryOpExpr b = (SQLBinaryOpExpr) e;
        walkExpr(b.getLeft(), w, ctx);
        walkExpr(b.getRight(), w, ctx);
    }

    private static void handleBinaryOpExprGroup(SQLExpr e, Walker w, Walker.ExprContext ctx) { // NOPMD UnusedPrivateMethod 方法引用注册 // NOPMD UnusedFormalParameter 签名对齐接口
        // SQLBinaryOpExprGroup 与 SQLBinaryOpExpr 均直接继承 SQLExprImpl（兄弟节点，分支互斥）；
        // 注册序沿用原实现排列以免语义漂移
        for (SQLExpr item : ((SQLBinaryOpExprGroup) e).getItems()) {
            walkExpr(item, w, ctx);
        }
    }

    private static void handleUnaryExpr(SQLExpr e, Walker w, Walker.ExprContext ctx) { // NOPMD UnusedPrivateMethod 方法引用注册 // NOPMD UnusedFormalParameter 签名对齐接口
        walkExpr(((SQLUnaryExpr) e).getExpr(), w, ctx);
    }

    private static void handleNotExpr(SQLExpr e, Walker w, Walker.ExprContext ctx) { // NOPMD UnusedPrivateMethod 方法引用注册 // NOPMD UnusedFormalParameter 签名对齐接口
        walkExpr(((SQLNotExpr) e).getExpr(), w, ctx);
    }

    private static void handleInSubQueryExpr(SQLExpr e, Walker w, Walker.ExprContext ctx) { // NOPMD UnusedPrivateMethod 方法引用注册 // NOPMD UnusedFormalParameter 签名对齐接口
        SQLInSubQueryExpr in = (SQLInSubQueryExpr) e;
        walkExpr(in.getExpr(), w, ctx);
        walkQuery(in.getSubQuery(), w);
    }

    private static void handleInListExpr(SQLExpr e, Walker w, Walker.ExprContext ctx) { // NOPMD UnusedPrivateMethod 方法引用注册 // NOPMD UnusedFormalParameter 签名对齐接口
        SQLInListExpr in = (SQLInListExpr) e;
        walkExpr(in.getExpr(), w, ctx);
        for (SQLExpr t : in.getTargetList()) {
            walkExpr(t, w, ctx);
        }
    }

    private static void handleExistsExpr(SQLExpr e, Walker w, Walker.ExprContext ctx) { // NOPMD UnusedPrivateMethod 方法引用注册 // NOPMD UnusedFormalParameter 签名对齐接口
        walkQuery(((SQLExistsExpr) e).getSubQuery(), w);
    }

    private static void handleAnyExpr(SQLExpr e, Walker w, Walker.ExprContext ctx) { // NOPMD UnusedPrivateMethod 方法引用注册 // NOPMD UnusedFormalParameter 签名对齐接口
        walkQuery(((SQLAnyExpr) e).getSubQuery(), w);
    }

    private static void handleAllExpr(SQLExpr e, Walker w, Walker.ExprContext ctx) { // NOPMD UnusedPrivateMethod 方法引用注册 // NOPMD UnusedFormalParameter 签名对齐接口
        walkQuery(((SQLAllExpr) e).getSubQuery(), w);
    }

    private static void handleSomeExpr(SQLExpr e, Walker w, Walker.ExprContext ctx) { // NOPMD UnusedPrivateMethod 方法引用注册 // NOPMD UnusedFormalParameter 签名对齐接口
        walkQuery(((SQLSomeExpr) e).getSubQuery(), w);
    }

    private static void handleQueryExpr(SQLExpr e, Walker w, Walker.ExprContext ctx) { // NOPMD UnusedPrivateMethod 方法引用注册 // NOPMD UnusedFormalParameter 签名对齐接口
        walkQuery(((SQLQueryExpr) e).getSubQuery(), w);
    }

    private static void handleMethodInvokeExpr(SQLExpr e, Walker w, Walker.ExprContext ctx) { // NOPMD UnusedPrivateMethod 方法引用注册 // NOPMD UnusedFormalParameter 签名对齐接口
        SQLMethodInvokeExpr m = (SQLMethodInvokeExpr) e;
        walkExpr(m.getOwner(), w, ctx);
        for (SQLExpr p : m.getArguments()) {
            walkExpr(p, w, ctx);
        }
    }

    private static void handleCaseExpr(SQLExpr e, Walker w, Walker.ExprContext ctx) { // NOPMD UnusedPrivateMethod 方法引用注册 // NOPMD UnusedFormalParameter 签名对齐接口
        SQLCaseExpr c = (SQLCaseExpr) e;
        walkExpr(c.getValueExpr(), w, ctx);
        for (SQLCaseExpr.Item item : c.getItems()) {
            walkExpr(item.getConditionExpr(), w, ctx);
            walkExpr(item.getValueExpr(), w, ctx);
        }
        walkExpr(c.getElseExpr(), w, ctx);
    }

    private static void handleBetweenExpr(SQLExpr e, Walker w, Walker.ExprContext ctx) { // NOPMD UnusedPrivateMethod 方法引用注册 // NOPMD UnusedFormalParameter 签名对齐接口
        SQLBetweenExpr b = (SQLBetweenExpr) e;
        walkExpr(b.getTestExpr(), w, ctx);
        walkExpr(b.getBeginExpr(), w, ctx);
        walkExpr(b.getEndExpr(), w, ctx);
    }

    private static void handleIntervalExpr(SQLExpr e, Walker w, Walker.ExprContext ctx) { // NOPMD UnusedPrivateMethod 方法引用注册 // NOPMD UnusedFormalParameter 签名对齐接口
        // INTERVAL 是合法容器（issue #4）：下钻值子表达式，unit 不含可检查结构。
        // ctx 原样透传——INTERVAL 值是外层谓词的一部分，不改变 WHERE/HAVING/ON 语义。
        walkExpr(((SQLIntervalExpr) e).getValue(), w, ctx);
    }

    // ==================== 注册工厂与已知叶子白名单 ====================

    /** 条目工厂：使声明块每个 entry(...) 物理单行（C7），N 由调用处目标类型推断。 */
    private static <N> DispatchRegistry.Entry<N> entry(Class<? extends N> anchor, // NOPMD UnusedPrivateMethod 方法引用注册 // NOPMD UnusedFormalParameter 签名对齐接口
            java.util.function.Predicate<N> guard, DispatchRegistry.Handler<N> handler) {
        return new DispatchRegistry.Entry<N>(anchor, guard, handler);
    }

    /**
     * walkExpr 已知叶子白名单：这些类型本就按叶子处理，不算未知节点（G4）。
     * 一类型一行的 .class 字面量形态是 MetricsDocConsistencyTest 的源文本扫描契约（勿合并行）。
     * 判定谓词为 isInstance 而非精确类匹配：SQLLiteralExpr 是接口，
     * 精确匹配会让其全部实现类（SQLIntegerExpr 等）掉出白名单、unknown 大面积误报。
     * 注：SQLLiteralExpr 为接口，其实现类（SQLDefaultExpr/SQLBooleanExpr 等）在白名单内
     * 构成合法的祖先-后代对——白名单内部不做两两无关断言（不变量 b-iii 豁免，接口
     * isInstance 语义即叶判定机制本身）；条目锚点↔白名单交叉方向由
     * DispatchRegistryInvariantTest 锁定（b-ii）。包私有供该守卫直读。
     */
    static final List<Class<? extends SQLObject>> KNOWN_LEAF_TYPES =
            java.util.Collections.unmodifiableList(
                    Arrays.<Class<? extends SQLObject>>asList(
                            com.alibaba.druid.sql.ast.expr.SQLLiteralExpr.class,
                            com.alibaba.druid.sql.ast.expr.SQLIdentifierExpr.class,
                            com.alibaba.druid.sql.ast.expr.SQLPropertyExpr.class,
                            com.alibaba.druid.sql.ast.expr.SQLVariantRefExpr.class,
                            com.alibaba.druid.sql.ast.expr.SQLAllColumnExpr.class,
                            com.alibaba.druid.sql.ast.expr.SQLDefaultExpr.class,
                            com.alibaba.druid.sql.ast.expr.SQLBooleanExpr.class,
                            com.alibaba.druid.sql.dialect.oracle.ast.expr.OracleOuterExpr.class));

    private static boolean isKnownLeaf(SQLExpr e) {
        for (Class<? extends SQLObject> t : KNOWN_LEAF_TYPES) {
            if (t.isInstance(e)) {
                return true;
            }
        }
        return false;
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

    /**
     * 取表达式的字面量整数值；非字面量返回 null。
     *
     * <p>只认裸 {@code SQLIntegerExpr} 会漏掉等价形态，实测漏判案例：
     * {@code LIMIT 10 OFFSET 20000::bigint}（PG cast，AST 是 {@code PGTypeCastExpr}
     * 包着整数）取不到值 → WH005 静默放过。此处剥掉 cast 包裹后再取整数。</p>
     *
     * <p>实测括号形态（{@code OFFSET (20000)}）Druid 已自行规整为裸 {@code SQLIntegerExpr}，
     * 无需额外处理。</p>
     */
    static Long literalValue(SQLExpr e) {
        SQLExpr inner = unwrapLiteral(e);
        if (inner instanceof SQLIntegerExpr) {
            return ((SQLIntegerExpr) inner).getNumber().longValue();
        }
        return null;
    }

    /**
     * 剥掉类型转换包裹，返回最内层表达式。
     *
     * <p>覆盖两种 cast 节点：标准 {@link SQLCastExpr}（{@code CAST(x AS t)}）与
     * PG 方言 {@code PGTypeCastExpr}（{@code x::t}）。循环而非递归：{@code x::bigint::int8}
     * 这类多重 cast 一层层剥，深度由 SQL 长度自然有界。</p>
     */
    private static SQLExpr unwrapLiteral(SQLExpr e) {
        SQLExpr cur = e;
        while (true) {
            if (cur instanceof SQLCastExpr) {
                cur = ((SQLCastExpr) cur).getExpr();
            } else if (cur instanceof PGTypeCastExpr) {
                cur = ((PGTypeCastExpr) cur).getExpr();
            } else {
                return cur;
            }
            if (cur == null) {
                return null;
            }
        }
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
         * 遍历到一条 DML 语句（UPDATE/DELETE）时回调。
         *
         * <p><b>为什么需要</b>：此前 Walker 只暴露 queryBlock / tableSource / expr 三类回调，
         * DML 语句根本身没有出口，WH001（"无 WHERE 的 UPDATE/DELETE"）只能在自己的
         * {@code check()} 里用 {@code root instanceof} 自行判定——这带来两个盲区：
         * <ol>
         *   <li>PG 数据修改型 CTE（{@code WITH x AS (DELETE FROM t) SELECT ...}）的语句根是
         *       SELECT，其 DML 体在 {@code Entry.getReturningStatement()} 上，
         *       {@code check()} 收到的 root 永远不是 DELETE/UPDATE，WH001 看不到它；</li>
         *   <li>任何将来出现的"DML 嵌在别的语句里"的形态都会重犯同样的错。</li>
         * </ol>
         * 由骨架在分发到 DML 时统一回调，规则不再需要靠 root 类型判断自己"该不该干活"，
         * 与 WH002/WH003 等已经走 Walker 的规则口径一致。</p>
         */
        void onDmlStatement(SQLStatement dml) {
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
