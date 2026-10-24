package io.github.boyingliu01.whaleaudit.explain;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.ast.statement.SQLSelectStatement;

import io.github.boyingliu01.whaleaudit.sql.SqlParser;

/**
 * <b>采集准入</b>：一条请求是否值得发 EXPLAIN，以及被拒绝时该记哪个指标。
 *
 * <h3>为什么从 {@link PlanCollector} 拆出来</h3>
 * <p>{@code admit()} 是采集链路的第一个决策点，它的三条拒绝路径各自对应一个不同的
 * 指标（{@code planUnsupportedDialect} / {@code planSqlUnavailable} /
 * {@code planNonSelectSkipped}）。这段逻辑原先是 {@code PlanCollector} 里的四个私有方法，
 * 夹在连接借用、结果集解析、失败上报之间 —— 而它其实是<b>完全独立于 IO 的纯判定</b>：
 * 只需要一条请求和配置里的方言，不需要连接、不需要时钟。抽出来后它可以被直接单测，
 * 也让 {@code PlanCollector} 的类体只剩下「借连接 → EXPLAIN → 上报」。
 *
 * <h3>为什么计数必须在判定内部完成（这是本类存在的核心理由）</h3>
 * <p>三条失败路径要计的指标不同。如果把判定与计数分开（判定返回「为什么失败」，
 * 外层再 switch 计数），外层就必须把「失败原因 → 指标」的映射再写一遍。
 * 两份映射一旦漂移，指标就会系统性偏差 —— 最典型的后果是「方言不支持」
 * 被算成「非 SELECT」，运维照指标去查语句类型，查的方向完全错了。
 * 因此本类的每条 {@code reject} 分支都<b>就地计数并立即返回</b>，
 * 不给调用方留下「稍后再记」的机会。
 *
 * <h3>为什么解析失败按「非 SELECT」而非「SQL 不可用」计</h3>
 * <p>「SQL 无法解析」的正确归口是 filter 层的 {@code parseFail}——该 SQL 根本走不到
 * 采集（审计器在解析阶段就已 fail-open 或阻断）。能走到这里的请求，其 SQL 一定
 * 已被解析过一次，此时再解析失败属于极端边角（例如两次解析之间 SQL 文本被改写），
 * 合并进 {@code planNonSelectSkipped} 而不是虚增 {@code planSqlUnavailable}
 * 才是保守且不误导的口径。</p>
 */
final class PlanAdmission {

    private static final String DIALECT_MYSQL = "mysql";
    private static final String DIALECT_MARIADB = "mariadb";

    private final PlanMetricsSink metrics;
    private final PlanFailureDiagnostics diagnostics;

    /**
     * @param metrics     计划指标（记录拒绝原因；{@link PlanMetricsSink#noop()} 时仅判定）
     * @param diagnostics 诊断出口（一次性 WARN 的并发保证在它内部）
     */
    PlanAdmission(PlanMetricsSink metrics, PlanFailureDiagnostics diagnostics) {
        this.metrics = metrics;
        this.diagnostics = diagnostics;
    }

    /**
     * 准入判定：方言 → SQL 可用性 → 是否全为 SELECT，按此顺序短路。
     *
     * <p>顺序不能调换：方言不支持时，对 SQL 内容做任何判断都没有意义，
     * 而把方言检查放在最后会让「PG 库里的 SELECT」被计入 {@code planSampled} 的候选，
     * 指标上表现为「支持了不该支持的方言」。</p>
     *
     * @param request  采集请求
     * @param dialect  配置的方言（已由 {@code ExplainConfig} 规范化为小写）
     * @return true=可以继续采集
     */
    boolean admit(PlanRequest request, String dialect) {
        if (!isSupportedDialect(dialect)) {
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
     *
     * @param sql 原始 SQL
     * @return true=全部语句均为 SELECT
     */
    static boolean allStatementsAreSelect(String sql) {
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
     *
     * @param request 采集请求
     * @return true=可用于 EXPLAIN
     */
    static boolean hasUsableSql(PlanRequest request) {
        if (request.sqlDigest() == null) {
            return false;
        }
        return request.sql() != null && !request.sql().trim().isEmpty();
    }

    /**
     * 方言是否受支持（{@code mysql} / {@code mariadb}）。
     *
     * <p>不支持时打<b>一次性</b> WARN 并返回 false；「只打一次」的并发保证在
     * {@link PlanFailureDiagnostics#warnUnsupportedDialectOnce(String)}。</p>
     *
     * @param dialect 配置的方言
     * @return true=受支持
     */
    boolean isSupportedDialect(String dialect) {
        if (DIALECT_MYSQL.equals(dialect) || DIALECT_MARIADB.equals(dialect)) {
            return true;
        }
        diagnostics.warnUnsupportedDialectOnce(dialect);
        return false;
    }

    /**
     * 本采集器是否已就「方言不支持」告警过（转发给诊断出口）。
     *
     * @return true=已告警
     */
    boolean isUnsupportedDialectWarned() {
        return diagnostics.isUnsupportedDialectWarned();
    }
}
