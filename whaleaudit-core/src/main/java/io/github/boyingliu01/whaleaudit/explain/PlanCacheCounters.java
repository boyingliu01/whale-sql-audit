package io.github.boyingliu01.whaleaudit.explain;

import java.util.concurrent.atomic.AtomicLong;

/**
 * 采集<b>缓存与指纹表</b>计数。
 *
 * <p>与 {@link PlanCacheMetricsSink} 分组一致，与 {@link PlanCache} /
 * {@link PlanFingerprintTable} 的职责对应。这两组数字放在一起看才有意义：
 * 一次淘汰事件可能丢掉上千条计数，只记「淘汰了几次」会低估问题规模。</p>
 *
 * <p>为什么计数与 {@link PlanMetrics} 分开：指标对象要在每次 SQL 执行路径上被自增，
 * 它们不该与 JMX 注册、周期汇总线程、汇总格式化这些「重」状态混在同一个类里。
 * 拆开之后本类只是一个纯计数容器，可以被单独测试，也不会因为 JMX 生命周期
 * （register / unregister）而引入双写或泄漏。</p>
 */
final class PlanCacheCounters {

    /** 模板缓存命中次数。 */
    private final AtomicLong cacheHits = new AtomicLong();

    /** 模板缓存未命中次数。 */
    private final AtomicLong cacheMisses = new AtomicLong();

    /** 指纹表因容量上限被淘汰的次数。 */
    private final AtomicLong fingerprintTableEvicted = new AtomicLong();

    /** 因指纹表淘汰而丢弃的计数条目数（一次淘汰可能丢弃多条，故与次数分开记）。 */
    private final AtomicLong fingerprintCountsDiscarded = new AtomicLong();

    void addCacheHit(long delta) {
        cacheHits.addAndGet(delta);
    }

    void addCacheMiss(long delta) {
        cacheMisses.addAndGet(delta);
    }

    void addFingerprintTableEvicted(long delta) {
        fingerprintTableEvicted.addAndGet(delta);
    }

    void addFingerprintCountsDiscarded(long delta) {
        fingerprintCountsDiscarded.addAndGet(delta);
    }

    long cacheHits() {
        return cacheHits.get();
    }

    long cacheMisses() {
        return cacheMisses.get();
    }

    long fingerprintTableEvicted() {
        return fingerprintTableEvicted.get();
    }

    long fingerprintCountsDiscarded() {
        return fingerprintCountsDiscarded.get();
    }
}
