package io.github.boyingliu01.whaleaudit.explain;


import io.github.boyingliu01.whaleaudit.probe.InternalSqlMarker;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;

/**
 * 计划采集器：借连接 → 执行 {@code EXPLAIN} → 解析 → 写 {@link PlanCache} 与
 * {@link NegativePlanMemory}（设计 §3.1 / §3.3 / §4；REQ-E4）。
 *
 * <p><b>只被 {@link ExplainSidecar} 的采样线程调用</b>，不在业务主路径上。
 * 主路径只负责「计数 + 入队」（见 {@link ExplainSidecar#submit(PlanRequest)}）。</p>
 *
 * <h3>一、最关键的坑：EXPLAIN 必须包在 {@link InternalSqlMarker} 里</h3>
 * <p>采集线程执行的是 {@code stmt.executeQuery("EXPLAIN ...")}。若这个连接来自
 * <b>装在本项目 Filter 上的 Druid 池</b>（设计 §3.1 的新方案就是这样），
 * 那么这条 EXPLAIN 会再次穿过 {@code WhaleAuditFilter} 的
 * {@code statement_executeQuery} 回调 → 再次被审计 → 再次触发采集 → <b>无限递归</b>。
 * 真实后果不是死循环报错，而是连接池被自己的采集线程占满后全线失败。</p>
 * <p>唯一的解法是 {@link InternalSqlMarker#mark()}：Filter 的
 * {@code auditSkipped()} 首行就会因 {@code isInternalSql()} 为真而短路放行。
 * 本类严格遵守三条纪律：</p>
 * <ol>
 *   <li><b>标记范围最小化</b>：只包住「建 Statement + 执行 + 读结果」这一段，
 *       借连接（{@code borrow()}）与归还（{@code close()}）都在标记<b>之外</b> ——
 *       借连接本身也可能被审计（取决于池实现），但那不是递归源，包进来只会扩大面；</li>
 *   <li><b>必须 try/finally 清标记</b>：标记是 {@link ThreadLocal}，采样线程是
 *       <b>长期存活</b>的 daemon 线程。一旦某次异常跳过了 {@code clear()}，
 *       这条线程从此<b>永久</b>处于「内部 SQL」状态 —— 之后它执行的任何 SQL
 *       （哪怕将来有别的用途）都不再被审计，这是静默失效，比崩溃难查得多；</li>
 *   <li><b>不嵌套、不重置</b>：{@code mark()} 只置 true，不保存旧值。为保证
 *       「内层 clear 把外层的标记抹掉」不会发生，本类在同一线程上不嵌套使用标记。</li>
 * </ol>
 *
 * <h3>二、只采 SELECT（HC-7）</h3>
 * <p>spike 实测：只读采集账号对 {@code UPDATE/DELETE} 的 EXPLAIN <b>必然</b> 1142，
 * 而 DML 的执行计划对 WH006 的语境毫无用处（WH006 只看 SELECT 的 WHERE 条件）。
 * 因此非 SELECT 语句在<b>解析阶段</b>就被跳过并计 {@code planNonSelectSkipped}，
 * 连连接都不借 —— 这一步把「必然失败」挡在发请求之前。</p>
 *
 * <h3>三、方言（HC-4：不得静默降级）</h3>
 * <p>仅支持 {@code mysql}（{@code mariadb} 同义，二者 EXPLAIN 表格式是同一套）。
 * 其他方言<b>不采集</b>、计 {@code planUnsupportedDialect}、并打<b>一次性</b> WARN。
 * 绝不回落成 mysql：对 PG 执行 MySQL 的 EXPLAIN 会得到一个被错误解读的计划，
 * 比「没有计划」危险得多。</p>
 *
 * <h3>四、失败分类（设计 §3.3 的表格）</h3>
 * <table border="1">
 *   <caption>失败分类</caption>
 *   <tr><th>失败</th><th>{@link FailureKind}</th><th>日志口径</th></tr>
 *   <tr><td>{@code borrow()} 抛 {@link SQLException}</td><td>{@link FailureKind#CONNECT_ERROR}</td>
 *       <td>DEBUG（熔断器会在达到阈值时打那唯一一条 WARN，避免刷屏）</td></tr>
 *   <tr><td>EXPLAIN 抛 SQLException，vendor code 1044 / 1142</td>
 *       <td>{@link FailureKind#PERMISSION_DENIED}</td><td><b>仅首次 WARN</b></td></tr>
 *   <tr><td>其他 SQLException</td><td>{@link FailureKind#COLLECT_ERROR}</td>
 *       <td>WARN，带错误码</td></tr>
 *   <tr><td>非 SQLException 的运行期异常 / {@link Error}</td>
 *       <td>{@link FailureKind#UNEXPECTED}</td><td>WARN（被兜底捕获，不外溢）</td></tr>
 * </table>
 *
 * <h3>五、fail-open 铁律（HC-1）</h3>
 * <p>{@link #collect(PlanRequest)} <b>绝不向调用方抛任何异常</b>。最外层是
 * {@code catch (Throwable)}（{@code // NOPMD AvoidCatchingThrowable}，理由与
 * {@code WhaleAuditFilter.failOpen} 同口径）：本方法是旁路采集的<b>唯一</b>执行入口，
 * 它若抛异常，抛出点就在采样线程的循环里 —— 一次 {@code NoClassDefFoundError}
 * 或 {@code OutOfMemoryError} 就会静默杀死采样线程，而运维只能看到「采集不再发生」。
 * 与之相对，「捕获后计数并继续」的最坏结果只是这一次采集没成功。</p>
 * <p>注意：捕获 {@code Throwable} 的边界<b>不覆盖</b> {@link ThreadDeath} 与
 * {@link VirtualMachineError} 的<b>传播必要性</b> —— 这里捕获它们的唯一后果是
 * 采样线程活下来、下一个请求继续尝试；JVM 级别的致命错误仍会在 JVM 层面体现。</p>
 *
 * <h3>六、连接生命周期</h3>
 * <p>{@code borrow()} 拿到的连接在 {@code finally} 中 {@code close()}，
 * 且 <b>close 失败不得掩盖原异常</b>（详见 {@link #closeQuietly(Connection)}）。
 * 结果集与 Statement 也在 {@code finally} 中关闭，顺序为「后开的先关」。</p>
 */
public final class PlanCollector {

    private static final Logger LOG = LoggerFactory.getLogger(PlanCollector.class);

    /** 参数化 SQL 的 EXPLAIN 占位绑定值（issue #64：固定常量，不是业务参数）。 */
    private static final int PLACEHOLDER_BIND = 1;

    /** EXPLAIN 前缀（MySQL / MariaDB 表格式）。 */
    static final String EXPLAIN_PREFIX = EffectiveDialect.EXPLAIN_PREFIX_MYSQL;

    /** 只支持的方言（mariadb 与 mysql 的 EXPLAIN 表格式同源，视为同义）。 */
    static final String DIALECT_MYSQL = EffectiveDialect.MYSQL;

    private final ExplainConfig config;
    private final ExplainConnectionProvider provider;
    private final PlanParser parser;
    private final PlanCache cache;
    private final NegativePlanMemory memory;
    private final PlanCollectionCircuitBreaker circuitBreaker;
    private final NanoClock clock;
    private final PlanMetricsSink metrics;

    /** 装配期定好的有效方言（决定准入、EXPLAIN 前缀与失败分类口径）。 */
    private final EffectiveDialect effectiveDialect;

    /** 采集准入（方言 / SQL 可用性 / 全 SELECT 判定与计数）。 */
    private final PlanAdmission admission;

    /** 失败诊断出口（分类 / 日志 / 一次性 WARN 标志统一在此，避免两处各记一份）。 */
    private final PlanFailureDiagnostics diagnostics = new PlanFailureDiagnostics();

    /**
     * 常规构造器（六项协作对象 + 时钟 + 指标 + 有效方言）。
     *
     * <p>9 个参数接近但未超 {@code ParameterNumberCheck} 的 10 参上限；
     * 之所以不做 Builder：这些都不是「可选项」，缺一个采集器根本无法工作，
     * 而 Builder 会给「漏注入一项」留下隐式默认值的口子。</p>
     *
     * @param config        配置，不可为 null
     * @param provider      连接借还抽象，不可为 null（实现方在 filter 层，S6）
     * @param parser        解析器，不可为 null
     * @param cache         计划缓存，不可为 null
     * @param memory        负向计划记忆，不可为 null
     * @param circuitBreaker 熔断器，不可为 null
     * @param clock         单调时钟，不可为 null
     * @param metrics       指标钩子，不可为 null（S4 默认 {@link PlanMetricsSink#noop()}）
     * @param effectiveDialect 有效方言，不可为 null（装配期解析一次，见 ADR-004）
     * @throws IllegalArgumentException 任一协作对象为 null（构造期 fail-fast：装配错在启动时暴露）
     */
    @SuppressFBWarnings(value = "CT_CONSTRUCTOR_THROW",
            justification = "构造期 fail-fast 校验，属设计意图：装配错误必须在初始化时暴露，"
                    + "而不是等到第一条慢 SQL 需要采集时才发现 provider 为 null")
    public PlanCollector(ExplainConfig config, ExplainConnectionProvider provider, PlanParser parser,
                         PlanCache cache, NegativePlanMemory memory,
                         PlanCollectionCircuitBreaker circuitBreaker, NanoClock clock,
                         PlanMetricsSink metrics, EffectiveDialect effectiveDialect) {
        requireNonNull(config, "config");
        requireNonNull(provider, "provider");
        requireNonNull(parser, "parser");
        requireNonNull(cache, "cache");
        requireNonNull(memory, "memory");
        requireNonNull(circuitBreaker, "circuitBreaker");
        requireNonNull(clock, "clock");
        requireNonNull(effectiveDialect, "effectiveDialect");
        this.config = config;
        this.provider = provider;
        this.parser = parser;
        this.cache = cache;
        this.memory = memory;
        this.circuitBreaker = circuitBreaker;
        this.clock = clock;
        this.metrics = metrics == null ? PlanMetricsSink.noop() : metrics;
        this.effectiveDialect = effectiveDialect;
        this.admission = new PlanAdmission(this.metrics, diagnostics);
    }

    private static void requireNonNull(Object value, String name) {
        if (value == null) {
            throw new IllegalArgumentException(name + " 不得为 null");
        }
    }

    // ------------------------------------------------------------------
    // 入口
    // ------------------------------------------------------------------

    /**
     * 按 SQL 指纹只读查询已缓存的计划证据（REQ-E7 佐证入口）。
     *
     * <p><b>不触发采集</b>：只查缓存，未命中就返回 null。降级判定发生在业务 SQL
     * 的调用路径上，若这里顺手发起采集，就把「旁路异步」变成了「同步阻塞」，
     * 直接违背 NFR-1（对业务零阻塞）。</p>
     *
     * <p><b>不改计数</b>：缓存命中/未命中计数由采集流程维护，佐证查询若也去累加，
     * 命中率指标就会被「规则触发了几次」污染，不再反映采集效果。</p>
     *
     * @param sqlDigest SQL 指纹，null 返回 null
     * @return 计划证据；未缓存/已过期返回 null
     */
    public PlanEvidence findCachedPlanByDigest(String sqlDigest) {
        if (sqlDigest == null) {
            return null;
        }
        try {
            return cache.peekByDigest(sqlDigest);
        } catch (RuntimeException e) {
            // 佐证是可选优化：查询出错绝不能影响规则判定（fail-closed → 不降级）
            return null;
        }
    }

    /**
     * 该指纹是否被悲观记忆抑制降级（REQ-E7 / SF-3）。
     *
     * <p>只读：调用 {@link NegativePlanMemory#isSuppressed} 不会创建条目、
     * 不会刷新时间戳。副作用仅有「过期条目会被顺手清理」与抑制计数 +1。</p>
     *
     * @param sqlDigest SQL 指纹，null 返回 false
     * @return true 表示曾观测到未走索引的计划
     */
    public boolean isDowngradeSuppressedByMemory(String sqlDigest) {
        if (sqlDigest == null) {
            return false;
        }
        try {
            return memory.isSuppressed(sqlDigest);
        } catch (RuntimeException e) {
            // 记忆查询出错时保守取「抑制」（→ 不降级），宁可少降级也不漏报
            return true;
        }
    }

    /**
     * 采集一条计划请求（<b>采样线程调用；绝不抛异常</b>）。
     *
     * <p>流程：方言判定 → SELECT 判定 → 缓存查询 → 熔断判定 → 借连接 → 标记 + EXPLAIN →
     * 解析 → 写缓存/记忆 → 回报熔断器。每一步都有明确的「不采集」出口，
     * 且每个出口都只计数、不外溢。</p>
     *
     * @param request 请求，可为 null（直接忽略并计数）
     */
    public void collect(PlanRequest request) {
        if (request == null) {
            metrics.planSqlUnavailable(1L);
            return;
        }
        try {
            collectSafely(request);
        } catch (Throwable t) { // NOPMD AvoidCatchingThrowable 有意的 fail-open 安全网：采集异常绝不外溢/绝不杀死采样线程
            onUnexpected(t);
        }
    }

    /**
     * {@link #collect(PlanRequest)} 的实际流程（拆出来是为了让外层兜底保持 3 行，
     * 同时让「哪些步骤共用一个 try」在代码上可见）。
     */
    /**
     * SQL 是否含 JDBC 占位符 {@code ?}（issue #64）。
     *
     * <p>只看<b>代码区</b>：字符串字面量、注释里的问号不是占位符，否则
     * {@code WHERE note = 'why?'} 会被误判成参数化。判定与 {@code SqlLexicalSkipper}
     * 的口径一致（引号与注释块整体跳过）。</p>
     */
    static boolean isParameterized(String sql) {
        if (sql == null || sql.isEmpty()) {
            return false;
        }
        LexCursor cursor = new LexCursor(sql);
        while (cursor.hasNext()) {
            if (cursor.advance() == LexState.PLACEHOLDER_FOUND) {
                return true;
            }
        }
        return false;
    }


    /** 占位符扫描的词法状态（小状态机：每种状态的转移各自一行，避免深嵌套）。 */
    private enum LexState {
        NORMAL, SINGLE, DOUBLE, BACKTICK, LINE_COMMENT, BLOCK_COMMENT, PLACEHOLDER_FOUND;

        /** 每个状态下「什么字符让状态转移」的判定，各自一行，避免多分支同处。 */
        LexState next(char c, char next) {
            switch (this) {
                case NORMAL:
                    return fromNormal(c, next);
                case SINGLE:
                    return endsQuote(c, '\'');
                case DOUBLE:
                    return endsQuote(c, '"');
                case BACKTICK:
                    return endsQuote(c, '`');
                case BLOCK_COMMENT:
                    return endsBlockComment(c, next);
                case LINE_COMMENT:
                    return endsLine(c);
                default:
                    return PLACEHOLDER_FOUND;
            }
        }

        private static LexState endsQuote(char c, char quote) {
            return c == quote ? NORMAL : (quote == '\'' ? SINGLE : (quote == '"' ? DOUBLE : BACKTICK));
        }

        private static LexState endsBlockComment(char c, char next) {
            return c == '*' && next == '/' ? NORMAL : BLOCK_COMMENT;
        }

        private static LexState endsLine(char c) {
            return c == '\n' || c == '\r' ? NORMAL : LINE_COMMENT;
        }

        /** 当前状态处理该字符后，循环还应额外跳过几个字符（转义与注释开头的第二个字符）。 */
        /**
         * 本步之后还应额外跳过几个字符。
         *
         * <p>三种情况：引号内的反斜杠要跳过被转义字符；进入行注释要跳过第二个 {@code -}；
         * 进入块注释要跳过第二个字符（{@code *}）。</p>
         *
         * <p><b>块注释的 {@code *} 不能跳过</b>：{@code /*} 之后那个字符若不是 {@code *}，
         * 跳过它没有影响；若是（即开头就是空注释 {@code /**} 或立即闭合），跳过后
         * {@code *}{@code /} 的检测就会错位、永远配不上 {@code *}{@code /}，
         * 于是把整段后续文本都当成注释内容——这正是 issue #64 修复中实测到的偏差。</p>
         */
        int skipAfter(LexState moved, char c) {
            if ((this == SINGLE || this == DOUBLE) && c == '\\') {
                return 1;
            }
            if (moved == LINE_COMMENT) {
                return 1;
            }
            return 0;
        }

        private static LexState fromNormal(char c, char next) {
            if (c == '-' && next == '-') {
                return LINE_COMMENT;
            }
            if (c == '/' && next == '*') {
                return BLOCK_COMMENT;
            }
            if (c == '\'') {
                return SINGLE;
            }
            if (c == '"') {
                return DOUBLE;
            }
            if (c == '`') {
                return BACKTICK;
            }
            return c == '?' ? PLACEHOLDER_FOUND : NORMAL;
        }
    }

    private void collectSafely(PlanRequest request) {
        if (!admission.admit(request, effectiveDialect)) {
            return;
        }
        String planKey = request.planKey();
        if (cache.get(planKey) != null) {
            metrics.planCacheHit(1L);
            return;
        }
        metrics.planCacheMiss(1L);
        if (!circuitBreaker.allowRequest()) {
            metrics.planCircuitOpen(1L);
            return;
        }
        CollectionOutcome outcome = doCollect(request, planKey);
        reportOutcome(outcome);
    }

    // 采集准入与纯判定已移至 PlanAdmission（划分原因见该类注释）。
    // ------------------------------------------------------------------
    // 实际采集
    // ------------------------------------------------------------------

    /**
     * 借连接 → 标记 + EXPLAIN → 解析（返回结果而不直接计数，便于把「成功/失败」的处置集中到一处）。
     *
     * <p>连接的生命周期完全由 {@code try/finally} 覆盖：任何路径（含 {@link Error}）
     * 都会走到 {@code closeQuietly}。</p>
     */
    private CollectionOutcome doCollect(PlanRequest request, String planKey) {
        long startNanos = clock.nanoTime();
        Connection connection;
        try {
            connection = provider.borrow();
        } catch (SQLException e) {
            // 借连接失败：CONNECT_ERROR。设计 §3.3 要求「退避重连」，退避由熔断器承担，
            // 这里只记 DEBUG —— 若在这里 WARN，熔断前会先刷出 threshold 条日志，
            // 正好违背 §3.3.1「日志一次化」的初衷
            if (LOG.isDebugEnabled()) {
                LOG.debug("whaleAudit 计划采集借连接失败: errorCode={} message={}",
                        e.getErrorCode(), sanitizeForLog(e.getMessage()));
            }
            return CollectionOutcome.failed(FailureKind.CONNECT_ERROR, e, elapsedMillis(startNanos));
        }
        try {
            return runExplain(connection, request, planKey, startNanos);
        } finally {
            closeQuietly(connection);
        }
    }

    /**
     * 在已借到的连接上执行 EXPLAIN（<b>标记范围 = 本方法体</b>）。
     *
     * <p>{@code finally} 里的 {@link InternalSqlMarker#clear()} 是本类最重要的一行，
     * 见类注释「一」。</p>
     */
    @SuppressFBWarnings(value = "SQL_INJECTION_JDBC",
            justification = "EXPLAIN 前缀只能拼接：JDBC 协议不支持把 EXPLAIN 作为参数化查询；"
                    + "被 EXPLAIN 的 SQL 是已经过审计的业务语句本身（仅 SELECT），本处不引入新的注入面")
    private CollectionOutcome runExplain(Connection connection, PlanRequest request,
                                         String planKey, long startNanos) {
        InternalSqlMarker.mark();
        try {
            // try-with-resources：Statement/ResultSet 的关闭由编译器保证（含异常路径），
            // 比手工 finally 更难写错；关闭顺序也由语言规范保证为「后开先关」
            try (ResultSet rs = executeExplain(connection, request.sql())) {
                PlanResult plan = readPlan(rs);
                return CollectionOutcome.succeeded(plan, planKey, request, elapsedMillis(startNanos));
            }
        } catch (SQLException e) {
            diagnostics.logSqlFailure(e, effectiveDialect);
            // issue #64：参数化 SQL 现在会用 PreparedStatement 绑定占位值后重试（见 executeExplain）。
            // 若绑定后**仍然**失败，说明这条语句在该方言/驱动上确实采不到计划，
            // 归为「本形态不可测」而非「采集故障」——它不该计入熔断连续失败，
            // 否则 DAO 里占多数的参数化 SELECT 会把熔断器推 open，连带压制字面量 SQL。
            FailureKind kind = isParameterized(request.sql())
                    ? FailureKind.PARAMETERIZED_UNSUPPORTED
                    : classify(e, effectiveDialect);
            return CollectionOutcome.failed(kind, e, elapsedMillis(startNanos));
        } finally {
            InternalSqlMarker.clear();
        }
    }

    /**
     * 执行 {@code EXPLAIN + sql}，参数化语句走 PreparedStatement 绑定<b>占位值</b>（issue #64）。
     *
     * <h3>为什么要绑定而不是拼字符串</h3>
     * <p>MySQL / PostgreSQL 的 EXPLAIN 都<b>不接受</b>未绑定的 {@code ?}：
     * 直接拼接必然返回语法错误（MySQL 1064），采集永远失败。用
     * {@code PreparedStatement} 把 EXPLAIN 与语句一起准备，再把 {@code ?} 绑成常量占位值，
     * 数据库就能正常给出计划。</p>
     *
     * <h3>为什么这<b>不</b>违反脱敏契约</h3>
     * <p>契约要求「证据不含原始 SQL 与字面量」。这里绑定的是<b>固定占位值</b>
     * （{@link #PLACEHOLDER_BIND}），不是业务真实参数——业务参数从未进入 EXPLAIN，
     * 也不进入任何证据（证据只存 {@code sqlDigest}）。占位值只影响「谓词是否恒定」，
     * 而计划形态由语句结构、索引与统计决定，绑定常量与绑定真实值得到的是同一类访问路径。</p>
     *
     * <h3>兼容性</h3>
     * <p>不含占位符的语句仍走原 {@code createStatement()} 路径——行为逐字节不变，
     * 既有方言适配（如 PG 的 {@code EXPLAIN (FORMAT JSON)} 前缀）不受影响。</p>
     *
     * @param connection 已借到的连接
     * @param sql        业务 SQL（可含 {@code ?}）
     * @return EXPLAIN 的结果集；调用方负责关闭
     */
    @SuppressFBWarnings(value = "SQL_INJECTION_JDBC",
            justification = "EXPLAIN 前缀只能拼接：JDBC 协议不支持把 EXPLAIN 作为参数化查询的参数；"
                    + "被 EXPLAIN 的 SQL 是已经过审计的业务语句本身（仅 SELECT），"
                    + "参数化语句的 ? 由 bindPlaceholders 绑定常量，本处不引入新的注入面")
    private ResultSet executeExplain(Connection connection, String sql) throws SQLException {
        String explainSql = effectiveDialect.explainPrefix() + sql;
        if (!isParameterized(sql)) {
            return explainWithStatement(connection, explainSql);
        }
        return explainWithPrepared(connection, sql, explainSql);
    }

    /** 无占位符：沿用原 {@code createStatement()} 路径，行为与 0.8.6 逐字节一致。 */
    private ResultSet explainWithStatement(Connection connection, String explainSql)
            throws SQLException {
        Statement statement = connection.createStatement();
        try {
            applyQueryTimeout(statement);
            return statement.executeQuery(explainSql);
        } catch (SQLException e) {
            closeQuietly(statement);
            throw e;
        }
    }

    /** 含占位符：{@code PreparedStatement} + 占位值绑定（见 {@link #executeExplain} 的脱敏说明）。 */
    private ResultSet explainWithPrepared(Connection connection, String sql, String explainSql)
            throws SQLException {
        PreparedStatement statement = connection.prepareStatement(explainSql);
        try {
            applyQueryTimeout(statement);
            bindPlaceholders(statement, countPlaceholders(sql));
            return statement.executeQuery();
        } catch (SQLException e) {
            closeQuietly(statement);
            throw e;
        }
    }

    /**
     * 把每个 {@code ?} 绑成固定占位值。
     *
     * <p>绑 {@code 1}（整数）而不是字符串：整数对数值列、字符串列都能被数据库隐式转换，
     * 且在「索引列 = 常量」这类最常见谓词上得到与真实值一致的访问路径。
     * 绑 {@code NULL} 会走完全不同的计划（IS NULL 分支），那才是失真的选择。</p>
     */
    private static void bindPlaceholders(PreparedStatement statement, int count) throws SQLException {
        for (int i = 1; i <= count; i++) {
            statement.setInt(i, PLACEHOLDER_BIND);
        }
    }

    /** 统计代码区的 {@code ?} 个数（与 isParameterized 同一词法口径）。 */
    static int countPlaceholders(String sql) {
        if (sql == null || sql.isEmpty()) {
            return 0;
        }
        int count = 0;
        LexCursor cursor = new LexCursor(sql);
        while (cursor.hasNext()) {
            if (cursor.advance() == LexState.PLACEHOLDER_FOUND) {
                count++;
            }
        }
        return count;
    }

    /**
     * 词法游标：把「读一个字符 → 转移状态 → 跳过被消费的后续字符」封装起来，
     * 让 isParameterized 与 countPlaceholders 共用同一套词法口径（两者若各写一遍，
     * 迟早会在某个边界上给出不同答案）。
     */
    private static final class LexCursor {
        private final String sql;
        private int i;
        private LexState state = LexState.NORMAL;

        LexCursor(String sql) {
            this.sql = sql;
        }

        boolean hasNext() {
            return i < sql.length();
        }

        /** 读当前位置并返回转移后的状态（{@code PLACEHOLDER_FOUND} 表示命中一个占位符）。 */
        LexState advance() {
            char c = sql.charAt(i);
            char next = i + 1 < sql.length() ? sql.charAt(i + 1) : '\0';
            LexState moved = state.next(c, next);
            int skip = state.skipAfter(moved, c);
            if (moved == LexState.PLACEHOLDER_FOUND) {
                state = LexState.NORMAL;
            } else {
                state = moved;
            }
            i += 1 + skip;
            return moved;
        }
    }

    /**
     * 设置 EXPLAIN 查询超时（ADR-005）。
     *
     * <p>只在 {@code seconds > 0} 时调用 {@code setQueryTimeout}：0 表示
     * 「沿用驱动默认」，而对「不支持该方法的驱动」调用它会抛
     * {@link java.sql.SQLFeatureNotSupportedException}，把一次本可成功的采集变成失败。
     * 失败也不外溢 —— 超时是「尽力而为」的护栏，不是采集的前提。
     * 但失败必须<b>可见</b>：护栏静默失效时，一次长跑的 EXPLAIN 会占住采样线程，
     * 故一次性 WARN（口径见 {@link PlanFailureDiagnostics#warnQueryTimeoutUnsupportedOnce}）。</p>
     *
     * <p><b>为什么连 {@link RuntimeException} 一起兜住</b>：{@code setQueryTimeout} 在
     * 代理/包装驱动上可能抛运行期异常。若只兜 {@link SQLException}，这类异常会一路
     * 冒到最外层的 {@code catch (Throwable)}，被记成「采集出现未预期异常」——
     * 一次<b>护栏没装上</b>被记成一次<b>采集故障</b>，两件事混在一张计数里，
     * 运维既看不到「护栏失效敞口」，也会误判采集链路出了问题。</p>
     *
     * @param statement 待执行的 Statement
     */
    private void applyQueryTimeout(Statement statement) {
        int seconds = config.getQueryTimeoutSeconds();
        if (seconds <= 0) {
            return;
        }
        try {
            statement.setQueryTimeout(seconds);
        } catch (SQLException | RuntimeException e) {
            // 护栏没装上：WARN 去重（防刷屏），计数不去重（如实反映敞口频次）。
            metrics.planQueryTimeoutGuardrailDisabled(1L);
            diagnostics.warnQueryTimeoutUnsupportedOnce(seconds, e);
            if (LOG.isDebugEnabled()) {
                LOG.debug("whaleAudit 计划采集设置查询超时失败（已忽略）: {}", sanitizeForLog(e.getMessage()));
            }
        }
    }

    /**
     * 读取 EXPLAIN 的第一行并交给解析器。
     *
     * <p>表格式 EXPLAIN 一行 = 一个参与的表（JOIN 会有多行）。本期语义是「当次 SQL 是否存在
     * 走索引的访问路径」，因此<b>只读第一行</b>并把语义交给 {@link PlanResult}；
     * 多行聚合（任一表全表扫即视为未走索引）属于 S8 佐证层的判定增强，不在采集层做 ——
     * 采集层只负责「忠实把服务器给出的东西交出去」，聚合口径变了不该要求重采。</p>
     *
     * <p>无行可读时返回 {@link PlanResult#unknown()}（= 没有证据），并<b>不算失败</b>：
     * MySQL 对某些语句（如 {@code SELECT} 常量、视图）会返回 0 行，那不是错误。</p>
     */
    private PlanResult readPlan(ResultSet rs) throws SQLException {
        if (!rs.next()) {
            return PlanResult.unknown();
        }
        return parser.parse(rs);
    }

    private long elapsedMillis(long startNanos) {
        long elapsed = clock.nanoTime() - startNanos;
        return TimeUnit.NANOSECONDS.toMillis(Math.max(elapsed, 0L));
    }

    // ------------------------------------------------------------------
    // 失败分类
    // ------------------------------------------------------------------

    /**
     * 把 {@link SQLException} 归到 {@link FailureKind}（设计 §3.3 的表格）。
     *
     * <p>分类口径<b>随方言而变</b>：MySQL/MariaDB 用 vendor code（1044 库级 /
     * 1142 表级），PostgreSQL 用 SQLState（42501 = insufficient_privilege）。
     * 两者不可互换：MySQL 的权限拒绝 SQLState 是 42000（通用语法错），
     * PG 的 vendor code 是 42P01 这类自定义码，跨方言套用会把权限问题
     * 误判成普通采集错误（运维会查错方向）。</p>
     *
     * <p>实现委托给 {@link PlanFailureDiagnostics}：分类与日志口径必须同源，
     * 否则会出现「日志说权限不足、计数说普通错误」这类自相矛盾。</p>
     *
     * @param e       采集期间的 SQL 异常
     * @param dialect 有效方言
     * @return 失败分类，永不为 null
     */
    static FailureKind classify(SQLException e, EffectiveDialect dialect) {
        return PlanFailureDiagnostics.classify(e, dialect);
    }


    /** 成功结果的落库与计数（写缓存 + 写负向记忆 + 回报熔断器）。 */
    private void reportOutcome(CollectionOutcome outcome) {
        if (outcome.kind != null) {
            reportFailure(outcome.kind, outcome.cause, outcome.elapsedMillis);
            return;
        }
        PlanEvidence evidence = new PlanEvidence(outcome.plan, outcome.request.observedAtNanos(),
                outcome.request.sqlDigest(), 1);
        cache.put(outcome.planKey, evidence);
        // 顺序要点：先记录本次观测，再对齐记忆时间戳。
        // 若先 touch 后 record：本次若是不利观测，recordNoIndex 会保留旧时间戳，
        // touch 就白白把窗口延长了一次（等于「持续报错反而让记忆永不过期」）。
        recordMemory(outcome.request.sqlDigest(), outcome.plan);
        touchMemoryAfterCacheWrite(outcome.request.sqlDigest());
        circuitBreaker.recordSuccess();
        metrics.planSucceeded(1L);
        metrics.planCollectLatency(outcome.elapsedMillis);
    }

    /**
     * 缓存写入后对齐悲观记忆的时间戳（设计 §5.1.1，S8 必验项）。
     *
     * <p>目的只有一个：让「记忆 TTL &gt; 缓存 TTL」真正等价于
     * 「缓存存活期内悲观记忆一定存活」，从而消除同一份缓存计划
     * 「时而抑制降级、时而允许降级」的翻转窗口。</p>
     *
     * <p>仅对<b>已有不利记忆</b>的指纹生效：{@code touch} 自身保证不创建条目，
     * 因此正常 SQL 不会因为「被缓存」而占用记忆容量。</p>
     *
     * @param sqlDigest 指纹
     */
    private void touchMemoryAfterCacheWrite(String sqlDigest) {
        memory.touch(sqlDigest);
    }

    /**
     * 把计划结论写进负向记忆（SF-3）。
     *
     * <p>{@link PlanResult.IndexUsage#EFFECTIVE} 之外的形态（{@code NONE} /
     * {@code FULL_INDEX_SCAN}）都记 {@code recordNoIndex} —— 因为对 WH006 的语境而言，
     * 「没有用索引定位」才是事实，二者都不允许降级（SF-6）。
     * {@code FullIndexScan} 也记成「未走索引」是保守方向：宁可多抑制降级，也不漏抑制。</p>
     */
    private void recordMemory(String sqlDigest, PlanResult plan) {
        if (plan.indexUsage() == PlanResult.IndexUsage.EFFECTIVE) {
            memory.recordIndexed(sqlDigest);
            return;
        }
        memory.recordNoIndex(sqlDigest);
    }

    /** 失败处置：计数 + 回报熔断器（不写缓存、不写记忆）。 */
    private void reportFailure(FailureKind kind, Throwable cause, long elapsedMillis) {
        // 只调分类入口：它的实现已同时累加总失败数（见 PlanMetrics.planFailed(kind, delta)）。
        // 若这里再补一次 planFailed(1L)，失败数会翻倍 —— 这个坑因「分类与总数是两条累加路径」而生，
        // 已由 PlanMetricsTest.failedTotalEqualsSumOfKinds 兜住
        metrics.planFailed(kind, 1L);
        metrics.planCollectLatency(elapsedMillis);
        // issue #64：参数化 SQL 的 EXPLAIN 失败是「本形态不可测」，不是「采集链路坏了」。
        // 计入熔断会让 DAO 里占多数的参数化 SELECT 把熔断器推 open，
        // 连带压制字面量 SQL 的采集 —— 那是本 issue 明确要求避免的连带污染。
        if (kind != FailureKind.PARAMETERIZED_UNSUPPORTED) {
            circuitBreaker.recordFailure(cause);
        }
    }

    /**
     * 兜底：任何未被分类的 {@link Throwable}（含 {@link Error}）。
     *
     * <p>只计数 + 回报熔断器，然后<b>正常返回</b>。这条路径的存在不是为了「好看」，
     * 而是为了让采样线程在任何情况下都活着 —— 线程死亡会让熔断器永远停在
     * CLOSED 且再无请求被处理，表面上「一切正常」，实际采集已停摆。</p>
     */
    @SuppressFBWarnings(value = "CRLF_INJECTION_LOGS",
            justification = "日志实参为失败分类与异常简单类名，内部生成，无日志注入面")
    private void onUnexpected(Throwable t) {
        // 同上：分类入口已含总数累加，不再补 planFailed(1L)
        metrics.planFailed(FailureKind.UNEXPECTED, 1L);
        circuitBreaker.recordFailure(t);
        if (LOG.isWarnEnabled()) {
            LOG.warn("whaleAudit 计划采集出现未预期异常（fail-open，不影响业务） kind={} type={}",
                    FailureKind.UNEXPECTED, t.getClass().getName());
        }
    }

    // ------------------------------------------------------------------
    // 资源关闭
    // ------------------------------------------------------------------

    /**
     * 关闭连接（= 归还连接池），<b>关闭失败只记 DEBUG，绝不抛出</b>。
     *
     * <p>为什么必须吞掉：本方法在 {@code finally} 中调用。若它抛出，
     * 会<b>覆盖</b> try 块里正在传播的原异常 —— 排查的人拿到的将是「归还失败」，
     * 而真正的失败原因（例如 1142 权限拒绝）消失了。<b>close 失败不能掩盖原异常</b>
     * 是这里唯一的硬约束。</p>
     */
    private static void closeQuietly(AutoCloseable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (Exception e) {
            if (LOG.isDebugEnabled()) {
                LOG.debug("whaleAudit 计划采集资源关闭失败（已忽略）: {}", e.toString());
            }
        }
    }

    /**
     * 日志实参的 CR/LF 转义（<b>只转义换行</b>，不做脱敏）。
     *
     * <p>为什么需要：驱动异常消息可能含换行，会把一条 WARN 断成多行，
     * 让日志采集把它识别成两条事件（与仓库既有的 {@code CRLF_INJECTION_LOGS}
     * 处置口径一致）。</p>
     * <p>为什么<b>不做</b> SQL 脱敏：本类从不把 SQL 原文传给日志 —— 全部日志只输出
     * 错误码 / 分类 / 驱动消息 / 方言名，原文只出现在 {@code EXPLAIN + sql} 的
     * {@code executeQuery} 实参里（SF-5 的口径是「证据、日志、JMX」不得含明文）。</p>
     */
    private static String sanitizeForLog(String raw) {
        if (raw == null) {
            return "null";
        }
        return raw.replace('\r', ' ').replace('\n', ' ');
    }

    // ------------------------------------------------------------------
    // 观测入口（测试 / S5 指标 / JMX）
    // ------------------------------------------------------------------

    /** 配置。 */
    public ExplainConfig getConfig() {
        return config;
    }

    /** 熔断器（S5 读状态指标、S6 挂 JMX 用）。 */
    public PlanCollectionCircuitBreaker getCircuitBreaker() {
        return circuitBreaker;
    }

    /** 是否已就「方言不支持」打过那唯一一条 WARN（可观测性断言用）。 */
    public boolean isUnsupportedDialectWarned() {
        return admission.isUnsupportedDialectWarned();
    }

    /** 是否已就「权限拒绝」打过那唯一一条 WARN（可观测性断言用）。 */
    public boolean isPermissionWarned() {
        return diagnostics.isPermissionWarned();
    }

    /** 小写化的方言名（诊断用，不含任何凭据）。方言唯一来源是 whale.audit.dbtype。 */
    String dialectName() {
        String dialect = effectiveDialect.effective();
        return dialect == null ? "null" : dialect.toLowerCase(Locale.ROOT);
    }

    // ==================================================================
    // 内部类型（必须置于所有成员之后，满足 InnerTypeLastCheck）
    // ==================================================================

    /**
     * 采集失败分类（设计 §3.3 表格的枚举化）。
     *
     * <p>放在类末尾（{@code InnerTypeLast}）。作为 {@code public} 枚举是为了让 S5 的
     * {@code PlanMetricsSink} 实现能按分类打标签，而不必反查错误码。</p>
     */
    public enum FailureKind {
        /** 1044 / 1142：权限拒绝（采集账号缺原语句权限）。 */
        PERMISSION_DENIED,
        /** 其他 SQLException（语法、超时、连接被断等）。 */
        COLLECT_ERROR,
        /** {@code borrow()} 本身失败（池耗尽 / 超时 / 库不可达）。 */
        CONNECT_ERROR,
        /** 非 SQLException 的运行期异常或 Error（被兜底捕获）。 */
        UNEXPECTED,
        /** 方言不支持（不借连接、不计失败，单独分类便于运维区分「没开」与「开了但没用」）。 */
        UNSUPPORTED_DIALECT,
        /**
         * SQL 含 {@code ?} 占位符，侧车 EXPLAIN 无法绑定参数（issue #64）。
         *
         * <p>这不是「采集失败」，而是「本形态不可测」：JDBC 的 EXPLAIN 前缀只能拼接，
         * 参数化语句拼进 EXPLAIN 后必然 1064。把它与真正的失败分开，
         * 否则 DAO 里占多数的参数化 SELECT 会持续污染熔断器，连带压制字面量 SQL 的采集。
         * 同样不借连接、不计入熔断。</p>
         */
        PARAMETERIZED_UNSUPPORTED
    }

    /**
     * 一次采集的结果快照（不可变）。
     *
     * <p>为什么用一个载体而不是「边采边计数」：成功路径要做的三件事
     * （写缓存 / 写记忆 / 回报熔断器）必须与「解析成功」严格同进同退。
     * 若在 {@code runExplain} 里直接写缓存，就会在 {@code finally} 归还连接之前
     * 就对外可见一条证据 —— 那意味着「缓存里有了计划，但连接还没还」，两者之间的
     * 异常窗口会产生「有证据但采集被判失败」的矛盾状态。先算完、再统一落库，
     * 语义上更干净。</p>
     */
    private static final class CollectionOutcome {

        private final FailureKind kind;
        private final Throwable cause;
        private final PlanResult plan;
        private final String planKey;
        private final PlanRequest request;
        private final long elapsedMillis;

        private CollectionOutcome(FailureKind kind, Throwable cause, PlanResult plan,
                                  String planKey, PlanRequest request, long elapsedMillis) {
            this.kind = kind;
            this.cause = cause;
            this.plan = plan;
            this.planKey = planKey;
            this.request = request;
            this.elapsedMillis = elapsedMillis;
        }

        private static CollectionOutcome succeeded(PlanResult plan, String planKey,
                                                   PlanRequest request, long elapsedMillis) {
            return new CollectionOutcome(null, null, plan, planKey, request, elapsedMillis);
        }

        private static CollectionOutcome failed(FailureKind kind, Throwable cause, long elapsedMillis) {
            return new CollectionOutcome(kind, cause, null, null, null, elapsedMillis);
        }
    }
}
