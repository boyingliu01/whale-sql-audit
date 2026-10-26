package io.github.boyingliu01.whaleaudit.attribution;

import com.alibaba.druid.DbType;
import io.github.boyingliu01.whaleaudit.api.MarkingMetricsSink;
import com.alibaba.druid.sql.SQLUtils;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.ast.statement.SQLSelectStatement;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Pattern;

/**
 * SQL 染色：把归因信息以注释形式追加到 SQL 末尾，让数据库侧的慢日志也能认领这条 SQL。
 *
 * <p><b>要不要染色的判断依据</b>：
 * <ul>
 *   <li>它<b>只是注释</b>。实测（Druid 1.2.25）在 mysql / oracle / postgresql 三个方言下，
 *       追加注释后参数化指纹不变；H2 上 Statement 与 PreparedStatement 两条路径均能正常执行。</li>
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

    /** 注释后缀 */
    private static final String MARKER_SUFFIX = " */";

    /** 默认最大归因文本长度：够放下列名+方法名，又不至于让注释过长。 */
    public static final int DEFAULT_MAX_LENGTH = 200;

    /** 默认方言白名单：只含 mysql。实测三方言都安全，但保守起步。 */
    private static final List<DbType> DEFAULT_DIALECTS =
            Collections.unmodifiableList(Collections.singletonList(DbType.mysql));

    /**
     * 幂等检测：末尾是否已经是本工具注入的注释。
     *
     * <p>用严格的「行尾锚定 + 只允许注释内有非 {@code *} 字符」的正则，而不是 {@code contains}，
     * 因为业务 SQL 自己可能恰好包含同样文本；只有出现在<b>末尾</b>才算已染色。
     * 必须容忍注释前后有空白（含换行），否则带尾随空白的 SQL 会被重复染色。
     */
    private static final Pattern ALREADY_MARKED =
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
        if (maxLength <= 0) {
            throw new IllegalArgumentException("maxLength 必须为正整数: " + maxLength);
        }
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
                return sql + MARKER_PREFIX + text + MARKER_SUFFIX;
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
        if (isAlreadyMarked(sql)) {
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
        if (!allowNonSelect) {
            return isSelect(sql, dbType) ? null : SkipReason.NON_SELECT;
        }
        // 允许 DML 染色时仍然要求「能解析」：解析失败的 SQL 我们无法判断它是什么语句，
        // 在它后面拼注释风险最高（可能落在字符串字面量或未闭合的结构里）。
        // 宁可不染色 —— 染色失败只是少一条归因线索，改坏 SQL 则是生产事故。
        return isParsable(sql, dbType) ? null : SkipReason.UNPARSABLE;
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
            default:
                // INVALID_TEXT 与 UNPARSABLE 同为「文本/结构不可用」
                metrics.onInvalidText();
                break;
        }
    }

    /** 方言是否在白名单内 */
    private boolean isDialectAllowed(DbType dbType) {
        return dbType != null && dialects.contains(dbType);
    }

    private boolean isAlreadyMarked(String sql) {
        return ALREADY_MARKED.matcher(sql).find();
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
     * <p>解析失败时返回 {@code false}（不染色）——解析不了就无法保证安全，保守跳过。
     */
    private boolean isSelect(String sql, DbType dbType) {
        try {
            List<SQLStatement> statements = SQLUtils.parseStatements(sql, dbType);
            if (statements == null || statements.size() != 1) {
                // 多语句或空：不做染色，避免只给其中一条加注释造成语义不一致
                return false;
            }
            return statements.get(0) instanceof SQLSelectStatement;
        } catch (Throwable t) { // NOPMD AvoidCatchingThrowable 染色绝不因内部异常改变业务 SQL
            // 解析失败 → 不染色（fail-open 的保守方向：宁可不染，不可染错）
            return false;
        }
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
