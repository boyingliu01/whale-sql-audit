package io.github.boyingliu01.whaleaudit.metrics;

import java.util.concurrent.atomic.AtomicLong;

/**
 * 解析与缓存计数器。
 *
 * <h3>为什么不只收拢字段，还要自带派生指标</h3>
 * <p>{@code parseFailRate = parseFail / totalEvaluations} 的分子在本组、分母在
 * {@link AuditVerdictCounters}。把它实现成本类方法需要跨组读分母，因此这里
 * <b>接收分母作为参数</b>而不是自己持有：这样「谁定义比率」与「谁定义总数」
 * 没有循环依赖，也让 {@code AuditMetrics} 明确成为两者的组合点。</p>
 *
 * <p>{@code parseRecovered} 与 {@code parseFail} 是<b>互斥的两个结局</b>
 * （见 {@link AuditParseCacheMXBean} 的说明）：同一个失败先尝试 RETURNING 剥离恢复，
 * 恢复成功就记 recovered、不进 fail。两者加起来才等于「解析出错的次数」。</p>
 */
final class AuditParseCacheCounters {

    /** 解析失败次数（含负缓存命中路径）。 */
    private final AtomicLong parseFailCount = new AtomicLong();

    /** RETURNING 剥离恢复次数（issue #12：直接解析失败、剥离后重试成功）。 */
    private final AtomicLong parseRecoveredCount = new AtomicLong();

    /** 负缓存命中数。 */
    private final AtomicLong negativeCacheHits = new AtomicLong();

    /**
     * 病态 SQL 超限跳过数（D-07 / issue #50）。
     *
     * <p>与 {@code parseFail} 分开计：前者是「我们主动判定这条太大、不值得解析」，
     * 后者是「解析器真出错了」。混在一起会让运维无法区分「阈值配置是否过紧」与
     * 「方言盲区又出现了」。</p>
     */
    private final AtomicLong oversizeSkipCount = new AtomicLong();

    private final AtomicLong cacheHits = new AtomicLong();
    private final AtomicLong cacheMisses = new AtomicLong();
    private final AtomicLong cacheEvictions = new AtomicLong();

    void incParseFail() {
        parseFailCount.incrementAndGet();
    }

    void incParseRecovered() {
        parseRecoveredCount.incrementAndGet();
    }

    void incNegativeCacheHit() {
        negativeCacheHits.incrementAndGet();
    }

    void incOversizeSkip() {
        oversizeSkipCount.incrementAndGet();
    }

    void incCacheHit() {
        cacheHits.incrementAndGet();
    }

    void incCacheMiss() {
        cacheMisses.incrementAndGet();
    }

    /**
     * 记一次淘汰，可一次记多条。
     *
     * @param delta 本次淘汰的条目数（{@code <= 0} 时不记账：LRU 淘汰数只增不减，
     *              差值算错成负数说明上游统计有误，记进去会污染「淘汰总量」）
     */
    void incCacheEviction(long delta) {
        if (delta > 0L) {
            cacheEvictions.addAndGet(delta);
        }
    }

    long parseFailCount() {
        return parseFailCount.get();
    }

    long parseRecoveredCount() {
        return parseRecoveredCount.get();
    }

    long negativeCacheHits() {
        return negativeCacheHits.get();
    }

    long oversizeSkipCount() {
        return oversizeSkipCount.get();
    }

    long cacheHits() {
        return cacheHits.get();
    }

    long cacheMisses() {
        return cacheMisses.get();
    }

    long cacheEvictions() {
        return cacheEvictions.get();
    }

    /**
     * parse-fail 占比。
     *
     * @param totalEvaluations 评估总量（分母由调用方提供，见类注释）
     * @return 占比 ∈ [0, 1]；分母为 0 时返回 0（无评估 → 无失败率，而非除零）
     */
    double parseFailRate(long totalEvaluations) {
        return totalEvaluations == 0L ? 0.0 : (double) parseFailCount.get() / totalEvaluations;
    }
}
