package io.github.boyingliu01.whaleaudit.metrics;

import io.github.boyingliu01.whaleaudit.api.AttributionMetricsSink;
import io.github.boyingliu01.whaleaudit.api.MarkingMetricsSink;

import java.util.concurrent.atomic.AtomicLong;

/**
 * 归因与染色的运行指标（JMX 可读）。
 *
 * <p><b>为什么归因需要指标</b>：归因是「看不见收益」的能力 —— 它不改变任何审计结论，
 * 只是让日志多一个字段。没有指标就无法回答三个关键问题：
 * <ol>
 *   <li>归因到底成功了没有？（{@code unknownCount} 高说明栈里全是框架帧，配置或代码结构有问题）</li>
 *   <li>抓栈开销有多大？（{@code stackCaptureCount} × 单次耗时）</li>
 *   <li>染色被拦了多少？（{@code highEntropyRejectedCount} 非零说明有人注入了每请求变化的值）</li>
 * </ol>
 *
 * <p><b>全部用原子计数器</b>：这些指标在业务线程里更新，必须是无锁的。
 * 计数最终一致即可，不需要跨字段的强一致性。
 */
public final class AttributionMetrics implements AttributionMetricsSink, MarkingMetricsSink {

    private final AtomicLong stackCaptureCount = new AtomicLong();
    private final AtomicLong stackCaptureNanosTotal = new AtomicLong();
    private final AtomicLong cacheHitCount = new AtomicLong();
    private final AtomicLong unknownCount = new AtomicLong();
    private final AtomicLong errorCount = new AtomicLong();

    private final AtomicLong markedCount = new AtomicLong();
    private final AtomicLong skippedDisabledCount = new AtomicLong();
    private final AtomicLong skippedDialectCount = new AtomicLong();
    private final AtomicLong skippedNonSelectCount = new AtomicLong();
    private final AtomicLong alreadyMarkedCount = new AtomicLong();
    private final AtomicLong highEntropyRejectedCount = new AtomicLong();
    private final AtomicLong invalidTextCount = new AtomicLong();

    // ---- AttributionResolver.AttributionMetricsSink ----

    @Override
    public void onStackCaptured(long nanos) {
        stackCaptureCount.incrementAndGet();
        if (nanos > 0) {
            stackCaptureNanosTotal.addAndGet(nanos);
        }
    }

    @Override
    public void onCacheHit() {
        cacheHitCount.incrementAndGet();
    }

    @Override
    public void onUnknown() {
        unknownCount.incrementAndGet();
    }

    @Override
    public void onError(Throwable t) {
        errorCount.incrementAndGet();
    }

    // ---- SqlMarking.MarkingMetricsSink ----

    @Override
    public void onMarked() {
        markedCount.incrementAndGet();
    }

    @Override
    public void onSkippedDisabled() {
        skippedDisabledCount.incrementAndGet();
    }

    @Override
    public void onSkippedDialect() {
        skippedDialectCount.incrementAndGet();
    }

    @Override
    public void onSkippedNonSelect() {
        skippedNonSelectCount.incrementAndGet();
    }

    @Override
    public void onAlreadyMarked() {
        alreadyMarkedCount.incrementAndGet();
    }

    @Override
    public void onHighEntropyRejected() {
        highEntropyRejectedCount.incrementAndGet();
    }

    @Override
    public void onInvalidText() {
        invalidTextCount.incrementAndGet();
    }

    // ---- 只读访问器（JMX 属性）----

    /** 抓栈次数 */
    public long getStackCaptureCount() {
        return stackCaptureCount.get();
    }

    /** 抓栈总耗时（纳秒） */
    public long getStackCaptureNanosTotal() {
        return stackCaptureNanosTotal.get();
    }

    /**
     * 平均单次抓栈耗时（微秒）；未抓过栈时为 0。
     *
     * <p>用整数微秒而非浮点，因为 JMX 属性用 double 在部分监控系统里会被格式化得很丑，
     * 而微秒精度对「判断是否在 4.4us 量级」已经足够。
     */
    public long getStackCaptureAvgMicros() {
        long count = stackCaptureCount.get();
        if (count == 0) {
            return 0L;
        }
        return stackCaptureNanosTotal.get() / count / 1000L;
    }

    /** 归因缓存命中次数 */
    public long getCacheHitCount() {
        return cacheHitCount.get();
    }

    /** 无法归因次数（栈中无业务帧） */
    public long getUnknownCount() {
        return unknownCount.get();
    }

    /** 归因/染色内部异常次数（fail-open 次数） */
    public long getErrorCount() {
        return errorCount.get();
    }

    /** 实际染色次数 */
    public long getMarkedCount() {
        return markedCount.get();
    }

    /** 因染色总开关关闭而跳过次数 */
    public long getSkippedDisabledCount() {
        return skippedDisabledCount.get();
    }

    /** 因方言不在白名单而跳过次数 */
    public long getSkippedDialectCount() {
        return skippedDialectCount.get();
    }

    /** 因非 SELECT 语句而跳过次数 */
    public long getSkippedNonSelectCount() {
        return skippedNonSelectCount.get();
    }

    /** 因已染色（幂等）而跳过次数 */
    public long getAlreadyMarkedCount() {
        return alreadyMarkedCount.get();
    }

    /** 因高熵值拒绝染色次数 */
    public long getHighEntropyRejectedCount() {
        return highEntropyRejectedCount.get();
    }

    /** 因归因文本非法/不可用而跳过次数 */
    public long getInvalidTextCount() {
        return invalidTextCount.get();
    }

    @Override
    public String toString() {
        return "AttributionMetrics{stackCapture=" + stackCaptureCount.get()
                + ", avgMicros=" + getStackCaptureAvgMicros()
                + ", cacheHit=" + cacheHitCount.get()
                + ", unknown=" + unknownCount.get()
                + ", marked=" + markedCount.get()
                + ", skippedDisabled=" + skippedDisabledCount.get()
                + ", skippedDialect=" + skippedDialectCount.get()
                + ", skippedNonSelect=" + skippedNonSelectCount.get()
                + ", alreadyMarked=" + alreadyMarkedCount.get()
                + ", highEntropyRejected=" + highEntropyRejectedCount.get()
                + ", invalidText=" + invalidTextCount.get()
                + ", errors=" + errorCount.get() + '}';
    }
}
