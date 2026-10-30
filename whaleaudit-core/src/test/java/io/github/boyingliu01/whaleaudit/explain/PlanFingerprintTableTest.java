package io.github.boyingliu01.whaleaudit.explain;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link PlanFingerprintTable} 的容量守卫与并发语义（REQ-E2 / AC-003）。
 *
 * <h3>这个类守的是什么</h3>
 * <p>本类此前<b>完全没有测试</b> —— 而它恰好是「采样阈值」的唯一状态载体，且内部有
 * 一套手写的「原子换表 + CAS 单飞」并发协议。没有测试的并发代码等于没有验证过的并发代码。</p>
 *
 * <ul>
 *   <li><b>阈值语义</b>：{@code observe} 返回的是<b>本次累加后</b>的累计次数，调用方用
 *       {@code seen == threshold} 判定采样时机。若返回值语义漂移（例如返回累加前的值），
 *       采样会整体偏移一格 —— 不报错，只是永远少采/多采一条。</li>
 *   <li><b>容量守卫</b>：超过 {@code maxTracked} 时<b>整表原子换新</b>，并把被丢弃的计数
 *       累加进 {@code discardedCounts}。这是「指纹表无限增长」的唯一防线。</li>
 *   <li><b>换表不丢事件</b>：换表期间并发 {@code observe} 必须仍能成功计数（可能落到新表），
 *       不允许抛异常或阻塞。</li>
 *   <li><b>null 容错</b>：{@code null} 指纹返回 0 且不建条目（调用方据此判定「无摘要」）。</li>
 * </ul>
 */
@DisplayName("PlanFingerprintTable：采样阈值计数 + 容量守卫 + 并发换表")
class PlanFingerprintTableTest { // NOPMD UseUtilityClass JUnit 测试类须可实例化且非 final

    @Test
    @DisplayName("observe 返回累加后的累计次数（阈值判定的语义基准）")
    void observeReturnsCumulativeCount() {
        PlanFingerprintTable table = new PlanFingerprintTable(100);

        assertThat(table.observe("sha256:a")).as("首次观测应为 1").isEqualTo(1L);
        assertThat(table.observe("sha256:a")).as("第二次观测应为 2").isEqualTo(2L);
        assertThat(table.observe("sha256:a")).as("第三次观测应为 3").isEqualTo(3L);
        assertThat(table.countOf("sha256:a")).isEqualTo(3L);
    }

    @Test
    @DisplayName("不同指纹各自独立计数")
    void distinctDigestsCountIndependently() {
        PlanFingerprintTable table = new PlanFingerprintTable(100);

        table.observe("sha256:a");
        table.observe("sha256:a");
        table.observe("sha256:b");

        assertThat(table.countOf("sha256:a")).isEqualTo(2L);
        assertThat(table.countOf("sha256:b")).isEqualTo(1L);
        assertThat(table.size()).isEqualTo(2);
    }

    @Test
    @DisplayName("null 指纹返回 0 且不建条目")
    void nullDigestReturnsZeroAndTracksNothing() {
        PlanFingerprintTable table = new PlanFingerprintTable(100);

        assertThat(table.observe(null)).as("null 无法入键，返回 0").isZero();
        assertThat(table.size()).as("不得为 null 建条目").isZero();
        assertThat(table.countOf(null)).isZero();
    }

    @Test
    @DisplayName("countOf 不产生条目、不计数")
    void countOfIsReadOnly() {
        PlanFingerprintTable table = new PlanFingerprintTable(100);

        assertThat(table.countOf("sha256:never")).as("读未知指纹应为 0").isZero();
        assertThat(table.size()).as("读操作不得建条目").isZero();
    }

    @Test
    @DisplayName("超过容量上限 → 原子换表，evictions 与 discardedCounts 递增")
    void overflowEvictsAndRecordsDiscarded() {
        // 容量 2：观测 3 个不同指纹必然触发换表
        PlanFingerprintTable table = new PlanFingerprintTable(2);

        table.observe("sha256:a");
        table.observe("sha256:b");
        assertThat(table.getEvictions()).as("未超限时不应换表").isZero();

        table.observe("sha256:c");

        assertThat(table.getEvictions()).as("超限后应换表一次").isEqualTo(1L);
        assertThat(table.getDiscardedCounts())
                .as("被丢弃的累计计数应被记账：换表发生在本次计数之后，故 a、b、c 各 1 次共 3")
                .isEqualTo(3L);
        assertThat(table.size()).as("换表后应只剩新表内容").isLessThanOrEqualTo(2);
        assertThat(table.countOf("sha256:a")).as("旧表条目已丢弃").isZero();
    }

    @Test
    @DisplayName("默认构造使用 DEFAULT_CAPACITY，容量非正数时回落默认")
    void capacityFallsBackToDefault() {
        assertThat(new PlanFingerprintTable().getMaxTracked())
                .isEqualTo(ExplainConfig.DEFAULT_MAX_TRACKED_FINGERPRINTS);
        assertThat(new PlanFingerprintTable(0).getMaxTracked())
                .as("非正容量应收敛为默认值而非 0（否则每次 observe 都换表）")
                .isEqualTo(ExplainConfig.DEFAULT_MAX_TRACKED_FINGERPRINTS);
        assertThat(new PlanFingerprintTable(-5).getMaxTracked())
                .isEqualTo(ExplainConfig.DEFAULT_MAX_TRACKED_FINGERPRINTS);
    }

    @Test
    @DisplayName("clear 只清空表内容，不清零累计计数器（与 PlanCache.clear 同口径）")
    void clearResetsTableButKeepsCounters() {
        PlanFingerprintTable table = new PlanFingerprintTable(2);
        table.observe("sha256:a");
        table.observe("sha256:b");
        table.observe("sha256:c");
        assertThat(table.getEvictions()).isEqualTo(1L);

        table.clear();

        assertThat(table.size()).as("clear 应清空表内容").isZero();
        assertThat(table.countOf("sha256:a")).as("旧条目已不可见").isZero();
        assertThat(table.getEvictions())
                .as("计数器刻意不清零：JMX 看到的是进程生命周期累计量，clear 不是重置指标")
                .isEqualTo(1L);
    }

    @Test
    @DisplayName("并发 observe：计数不丢、不抛异常、总量守恒")
    void concurrentObserveIsLossless() throws Exception {
        final int threads = 8;
        final int perThread = 500;
        PlanFingerprintTable table = new PlanFingerprintTable(10_000);
        ExecutorService pool = Executors.newFixedThreadPool(threads); // NOPMD CloseResource 池在 finally 中 shutdownNow
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger failures = new AtomicInteger();

        try {
            for (int t = 0; t < threads; t++) {
                pool.submit(() -> {
                    try {
                        start.await();
                        for (int i = 0; i < perThread; i++) {
                            table.observe("sha256:hot");
                        }
                    } catch (Throwable e) { // NOPMD AvoidCatchingThrowable 测试需捕获任何异常并计数
                        failures.incrementAndGet();
                    }
                });
            }
            start.countDown();
            pool.shutdown();
            assertThat(pool.awaitTermination(30, TimeUnit.SECONDS)).as("并发观测应在 30s 内完成").isTrue();
        } finally {
            pool.shutdownNow();
        }

        assertThat(failures.get()).as("并发观测不得抛异常").isZero();
        assertThat(table.countOf("sha256:hot"))
                .as("LongAdder 计数不得丢失（%d 线程 × %d 次）", threads, perThread)
                .isEqualTo((long) threads * perThread);
    }

    @Test
    @DisplayName("并发换表：超限期间 observe 仍成功，不阻塞不抛异常")
    void concurrentEvictionKeepsObserveWorking() throws Exception {
        // 容量 1：几乎每次 observe 新指纹都会触发换表，最大化换表竞争
        final int threads = 6;
        final int perThread = 200;
        PlanFingerprintTable table = new PlanFingerprintTable(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads); // NOPMD CloseResource 池在 finally 中 shutdownNow
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger failures = new AtomicInteger();

        try {
            for (int t = 0; t < threads; t++) {
                final int id = t;
                pool.submit(() -> {
                    try {
                        start.await();
                        for (int i = 0; i < perThread; i++) {
                            // 每线程用不同指纹，持续压容量上限
                            table.observe("sha256:t" + id + "-" + i);
                        }
                    } catch (Throwable e) { // NOPMD AvoidCatchingThrowable 测试需捕获任何异常并计数
                        failures.incrementAndGet();
                    }
                });
            }
            start.countDown();
            pool.shutdown();
            assertThat(pool.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
        } finally {
            pool.shutdownNow();
        }

        assertThat(failures.get()).as("换表竞争下 observe 不得抛异常").isZero();
        assertThat(table.getEvictions())
                .as("持续超限应发生多次换表")
                .isGreaterThan(0L);
        assertThat(table.size()).as("换表后表规模应受容量约束").isLessThanOrEqualTo(1);
    }
}
