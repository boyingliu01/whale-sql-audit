package io.github.boyingliu01.whaleaudit.explain;

/**
 * 计划采集 JMX 视图之「<b>缓存与指纹表</b>」。
 *
 * <p>这组属性的共同问题域是「<b>我们记住了什么、忘了什么</b>」：缓存命中率决定
 * 采集成本是否被摊薄，指纹表的淘汰决定阈值判定是否在「遗忘」。
 * 它们与吞吐漏斗（{@link PlanThroughputMXBean}）和诊断信号
 * （{@link PlanDiagnosticsMXBean}）无关，因此单独成接口。</p>
 *
 * <p>调优提示：{@code CacheHits / (CacheHits + CacheMisses)} 是缓存有效率；
 * 若 {@code FingerprintTableEvicted} 持续增长，说明 {@code maxTrackedFingerprints}
 * 相对业务 SQL 的基数偏小，`sampleThreshold` 的「N 次后采样」会反复从头开始计数。</p>
 */
public interface PlanCacheMXBean {

    /** 命中计划缓存的次数（命中则不重复 EXPLAIN）。 */
    long getCacheHits();

    /** 未命中计划缓存的次数。 */
    long getCacheMisses();

    /** 指纹表换表（超上限淘汰）的次数。 */
    long getFingerprintTableEvicted();

    /** 指纹表换表时丢弃的计数量（用于判断阈值判定是否在「遗忘」）。 */
    long getFingerprintCountsDiscarded();
}
