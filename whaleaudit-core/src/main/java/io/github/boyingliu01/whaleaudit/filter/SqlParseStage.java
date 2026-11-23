package io.github.boyingliu01.whaleaudit.filter;

import io.github.boyingliu01.whaleaudit.config.AuditConfig;
import com.alibaba.druid.sql.ast.SQLStatement;
import io.github.boyingliu01.whaleaudit.cache.NegativeCache;
import io.github.boyingliu01.whaleaudit.metrics.AuditMetrics;
import io.github.boyingliu01.whaleaudit.sql.SqlComplexityScanner;
import io.github.boyingliu01.whaleaudit.sql.SqlParser;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;

/**
 * <b>解析阶段</b>：SQL 文本 → 语句列表，以及解析失败的一切处置。
 *
 * <h3>为什么从 {@code WhaleAuditFilter} 拆出来</h3>
 * <p>{@code WhaleAuditFilter} 是一个 Druid {@code Filter} 实现，约 30 个方法是框架
 * 强制的重写入口（{@code connection_prepareStatement} × 6、{@code statement_executeUpdate} × 4 …）。
 * 这些入口本身只是一行转调，无法也不该移动。真正吃篇幅的是它们背后的三件事：</p>
 * <ol>
 *   <li><b>解析</b>与解析失败的处置（本类）；</li>
 *   <li>解析成功后的逐语句规则评估（{@link StatementEvaluator}）；</li>
 *   <li>生命周期与 JMX/调度装配（留在 Filter）。</li>
 * </ol>
 * <p>拆开之后 Filter 的成员数回到「适配器 + 装配」该有的规模，而本类可以脱离
 * Druid 的 Filter 生命周期被单独测试（它只需要 parser、负缓存、指标、上报器）。</p>
 *
 * <h3>为什么解析失败的所有出口都在本类</h3>
 * <p>「解析失败怎么办」是本模块最容易被改错的判定：它同时涉及负缓存写入时机、
 * fail-open / fail-closed 配置、prod 强制观测降级、以及三类不同原因的区分。
 * 只要有一个出口分散在别处，「负缓存写不写」和「计数加几次」就会不一致。
 * 因此<b>只有本类</b>能往负缓存写、只有本类能产出解析失败结论。</p>
 *
 * <h3>fail-open 纪律</h3>
 * <p>本类的每个公开入口都不得向调用方抛异常：审计是旁路，任何内部故障都必须
 * 放行并计数，绝不能反向打断业务 SQL。</p>
 */
final class SqlParseStage {
    /** 日志里 SQL 的最大长度：解析失败日志要能看出问题又不能让单条日志淹没日志文件。 */
    private static final int MAX_LOG_SQL_CHARS = 200;

    private static final Logger LOG = LoggerFactory.getLogger(SqlParseStage.class);

    /** 负缓存命中时的上报原因（与解析失败区分，便于日志侧统计）。 */
    static final String REASON_NEGATIVE_CACHE = "negative-cache-hit";

    /** 解析出空语句列表时的上报原因。 */
    static final String REASON_EMPTY_LIST = "empty-statement-list";

    /** 病态 SQL 超限跳过时的上报原因前缀（D-07 / issue #50，后接 {@code :bytes|:boolean_terms|:paren_depth}）。 */
    static final String REASON_OVERSIZE = "oversize-skip";

    private final NegativeCache negativeCache;
    private final ViolationReporter reporter;
    private final AtomicBoolean returningRecoveryLogged;
    private final AuditMetrics metrics;
    /** 超限 WARN 去重：每类原因每实例只打一条（持续性观测走 OversizeSkipCount 指标）。 */
    private final Set<SqlComplexityScanner.Reason> oversizeLogged =
            Collections.synchronizedSet(EnumSet.noneOf(SqlComplexityScanner.Reason.class));

    SqlParseStage(NegativeCache negativeCache, ViolationReporter reporter,
                  AtomicBoolean returningRecoveryLogged, AuditMetrics metrics) {
        this.negativeCache = negativeCache;
        this.reporter = reporter;
        this.returningRecoveryLogged = returningRecoveryLogged;
        this.metrics = metrics;
    }

    /**
     * 解析一条 SQL。
     *
     * @param sql 原始 SQL（调用方已保证非空）
     * @param ac  当前生效配置
     * @return 语句列表；非 null 且非空时调用方继续评估，否则本方法已产出失败结论
     */
    ParseOutcome parse(String sql, AuditConfig ac) {
        // ① 规模预检（D-07 / issue #50）：超限不再送解析器。Druid 对 OR/IN 逐项递归，
        //    单条超大语句会在业务线程抛 StackOverflowError，且每次执行都复现。
        //    处置与解析失败同口径：fail-open 放行 + 独立计数
        SqlComplexityScanner.Reason oversize = SqlComplexityScanner.check(
                sql, ac.getMaxSqlBytes(), ac.getMaxBooleanTerms(), ac.getMaxParenDepth());
        if (oversize != null) {
            return ParseOutcome.failed(onOversizeSkip(sql, ac, oversize));
        }

        // ② 负缓存：解析失败结论命中则不重复解析（fail-open 结论为 null 也直接放行，绝不继续解析）
        String negKey = NegativeCache.keyOf(sql);
        if (negativeCache.get(negKey)) {
            onNegativeCacheHit(sql);
            return ParseOutcome.failed(parseFailResult(ac, sql));
        }

        // ③ 解析（多语句返回列表逐条处理）。解析失败走 RETURNING 剥离恢复
        //    （issue #12：Druid 1.2.28 PG 方言对 DELETE 仍只接受裸 RETURNING *，
        //    列清单形态如 Prisma/Hibernate delete；恢复成功继续正常评估，不写负缓存）
        List<SQLStatement> statements;
        try {
            SqlParser.ParseResult pr = SqlParser.parse(sql, ac.getDbType());
            statements = pr.getStatements();
            if (pr.isRecovered()) {
                onReturningRecovered(sql);
            }
        } catch (Exception e) {
            return ParseOutcome.failed(
                    onParseFailure(sql, ac, negKey, rootMessage(e), true));
        }
        if (statements == null || statements.isEmpty()) {
            return ParseOutcome.failed(
                    onParseFailure(sql, ac, negKey, REASON_EMPTY_LIST, false));
        }
        return ParseOutcome.parsed(statements);
    }

    /**
     * 病态 SQL 超限处置（D-07 / issue #50）。
     *
     * <p>与 {@link #onParseFailure} 的区别只在计数口径：超限是「我们主动判定不解析」，
     * 记 {@code oversizeSkip} 而<b>不</b>记 {@code parseFail}——否则阈值配置是否过紧
     * 与「解析器又出错了」在指标上无法区分。</p>
     *
     * <p>负缓存照写（键与解析失败同一口径），但它对超限语句<b>不省事</b>：预检排在
     * 负缓存查询之前（见 {@link #parse}），同一条超长 SQL 的后续执行仍会先扫一遍再命中负缓存。
     * 写它的目的是处置口径统一，而不是省掉扫描；省日志由 {@link #logOversizeSkipOnce} 的
     * 去重完成。</p>
     *
     * <p>处置结论沿用 {@link #parseFailResult}：默认 fail-open 放行；仅当显式配置
     * {@code parseFailAction=BLOCK} 且阻断真实生效时才阻断。方向与 Phase C 一致：
     * 宁可漏检一条病态语句，不可让它把业务线程或审计链路拖垮。</p>
     *
     * @return 阻断用异常；{@code null} 表示放行
     */
    private java.sql.SQLException onOversizeSkip(String sql, AuditConfig ac,
                                                 SqlComplexityScanner.Reason reason) {
        negativeCache.put(NegativeCache.keyOf(sql));
        if (metrics != null) {
            metrics.incOversizeSkip();
        }
        logOversizeSkipOnce(sql, ac, reason);
        reporter.reportParseFailure(sql, REASON_OVERSIZE + ":" + reason.name().toLowerCase(Locale.ROOT));
        return parseFailResult(ac, sql);
    }

    /**
     * 超限告警：每 Filter 实例每类原因仅一次 WARN。
     *
     * <p>D-07 的放大器正是「每次执行都 WARN」；持续性观测由 {@code OversizeSkipCount}
     * 指标和 5 分钟汇总日志承担，这里只保证首次出现可见。</p>
     */
    @SuppressFBWarnings(value = "CRLF_INJECTION_LOGS",
            justification = "日志实参为内部状态/配置值/异常消息，非外部不可信输入，无日志注入面")
    private void logOversizeSkipOnce(String sql, AuditConfig ac, SqlComplexityScanner.Reason reason) {
        if (oversizeLogged.add(reason) && LOG.isWarnEnabled()) {
            LOG.warn("whaleAudit 病态 SQL 超限，跳过审计（fail-open 放行；D-07，issue #50）| reason={}"
                    + " | maxSqlBytes={}, maxBooleanTerms={}, maxParenDepth={} | sample=\"{}\"",
                    reason, ac.getMaxSqlBytes(), ac.getMaxBooleanTerms(), ac.getMaxParenDepth(),
                    truncate(sql));
        }
    }


    /**
     * 解析失败处置：按需写负缓存 + 计数 + 上报 + 配置化处置结果。
     *
     * <p>仅解析异常路径写负缓存（{@code putNegativeCache=true}）：空语句列表虽然也是
     * 「不能审计」，但它是 SQL 结构问题而非方言/语法盲区，缓存它会让用户改完 SQL
     * 之后仍被旧结论挡住。</p>
     *
     * @param sql              原始 SQL
     * @param ac               当前配置
     * @param negKey           负缓存键
     * @param reason           失败原因（进日志与上报）
     * @param putNegativeCache 是否写负缓存
     * @return 阻断用异常；null 表示放行
     */
    @SuppressFBWarnings(value = "CRLF_INJECTION_LOGS",
            justification = "日志实参为内部状态/配置值/异常消息，非外部不可信输入，无日志注入面")
    private java.sql.SQLException onParseFailure(String sql, AuditConfig ac, String negKey,
                                                 String reason, boolean putNegativeCache) {
        if (putNegativeCache) {
            negativeCache.put(negKey);
        }
        if (metrics != null) {
            metrics.incParseFail();
        }
        reporter.reportParseFailure(sql, reason);
        return parseFailResult(ac, sql);
    }

    /** 负缓存命中：计数 + 上报（返回值由调用方统一走 parseFailResult，fail-open 时为 null 也直接放行）。 */
    private void onNegativeCacheHit(String sql) {
        if (metrics != null) {
            metrics.incNegativeCacheHit();
            metrics.incParseFail();
        }
        reporter.reportParseFailure(sql, REASON_NEGATIVE_CACHE);
    }

    /**
     * RETURNING 剥离恢复命中（issue #12）：计数 + 每 Filter 实例仅一次 WARN。
     *
     * <p>高频 ORM delete 路径按次 WARN 会刷屏，持续性观测由 {@code parseRecovered} 指标
     * （JMX + 5 分钟汇总日志）承担；单次 WARN 保证方言盲区兜底首次可见。</p>
     *
     * @param sql 原始 SQL
     */
    @SuppressFBWarnings(value = "CRLF_INJECTION_LOGS",
            justification = "日志实参为内部状态/配置值/异常消息，非外部不可信输入，无日志注入面")
    private void onReturningRecovered(String sql) {
        if (metrics != null) {
            metrics.incParseRecovered();
        }
        if (returningRecoveryLogged.compareAndSet(false, true) && LOG.isWarnEnabled()) {
            LOG.warn("whaleAudit 解析恢复：直接解析失败，剥离顶层 RETURNING 后重试成功"
                    + "（Druid 方言盲区兜底，issue #12；该提示每数据源仅打印一次，"
                    + "持续计数见 parseRecovered 指标）| sample=\"{}\"", truncate(sql));
        }
    }

    /**
     * 解析失败处置结论：默认 ALLOW；配置 BLOCK 且阻断真实生效（{@code isBlockingEffective}）时
     * 阻断（同 93001/WA001 语义）。prod/shadow 强制观测（G1）时降级：不阻断，
     * warn 记录 + shadow 计数（与违规 ERROR 处置同口径）。
     *
     * @param ac  当前配置
     * @param sql 原始 SQL
     * @return 阻断用异常；null 表示放行
     */
    @SuppressFBWarnings(value = "CRLF_INJECTION_LOGS",
            justification = "日志实参为内部状态/配置值/异常消息，非外部不可信输入，无日志注入面")
    private java.sql.SQLException parseFailResult(AuditConfig ac, String sql) {
        if (ac.getParseFailAction() == AuditConfig.ParseFailAction.BLOCK) {
            if (ac.isBlockingEffective()) {
                return new java.sql.SQLException(
                        "whaleAudit 阻断（解析失败，parseFailAction=BLOCK） | sample=\"" + truncate(sql) + "\"",
                        WhaleAuditFilter.BLOCK_SQLSTATE, WhaleAuditFilter.BLOCK_VENDOR_CODE);
            }
            // prod 只观测不阻断（G1）：降级为 shadow 计数 + warn 日志
            if (metrics != null) {
                metrics.incShadow();
            }
            if (LOG.isWarnEnabled()) {
                LOG.warn("whaleAudit 解析失败配置 parseFailAction=BLOCK，但阻断未生效（prod/shadow 强制观测），"
                        + "降级放行 | sample=\"{}\"", truncate(sql));
            }
        }
        return null;
    }

    /** 截断 SQL 供日志样本使用（不输出完整语句，避免敏感值进日志）。 */
    @SuppressFBWarnings(value = "CRLF_INJECTION_LOGS",
            justification = "日志实参为 SQL 样本(已截断)/失败原因，内部生成，无日志注入面（自 WhaleAuditFilter 迁入的解析失败处置）")
    static String truncate(String s) {
        if (s == null) {
            return "null";
        }
        return s.length() > MAX_LOG_SQL_CHARS ? s.substring(0, MAX_LOG_SQL_CHARS) + "..." : s;
    }

    /** 取异常的可读原因（{@code getMessage()} 为空时用类名，避免日志出现空白原因）。 */
    static String rootMessage(Throwable t) {
        String msg = t.getMessage();
        return msg == null || msg.isEmpty() ? t.getClass().getSimpleName() : msg;
    }

    /** 解析阶段的结果：要么拿到非空语句列表，要么已产出处置结论。 */
    static final class ParseOutcome {

        private final List<SQLStatement> statements;
        private final java.sql.SQLException block;

        private ParseOutcome(List<SQLStatement> statements, java.sql.SQLException block) {
            this.statements = statements;
            this.block = block;
        }

        static ParseOutcome parsed(List<SQLStatement> statements) {
            return new ParseOutcome(statements, null);
        }

        static ParseOutcome failed(java.sql.SQLException block) {
            return new ParseOutcome(null, block);
        }

        boolean isParsed() {
            return statements != null;
        }

        List<SQLStatement> statements() {
            return statements;
        }

        java.sql.SQLException block() {
            return block;
        }
    }
}
