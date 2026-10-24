package io.github.boyingliu01.whaleaudit.explain;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.ast.statement.SQLSelectStatement;

import io.github.boyingliu01.whaleaudit.probe.InternalSqlMarker;
import io.github.boyingliu01.whaleaudit.sql.SqlParser;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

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

    /** EXPLAIN 前缀（MySQL / MariaDB 表格式）。 */
    static final String EXPLAIN_PREFIX = "EXPLAIN ";

    /** 库级权限拒绝（spike 实测：库级 1044、表级 1142，SQLState 均为 42000）。 */
    static final int ERR_DB_ACCESS_DENIED = 1044;

    /** 表级权限拒绝。 */
    static final int ERR_TABLE_ACCESS_DENIED = 1142;

    /** 只支持的方言（mariadb 与 mysql 的 EXPLAIN 表格式同源，视为同义）。 */
    static final String DIALECT_MYSQL = "mysql";

    private final ExplainConfig config;
    private final ExplainConnectionProvider provider;
    private final ExplainPlanParser parser;
    private final PlanCache cache;
    private final NegativePlanMemory memory;
    private final PlanCollectionCircuitBreaker circuitBreaker;
    private final NanoClock clock;
    private final PlanMetricsSink metrics;

    /** 一次性 WARN 标志：非 MySQL 方言（HC-4「一次性 WARN」）。 */
    private final AtomicBoolean unsupportedDialectWarned = new AtomicBoolean(false);

    /** 一次性 WARN 标志：权限拒绝（设计 §3.3「首次 WARN，不刷屏」）。 */
    private final AtomicBoolean permissionWarned = new AtomicBoolean(false);

    /**
     * 常规构造器（五项协作对象 + 时钟 + 指标）。
     *
     * <p>7 个参数接近但未超 {@code ParameterNumberCheck} 的 10 参上限；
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
     * @throws IllegalArgumentException 任一协作对象为 null（构造期 fail-fast：装配错在启动时暴露）
     */
    @SuppressFBWarnings(value = "CT_CONSTRUCTOR_THROW",
            justification = "构造期 fail-fast 校验，属设计意图：装配错误必须在初始化时暴露，"
                    + "而不是等到第一条慢 SQL 需要采集时才发现 provider 为 null")
    public PlanCollector(ExplainConfig config, ExplainConnectionProvider provider, ExplainPlanParser parser,
                         PlanCache cache, NegativePlanMemory memory,
                         PlanCollectionCircuitBreaker circuitBreaker, NanoClock clock,
                         PlanMetricsSink metrics) {
        requireNonNull(config, "config");
        requireNonNull(provider, "provider");
        requireNonNull(parser, "parser");
        requireNonNull(cache, "cache");
        requireNonNull(memory, "memory");
        requireNonNull(circuitBreaker, "circuitBreaker");
        requireNonNull(clock, "clock");
        this.config = config;
        this.provider = provider;
        this.parser = parser;
        this.cache = cache;
        this.memory = memory;
        this.circuitBreaker = circuitBreaker;
        this.clock = clock;
        this.metrics = metrics == null ? PlanMetricsSink.noop() : metrics;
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
    private void collectSafely(PlanRequest request) {
        if (!admit(request)) {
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

    /**
     * 准入 + 计数（<b>所有「不采集」的出口都在这里计数</b>）。
     *
     * <p>为什么计数必须在准入方法里而不是在 {@link #collectSafely}：准入有三条失败路径
     * （方言 / SQL 不可用 / 非 SELECT），每条要计的指标不同。若把计数写在外层，
     * 外层就必须再判一次「是哪条失败」，等于把判定逻辑复制成两份 ——
     * 副本一旦与判定漂移，指标就会系统性偏差（例如方言不支持时被算成「非 SELECT」）。</p>
     *
     * @return true=可以继续采集
     */
    private boolean admit(PlanRequest request) {
        if (!isSupportedDialect()) {
            metrics.planUnsupportedDialect(1L);
            return false;
        }
        if (!hasUsableSql(request)) {
            metrics.planSqlUnavailable(1L);
            return false;
        }
        if (!allStatementsAreSelect(request.sql())) {
            metrics.planNonSelectSkipped(1L);
            return false;
        }
        return true;
    }

    /**
     * 是否只含 SELECT 语句（HC-7）。
     *
     * <p>用 Druid AST 判定而不是字符串前缀匹配：{@code /* c *}{@code / SELECT ...}、
     * {@code WITH ... SELECT ...}、{@code (SELECT ...) UNION (SELECT ...)} 的文本千变万化，
     * 而 AST 的顶层类型是确定的。多语句时要求<b>每一条</b>都是 SELECT
     * （{@code SELECT 1; DROP TABLE t} 这种拼接不应被当成 SELECT）。
     * 解析失败时返回 false（保守：采不了就不采）。</p>
     */
    private static boolean allStatementsAreSelect(String sql) {
        try {
            for (SQLStatement statement : SqlParser.parseStatements(sql, DbType.mysql)) {
                if (!(statement instanceof SQLSelectStatement)) {
                    return false;
                }
            }
            return true;
        } catch (Exception e) {
            // 解析失败 = 无法判定语句类型。保守方向是「不采集」：对 DML 发 EXPLAIN 只会换来 1142。
            // 不在这里单独计数：「SQL 无法解析」的正确归口是 filter 层的 parseFail，
            // 该 SQL 根本走不到采集；这里只让它落入 planNonSelectSkipped 的合并口径。
            return false;
        }
    }

    /**
     * SQL 是否可用于 EXPLAIN（有摘要、有原文）——<b>纯判定，不计数</b>
     * （计数由 {@link #admit} 统一负责，避免同一指标两处记账）。
     */
    private static boolean hasUsableSql(PlanRequest request) {
        if (request.sqlDigest() == null) {
            return false;
        }
        return request.sql() != null && !request.sql().trim().isEmpty();
    }

    /**
     * 方言是否受支持（{@code mysql} / {@code mariadb}）。
     *
     * <p>不支持时打<b>一次性</b> WARN 并返回 false。一次性由
     * {@link AtomicBoolean#compareAndSet} 保证并发安全（采样线程只有一个，
     * 但本方法也可能被 S6 的初始化自检调用）。</p>
     */
    private boolean isSupportedDialect() {
        String dialect = config.getDialect();
        if (DIALECT_MYSQL.equals(dialect) || "mariadb".equals(dialect)) {
            return true;
        }
        if (unsupportedDialectWarned.compareAndSet(false, true) && LOG.isWarnEnabled()) {
            LOG.warn("whaleAudit 计划采集不支持方言 dialect='{}'（仅支持 mysql/mariadb），"
                    + "采集不会发生；这不等于「计划显示没有问题」", sanitizeForLog(dialect));
        }
        return false;
    }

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
            try (Statement statement = connection.createStatement();
                 ResultSet rs = statement.executeQuery(EXPLAIN_PREFIX + request.sql())) {
                PlanResult plan = readPlan(rs);
                return CollectionOutcome.succeeded(plan, planKey, request, elapsedMillis(startNanos));
            }
        } catch (SQLException e) {
            logSqlFailure(e);
            return CollectionOutcome.failed(classify(e), e, elapsedMillis(startNanos));
        } finally {
            InternalSqlMarker.clear();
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
     * <p>用查表式的两分支而不是 if 链：1044/1142 是两个<b>具体</b>取值，
     * 其余一律 {COLLECT_ERROR}。把「错误码集合」写成一个名的判定，
     * 是为了让「哪些码算权限问题」这件事只有一处定义。</p>
     */
    static FailureKind classify(SQLException e) {
        int code = e.getErrorCode();
        if (code == ERR_DB_ACCESS_DENIED || code == ERR_TABLE_ACCESS_DENIED) {
            return FailureKind.PERMISSION_DENIED;
        }
        return FailureKind.COLLECT_ERROR;
    }

    /**
     * SQLException 发生时的日志口径（<b>计数由 {@link #reportFailure} 统一完成</b>，
     * 本方法只负责「打不打日志、打哪一级」）。
     *
     * <p>为什么把日志与计数分开：若日志方法顺手也计数，就会出现「记账在两处」，
     * 而失败路径有 4 条出口，极易漏记或重记（本类初稿就在借连接失败分支重记过一次）。
     * 现在计数只有 {@link #reportFailure} 一处。</p>
     */
    @SuppressFBWarnings(value = "CRLF_INJECTION_LOGS",
            justification = "CRLF_INJECTION_LOGS 日志实参为采集器自身的错误码/失败分类/驱动消息，"
                    + "内部生成且不含 SQL 原文与口令，无日志注入面")
    private void logSqlFailure(SQLException e) {
        FailureKind kind = classify(e);
        if (kind != FailureKind.PERMISSION_DENIED) {
            if (LOG.isWarnEnabled()) {
                LOG.warn("whaleAudit 计划采集失败 errorCode={} sqlState={} kind={}: {}",
                        e.getErrorCode(), sanitizeForLog(e.getSQLState()), kind,
                        sanitizeForLog(e.getMessage()));
            }
            return;
        }
        if (permissionWarned.compareAndSet(false, true) && LOG.isWarnEnabled()) {
            LOG.warn("whaleAudit 计划采集权限不足 errorCode={}（仅首次提示）：采集账号需要原语句的 SELECT 权限；"
                    + "建议使用只读账号，DML 语句不会发起 EXPLAIN", e.getErrorCode());
        }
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
        circuitBreaker.recordFailure(cause);
    }

    /**
     * 兜底：任何未被分类的 {@link Throwable}（含 {@link Error}）。
     *
     * <p>只计数 + 回报熔断器，然后<b>正常返回</b>。这条路径的存在不是为了「好看」，
     * 而是为了让采样线程在任何情况下都活着 —— 线程死亡会让熔断器永远停在
     * CLOSED 且再无请求被处理，表面上「一切正常」，实际采集已停摆。</p>
     */
    @SuppressFBWarnings(value = "CRLF_INJECTION_LOGS",
            justification = "CRLF_INJECTION_LOGS 日志实参为失败分类与异常简单类名，内部生成，无日志注入面")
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
        return unsupportedDialectWarned.get();
    }

    /** 是否已就「权限拒绝」打过那唯一一条 WARN（可观测性断言用）。 */
    public boolean isPermissionWarned() {
        return permissionWarned.get();
    }

    /** 小写化的方言名（诊断用，不含任何凭据）。 */
    String dialectName() {
        String dialect = config.getDialect();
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
        UNSUPPORTED_DIALECT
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
