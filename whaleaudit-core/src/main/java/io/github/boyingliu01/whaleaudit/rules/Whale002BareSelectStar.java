package io.github.boyingliu01.whaleaudit.rules;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.ast.SQLExpr;
import com.alibaba.druid.sql.ast.SQLObject;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.ast.expr.SQLAllColumnExpr;
import com.alibaba.druid.sql.ast.expr.SQLIdentifierExpr;
import com.alibaba.druid.sql.ast.expr.SQLPropertyExpr;
import com.alibaba.druid.sql.ast.statement.SQLDeleteStatement;
import com.alibaba.druid.sql.ast.statement.SQLExprTableSource;
import com.alibaba.druid.sql.ast.statement.SQLInsertStatement;
import com.alibaba.druid.sql.ast.statement.SQLJoinTableSource;
import com.alibaba.druid.sql.ast.statement.SQLSelectItem;
import com.alibaba.druid.sql.ast.statement.SQLSelectQuery;
import com.alibaba.druid.sql.ast.statement.SQLSelectQueryBlock;
import com.alibaba.druid.sql.ast.statement.SQLSelectStatement;
import com.alibaba.druid.sql.ast.statement.SQLSubqueryTableSource;
import com.alibaba.druid.sql.ast.statement.SQLTableSource;
import com.alibaba.druid.sql.ast.statement.SQLUnionQuery;
import com.alibaba.druid.sql.ast.statement.SQLUnionQueryTableSource;
import com.alibaba.druid.sql.ast.statement.SQLUpdateStatement;
import com.alibaba.druid.sql.ast.statement.SQLWithSubqueryClause;
import com.alibaba.druid.sql.dialect.postgresql.ast.stmt.PGDeleteStatement;
import com.alibaba.druid.sql.dialect.postgresql.ast.stmt.PGInsertStatement;
import com.alibaba.druid.sql.dialect.postgresql.ast.stmt.PGUpdateStatement;
import io.github.boyingliu01.whaleaudit.api.RuleConfig;
import io.github.boyingliu01.whaleaudit.api.WhaleRule;
import io.github.boyingliu01.whaleaudit.api.Violation;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * WH002 裸 SELECT *（按开发规范原文精确对齐）。
 *
 * <h3>一、规范依据</h3>
 * <p>Oracle 4061 §4.4【强制】：禁止 {@code SELECT *}，特别是在程序代码内部；需要查询全部列时也需列出字段名。
 * <b>Note：如果有子查询，而且子查询有列名的，可以使用 "select *"</b>（样例见 §4.19 分页场景）。</p>
 * <p>PostgreSQL 121316【强制】、MySQL 4064【强制】给出同一例外：对子查询结果集的外层嵌套查询可用 {@code select *}。</p>
 * <p>三份规范豁免理由同源：<b>列名由内层显式决定 ⇒ 外层 {@code *} 可控</b>。因此本规则不按"内层/外层"
 * 分层判定（规范中无该维度），而按 FROM 数据源形态判定。</p>
 *
 * <h3>二、判定口径</h3>
 * <ol>
 *   <li><b>限定星号 {@code t.*}</b>（设计 DR-009）：owner 解析到<b>真实表</b> ⇒ 违规（等价于 {@code SELECT *}）；
 *       owner 解析到<b>子查询别名</b> ⇒ 豁免（否则会误伤 4061 §4.19 的正例 {@code SELECT A.*}）。</li>
 *   <li><b>裸 {@code *}</b>：所在查询块 FROM 无子查询（裸表 / 裸表 JOIN / 无 FROM）⇒ 违规；
 *       FROM 含子查询时，仅当<b>全部</b>子查询块都"有列名"（投影中不含裸 {@code *}）才豁免。</li>
 * </ol>
 * <p>每个 star site 独立判定、独立计数；外层判定只读自身 FROM 子树，不读取内层结论，故不会重复计数。</p>
 *
 * <h3>三、与旧口径的差异（均为规范对齐）</h3>
 * <ul>
 *   <li><b>收紧</b>：真实表的 {@code t.*} 由豁免改为违规（DR-009）。</li>
 *   <li><b>放宽</b>：子查询包装层的裸 {@code *} 由违规改为豁免（规范 4.4 Note，<b>规范正例纠正</b>）。</li>
 *   <li><b>补漏</b>：投影列表 / GROUP BY / ORDER BY 中的子查询此前完全不被遍历（{@code AstWalker} 修复）。</li>
 * </ul>
 *
 * <p><b>RETURNING 子句</b>：{@code UPDATE/INSERT/DELETE ... RETURNING *} 的投影挂在 DML 语句根上，
 * 不产生 select item，故单独判定（见 {@link #returningList}）。</p>
 */
public class Whale002BareSelectStar implements WhaleRule {

    public static final String ID = "WH002";

    /** SELECT 投影列表的告警文案（金样固化，勿改）。 */
    private static final String MSG_SELECT_LIST = "SELECT 列表存在裸 *（未指定列清单），建议改为显式列";

    /** RETURNING 投影列表的告警文案（指向 RETURNING 子句，别让运维去找 SELECT 列表）。 */
    private static final String MSG_RETURNING = "RETURNING 列表存在裸 *（未指定列清单），建议改为显式列";

    @Override
    public String id() {
        return ID;
    }

    @Override
    public Set<Class<? extends SQLObject>> nodeTypes() {
        // SELECT / INSERT-SELECT / UPDATE / DELETE 中的子查询都可能带 SELECT *
        Set<Class<? extends SQLObject>> s = new LinkedHashSet<Class<? extends SQLObject>>();
        s.add(SQLSelectStatement.class);
        s.add(SQLInsertStatement.class);
        s.add(SQLUpdateStatement.class);
        s.add(SQLDeleteStatement.class);
        return s;
    }

    @Override
    public List<Violation> check(SQLStatement root, DbType dbType, RuleConfig cfg) {
        final List<Violation> violations = new ArrayList<Violation>();
        final Set<String> cteNames = collectCteNames(root);
        RuleSupport.walkStatement(root, new RuleSupport.Walker(dbType) {
            @Override
            void onQueryBlock(SQLSelectQueryBlock block) {
                collectSelectListViolations(block, cfg, dbType, cteNames, violations);
            }
        });
        for (SQLExpr returning : returningList(root)) {
            addIfBareStar(returning, MSG_RETURNING, cfg, dbType, violations);
        }
        return violations;
    }

    /** 扫描一个查询块的投影列表，收集违规（从 check 拆出以保持嵌套层级 ≤4）。 */
    private static void collectSelectListViolations(SQLSelectQueryBlock block, RuleConfig cfg,
                                                    DbType dbType, Set<String> cteNames,
                                                    List<Violation> violations) {
        for (SQLSelectItem item : block.getSelectList()) {
            if (isViolation(block, item.getExpr(), cteNames)) {
                violations.add(RuleSupport.violation(ID, cfg, dbType, MSG_SELECT_LIST));
            }
        }
    }

    // ==================== 判定核心（设计 §4.2） ====================

    /**
     * 单个投影表达式在其所在查询块中是否违规。
     *
     * @param block 该投影所属的查询块（判定只依赖它，与块如何被到达无关）
     * @param expr  投影表达式
     * @return true = 违规
     */
    private static boolean isViolation(SQLSelectQueryBlock block, SQLExpr expr, Set<String> cteNames) {
        if (!(expr instanceof SQLAllColumnExpr)) {
            return false;
        }
        SQLAllColumnExpr star = (SQLAllColumnExpr) expr;
        return star.getOwner() != null
                ? isQualifiedStarViolation(block, star, cteNames)
                : isBareStarViolation(block);
    }

    /** 限定星号：owner 指向真实表才违规（DR-009）；指向子查询/CTE 别名豁免。 */
    private static boolean isQualifiedStarViolation(SQLSelectQueryBlock block, SQLAllColumnExpr star,
                                                    Set<String> cteNames) {
        return ownerKind(block, star.getOwner(), cteNames) == OwnerKind.REAL_TABLE;
    }

    /**
     * 裸星号：FROM 无子查询 ⇒ 违规；FROM 含子查询时，任一子查询块"无列名" ⇒ 违规。
     */
    private static boolean isBareStarViolation(SQLSelectQueryBlock block) {
        // FROM 里只要还有一个真实表，其列名就仍不受内层控制 ⇒ 不豁免。
        // 例：FROM t, (SELECT a FROM x) s —— s 有列名，但 t 的全部列仍会经 * 流出。
        return hasRealTable(block.getFrom()) || !allSubqueryBlocksExplicit(subqueryBlocks(block.getFrom()));
    }

    /**
     * FROM 子树中是否存在**真实表**。
     *
     * <p><b>不排除 CTE 引用——这是有意的保守取舍，不是遗漏，请勿"修复"。</b>
     * {@code SQLExprTableSource} 既表示真实表也表示 CTE 引用（见 {@link #matchesTableName}），
     * 本方法按"真实表"对待 CTE，因此 {@code WITH c AS (...) SELECT * FROM c, (SELECT a FROM x) s}
     * 会被判违规。</p>
     *
     * <p><b>为什么不做得更精确</b>：要区分二者需要 CTE 的词法作用域与同名遮蔽分析（嵌套 WITH、
     * 同名 CTE 遮蔽外层对象），成本远高于收益；而误判方向是"多报"——用户看到告警后显式列名即可，
     * 不会造成漏检。方向与项目既定原则一致：「宁可漏判走观测计数，不可误判」
     * （见 {@code AstWalker} 类注释），此处是同一原则在 CTE 上的具体体现。</p>
     *
     * <p>相关：{@link #matchesTableName} 在判定**限定星号 owner** 时是会排除 CTE 的
     * （那里能精确命中，且误判会直接误伤 §4.19 正例）。两处口径不同源于判定对象不同，
     * 不是不一致。</p>
     */
    private static boolean hasRealTable(SQLTableSource ts) {
        if (ts == null) {
            return false;
        }
        if (ts instanceof SQLJoinTableSource) {
            SQLJoinTableSource j = (SQLJoinTableSource) ts;
            return hasRealTable(j.getLeft()) || hasRealTable(j.getRight());
        }
        return ts instanceof SQLExprTableSource;
    }

    /**
     * 给定 FROM 子查询块列表，是否全部"有列名"。
     *
     * <p>空列表（FROM 为真实表 / 裸表 JOIN / 无 FROM）返回 false——这类形态没有"内层列名可控"
     * 的依据，裸星号一律违规。这是规范 4061 §4.4「即使需要查询表中的所有列时，也需列出所有的字段名」
     * 的直接要求。</p>
     */
    private static boolean allSubqueryBlocksExplicit(List<SQLSelectQueryBlock> subs) {
        if (subs.isEmpty()) {
            return false;
        }
        for (SQLSelectQueryBlock sub : subs) {
            if (!isExplicit(sub)) {
                return false;
            }
        }
        return true;
    }

    /**
     * 查询块是否"有列名"（设计 P3，宽松口径 DR-007）：投影中不存在裸 {@code *}。
     *
     * <p>常量投影（{@code SELECT 1}）也算有列名——规范原文只要求"子查询有列名"，未对常量设限；
     * 把常量判为无列名属于规则自创语义，会产生规范未要求的告警。</p>
     */
    private static boolean isExplicit(SQLSelectQueryBlock block) {
        for (SQLSelectItem item : block.getSelectList()) {
            SQLExpr e = item.getExpr();
            if (e instanceof SQLAllColumnExpr && ((SQLAllColumnExpr) e).getOwner() == null) {
                return false;
            }
        }
        return true;
    }

    /** 限定星号的 owner 指向类型（设计 P4）。 */
    private enum OwnerKind {
        /** 指向真实表：{@code SELECT t.*} 等价于 {@code SELECT *} ⇒ 违规 */
        REAL_TABLE,
        /** 指向子查询别名：列名由内层决定 ⇒ 豁免 */
        SUBQUERY,
        /** 无法在 FROM 中定位（如跨层引用、函数别名）⇒ 保守豁免，避免误报 */
        UNKNOWN
    }

    private static OwnerKind ownerKind(SQLSelectQueryBlock block, SQLObject owner, Set<String> cteNames) {
        String name = ownerName(owner);
        if (name == null) {
            return OwnerKind.UNKNOWN;
        }
        return lookupOwner(block.getFrom(), name, cteNames);
    }

    /**
     * 收集语句内全部 CTE 名（大写归一）：SELECT 的 WITH 挂在 {@code SQLSelect.getWithSubQuery()} 上。
     * 用于把 {@code FROM cteName} 与真实表区分开。
     */
    private static Set<String> collectCteNames(SQLStatement root) {
        SQLWithSubqueryClause with = withClauseOf(root);
        if (with == null) {
            return Collections.emptySet();
        }
        Set<String> names = new HashSet<String>();
        for (SQLWithSubqueryClause.Entry entry : with.getEntries()) {
            names.add(RuleConfig.stripIdentifierQuotes(entry.getAlias())
                    .toUpperCase(java.util.Locale.ROOT));
        }
        return names;
    }

    /**
     * 取语句根挂载的 WITH 子句。
     *
     * <p><b>两处挂载点</b>：SELECT 的 WITH 在 {@code SQLSelect.getWithSubQuery()}，
     * 而 DML 的 WITH 在语句自身的 {@code getWith()}（{@code WITH c AS (...) UPDATE ...}）。
     * 只处理前者会让 DML 语句里的 CTE 名漏收，`FROM c` 又会被当成真实表而误报——
     * 与 SELECT 侧同一缺陷。</p>
     */
    private static SQLWithSubqueryClause withClauseOf(SQLStatement root) {
        if (root instanceof SQLSelectStatement) {
            return ((SQLSelectStatement) root).getSelect().getWithSubQuery();
        }
        if (root instanceof SQLUpdateStatement) {
            return ((SQLUpdateStatement) root).getWith();
        }
        if (root instanceof SQLDeleteStatement) {
            return ((SQLDeleteStatement) root).getWith();
        }
        if (root instanceof SQLInsertStatement) {
            return ((SQLInsertStatement) root).getWith();
        }
        return null;
    }

    /** 取 owner 的标识符名；{@code schema.t} 形式取最右段。 */
    private static String ownerName(SQLObject owner) {
        if (owner instanceof SQLPropertyExpr) {
            return ((SQLPropertyExpr) owner).getName();
        }
        if (owner instanceof SQLIdentifierExpr) {
            return ((SQLIdentifierExpr) owner).getName();
        }
        return null;
    }

    /** 在 FROM 树中按别名或表名定位 owner 指向的数据源。 */
    private static OwnerKind lookupOwner(SQLTableSource ts, String name, Set<String> cteNames) {
        if (ts instanceof SQLJoinTableSource) {
            return lookupInJoin((SQLJoinTableSource) ts, name, cteNames);
        }
        return kindOfSingleSource(ts, name, cteNames);
    }

    /** 单个表源的 owner 归属判定：别名命中优先，其次真实表名。 */
    private static OwnerKind kindOfSingleSource(SQLTableSource ts, String name, Set<String> cteNames) {
        if (ts == null) {
            return OwnerKind.UNKNOWN;
        }
        if (matches(ts.getAlias(), name)) {
            return ts instanceof SQLExprTableSource ? OwnerKind.REAL_TABLE : OwnerKind.SUBQUERY;
        }
        return matchesTableName(ts, name, cteNames) ? OwnerKind.REAL_TABLE : OwnerKind.UNKNOWN;
    }

    /**
     * 表名命中且**不是** CTE 引用才算真实表。
     *
     * <p><b>为什么必须排除 CTE</b>（实测）：{@code WITH c AS (SELECT id FROM t) SELECT c.* FROM c}
     * 中 {@code FROM c} 在 Druid 里是 {@link SQLExprTableSource}（表名 {@code c}），与真实表同型。
     * 不排除会把 CTE 别名误判为真实表而误报——而 CTE 的列名恰恰由 CTE 体显式决定，属规范豁免范畴。</p>
     */
    private static boolean matchesTableName(SQLTableSource ts, String name, Set<String> cteNames) {
        if (!(ts instanceof SQLExprTableSource)) {
            return false;
        }
        String tableName = ((SQLExprTableSource) ts).getTableName();
        return !cteNames.contains(RuleConfig.stripIdentifierQuotes(tableName).toUpperCase(java.util.Locale.ROOT))
                && matches(tableName, name);
    }

    /** JOIN：先查左子树，未命中再查右子树。 */
    private static OwnerKind lookupInJoin(SQLJoinTableSource j, String name, Set<String> cteNames) {
        OwnerKind left = lookupOwner(j.getLeft(), name, cteNames);
        return left == OwnerKind.UNKNOWN ? lookupOwner(j.getRight(), name, cteNames) : left;
    }

    /**
     * 标识符比较：剥引用符后大小写不敏感。
     *
     * <p><b>为什么必须剥引用符</b>（实测）：Druid 对 {@code "t".*} 的 owner 与 {@code FROM "Template" "t"}
     * 的别名都**保留双引号**（{@code getName()="\"t\""}、{@code getAlias()="\"t\""}），
     * 直接 {@code equalsIgnoreCase} 会判不相等 → owner 落到 UNKNOWN → 本该判违规的真实表 {@code t.*} 被放过。
     * Prisma / Hibernate 生成的 PG SQL 恒带双引号，不归一化等于对这类项目整体失效。
     * 复用 {@link RuleConfig#stripIdentifierQuotes(String)}，与表名白名单同一套归一化口径。</p>
     */
    private static boolean matches(String candidate, String name) {
        return candidate != null
                && RuleConfig.stripIdentifierQuotes(candidate)
                        .equalsIgnoreCase(RuleConfig.stripIdentifierQuotes(name));
    }

    /**
     * FROM 子树中承载的全部子查询叶子查询块（设计 P2）。
     *
     * <p>只关心"FROM 里有没有子查询、它们是否有列名"，与 owner 判定（P4）互不依赖。</p>
     */
    private static List<SQLSelectQueryBlock> subqueryBlocks(SQLTableSource ts) {
        if (ts == null) {
            return Collections.emptyList();
        }
        List<SQLSelectQueryBlock> out = new ArrayList<SQLSelectQueryBlock>();
        collectSubqueryBlocks(ts, out);
        return out;
    }

    /**
     * 把 FROM 子树中的子查询叶子块收集进 {@code out}（设计 P2 的递归实现）。
     *
     * <p>拆成「JOIN 分派 / 单个表源分派」两层，使每个方法的分支数保持在可读范围：
     * 原来的单方法写法把四种表源类型的分派与两种查询表达式展开混在一起，圈复杂度达 11。</p>
     */
    private static void collectSubqueryBlocks(SQLTableSource ts, List<SQLSelectQueryBlock> out) {
        if (ts instanceof SQLJoinTableSource) {
            SQLJoinTableSource j = (SQLJoinTableSource) ts;
            collectSubqueryBlocks(j.getLeft(), out);
            collectSubqueryBlocks(j.getRight(), out);
            return;
        }
        collectLeaves(subQueryOf(ts), out);
    }

    /** 单个（非 JOIN）表源承载的查询表达式；真实表返回 null。 */
    private static SQLSelectQuery subQueryOf(SQLTableSource ts) {
        if (ts instanceof SQLSubqueryTableSource) {
            return ((SQLSubqueryTableSource) ts).getSelect().getQuery();
        }
        if (ts instanceof SQLUnionQueryTableSource) {
            return ((SQLUnionQueryTableSource) ts).getUnion();
        }
        return null;
    }

    /** 查询表达式展开为叶子查询块（设计 P1）：UNION 递归展开到各分支。 */
    private static void collectLeaves(SQLSelectQuery q, List<SQLSelectQueryBlock> out) {
        if (q instanceof SQLSelectQueryBlock) {
            out.add((SQLSelectQueryBlock) q);
            return;
        }
        if (q instanceof SQLUnionQuery) {
            SQLUnionQuery u = (SQLUnionQuery) q;
            collectLeaves(u.getLeft(), out);
            collectLeaves(u.getRight(), out);
        }
    }

    // ==================== RETURNING 子句 ====================

    /**
     * RETURNING 子句里的裸 {@code *} 检查。
     *
     * <p><b>为什么单独处理</b>：{@code RETURNING *} 的投影位于 DML 语句根上
     * （{@code PGUpdateStatement.getReturning()} 等），不产生 {@code SQLSelectQueryBlock}，
     * 因此上面的 {@code onQueryBlock} 回调永远看不到它——{@code UPDATE ... RETURNING *}
     * 此前完全静默。实测 Druid 1.2.25 能正常解析并保留该列表
     * （{@code getReturning()} 返回 {@code [*]}），所以这是可检的，不是不可避免的盲区。</p>
     *
     * <p><b>各方言 API 形态不一致</b>（实测）：{@code PGUpdateStatement.getReturning()} 返回
     * {@code List<SQLExpr>}（惰性初始化，永不为 null）；{@code PGInsertStatement.getReturning()}
     * 返回单个 {@code SQLExpr}（无 RETURNING 时为 null）；{@code PGDeleteStatement} 只有
     * {@code isReturning()} 布尔位——见 {@link #addDeleteReturning}。</p>
     */
    private static List<SQLExpr> returningList(SQLStatement root) {
        List<SQLExpr> out = new ArrayList<SQLExpr>();
        if (root instanceof PGUpdateStatement) {
            out.addAll(((PGUpdateStatement) root).getReturning());
        } else if (root instanceof PGInsertStatement) {
            SQLExpr single = ((PGInsertStatement) root).getReturning();
            if (single != null) {
                out.add(single);
            }
        } else if (root instanceof PGDeleteStatement) {
            addDeleteReturning(out, (PGDeleteStatement) root);
        }
        return out;
    }

    /**
     * DELETE 的 RETURNING 投影（实测 Druid 1.2.25 的形状限制）。
     *
     * <p>{@code PGDeleteStatement} 没有结构化投影访问器，只有 {@code isReturning()} 布尔位。
     * 但该布尔位足以定位裸 {@code *}：Druid 的 PG 解析器对 DELETE 的 RETURNING
     * <b>只接受</b> {@code RETURNING *}——{@code RETURNING id}、{@code RETURNING t.*}、
     * {@code RETURNING *, id} 一律直接解析失败（走 RETURNING 剥离恢复，RETURNING 不参与规则）。
     * 因此 {@code isReturning()} 为 true ⟺ 源码里是裸 {@code *}。</p>
     *
     * <p><b>版本兼容性</b>：该推断对 Druid 1.2.25–1.2.28（本仓 {@code druid.version} 所在区间）
     * 成立——即「DELETE RETURNING 只接受裸 {@code *}」。
     * Druid 一旦支持了 DELETE 的 RETURNING 列清单，{@code isReturning()} 仍为 true 但
     * 源码未必是裸 {@code *}，本方法会<b>误报</b>（方向是误报，不是漏报）。</p>
     *
     * <p><b>护栏</b>：该推断由 {@code ReturningMatrixTest} 的 delete-returning-columns 行
     * 反证保护，而该测试是 {@code mvn verify} 的常规单元测试（不在需要额外开关的
     * 集成测试里）——Druid 升级后若 DELETE 支持了列清单，该行会先红（预期结局从
     * 「剥离恢复」变为「直接解析」），构建失败而不是发版后才误报。</p>
     */
    private static void addDeleteReturning(List<SQLExpr> out, PGDeleteStatement stmt) {
        if (stmt.isReturning()) {
            // Druid 只留了布尔位，投影本身无处可取：按裸 * 建一个占位投影走统一判定路径
            out.add(new SQLAllColumnExpr());
        }
    }

    /** RETURNING 投影是裸 {@code *} 则记一条违规 */
    private static void addIfBareStar(SQLExpr expr, String message, RuleConfig cfg, DbType dbType,
                                      List<Violation> violations) {
        if (expr instanceof SQLAllColumnExpr && ((SQLAllColumnExpr) expr).getOwner() == null) {
            violations.add(RuleSupport.violation(ID, cfg, dbType, message));
        }
    }
}
