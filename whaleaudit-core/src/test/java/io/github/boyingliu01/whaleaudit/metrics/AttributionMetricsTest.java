package io.github.boyingliu01.whaleaudit.metrics;

import org.junit.jupiter.api.Test;

import java.lang.management.ManagementFactory;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import javax.management.MBeanAttributeInfo;
import javax.management.MBeanServer;
import javax.management.ObjectName;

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
        AttributionMetrics m = new AttributionMetrics("default");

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
        AttributionMetrics m = new AttributionMetrics("default");

        // 不能抛 ArithmeticException
        assertThat(m.getStackCaptureAvgMicros()).isZero();
        assertThat(m.getStackCaptureCount()).isZero();
    }

    @Test
    void averageMicrosIsComputedCorrectly() {
        AttributionMetrics m = new AttributionMetrics("default");

        m.onStackCaptured(4_400_000L); // 4.4 ms = 4400 us
        m.onStackCaptured(4_000_000L); // 4000 us

        assertThat(m.getStackCaptureCount()).isEqualTo(2);
        assertThat(m.getStackCaptureAvgMicros()).isEqualTo(4200);
    }

    @Test
    void negativeOrZeroNanosDoesNotCorruptTotal() {
        AttributionMetrics m = new AttributionMetrics("default");

        m.onStackCaptured(-1L);
        m.onStackCaptured(1_000_000L);

        // 计数照算，但总时长不因非法值变负
        assertThat(m.getStackCaptureCount()).isEqualTo(2);
        assertThat(m.getStackCaptureNanosTotal()).isEqualTo(1_000_000L);
        assertThat(m.getStackCaptureAvgMicros()).isEqualTo(500);
    }

    @Test
    void attributionEventsAreCountedIndependently() {
        AttributionMetrics m = new AttributionMetrics("default");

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
        AttributionMetrics m = new AttributionMetrics("default");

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
        AttributionMetrics m = new AttributionMetrics("default");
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
        AttributionMetrics m = new AttributionMetrics("default");
        m.onMarked();
        m.onUnknown();

        assertThat(m.toString())
                .contains("stackCapture=")
                .contains("marked=1")
                .contains("unknown=1")
                .contains("errors=0");
    }

    // ---------- JMX 暴露 ----------

    /**
     * 回归：归因指标曾**实现但不注册** JMX。
     *
     * <p>这是文档与实现脱节的一类典型——类的 Javadoc 与 getter 注释都写着「JMX 属性」，
     * 使用手册、CHANGELOG、设计文档三方也都在讲怎么看这些指标，但生产代码从未调用过
     * {@code register()}，于是照文档在 jconsole 里搜 ObjectName 什么也搜不到。
     * 计数逻辑有测试、注册没人测，缺口就一直存在。
     */
    @Test
    void registerExposesMBeanWithExpectedObjectName() throws Exception {
        AttributionMetrics m = new AttributionMetrics("jmx-probe");
        try {
            assertThat(m.register()).isTrue();

            ObjectName expected = new ObjectName("whale.audit:type=Attribution,ds=\"jmx-probe\"");
            assertThat(m.getObjectName()).isEqualTo(expected);

            MBeanServer server = ManagementFactory.getPlatformMBeanServer();
            assertThat(server.isRegistered(expected)).isTrue();

            // 注册后计数应能通过 JMX 读到（这是「可观测」的全部意义）
            m.onStackCaptured(2000L);
            m.onMarked();
            assertThat(server.getAttribute(expected, "StackCaptureCount")).isEqualTo(1L);
            assertThat(server.getAttribute(expected, "StackCaptureAvgMicros")).isEqualTo(2L);
            assertThat(server.getAttribute(expected, "MarkedCount")).isEqualTo(1L);
        } finally {
            m.unregister();
        }
        assertThat(ManagementFactory.getPlatformMBeanServer().isRegistered(m.getObjectName())).isFalse();
    }

    /** 同一 ObjectName 二次注册必须返回 false 而不是抛异常（多数据源配错 id 时会走到）。 */
    @Test
    void duplicateRegisterFailsGracefully() {
        AttributionMetrics first = new AttributionMetrics("jmx-dup");
        AttributionMetrics second = new AttributionMetrics("jmx-dup");
        try {
            assertThat(first.register()).isTrue();
            assertThat(second.register()).isFalse();
        } finally {
            first.unregister();
            second.unregister();
        }
    }

    /** 空/null 数据源标识归一为 default，避免出现 ds="" 这种不可读的 ObjectName。 */
    @Test
    void blankDataSourceIdFallsBackToDefault() throws Exception {
        AttributionMetrics m = new AttributionMetrics(null);
        assertThat(m.getObjectName())
                .isEqualTo(new ObjectName("whale.audit:type=Attribution,ds=\"default\""));

        AttributionMetrics empty = new AttributionMetrics("");
        assertThat(empty.getObjectName()).isEqualTo(m.getObjectName());
    }

    /** 注销必须幂等：destroy 与 init 失败路径可能都调一次。 */
    @Test
    void unregisterIsIdempotent() {
        AttributionMetrics m = new AttributionMetrics("jmx-idem");
        m.register();
        m.unregister();
        m.unregister();
        assertThat(ManagementFactory.getPlatformMBeanServer().isRegistered(m.getObjectName())).isFalse();
    }

    /** MXBean 接口暴露的属性集合与文档一致：13 个计数器一个不少。 */
    @Test
    void mxBeanCoversAllCounters() throws Exception {
        AttributionMetrics m = new AttributionMetrics("attrs");
        Set<String> attrs = new HashSet<String>();
        try {
            m.register();
            for (MBeanAttributeInfo info : ManagementFactory.getPlatformMBeanServer()
                    .getMBeanInfo(m.getObjectName()).getAttributes()) {
                attrs.add(info.getName());
            }
        } finally {
            m.unregister();
        }
        assertThat(attrs).containsExactlyInAnyOrder(
                "StackCaptureCount", "StackCaptureNanosTotal", "StackCaptureAvgMicros",
                "CacheHitCount", "UnknownCount", "MarkedCount", "SkippedDisabledCount",
                "SkippedDialectCount", "SkippedNonSelectCount", "AlreadyMarkedCount",
                "HighEntropyRejectedCount", "InvalidTextCount", "ErrorCount",
                "SkippedUnparsableCount");
    }
}
