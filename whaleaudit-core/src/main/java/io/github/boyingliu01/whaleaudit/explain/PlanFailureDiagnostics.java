package io.github.boyingliu01.whaleaudit.explain;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 采集失败的<b>分类</b>与<b>日志口径</b>（设计 §3.3 的表格）。
 *
 * <h3>一、为什么单独成类</h3>
 * <p>「这次采集失败了」与「它是哪一类失败、该不该打日志、打几次」是两个变化方向：
 * 前者随 {@link PlanCollector} 的执行流程变，后者随运维口径（不刷屏、首次提示、
 * DEBUG/WARN 分档）变。把它们放在同一个类里，每次调日志口径都要动采集流程所在的文件，
 * 而这段逻辑恰恰是最需要被单独审阅、单独测试的部分。</p>
 *
 * <h3>二、为什么把「分类」与「计数」彻底分开</h3>
 * <p>本类<b>只决定分类与日志，绝不计数</b>。计数统一由
 * {@link PlanCollector#reportFailure} 一处完成 —— 失败路径有 4 条出口，
 * 记账散在两处时极易漏记或重记（{@code PlanCollector} 初稿就在借连接失败分支重记过一次）。
 * 因此本类的方法都是「读」语义：给定异常，回答「它算哪一类、要不要吭声」。</p>
 *
 * <h3>三、为什么要「只 WARN 一次」</h3>
 * <p>同一故障（权限不足、方言不支持）会在每一条 SQL 上重复出现。若每次都 WARN，
 * 熔断器还没打开，日志平台先被刷满，真正的第一条线索反而被淹掉。两个
 * {@link AtomicBoolean} 因此是「一次性闩锁」：置位后永久静默，而计数值仍然完整
 * （静默的是日志，不是统计）。</p>
 *
 * <p><b>线程安全</b>：单次调用无共享可变状态；两个 {@code AtomicBoolean} 用
 * {@code compareAndSet} 保证并发下只有一条线程打印。</p>
 */
final class PlanFailureDiagnostics {

    private static final Logger LOG = LoggerFactory.getLogger(PlanFailureDiagnostics.class);

    /** 库级权限拒绝（spike 实测：库级 1044、表级 1142，SQLState 均为 42000）。 */
    static final int ERR_DB_ACCESS_DENIED = 1044;

    /** 表级权限拒绝。 */
    static final int ERR_TABLE_ACCESS_DENIED = 1142;

    /** PostgreSQL 权限不足的 SQLState（{@code insufficient_privilege}）。 */
    static final String PG_SQLSTATE_INSUFFICIENT_PRIVILEGE = "42501";

    /** 一次性 WARN 标志：非 MySQL 方言（HC-4「一次性 WARN」）。 */
    private final AtomicBoolean unsupportedDialectWarned = new AtomicBoolean(false);

    /** 一次性 WARN 标志：权限拒绝（设计 §3.3「首次 WARN，不刷屏」）。 */
    private final AtomicBoolean permissionWarned = new AtomicBoolean(false);

    /** 一次性 WARN 标志：EXPLAIN 查询超时设置失败（护栏静默失效）。 */
    private final AtomicBoolean queryTimeoutWarned = new AtomicBoolean(false);

    /**
     * 把 {@link SQLException} 归到 {@link PlanCollector.FailureKind}（设计 §3.3 的表格）。
     *
     * <p><b>口径随方言而变</b>：MySQL/MariaDB 用 vendor code（1044 库级 /
     * 1142 表级），PostgreSQL 用 SQLState（42501 = {@code insufficient_privilege}）。
     * 跨方言套用会误判：MySQL 的权限拒绝 SQLState 是 42000（通用语法错），
     * PG 的权限拒绝 vendor code 是 42P01 这类自定义码。</p>
     *
     * <p>其余一律 {@code COLLECT_ERROR}：PG 的 57014（{@code query_canceled}，
     * 含超时）与 H2 的 42001（语法错）都落在这里 —— 有意合并，因为它们对运维
     * 是同一类结论：「采集没成功，但没有权限问题，去看日志里的错误码」。</p>
     *
     * @param e       采集期间的 SQL 异常
     * @param dialect 有效方言
     * @return 失败分类，永不为 null
     */
    static PlanCollector.FailureKind classify(SQLException e, EffectiveDialect dialect) {
        if (isPermissionDenied(e, dialect)) {
            return PlanCollector.FailureKind.PERMISSION_DENIED;
        }
        return PlanCollector.FailureKind.COLLECT_ERROR;
    }

    /**
     * 是否属于「权限不足」：判定口径由方言决定。
     *
     * @param e       采集期间的 SQL 异常
     * @param dialect 有效方言
     * @return true=权限不足
     */
    private static boolean isPermissionDenied(SQLException e, EffectiveDialect dialect) {
        if (dialect.isPostgresql()) {
            return PG_SQLSTATE_INSUFFICIENT_PRIVILEGE.equals(e.getSQLState());
        }
        int code = e.getErrorCode();
        return code == ERR_DB_ACCESS_DENIED || code == ERR_TABLE_ACCESS_DENIED;
    }

    /**
     * EXPLAIN 期间 SQLException 的日志口径（<b>不计数</b>，计数在
     * {@link PlanCollector#reportFailure}）。
     *
     * <p>权限不足只提示一次：它对每条 SQL 都会重复触发，刷屏毫无信息增量；
     * 其余失败每次都 WARN，因为它们的错误码本身就是排查入口。</p>
     *
     * @param e       采集期间的 SQL 异常
     * @param dialect 有效方言
     */
    @SuppressFBWarnings(value = "CRLF_INJECTION_LOGS",
            justification = "CRLF_INJECTION_LOGS 日志实参为采集器自身的错误码/失败分类与驱动消息，"
                    + "且每条文本实参都先过 sanitizeForLog（CR/LF 已替换为空格），不含 SQL 原文与口令，无日志注入面")
    void logSqlFailure(SQLException e, EffectiveDialect dialect) {
        PlanCollector.FailureKind kind = classify(e, dialect);
        if (kind != PlanCollector.FailureKind.PERMISSION_DENIED) {
            if (LOG.isWarnEnabled()) {
                LOG.warn("whaleAudit 计划采集失败 errorCode={} sqlState={} kind={}: {}",
                        e.getErrorCode(), sanitizeForLog(e.getSQLState()), kind,
                        sanitizeForLog(e.getMessage()));
            }
            return;
        }
        if (permissionWarned.compareAndSet(false, true) && LOG.isWarnEnabled()) {
            LOG.warn("whaleAudit 计划采集权限不足 errorCode={} sqlState={}（仅首次提示）：采集账号需要原语句的 SELECT 权限；"
                    + "建议使用只读账号，DML 语句不会发起 EXPLAIN",
                    e.getErrorCode(), sanitizeForLog(e.getSQLState()));
        }
    }

    /**
     * 借连接失败的口径：<b>只记 DEBUG</b>。
     *
     * <p>设计 §3.3 要求「退避重连」，退避由熔断器承担；若在这里 WARN，
     * 熔断前会先刷出 threshold 条日志，正好违背 §3.3.1「日志一次化」的初衷。</p>
     *
     * @param e 借连接抛出的 SQL 异常
     */
    void logBorrowFailure(SQLException e) {
        if (LOG.isDebugEnabled()) {
            LOG.debug("whaleAudit 计划采集借连接失败: errorCode={} message={}",
                    e.getErrorCode(), sanitizeForLog(e.getMessage()));
        }
    }

    /**
     * 未预期异常的兜底口径（<b>fail-open 安全网</b>）。
     *
     * <p>这类异常不来自驱动，而是采集器自身的缺陷或环境问题；它的存在价值是让
     * 采样线程活着，所以只 WARN 不重试、不抛出。</p>
     *
     * @param t 未被分类的异常
     */
    @SuppressFBWarnings(value = "CRLF_INJECTION_LOGS",
            justification = "CRLF_INJECTION_LOGS 日志实参为失败分类常量与异常类名，均由本类生成，无日志注入面")
    void logUnexpected(Throwable t) {
        if (LOG.isWarnEnabled()) {
            LOG.warn("whaleAudit 计划采集出现未预期异常（fail-open，不影响业务） kind={} type={}",
                    PlanCollector.FailureKind.UNEXPECTED, t.getClass().getName());
        }
    }

    /**
     * 非 MySQL 方言的一次性 WARN。
     *
     * <p>必须说清「不采集 ≠ 没有问题」：否则运维会把这个静默理解为
     * 「计划检查过了，没毛病」（HC-4 禁止的正是这种静默降级）。</p>
     *
     * @param dialect 实际方言
     * @return true = 本次调用打印了 WARN（供测试断言「只打一次」）
     */
    boolean warnUnsupportedDialectOnce(String dialect) {
        if (!unsupportedDialectWarned.compareAndSet(false, true)) {
            return false; // 已告警过：CAS 失败说明另有线程先打过了
        }
        if (LOG.isWarnEnabled()) {
            LOG.warn("whaleAudit 计划采集不支持方言 dialect='{}'（仅支持 mysql/mariadb 与 postgresql），"
                    + "采集不会发生；这不等于「计划显示没有问题」", sanitizeForLog(dialect));
            return true;
        }
        return false; // 日志级别关闭：不构造消息，但仍已标记为「已告警过」
    }

    /** 因方言不支持而告警过（测试与观测口）。 */
    boolean isUnsupportedDialectWarned() {
        return unsupportedDialectWarned.get();
    }

    /** 因权限不足而告警过（测试与观测口）。 */
    boolean isPermissionWarned() {
        return permissionWarned.get();
    }

    /**
     * EXPLAIN 查询超时设置失败的口径（一次性 WARN）。
     *
     * <p>超时是「尽力而为」的护栏：设置失败不阻断采集（HC-2 fail-open），
     * 但必须让运维知道<b>护栏没生效</b>——否则一次可能长跑的 EXPLAIN
     * 会静默地占住采样线程，而日志里没有任何线索。同一故障会在每条 SQL 上重复出现，
     * 故只提示一次（与权限不足同一口径）。</p>
     *
     * @param seconds 期望设置的秒数
     * @param e       驱动抛出的异常
     * @return true = 本次调用打印了 WARN（供测试断言「只打一次」）
     */
    @SuppressFBWarnings(value = "CRLF_INJECTION_LOGS",
            justification = "CRLF_INJECTION_LOGS 日志实参为超时秒数与驱动消息，"
                    + "驱动消息先过 sanitizeForLog（CR/LF 已替换为空格），不含 SQL 原文与口令，无日志注入面")
    boolean warnQueryTimeoutUnsupportedOnce(int seconds, SQLException e) {
        if (!queryTimeoutWarned.compareAndSet(false, true)) {
            return false; // 已告警过：CAS 失败说明另有线程先打过了
        }
        if (LOG.isWarnEnabled()) {
            LOG.warn("whaleAudit 计划采集未能设置 EXPLAIN 查询超时（{}秒，已忽略，不影响业务）：{}；"
                    + "该护栏本次未生效，大计划可能长时间占用采样线程",
                    seconds, sanitizeForLog(e.getMessage()));
            return true;
        }
        return false; // 日志级别关闭：不构造消息，但仍已标记为「已告警过」
    }

    /** 因超时设置失败而告警过（测试与观测口）。 */
    boolean isQueryTimeoutWarned() {
        return queryTimeoutWarned.get();
    }

    /**
     * 日志实参的 CR/LF 转义（<b>只转义换行</b>，不做脱敏）。
     *
     * <p>为什么需要：驱动异常消息可能含换行，会把一条 WARN 断成多行，
     * 让日志采集把它识别成两条事件（与仓库既有的 {@code CRLF_INJECTION_LOGS}
     * 处置口径一致）。</p>
     * <p>为什么<b>不做</b> SQL 脱敏：本包从不把 SQL 原文<b>作为实参</b>传给日志 ——
     * 全部日志只输出错误码 / 分类 / 驱动消息 / 方言名，原文只出现在
     * {@code EXPLAIN + sql} 的 {@code executeQuery} 实参里（SF-5 的口径是
     * 「证据、日志、JMX」不得含明文）。</p>
     * <p><b>但驱动消息本身可能引用语句片段</b>（PG 的
     * {@code syntax error at or near "..."} 会带上出错的词），这是服务端生成、
     * 我们无法在不丢失诊断信息的前提下还原的内容。此处保留驱动消息是
     <b>与 0.6.x 的 MySQL 口径一致</b>（MySQL 侧同样打印驱动消息）：
     去掉它会让 MySQL 的日志行为发生变化，那才是真正的零回归破口。
     驱动消息里的标识符片段不等于业务 SQL 原文（无字面量、无口令）。</p>
     *
     * @param raw 原始文本，可为 null
     * @return 换行被替换为空格后的文本；null 渲染为字面量 "null"
     */
    static String sanitizeForLog(String raw) {
        if (raw == null) {
            return "null";
        }
        return raw.replace('\r', ' ').replace('\n', ' ');
    }
}