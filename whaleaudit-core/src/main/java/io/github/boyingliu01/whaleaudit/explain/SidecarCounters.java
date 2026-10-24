package io.github.boyingliu01.whaleaudit.explain;

import java.util.concurrent.atomic.AtomicLong;

/**
 * 旁路队列的<b>提交侧计数</b>：丢弃 / 采样 / 跳过。
 *
 * <h3>为什么这三个计数要单独成类</h3>
 * <p>它们与 {@link ExplainSidecar} 的另外 10 个成员性质不同：队列、限流器、指纹表是
 * <b>协作者</b>，而这三个是旁路自己的<b>观测值</b>。混在同一片字段区里时，
 * 「哪些字段是装配进来的、哪些是本对象自己的计数」没有视觉区分，而
 * {@code ExplainSidecar} 恰好在生命周期（start/close）上有复杂的状态机，
 * 字段归属不清会直接导致「这个计数该在哪个阶段清零」的判断出错。</p>
 *
 * <h3>为什么它们必须独立于指标存在</h3>
 * <p>{@code metrics} 可能是一个空实现（S4 无指标时）甚至为 null 的等价形态。
 * 若这三个数只存在于指标里，那么在「没有指标实现」的部署上就完全无法观测旁路
 * 是否在工作。因此它们<b>先记在本对象上</b>，再由指标实现去读或另行累加 ——
 * 本类是指标的<b>来源</b>，不是指标的缓存。</p>
 */
final class SidecarCounters {

    /** 因队列满被丢弃的提交数。 */
    private final AtomicLong droppedCount = new AtomicLong();

    /** 实际执行 EXPLAIN 的次数。 */
    private final AtomicLong sampledCount = new AtomicLong();

    /** 达到阈值但被限流跳过（或熔断打开）的次数。 */
    private final AtomicLong skippedCount = new AtomicLong();

    void incDropped() {
        droppedCount.incrementAndGet();
    }

    void incSampled() {
        sampledCount.incrementAndGet();
    }

    void incSkipped() {
        skippedCount.incrementAndGet();
    }

    long droppedCount() {
        return droppedCount.get();
    }

    long sampledCount() {
        return sampledCount.get();
    }

    long skippedCount() {
        return skippedCount.get();
    }
}
