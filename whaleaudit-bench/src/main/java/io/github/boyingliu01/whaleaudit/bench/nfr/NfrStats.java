package io.github.boyingliu01.whaleaudit.bench.nfr;

import org.HdrHistogram.Histogram;

import java.util.concurrent.atomic.LongAdder;

/**
 * 开环压测的延迟与计数收集。
 *
 * <p>延迟按「计划发起时刻 → 完成时刻」计（{@code intended start}），
 * 这样线程排队与 GC 停顿都会计入尾部延迟，避免 coordinated omission。</p>
 *
 * <p>{@link Histogram} 不是线程安全的：多线程写入时若触发自动扩容，
 * 可能丢样本或抛 {@code ArrayIndexOutOfBoundsException}（实测发生过一次，
 * 直接中断整轮压测）。因此 {@link #record} 必须串行化；量级是每秒数千次
 * 极短临界区，对 8 线程压测可忽略。直方图另显式覆盖 1µs–1h 并保留自动扩容，
 * 以免极端尾延迟越界。</p>
 */
final class NfrStats {

    private static final long MAX_TRACKABLE_US = 3_600_000_000L;

    private final Histogram histogram = new Histogram(1L, MAX_TRACKABLE_US, 3);
    private final LongAdder completed = new LongAdder();
    private final LongAdder failed = new LongAdder();
    private final LongAdder lateOps = new LongAdder();
    private volatile long startedAtMillis;

    void start() {
        startedAtMillis = System.currentTimeMillis();
    }

    synchronized void record(long latencyNanos, boolean late) {
        histogram.recordValue(Math.max(0L, latencyNanos / 1000L));
        completed.increment();
        if (late) {
            lateOps.increment();
        }
    }

    void recordFailure() {
        failed.increment();
    }

    long completed() {
        return completed.sum();
    }

    long failures() {
        return failed.sum();
    }

    long lateOps() {
        return lateOps.sum();
    }

    long elapsedMillis() {
        return Math.max(1L, System.currentTimeMillis() - startedAtMillis);
    }

    double throughputPerSecond() {
        return completed.sum() * 1000.0 / elapsedMillis();
    }

    long percentileMicros(double percentile) {
        return histogram.getTotalCount() == 0 ? 0L : histogram.getValueAtPercentile(percentile);
    }

    long maxMicros() {
        return histogram.getMaxValue();
    }

    NfrJson toJson() {
        return new NfrJson().beginObject()
                .field("completed", completed.sum())
                .field("histogramCount", histogram.getTotalCount())
                .field("failed", failed.sum())
                .field("lateOps", lateOps.sum())
                .field("elapsedMs", elapsedMillis())
                .field("throughputOpsPerSec", throughputPerSecond())
                .field("p50Us", percentileMicros(50.0))
                .field("p90Us", percentileMicros(90.0))
                .field("p99Us", percentileMicros(99.0))
                .field("p999Us", percentileMicros(99.9))
                .field("maxUs", maxMicros())
                .endObject();
    }
}
