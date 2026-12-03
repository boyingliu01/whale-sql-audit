package io.github.boyingliu01.whaleaudit.attribution;

import io.github.boyingliu01.whaleaudit.api.AttributionMetricsSink;
import io.github.boyingliu01.whaleaudit.api.MarkingMetricsSink;

/**
 * 指标汇点的<b>安全包装</b>：吞掉实现抛出的任何异常。
 *
 * <h3>为什么必须有这一层</h3>
 * <p>指标是<b>纯粹的旁路</b>：归因结果与染色结果在逻辑上完全不依赖计数是否成功。
 * 但 Java 的方法调用没有「失败请忽略」的语义 —— 如果 {@code onMarked()} 因为
 * 任何一个原因（实现里的 bug、JMX 反射失败、被换成了第三方实现）抛出异常，
 * 它就会沿着调用栈往上冒，最终可能冒到业务线程，让一条本应正常执行的 SQL 失败。
 *
 * <p>这正是 fail-open 承诺必须由<b>结构</b>而非<b>纪律</b>来保证的地方：
 * 在 15 个调用点各写一遍 try/catch 既啰嗦又容易漏（新增事件时最容易漏），
 * 而用一层包装器，漏掉的可能性就不存在了。
 *
 * <h3>为什么 onError 也吞</h3>
 * <p>看起来自相矛盾（记录错误的动作本身出错），但这里必须吞：如果连「记录错误」
 * 都可能抛异常，那么唯一的出路就是彻底放弃这条错误记录，而不是让它变成新的错误。
 * 这种情况下异常确实丢失了，但替代方案是让业务 SQL 失败 —— 两害相权，取前者。
 *
 * <p><b>线程安全</b>：无状态，仅转发，可共享。
 */
final class SafeMetrics implements AttributionMetricsSink, MarkingMetricsSink {

    private final AttributionMetricsSink attrDelegate;
    private final MarkingMetricsSink markDelegate;

    /**
     * @param attrDelegate 归因指标实现，可为 null（等价于 NOOP）
     * @param markDelegate 染色指标实现，可为 null（等价于 NOOP）
     */
    SafeMetrics(AttributionMetricsSink attrDelegate, MarkingMetricsSink markDelegate) {
        this.attrDelegate = attrDelegate == null ? AttributionMetricsSink.NOOP : attrDelegate;
        this.markDelegate = markDelegate == null ? MarkingMetricsSink.NOOP : markDelegate;
    }

    /** 仅归因的便利构造 */
    static SafeMetrics forAttribution(AttributionMetricsSink delegate) {
        return new SafeMetrics(delegate, null);
    }

    /** 仅染色的便利构造 */
    static SafeMetrics forMarking(MarkingMetricsSink delegate) {
        return new SafeMetrics(null, delegate);
    }

    // ---- AttributionMetricsSink ----

    @Override
    public void onStackCaptured(long nanos) {
        try {
            attrDelegate.onStackCaptured(nanos);
        } catch (Throwable ignored) { // NOPMD AvoidCatchingThrowable 指标是纯旁路，其失败绝不能影响主流程
            // 有意吞掉：指标失败不得影响主流程
        }
    }

    @Override
    public void onCacheHit() {
        try {
            attrDelegate.onCacheHit();
        } catch (Throwable ignored) { // NOPMD AvoidCatchingThrowable 指标是纯旁路，其失败绝不能影响主流程
            // 有意吞掉
        }
    }

    @Override
    public void onUnknown() {
        try {
            attrDelegate.onUnknown();
        } catch (Throwable ignored) { // NOPMD AvoidCatchingThrowable 指标是纯旁路，其失败绝不能影响主流程
            // 有意吞掉
        }
    }

    // ---- MarkingMetricsSink ----

    @Override
    public void onMarked() {
        try {
            markDelegate.onMarked();
        } catch (Throwable ignored) { // NOPMD AvoidCatchingThrowable 指标是纯旁路，其失败绝不能影响主流程
            // 有意吞掉
        }
    }

    @Override
    public void onSkippedDisabled() {
        try {
            markDelegate.onSkippedDisabled();
        } catch (Throwable ignored) { // NOPMD AvoidCatchingThrowable 指标是纯旁路，其失败绝不能影响主流程
            // 有意吞掉
        }
    }

    @Override
    public void onSkippedDialect() {
        try {
            markDelegate.onSkippedDialect();
        } catch (Throwable ignored) { // NOPMD AvoidCatchingThrowable 指标是纯旁路，其失败绝不能影响主流程
            // 有意吞掉
        }
    }

    @Override
    public void onSkippedNonSelect() {
        try {
            markDelegate.onSkippedNonSelect();
        } catch (Throwable ignored) { // NOPMD AvoidCatchingThrowable 指标是纯旁路，其失败绝不能影响主流程
            // 有意吞掉
        }
    }

    /**
     * issue #28：解析失败计数。
     *
     * <p>必须显式转发——本类是所有指标调用的唯一出入口，
     * 漏一个方法就意味着一类事件被静默丢弃（该方法的默认实现在接口上是空的）。</p>
     */
    @Override
    public void onUnparsable() {
        try {
            markDelegate.onUnparsable();
        } catch (Throwable ignored) { // NOPMD AvoidCatchingThrowable 指标是纯旁路，其失败绝不能影响主流程
            // 有意吞掉
        }
    }

    @Override
    public void onAlreadyMarked() {
        try {
            markDelegate.onAlreadyMarked();
        } catch (Throwable ignored) { // NOPMD AvoidCatchingThrowable 指标是纯旁路，其失败绝不能影响主流程
            // 有意吞掉
        }
    }

    @Override
    public void onHighEntropyRejected() {
        try {
            markDelegate.onHighEntropyRejected();
        } catch (Throwable ignored) { // NOPMD AvoidCatchingThrowable 指标是纯旁路，其失败绝不能影响主流程
            // 有意吞掉
        }
    }

    @Override
    public void onInvalidText() {
        try {
            markDelegate.onInvalidText();
        } catch (Throwable ignored) { // NOPMD AvoidCatchingThrowable 指标是纯旁路，其失败绝不能影响主流程
            // 有意吞掉
        }
    }

    // ---- 两侧共用的 onError ----

    @Override
    public void onError(Throwable t) {
        try {
            attrDelegate.onError(t);
        } catch (Throwable ignored) { // NOPMD AvoidCatchingThrowable 记录错误的动作本身出错时只能放弃记录
            // 有意吞掉：记录错误的动作本身出错时，只能放弃记录
        }
        try {
            markDelegate.onError(t);
        } catch (Throwable ignored) { // NOPMD AvoidCatchingThrowable 指标是纯旁路，其失败绝不能影响主流程
            // 有意吞掉
        }
    }
}
