package io.github.boyingliu01.whaleaudit.explain;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 采集<b>漏斗</b>计数：提交 → 丢弃/资格 → 采样 → 成功/失败。
 *
 * <p>分组的依据与 {@link PlanFunnelMetricsSink} 一致，也与一条 SQL 经过旁路时的
 * 顺序一致，因此这几个数字可以逐级相减来看掉量。按失败分类的 map 也在这里 ——
 * 它拆解的是 {@code failed} 这个总数，放在漏斗之外就无法自解释。</p>
 *
 * <h3>为什么全部 {@code addAndGet(delta)}</h3>
 * <p>契约要求批量（见 {@link PlanFunnelMetricsSink} 的说明）：指纹表淘汰一次会回收
 * 上千条计数。{@code delta} 会不会为负？不会 —— 所有调用点传的都是「本次发生了几次」。
 * 因此这里不做 {@code <= 0} 过滤：0 是合法输入（表示「没发生」），
 * 静默丢弃只会掩盖调用点的 bug。</p>
 */
final class PlanFunnelCounters {

    private final AtomicLong submitted = new AtomicLong();
    private final AtomicLong dropped = new AtomicLong();
    private final AtomicLong eligible = new AtomicLong();
    private final AtomicLong sampled = new AtomicLong();
    private final AtomicLong succeeded = new AtomicLong();
    private final AtomicLong failed = new AtomicLong();

    /** 按失败分类计数：键 = {@link PlanCollector.FailureKind} 名字。 */
    private final ConcurrentMap<String, AtomicLong> failedByKind =
            new ConcurrentHashMap<String, AtomicLong>();

    void addSubmitted(long delta) {
        submitted.addAndGet(delta);
    }

    void addDropped(long delta) {
        dropped.addAndGet(delta);
    }

    void addEligible(long delta) {
        eligible.addAndGet(delta);
    }

    void addSampled(long delta) {
        sampled.addAndGet(delta);
    }

    void addSucceeded(long delta) {
        succeeded.addAndGet(delta);
    }

    /**
     * 记一次<b>未分类</b>失败：只加总数，不动分类表。
     *
     * <p>为什么不顺手记一个 {@code UNKNOWN}：{@code planFailed(delta)} 的语义是
     * 「发生了一次失败，但调用方不知道（或不需要知道）分类」，而
     * {@code planFailed(kind, delta)} 的语义是「知道了分类」。如果前者也往分类表里
     * 塞 {@code UNKNOWN}，那么 {@code byKind} 就无法回答「哪些分类真的出现过」——
     * 它会被一个只表示「没分类」的键污染。总失败数与分类明细因此不保证相等，
     * 这是<b>有意</b>的：{@code failed} 是「发生了多少次」，
     * {@code byKind} 是「已知原因的有多少次」。</p>
     *
     * @param delta 增量
     */
    void addUnclassifiedFailure(long delta) {
        failed.addAndGet(delta);
    }

    /**
     * 记一次<b>已分类</b>失败：同时加总数与分类计数。
     *
     * <p>两者在同一次调用里完成，是为了避免「分类计数了但总数忘了加」这类不对称 bug。</p>
     *
     * @param kind  失败分类名；null 归为 {@code UNKNOWN}（这是真正「取到了分类值但为空」
     *              的情形，与未分类失败不同）
     * @param delta 增量
     */
    void addFailed(String kind, long delta) {
        failed.addAndGet(delta);
        String key = kind == null ? "UNKNOWN" : kind;
        AtomicLong counter = failedByKind.get(key);
        if (counter == null) {
            counter = failedByKind.computeIfAbsent(key, k -> new AtomicLong());
        }
        counter.addAndGet(delta);
    }

    long submitted() {
        return submitted.get();
    }

    long dropped() {
        return dropped.get();
    }

    long eligible() {
        return eligible.get();
    }

    long sampled() {
        return sampled.get();
    }

    long succeeded() {
        return succeeded.get();
    }

    long failed() {
        return failed.get();
    }

    /**
     * 失败分类快照。
     *
     * <p>返回<b>可变</b>的新 Map（不是内部容器，也不是不可变包装）：调用方拿到后
     * 可能在别的线程遍历或临时加工，直接暴露内部 {@code ConcurrentMap} 会让
     * 「快照」语义含糊；而不可变包装会让「往快照里塞一个值」这种无害操作抛异常。</p>
     *
     * @return 新的 Map（键 = 失败分类名，值 = 计数）
     */
    ConcurrentMap<String, Long> failedByKindSnapshot() {
        ConcurrentMap<String, Long> snapshot = new ConcurrentHashMap<String, Long>();
        for (java.util.Map.Entry<String, AtomicLong> e : failedByKind.entrySet()) {
            snapshot.put(e.getKey(), e.getValue().get());
        }
        return snapshot;
    }
}
