package io.github.boyingliu01.whaleaudit.attribution;

import com.alibaba.druid.DbType;
import io.github.boyingliu01.whaleaudit.api.MarkingMetricsSink;
import com.alibaba.druid.sql.SQLUtils;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.ast.statement.SQLSelect;
import com.alibaba.druid.sql.ast.statement.SQLSelectStatement;
import com.alibaba.druid.sql.ast.statement.SQLWithSubqueryClause;
import io.github.boyingliu01.whaleaudit.sql.SqlTailAnchor;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * SQL 染色：把归因信息以注释形式追加到 SQL，让数据库侧的慢日志也能认领这条 SQL。
 *
 * <p><b>标记插在哪</b>：PostgreSQL 走锚点规则（尾分号之前 / 尾部注释之前 / 末尾），
 * 规则见 {@link SqlTailAnchor}。直接拼末尾会在「SQL 以行注释收尾」时让标记被行注释吞掉
 * ——染了等于没染。</p>
 *
 * <p><b>为什么锚点只对 PostgreSQL 生效</b>：锚点会改变发往数据库的 SQL 文本。
 * MySQL/MariaDB 是既有部署方，它们的染色文本必须逐字不变（INV-1），
 * 因此这两个方言保持 0.6.x 的「追加到末尾」语义不变；
 * 把 MySQL 切到锚点是一次独立的行为变更，需要单独评审与放行，
 * 不能夹带在「PG 一等公民」这次发布里。方言门见 {@link #usesAnchoredSemantics(DbType)}。</p>
 *
 * <p><b>要不要染色的判断依据</b>：
 * <ul>
 *   <li>它<b>只是注释</b>。实测（Druid 1.2.25）在 mysql / oracle / postgresql 三个方言下，
 *       追加注释后参数化指纹不变；H2 上 Statement 与 PreparedStatement 两条路径均能正常执行。
 *       1.2.28 起 PG/Oracle 的参数化输出会保留注释，指纹不变由
 *       {@code SqlParser.normalizeForDialect} 剥离本工具标记来保证（见 {@code OwnMarkerStripper}）。</li>
 *   <li>但它<b>改写了业务 SQL</b>。一旦目标库不接受该注释形态（方言差异、特殊语法），
 *       就是生产事故。所以 {@code marking.enabled} <b>默认关闭</b>，
 *       归因（只写日志）与染色（改 SQL）是两个独立开关。</li>
 * </ul>
 *
 * <p><b>绝不注入高熵值</b>——本类最重要的约束。京东的同类方案会注入 {@code traceId}，
 * 而 {@code traceId} 每个请求都不同。JDBC 预编译缓存的键就是 SQL 文本，
 * 文本每请求变化会导致缓存命中率归零，并可能打满 MySQL {@code max_prepared_stmt_count}（默认 16384）。
 * 京东有完整 APM 生态，付这个代价是它的选择；本项目只需要「定位到哪个方法」，
 * 因此只注入<b>对同一模板恒定</b>的 {@code 类名#方法名}，并把「禁止高熵」做成运行时拦截
 * （{@link #HIGH_ENTROPY_PATTERNS}），而不是只写在文档里。
 *
 * <p><b>全部 fail-open</b>：任何异常都返回原始 SQL 或「不染色」，绝不上抛。
 */
public final class SqlMarking {

    /** 本工具注入的注释前缀。幂等判断与外部识别都依赖它。 */
    private static final String MARKER_PREFIX = "/* whaleAudit: ";

    /** 标记前缀中的标签部分（幂等判定按它定位内容起点）。 */
    private static final String MARKER_LABEL = "whaleAudit:";

    /** 注释后缀 */
    private static final String MARKER_SUFFIX = " */";

    /** 默认最大归因文本长度：够放下列名+方法名，又不至于让注释过长。 */
    public static final int DEFAULT_MAX_LENGTH = 200;

    /** 默认方言白名单：只含 mysql。实测三方言都安全，但保守起步。 */
    private static final List<DbType> DEFAULT_DIALECTS =
            Collections.unmodifiableList(Collections.singletonList(DbType.mysql));

    /** 默认走锚点语义的方言：只有 postgresql（issue #15 的灰度口径）。 */
    private static final List<DbType> DEFAULT_ANCHOR_DIALECTS =
            Collections.unmodifiableList(Collections.singletonList(DbType.postgresql));

    /**
     * 幂等检测用的标记注释形态。
     *
     * <p>用严格的「只允许注释内有非 {@code *} 字符」的正则，而不是 {@code contains}，
     * 因为业务 SQL 自己可能恰好包含同样文本。是否算「已染色」由
     * {@link #isAlreadyMarked} 另行判定——它既要确认标记后面没有别的代码，
     * 也要确认注释内容形如本工具注入的归因文本（见 {@link #isOwnMarkerText}）。</p>
     */
    private static final Pattern MARKER_COMMENT =
            Pattern.compile("/\\*\\s*whaleAudit:\\s*[^*]*\\*/");

    /**
     * 既有方言的幂等判定：标记必须位于<b>文本末尾</b>（其后只允许空白）。
     *
     * <p>这是 0.6.x 的原判定：染色总是把标记追加到末尾，因此「末尾是标记」就等价于
     * 「已染色」。MySQL/MariaDB 保持这条判定（逐字不变），PostgreSQL 走锚点语义，
     * 标记可能落在尾分号或尾部注释之前，需要另一套判定。</p>
     */
    private static final Pattern LEGACY_ALREADY_MARKED =
            Pattern.compile("(?s)/\\*\\s*whaleAudit:\\s*[^*]*\\*/\\s*$");

    /**
     * 高熵值模式：命中任何一条即拒绝染色。
     *
     * <p>三条分别对应最常见的「每请求不同」的值：
     * <ol>
     *   <li><b>UUID</b>：{@code 8-4-4-4-12} 十六进制，如 traceId、请求 ID；</li>
     *   <li><b>长数字串</b>：10 位以上（时间戳、雪花 ID）；</li>
     *   <li><b>长十六进制串</b>：16 位以上（哈希、签名片段）。</li>
     * </ol>
     *
     * <p>反过来，合法的归因文本（{@code com.x.OrderDao#findByUser}）不会命中任何一条：
     * 类名里不会出现 10 位连续数字，方法名也不会。
     */
    private static final Pattern[] HIGH_ENTROPY_PATTERNS = {
            Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}"),
            Pattern.compile("\\d{10,}"),
            Pattern.compile("[0-9a-fA-F]{16,}"),
    };

    /**
     * 归因文本的字符白名单：只允许标识符合法字符与 {@code #}。
     *
     * <p>为什么必须校验：归因文本会被拼进 SQL 注释。若类名里混入 {@code *&#47;}、换行或引号，
     * 轻则注释被提前闭合，重则改变 SQL 语义（注释逃逸）。这是「拼接」最经典的安全坑，
     * 必须在拼接前证明文本安全，而不是依靠「类名一般不会有怪字符」这种假设。
     */
    private static final Pattern SAFE_TEXT = Pattern.compile("[A-Za-z0-9_$.]+#[A-Za-z0-9_$]+");

    private final boolean enabled;
    private final boolean allowNonSelect;
    private final List<DbType> dialects;
    private final int maxLength;
    private final SafeMetrics metrics;

    /** 走锚点语义的方言集（issue #15）。 */
    private final List<DbType> anchorDialects;

    /** 默认构造：关闭状态（安全默认），仅在显式开启时才会染色。 */
    public SqlMarking() {
        this(false, false, DEFAULT_DIALECTS, DEFAULT_MAX_LENGTH, MarkingMetricsSink.NOOP);
    }

    /**
     * @param enabled       是否启用染色
     * @param allowNonSelect 是否允许对非 SELECT 语句染色（默认 {@code false}）
     * @param dialects      允许染色的方言白名单
     * @param maxLength     归因文本最大长度
     * @param metrics       指标汇点
     */
    public SqlMarking(boolean enabled, boolean allowNonSelect, List<DbType> dialects,
                      int maxLength, MarkingMetricsSink metrics) {
        this(enabled, allowNonSelect, dialects, maxLength, metrics, DEFAULT_ANCHOR_DIALECTS);
    }

    /**
     * 全参构造：额外指定**走锚点语义的方言集**（issue #15）。
     *
     * <p>锚点语义把标记插在尾分号之前 / 尾部注释之前，使标记在数据库侧可见；
     * 但它会逐字改变下发的 SQL 文本，因此按方言灰度而不是全局生效。</p>
     *
     * @param anchorDialects 走锚点语义的方言；null 或空时回落 {{@code DEFAULT_ANCHOR_DIALECTS}}
     *                       （只有 postgresql，即 0.7.0.0 起的既有行为）
     */
    public SqlMarking(boolean enabled, boolean allowNonSelect, List<DbType> dialects,
                      int maxLength, MarkingMetricsSink metrics, List<DbType> anchorDialects) {
        if (maxLength <= 0) {
            throw new IllegalArgumentException("maxLength 必须为正整数: " + maxLength);
        }
        this.anchorDialects = (anchorDialects == null || anchorDialects.isEmpty())
                ? DEFAULT_ANCHOR_DIALECTS
                : Collections.unmodifiableList(new ArrayList<DbType>(anchorDialects));
        this.enabled = enabled;
        this.allowNonSelect = allowNonSelect;
        this.dialects = dialects == null || dialects.isEmpty()
                ? DEFAULT_DIALECTS
                : Collections.unmodifiableList(new ArrayList<DbType>(dialects));
        this.maxLength = maxLength;
        this.metrics = SafeMetrics.forMarking(metrics);
    }

    /**
     * 对 SQL 应用染色。
     *
     * <p><b>返回原对象</b>（而非等值新串）表示「未改动」，调用方可用引用相等快速判断。
     *
     * @param sql         原始 SQL
     * @param attribution 归因（{@code null} 或 UNKNOWN 时不染色）
     * @param dbType      数据库类型
     * @return 染色后的 SQL；不需要染色或任何异常时返回原始 {@code sql}
     */
    public String apply(String sql, Attribution attribution, DbType dbType) {
        try {
            SkipReason skip = firstSkipReason(sql, attribution, dbType);
            if (skip == null) {
                String text = attribution.asTextTruncatedTo(maxLength);
                metrics.onMarked();
                String marker = MARKER_PREFIX + text + MARKER_SUFFIX;
                return usesAnchoredSemantics(dbType)
                        ? insertMarker(sql, marker)
                        : sql + marker;
            }
            report(skip);
            return sql;
        } catch (Throwable t) { // NOPMD AvoidCatchingThrowable 染色失败必须放行原始 SQL，绝不能影响业务
            // 任何异常都不得影响业务 SQL：原样返回
            metrics.onError(t);
            return sql;
        }
    }

    /** 跳过染色的原因（每一条都对应一个具体的运维动作）。 */
    private enum SkipReason {
        DISABLED,
        INVALID_TEXT,
        DIALECT,
        ALREADY_MARKED,
        HIGH_ENTROPY,
        NON_SELECT,
        UNPARSABLE
    }

    /**
     * 依次检查所有「不该染色」的前置条件，返回<b>第一个</b>命中的原因。
     *
     * <p>为什么提取成独立方法：{@link #apply} 原先是 8 层嵌套 if，
     * 分支数超过复杂度阈值，更重要的是<b>检查顺序本身就是语义</b>
     * （先查开关再查文本、先查方言再查语句类型），
     * 混在「返回值/计数/拼串」的代码里极易在改动中被无意调换。
     * 现在顺序被固化成一段线性代码，一眼能读完全部优先级。
     *
     * @param sql         原始 SQL
     * @param attribution 归因
     * @param dbType      方言
     * @return 应跳过的原因；{@code null} 表示应当染色
     */
    private SkipReason firstSkipReason(String sql, Attribution attribution, DbType dbType) {
        SkipReason basic = basicSkipReason(sql, attribution, dbType);
        if (basic != null) {
            return basic;
        }
        return textSkipReason(attribution, sql, dbType);
    }

    /** 第一段：开关 / 入参 / 方言 / 幂等——完全不依赖归因文本内容 */
    private SkipReason basicSkipReason(String sql, Attribution attribution, DbType dbType) {
        if (!enabled) {
            return SkipReason.DISABLED;
        }
        if (sql == null || sql.isEmpty()) {
            return SkipReason.INVALID_TEXT;
        }
        if (attribution == null || !attribution.isKnown()) {
            return SkipReason.INVALID_TEXT;
        }
        if (!isDialectAllowed(dbType)) {
            return SkipReason.DIALECT;
        }
        if (isAlreadyMarked(sql, dbType)) {
            return SkipReason.ALREADY_MARKED;
        }
        return null;
    }

    /** 第二段：归因文本合法性 / 高熵值 / 语句类型 */
    private SkipReason textSkipReason(Attribution attribution, String sql, DbType dbType) {
        String text = attribution.asTextTruncatedTo(maxLength);
        if (text == null || !isSafeText(text)) {
            return SkipReason.INVALID_TEXT;
        }
        if (containsHighEntropy(text)) {
            return SkipReason.HIGH_ENTROPY;
        }
        return statementSkipReason(sql, dbType);
    }

    /** 第三段：语句类型是否允许染色 */
    private SkipReason statementSkipReason(String sql, DbType dbType) {
        // issue #28：**先判可解析性**，再判是否 SELECT。
        // 原来的顺序让「解析失败」冒充「这是 DML/DDL，本来就不该染」——前者是异常信号，
        // 后者是一切正常，混在同一个计数器里等于让运维看不到「有多少条因为解析不了而漏染」。
        if (!isParsable(sql, dbType)) {
            return SkipReason.UNPARSABLE;
        }
        if (!allowNonSelect) {
            return isSelect(sql, dbType) ? null : SkipReason.NON_SELECT;
        }
        // 允许 DML 染色：能解析（上面已确认）即说明语句边界清楚，可以安全追加注释。
        return null;
    }

    /** 把跳过原因记到对应的指标计数器上 */
    private void report(SkipReason reason) {
        switch (reason) {
            case DISABLED:
                metrics.onSkippedDisabled();
                break;
            case DIALECT:
                metrics.onSkippedDialect();
                break;
            case ALREADY_MARKED:
                metrics.onAlreadyMarked();
                break;
            case HIGH_ENTROPY:
                metrics.onHighEntropyRejected();
                break;
            case NON_SELECT:
                metrics.onSkippedNonSelect();
                break;
            case UNPARSABLE:
                // issue #28：解析失败独立计数，不再并进 invalidText
                // （「归因文本不合法」与「SQL 解析不了」是两回事）。
                metrics.onUnparsable();
                break;
            default:
                // INVALID_TEXT：归因文本缺失或含非法字符
                metrics.onInvalidText();
                break;
        }
    }

    /** 方言是否在白名单内 */
    private boolean isDialectAllowed(DbType dbType) {
        return dbType != null && dialects.contains(dbType);
    }

    /**
     * 该方言是否走「锚点标记 + 严格幂等 + 数据修改 CTE 判定」的新染色语义。
     *
     * <p>只有 PostgreSQL 走新语义。这三项都会改变既有方言的观测结果：
     * 标记落点（发往数据库的 SQL 文本）、幂等判定（是否重复染色）、
     * CTE 判定（带写 CTE 的语句是否被当作只读查询）。INV-1 要求既有方言
     * （MySQL/MariaDB）的行为与 SQL 文本逐字不变，因此新语义必须以方言为门。</p>
     *
     * @param dbType 方言
     * @return true=走锚点语义
     */
    private boolean usesAnchoredSemantics(DbType dbType) {
        return dbType != null && anchorDialects.contains(dbType);
    }

    /**
     * 把标记插到锚点位置：尾分号之前 / 尾部注释之前 / 末尾。
     *
     * <p>不能简单地拼在末尾：SQL 以行注释收尾时，末尾拼接的标记会被行注释吞掉，
     * 数据库侧看不到归因；SQL 以分号收尾时，标记落在分号之后也不再属于这条语句。
     * 锚点规则见 {@link SqlTailAnchor}。</p>
     */
    private static String insertMarker(String sql, String marker) {
        int at = SqlTailAnchor.anchorIndex(sql);
        return sql.substring(0, at) + marker + sql.substring(at);
    }

    /**
     * 幂等检测：SQL 里是否已经有本工具注入的标记。
     *
     * <p>方言语义不同：</p>
     * <ul>
     *   <li>MySQL/MariaDB：标记总是追加在末尾，故「末尾是标记」即已染色
     *       （0.6.x 的原判定，逐字保留）；</li>
     *   <li>PostgreSQL：锚点规则下标记可能落在尾分号或尾部注释之前，
     *       其后还跟着这些装饰。因此取<b>最后一处</b>标记，并要求其后只剩装饰、没有代码。
     *       取最后一处而非第一处，是为了让「业务 SQL 自带同名注释 + 我们又染了一次」
     *       这种形态被正确识别为已染色。</li>
     * </ul>
     *
     * @param sql    原始 SQL
     * @param dbType 方言
     * @return true=已染色
     */
    private boolean isAlreadyMarked(String sql, DbType dbType) {
        if (!usesAnchoredSemantics(dbType)) {
            return LEGACY_ALREADY_MARKED.matcher(sql).find();
        }
        Matcher matcher = MARKER_COMMENT.matcher(sql);
        int markerEnd = -1;
        while (matcher.find()) {
            if (isOwnMarkerText(matcher.group())) {
                markerEnd = matcher.end();
            }
        }
        if (markerEnd < 0) {
            return false;
        }
        return SqlTailAnchor.isTailOnly(sql, markerEnd);
    }

    /**
     * 标记注释的内容是否形如本工具注入的归因文本（{@code 类名#方法名}）。
     *
     * <p><b>为什么按内容形态收紧</b>：本工具注入的标记内容恒为 {@code 类名#方法名}
     * （注入前经 {@link #SAFE_TEXT} 校验，故必然匹配）；而业务 SQL 完全可能自带
     * 以 {@code whaleAudit:} 开头的同名注释——只看「有没有这个前缀的注释」，
     * 业务注释会被误判成「已染色」，该条语句就<b>丢掉归因</b>（慢日志里看不到归属）。
     * 按内容形态收紧后，业务注释不再顶替我们的标记，而我们的标记始终能被认出来。</p>
     *
     * <p>残余风险：业务注释若恰好也写成 {@code whaleAudit: 类名#方法名} 形态，
     * 与本工具的标记无法区分。这是「命名空间前缀」方案的固有代价，
     * 换来的是标记内容恒定（不引入高熵值、不破坏预编译缓存）。</p>
     *
     * @param comment 整段标记注释文本
     * @return true=内容形态与本工具注入的一致
     */
    private static boolean isOwnMarkerText(String comment) {
        int at = comment.indexOf(MARKER_LABEL);
        if (at < 0) {
            return false;
        }
        String content = comment.substring(at + MARKER_LABEL.length()).trim();
        if (content.endsWith(MARKER_SUFFIX)) {
            content = content.substring(0, content.length() - MARKER_SUFFIX.length()).trim();
        }
        return SAFE_TEXT.matcher(content).matches();
    }

    /**
     * SQL 能否被当前方言解析为<b>恰好一条</b>语句。
     *
     * <p>用于「允许 DML 染色」的路径：能解析说明我们知道语句边界在哪，
     * 在末尾追加注释不会破坏结构；解析失败则一律不染。
     */
    private boolean isParsable(String sql, DbType dbType) {
        try {
            List<SQLStatement> statements = SQLUtils.parseStatements(sql, dbType);
            return statements != null && statements.size() == 1;
        } catch (Throwable t) { // NOPMD AvoidCatchingThrowable 染色绝不因内部异常改变业务 SQL
            return false;
        }
    }

    private boolean isSafeText(String text) {
        return SAFE_TEXT.matcher(text).matches();
    }

    /**
     * 归因文本是否含高熵值（每请求变化的内容）。
     *
     * <p>这是把「不许注入 traceId」这条设计约束从文档升级为代码强制：
     * 即使将来有人改了归因的取值方式，注入高熵值也会被这里拦住。
     */
    static boolean containsHighEntropy(String text) {
        for (Pattern p : HIGH_ENTROPY_PATTERNS) {
            if (p.matcher(text).find()) {
                return true;
            }
        }
        return false;
    }

    /**
     * 判断是否为 SELECT 语句。
     *
     * <p><b>用 AST 顶层类型判定，而不是字符串前缀匹配</b>。
     * 前缀匹配会漏掉：
     * <ul>
     *   <li>{@code WITH t AS (...) SELECT ...}（CTE，前缀是 WITH 不是 SELECT）；</li>
     *   <li>{@code (SELECT ...) UNION (SELECT ...)}（括号开头）；</li>
     *   <li>前置注释或空白。</li>
     * </ul>
     * AST 判定关心的是「这条语句的语义类别」，与实际写法无关。
     *
     * <p>另需排除<b>数据修改 CTE</b>：PG 的 {@code WITH x AS (DELETE FROM t) SELECT ...}
     * 顶层类型是 SELECT，但这条语句会写数据；只按顶层类型判定会把它当成只读查询，
     * 在「只染色 SELECT」的策略下反而放行了写语句。该判定只对 PG 生效：
     * MySQL/MariaDB 语法本就不含「CTE 里写 DML」，而把它们的行为改掉会违反 INV-1。</p>
     *
     * <p>解析失败时返回 {@code false}（不染色）——解析不了就无法保证安全，保守跳过。
     */
    private boolean isSelect(String sql, DbType dbType) {
        try {
            List<SQLStatement> statements = SQLUtils.parseStatements(sql, dbType);
            if (statements == null || statements.size() != 1) {
                // 多语句或空：不做染色，避免只给其中一条加注释造成语义不一致
                return false;
            }
            SQLStatement root = statements.get(0);
            if (!(root instanceof SQLSelectStatement)) {
                return false;
            }
            return !usesAnchoredSemantics(dbType)
                    || !hasDataModifyingCte((SQLSelectStatement) root);
        } catch (Throwable t) { // NOPMD AvoidCatchingThrowable 染色绝不因内部异常改变业务 SQL
            // 解析失败 → 不染色（fail-open 的保守方向：宁可不染，不可染错）
            return false;
        }
    }

    /**
     * WITH 子句里是否含数据修改 CTE（{@code WITH x AS (DELETE|UPDATE|INSERT ...) ...}）。
     *
     * <p>Druid 把这类 CTE 的 DML 挂在 {@code Entry.getReturningStatement()} 上，
     * 普通 CTE 则是 {@code Entry.getSubQuery()} 非空、{@code returningStatement} 为 null。</p>
     */
    private static boolean hasDataModifyingCte(SQLSelectStatement statement) {
        SQLSelect select = statement.getSelect();
        if (select == null) {
            return false;
        }
        SQLWithSubqueryClause with = select.getWithSubQuery();
        if (with == null) {
            return false;
        }
        for (SQLWithSubqueryClause.Entry entry : with.getEntries()) {
            if (entry.getReturningStatement() != null) {
                return true;
            }
        }
        return false;
    }

    // ---- 供测试与调用方查询的只读属性 ----

    /** 是否启用 */
    public boolean isEnabled() {
        return enabled;
    }

    /** 是否允许非 SELECT 语句 */
    public boolean isAllowNonSelect() {
        return allowNonSelect;
    }

    /** 方言白名单（不可变） */
    public List<DbType> getDialects() {
        return dialects;
    }

    /** 归因文本最大长度 */
    public int getMaxLength() {
        return maxLength;
    }
}
