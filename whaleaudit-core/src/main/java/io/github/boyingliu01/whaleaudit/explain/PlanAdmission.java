package io.github.boyingliu01.whaleaudit.explain;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.ast.statement.SQLSelectStatement;

import io.github.boyingliu01.whaleaudit.sql.SqlParser;

import java.util.List;

/**
 * <b>采集准入</b>：一条请求是否值得发 EXPLAIN，以及被拒绝时该记哪个指标。
 *
 * <h3>为什么从 {@link PlanCollector} 拆出来</h3>
 * <p>{@code admit()} 是采集链路的第一个决策点，它的几条拒绝路径各自对应一个不同的
 * 指标（{@code planUnsupportedDialect} / {@code planSqlUnavailable} /
 * {@code planNonSelectSkipped} / {@code planMultiStatementSkipped}）。这段逻辑原先是
 * {@code PlanCollector} 里的四个私有方法，夹在连接借用、结果集解析、失败上报之间 ——
 * 而它其实是<b>完全独立于 IO 的纯判定</b>：只需要一条请求和装配期定好的有效方言，
 * 不需要连接、不需要时钟。抽出来后它可以被直接单测，
 * 也让 {@code PlanCollector} 的类体只剩下「借连接 → EXPLAIN → 上报」。</p>
 *
 * <h3>为什么计数必须在判定内部完成（这是本类存在的核心理由）</h3>
 * <p>各条失败路径要计的指标不同。如果把判定与计数分开（判定返回「为什么失败」，
 * 外层再 switch 计数），外层就必须把「失败原因 → 指标」的映射再写一遍。
 * 两份映射一旦漂移，指标就会系统性偏差 —— 最典型的后果是「方言不支持」
 * 被算成「非 SELECT」，运维照指标去查语句类型，查的方向完全错了。
 * 因此本类的每条 {@code reject} 分支都<b>就地计数并立即返回</b>，
 * 不给调用方留下「稍后再记」的机会。</p>
 *
 * <h3>为什么解析失败按「非 SELECT」而非「SQL 不可用」计</h3>
 * <p>「SQL 无法解析」的正确归口是 filter 层的 {@code parseFail}——该 SQL 根本走不到
 * 采集（审计器在解析阶段就已 fail-open 或阻断）。能走到这里的请求，其 SQL 一定
 * 已被解析过一次，此时再解析失败属于极端边角（例如两次解析之间 SQL 文本被改写），
 * 合并进 {@code planNonSelectSkipped} 而不是虚增 {@code planSqlUnavailable}
 * 才是保守且不误导的口径。</p>
 *
 * <h3>为什么 PostgreSQL 只接受单语句（设计 §5.1）</h3>
 * <p>{@code EXPLAIN (FORMAT JSON)} 在数据库侧<b>只接受单条语句</b>：多条语句会直接
 * 报语法错。MySQL 的 {@code EXPLAIN} 可以一次解释多条 SELECT，因此 MySQL 侧保持
 * 「全部是 SELECT 即放行」（零回归）。PG 侧提前拒绝多语句，是为了不把一次
 * <b>注定失败</b> 的采集送到数据库 —— 那会白白占用一次连接借用与一次往返。</p>
 */
final class PlanAdmission {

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
     * 准入判定：方言 → SQL 可用性 → 是否全为 SELECT → PG 单语句，按此顺序短路。
     *
     * <p>顺序不能调换：方言不支持时，对 SQL 内容做任何判断都没有意义，
     * 而把方言检查放在最后会让「PG 库里的 SELECT」被计入 {@code planSampled} 的候选，
     * 指标上表现为「支持了不该支持的方言」。</p>
     *
     * @param request 采集请求
     * @param dialect 装配期定好的有效方言（不可为 null）
     * @return true=可以继续采集
     */
    boolean admit(PlanRequest request, EffectiveDialect dialect) {
        if (!dialect.isSupported()) {
            metrics.planUnsupportedDialect(1L);
            diagnostics.warnUnsupportedDialectOnce(dialect.effective());
            return false;
        }
        if (!hasUsableSql(request)) {
            metrics.planSqlUnavailable(1L);
            return false;
        }
        return admitStatements(request, dialect);
    }

    /**
     * 语句级准入：全为 SELECT → PG 单语句（设计 §5.1）。
     *
     * <p>与 {@link #admit(PlanRequest, EffectiveDialect)} 分开是因为两段的判定对象不同：
     * 前者看「这条请求本身」（方言、SQL 是否可用），后者看「解析出的语句列表」。
     * 分开后每段只有两条拒绝路径，判定顺序（方言 → SQL 可用性 → 全 SELECT → PG 单语句）
     * 仍然是同一条直线。</p>
     *
     * @param request 采集请求（SQL 已确认可用）
     * @param dialect 装配期定好的有效方言
     * @return true=可以继续采集
     */
    private boolean admitStatements(PlanRequest request, EffectiveDialect dialect) {
        List<SQLStatement> statements = parseStatements(request.sql(), dialect.druidDbType());
        if (statements == null) {
            // 解析失败：既有口径合并进 planNonSelectSkipped（见类注释「三」）
            metrics.planNonSelectSkipped(1L);
            return false;
        }
        if (!allStatementsAreSelect(statements)) {
            metrics.planNonSelectSkipped(1L);
            return false;
        }
        if (isPgMultiStatement(dialect, statements)) {
            metrics.planMultiStatementSkipped(1L);
            return false;
        }
        return true;
    }

    /**
     * 是否为「PG 上的非单语句」（{@code EXPLAIN (FORMAT JSON)} 只接受单条语句）。
     *
     * <p>PG 侧要求<b>恰好一条</b>语句：多语句必然语法错；解析出 0 条（纯注释/空白）
     * 同样没有可解释的语句，一并归入本口径。MySQL 侧不受此限制：
     * {@code EXPLAIN} 可以一次解释多条 SELECT，保持既有行为不变。</p>
     *
     * @param dialect    有效方言
     * @param statements 已解析的语句列表
     * @return true=PG 且语句数不为 1
     */
    private static boolean isPgMultiStatement(EffectiveDialect dialect, List<SQLStatement> statements) {
        return dialect.isPostgresql() && statements.size() != 1;
    }

    /**
     * 解析 SQL 为语句列表；解析失败返回 {@code null}（<b>不抛异常</b>）。
     *
     * <p>{@code null} 与「空列表」必须区分：解析失败是「判定不出语句类型」，
     * 合并进 {@code planNonSelectSkipped}；而解析成功但没有语句（纯注释 SQL）
     * 在 MySQL 侧沿用 0.6.x 的判定（零条语句即「全是 SELECT」，继续放行）。</p>
     *
     * @param sql     原始 SQL
     * @param dbType  解析方言
     * @return 语句列表；解析失败时为 {@code null}
     */
    private static List<SQLStatement> parseStatements(String sql, DbType dbType) {
        try {
            // 原样返回：解析器若返回 null，含义是「解析失败」，
            // 不能折叠成空列表——空列表在 MySQL 侧意为「零条语句即全是 SELECT」，
            // 继续放行；把「解析失败」折叠成它，等于在解析器契约变化时把
            // 「判定不出语句类型」当成「全是 SELECT」，方向与「解析失败保守不采集」相反。
            return SqlParser.parseStatements(sql, dbType);
        } catch (Exception e) {
            // 解析失败 = 无法判定语句类型。保守方向是「不采集」：对 DML 发 EXPLAIN 只会换来 1142。
            // 不在这里单独计数：「SQL 无法解析」的正确归口是 filter 层的 parseFail，
            // 该 SQL 根本走不到采集；这里只让它落入 planNonSelectSkipped 的合并口径。
            return null; // NOPMD ReturnEmptyCollectionRatherThanNull null=无法判定语句类型，而非"没有语句"
        }
    }

    /**
     * 是否只含 SELECT 语句（HC-7）。
     *
     * <p>用 Druid AST 判定而不是字符串前缀匹配：{@code /* c *}{@code / SELECT ...}、
     * {@code WITH ... SELECT ...}、{@code (SELECT ...) UNION (SELECT ...)} 的文本千变万化，
     * 而 AST 的顶层类型是确定的。多语句时要求<b>每一条</b>都是 SELECT
     * （{@code SELECT 1; DROP TABLE t} 这种拼接不应被当成 SELECT）。
     * 零条语句（纯注释/空白 SQL）视为「全是 SELECT」——这是 0.6.x 的原判定，
     * 保持 MySQL 侧行为不变；PG 侧另有「恰好一条语句」的准入要求。</p>
     *
     * @param statements 已解析的语句列表（可为空）
     * @return true=全部语句均为 SELECT
     */
    static boolean allStatementsAreSelect(List<SQLStatement> statements) {
        for (SQLStatement statement : statements) {
            if (!(statement instanceof SQLSelectStatement)) {
                return false;
            }
        }
        return true;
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
     * 本采集器是否已就「方言不支持」告警过（转发给诊断出口）。
     *
     * @return true=已告警
     */
    boolean isUnsupportedDialectWarned() {
        return diagnostics.isUnsupportedDialectWarned();
    }
}
