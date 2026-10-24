package io.github.boyingliu01.whaleaudit.explain;

/**
 * 计划采集的<b>缓存与指纹表</b>指标。
 *
 * <p>这两件事放在一起，是因为它们回答同一个问题：<b>「我们记住了什么」</b>。
 * {@code PlanCache} 记住「这条指纹的计划是什么」，{@code PlanFingerprintTable}
 * 记住「这条指纹被见过几次」。前者的命中率决定采集成本，后者的淘汰规模决定
 * 阈值判定是否在「遗忘」——两者一起看才能判断旁路的记忆力够不够。</p>
 *
 * <p>{@code planFingerprintCountsDiscarded} 与 {@code planFingerprintTableEvicted}
 * 是一对：前者是「淘汰了几次」，后者是「一共丢了多少计数」。
 * 只上报前者会低估问题规模（一次淘汰可能丢上千条计数）。</p>
 */
public interface PlanCacheMetricsSink {

    /** 实际命中缓存、因此<b>没有</b>执行 EXPLAIN 的次数（省下的采集成本）。 */
    void planCacheHit(long delta);

    /** 缓存未命中、必须执行 EXPLAIN 的次数（{@code planEligible} 除去缓存命中部分）。 */
    void planCacheMiss(long delta);

    /** 指纹计数表淘汰事件的<b>发生次数</b>（NFR-4 的 {@code planFingerprintTableEvicted}）。 */
    void planFingerprintTableEvicted(long delta);

    /** 上述淘汰事件中<b>被丢弃的观测计数总和</b>（淘汰规模的量化）。 */
    void planFingerprintCountsDiscarded(long delta);
}
