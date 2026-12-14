package io.github.boyingliu01.whaleaudit.rules;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.ast.SQLExpr;
import com.alibaba.druid.sql.ast.SQLObject;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.ast.expr.SQLCastExpr;
import com.alibaba.druid.sql.ast.expr.SQLIntegerExpr;
import com.alibaba.druid.sql.ast.statement.SQLExprTableSource;
import com.alibaba.druid.sql.ast.statement.SQLInsertStatement;
import com.alibaba.druid.sql.ast.statement.SQLJoinTableSource;
import com.alibaba.druid.sql.ast.statement.SQLSelect;
import com.alibaba.druid.sql.ast.statement.SQLSelectQuery;
import com.alibaba.druid.sql.ast.statement.SQLSelectStatement;
import com.alibaba.druid.sql.ast.statement.SQLTableSource;
import com.alibaba.druid.sql.ast.statement.SQLUpdateStatement;
import com.alibaba.druid.sql.ast.statement.SQLDeleteStatement;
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
 * <p>本类只做三件事：</p>
 * <ol>
 *   <li><b>遍历入口</b>（{@code walkStatement / walkQuery / walkQueryNode /
 *       walkTableSource / walkExpr / walkObject}）——对 null 安全，未识别节点计入
 *       覆盖审计（G4）而不下降；</li>
 *   <li><b>规则公共骨架</b>（构建 {@link Violation} 的三个重载、{@link #allDmlStatementTypes()}、
 *       {@link #literalValue}、{@link #collectTableNames}）；</li>
 *   <li><b>已知叶子白名单</b>（{@link #KNOWN_LEAF_TYPES}）。</li>
 * </ol>
 *
 * <p><b>分发表与各锚点的处置动作不在这里</b>：它们在 {@link AstWalker}。
 * 拆分的理由见该类注释 —— 「违规对象长什么样」与「Druid AST 有哪些节点」是两个
 * 完全不同的变化方向，混在一个类里会让「新增一个 AST 节点」看起来像「改规则契约」。</p>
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
     * 目标表与 WHERE，以及 PG 的 {@code UPDATE ... FROM} / {@code DELETE ... USING} /
     * {@code ON CONFLICT} / RETURNING 与附着于 DML 的 CTE（见各 handler）。
     * SELECT 列表表达式不进入 onExpr（WH002 自行扫描 select items）。
     */
    static void walkStatement(SQLStatement root, Walker w) {
        if (root == null) {
            return;
        }
        if (!AstWalker.STATEMENT_DISPATCH.dispatch(root, w, Walker.ExprContext.OTHER)) {
            // 未识别的语句根（DDL/方言语句等）：规则不下钻，计入覆盖审计（G4）
            RuleAuditHook.notifyUnknownNode(root.getClass());
        }
    }

    static void walkQuery(SQLSelect select, Walker w) {
        if (select == null) {
            return;
        }
        walkWithClause(select.getWithSubQuery(), w);
        walkQueryNode(select.getQuery(), w);
    }

    /**
     * 下钻 WITH 子句（{@code WITH ... AS (...)}）的每个子查询定义。
     *
     * <p><b>为什么必须在这里下钻</b>：Druid 把 WITH 子句挂在 {@link SQLSelect#getWithSubQuery()}
     * 与 DML 语句的 {@code getWith()} 上，而 {@code SQLSelectQuery} 一侧完全看不到它。
     * 遍历骨架原先只走 {@code select.getQuery()}，于是
     * {@code WITH x AS (SELECT * FROM t) SELECT id FROM x} 里的 CTE 体既不被规则判定、
     * 也不产生 unknownNodes 计数——属于"静默漏判"（规则以为检查过了，实际从未执行）。
     * 挂在 SELECT 与 DML 两个入口可以覆盖全部形态：SELECT 根、INSERT-SELECT 的查询体、
     * 子查询表源、IN/EXISTS 子查询、UNION 分支，以及 PG {@code WITH ... UPDATE/DELETE/INSERT}。</p>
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
    static void walkWithClause(SQLWithSubqueryClause with, Walker w) {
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
        if (!AstWalker.QUERY_DISPATCH.dispatch(q, w, Walker.ExprContext.OTHER)) {
            // 未识别的查询节点：不下降，计入覆盖审计（G4）
            RuleAuditHook.notifyUnknownNode(q.getClass());
        }
    }

    static void walkTableSource(SQLTableSource ts, Walker w) {
        if (ts == null) {
            return;
        }
        w.onTableSource(ts);
        if (!AstWalker.TABLE_SOURCE_DISPATCH.dispatch(ts, w, Walker.ExprContext.OTHER)) {
            // 未识别的表源：不下降，计入覆盖审计（G4）
            RuleAuditHook.notifyUnknownNode(ts.getClass());
        }
    }

    /**
     * 深度遍历表达式树（含子查询）。PG {@code ::type}（PGTypeCastExpr 继承 SQLCastExpr）
     * 经 CAST 条目下钻内部表达式；未登记的方言节点按叶子处理——它们不持有需要下降的
     * 子结构（或其子结构是列引用）。默认上下文为 OTHER；WHERE/HAVING/ON 入口由遍历骨架
     * 显式指定并向下传递（F4）。
     */
    static void walkExpr(SQLExpr e, Walker w) {
        walkExpr(e, w, Walker.ExprContext.OTHER);
    }

    /**
     * 带显式上下文遍历表达式。<b>包私有而非 private</b>：{@link AstWalker} 的处置动作
     * 需要原样透传上下文（例如 INTERVAL 值属于外层谓词的一部分）。
     */
    static void walkExpr(SQLExpr e, Walker w, Walker.ExprContext ctx) {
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
        if (!AstWalker.EXPR_DISPATCH.dispatch(e, w, ctx) && !isKnownLeaf(e)) {
            // 未识别的容器节点：不下降（宁可漏判走观测），计入覆盖审计（G4）。
            // 已知叶子（字面量/列引用/占位符等）本就无需下钻，不计。
            RuleAuditHook.notifyUnknownNode(e.getClass());
        }
    }

    // ==================== 已知叶子白名单 ====================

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

        /**
         * 本次遍历的方言：<b>方言为门</b>的行为（PG 专属的下钻点）据此开关。
         *
         * <p>为什么遍历器要带方言：遍历骨架里有些下钻点是 PG 语法独有的
         * （DML 上的 WITH 子句、UPDATE 的 SET 值表达式），把它们对所有方言一并打开
         * 会改变 MySQL 的判定结论（实测 {@code WITH c AS (SELECT * FROM t) UPDATE t SET ...}
         * 会多出一条 WH002），违反「MySQL 零回归」。方言由规则在 {@code check} 里
         * 传入（{@code DbType dbType} 参数），遍历骨架不自行猜测。</p>
         *
         * <p>null 表示未知方言：按「非 PG」处理（保守，只保留旧行为）。</p>
         */
        private final DbType dbType;

        /** 当前表达式上下文：walkExpr 进入回调前设置、退出后恢复 */
        private ExprContext exprContext = ExprContext.OTHER;

        Walker() {
            this(null);
        }

        Walker(DbType dbType) {
            this.dbType = dbType;
        }

        /** 当前方言；null 表示未知。 */
        DbType dbType() {
            return dbType;
        }

        /** 是否 PostgreSQL 方言（PG 专属下钻点只对 PG 开放）。 */
        boolean isPostgresqlDialect() {
            return dbType == DbType.postgresql;
        }

        final ExprContext currentExprContext() {
            return exprContext;
        }

        /** 表达式访问（每个节点一次，子节点访问前） */
        void onExpr(SQLExpr e) {
            // 钩子方法：规则按需覆写，基类不做事
        }

        /** 语句根访问（DML：SELECT/INSERT/UPDATE/DELETE 的语句节点本身） */
        void onDmlStatement(SQLStatement st) {
            // 钩子方法：规则按需覆写，基类不做事
        }

        /** 查询块访问 */
        void onQueryBlock(com.alibaba.druid.sql.ast.statement.SQLSelectQueryBlock block) {
            // 钩子方法：规则按需覆写，基类不做事
        }

        /** 表源访问（含已知叶子表源） */
        void onTableSource(SQLTableSource ts) {
            // 钩子方法：规则按需覆写，基类不做事
        }

        /** 表达式上下文（WHERE/HAVING/ON 等），规则据此缩小判定范围 */
        enum ExprContext {
            /** 通用位置（SELECT 投影、UPDATE SET 等） */
            OTHER,
            /** WHERE 条件 */
            WHERE,
            /** HAVING 条件 */
            HAVING,
            /** JOIN ON 条件 */
            ON
        }
    }
}
