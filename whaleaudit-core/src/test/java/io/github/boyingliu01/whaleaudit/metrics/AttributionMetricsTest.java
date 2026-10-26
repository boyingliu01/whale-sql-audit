package io.github.boyingliu01.whaleaudit.metrics;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link AttributionMetrics} 测试。
 *
 * <p>重点验证三件事：各计数互不串扰、平均耗时在零次数时不除零、
 * 以及并发累加不丢数（指标在业务线程里更新，必须无锁且准确）。
 */
class AttributionMetricsTest {

    @Test
    void allCountersStartAtZero() {
        AttributionMetrics m = new AttributionMetrics();

        assertThat(m.getStackCaptureCount()).isZero();
        assertThat(m.getStackCaptureNanosTotal()).isZero();
        assertThat(m.getStackCaptureAvgMicros()).isZero();
        assertThat(m.getCacheHitCount()).isZero();
        assertThat(m.getUnknownCount()).isZero();
        assertThat(m.getErrorCount()).isZero();
        assertThat(m.getMarkedCount()).isZero();
        assertThat(m.getSkippedDisabledCount()).isZero();
        assertThat(m.getSkippedDialectCount()).isZero();
        assertThat(m.getSkippedNonSelectCount()).isZero();
        assertThat(m.getAlreadyMarkedCount()).isZero();
        assertThat(m.getHighEntropyRejectedCount()).isZero();
        assertThat(m.getInvalidTextCount()).isZero();
    }

    @Test
    void averageMicrosIsZeroWhenNeverCapturedNotDivideByZero() {
        AttributionMetrics m = new AttributionMetrics();

        // 不能抛 ArithmeticException
        assertThat(m.getStackCaptureAvgMicros()).isZero();
        assertThat(m.getStackCaptureCount()).isZero();
    }

    @Test
    void averageMicrosIsComputedCorrectly() {
        AttributionMetrics m = new AttributionMetrics();

        m.onStackCaptured(4_400_000L); // 4.4 ms = 4400 us
        m.onStackCaptured(4_000_000L); // 4000 us

        assertThat(m.getStackCaptureCount()).isEqualTo(2);
        assertThat(m.getStackCaptureAvgMicros()).isEqualTo(4200);
    }

    @Test
    void negativeOrZeroNanosDoesNotCorruptTotal() {
        AttributionMetrics m = new AttributionMetrics();

        m.onStackCaptured(-1L);
        m.onStackCaptured(1_000_000L);

        // 计数照算，但总时长不因非法值变负
        assertThat(m.getStackCaptureCount()).isEqualTo(2);
        assertThat(m.getStackCaptureNanosTotal()).isEqualTo(1_000_000L);
        assertThat(m.getStackCaptureAvgMicros()).isEqualTo(500);
    }

    @Test
    void attributionEventsAreCountedIndependently() {
        AttributionMetrics m = new AttributionMetrics();

        m.onCacheHit();
        m.onCacheHit();
        m.onUnknown();
        m.onError(new IllegalStateException("boom"));

        assertThat(m.getCacheHitCount()).isEqualTo(2);
        assertThat(m.getUnknownCount()).isEqualTo(1);
        assertThat(m.getErrorCount()).isEqualTo(1);
        assertThat(m.getStackCaptureCount()).isZero();
    }

    @Test
    void markingEventsAreCountedIndependently() {
        AttributionMetrics m = new AttributionMetrics();

        m.onMarked();
        m.onMarked();
        m.onMarked();
        m.onSkippedDisabled();
        m.onSkippedDialect();
        m.onSkippedNonSelect();
        m.onSkippedNonSelect();
        m.onAlreadyMarked();
        m.onHighEntropyRejected();
        m.onInvalidText();

        assertThat(m.getMarkedCount()).isEqualTo(3);
        assertThat(m.getSkippedDisabledCount()).isEqualTo(1);
        assertThat(m.getSkippedDialectCount()).isEqualTo(1);
        assertThat(m.getSkippedNonSelectCount()).isEqualTo(2);
        assertThat(m.getAlreadyMarkedCount()).isEqualTo(1);
        assertThat(m.getHighEntropyRejectedCount()).isEqualTo(1);
        assertThat(m.getInvalidTextCount()).isEqualTo(1);
        // 互不串扰
        assertThat(m.getMarkedCount()).isNotEqualTo(m.getSkippedDisabledCount());
    }

    @Test
    void concurrentUpdatesDoNotLoseCounts() throws Exception {
        AttributionMetrics m = new AttributionMetrics();
        int threads = 8;
        int perThread = 5_000;
        ExecutorService pool = Executors.newFixedThreadPool(threads); // NOPMD CloseResource 在 finally 中 shutdownNow 关闭
        CountDownLatch start = new CountDownLatch(1);
        try {
            for (int t = 0; t < threads; t++) {
                pool.submit(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            start.await();
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            return;
                        }
                        for (int i = 0; i < perThread; i++) {
                            m.onStackCaptured(1L);
                            m.onMarked();
                        }
                    }
                });
            }
            start.countDown();
            pool.shutdown();
            assertThat(pool.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
        } finally {
            pool.shutdownNow();
        }

        long expected = (long) threads * perThread;
        assertThat(m.getStackCaptureCount()).isEqualTo(expected);
        assertThat(m.getMarkedCount()).isEqualTo(expected);
        assertThat(m.getStackCaptureNanosTotal()).isEqualTo(expected);
    }

    @Test
    void toStringMentionsAllKeyCounters() {
        AttributionMetrics m = new AttributionMetrics();
        m.onMarked();
        m.onUnknown();

        assertThat(m.toString())
                .contains("stackCapture=")
                .contains("marked=1")
                .contains("unknown=1")
                .contains("errors=0");
    }
}
