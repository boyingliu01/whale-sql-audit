package io.github.boyingliu01.whaleaudit.metrics;

/**
 * 审计 JMX 视图之「<b>解析与缓存</b>」。
 *
 * <p>这组属性的共同问题是「我们的解析器和缓存表现如何」：解析失败率过高说明
 * 规则判定根本没机会执行（fail-open 会让问题静默），缓存命中率决定审计开销。</p>
 *
 * <p>{@code ParseRecoveredCount} 单列的理由（issue #12）：它是「直接解析失败、
 * 剥离顶层 RETURNING 后重试成功」的次数。它与 {@code ParseFailCount} 是
 * <b>互斥的两个结局</b>——同一个失败先被恢复尝试，恢复成功就记 recovered、
 * 不进 fail。若只上报 fail，恢复能力的存在就不可见。</p>
 */
public interface AuditParseCacheMXBean {

    /** 解析失败次数（含负缓存命中路径） */
    long getParseFailCount();

    /** RETURNING 剥离恢复次数（issue #12：直接解析失败、剥离顶层 RETURNING 后重试成功） */
    long getParseRecoveredCount();

    /** parse-fail 占比 = parseFail / totalEvaluations */
    double getParseFailRate();

    /** 负缓存命中数 */
    long getNegativeCacheHits();

    /**
     * 病态 SQL 超限跳过数（D-07 / issue #50）。
     *
     * <p>单条 SQL 超出 {@code maxSqlBytes} / {@code maxBooleanTerms} / {@code maxParenDepth}
     * 任一阈值时，解析前即被拦截（放行 + 负缓存），并计一次。与 {@code ParseFailCount}
     * 分开：这里代表「我们主动决定不解析」，不是「解析器出错」。持续非 0 且伴随业务报错，
     * 说明阈值偏紧；持续非 0 但业务正常，说明确实存在超长动态 SQL。</p>
     */
    long getOversizeSkipCount();


    long getCacheHits();

    long getCacheMisses();

    long getCacheEvictions();
}
