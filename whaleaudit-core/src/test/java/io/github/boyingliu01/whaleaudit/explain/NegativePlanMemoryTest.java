package io.github.boyingliu01.whaleaudit.explain;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link NegativePlanMemory} 的单元测试（REQ-E3 / SF-3，<b>本切片安全要求最高的一组</b>）。
 *
 * <h3>一、核心安全不变量（必须一直为真）</h3>
 * <p>{@code recordNoIndex(x)} 之后，<b>无论后续插入多少次 {@code recordIndexed(x)}，
 * {@code isSuppressed(x)} 都必须仍为 true</b>。语义来源见设计 §5.1.1 MC-02 答复：
 * 「一次成功不能证明问题消失」—— 同一 SQL 在不同参数选择性下会得到不同计划（spike §5 实测），
 * 用一次 {@code EFFECTIVE} 去清掉「曾坏过」的记忆，等于让最乐观的一次采样推翻最悲观的一次，
 * 正是 R1 要防的漏报。清除只有两条合法路径：<b>TTL 到期</b> 或 <b>手动 clear</b>。</p>
 *
 * <h3>二、为什么必须用单调时钟</h3>
 * <p>负向记忆的安全方向是「宁可多抑制降级，也不要漏抑制」。若用墙钟，
 * NTP 回拨会让「已过期」的条目重新变成「未过期」（抑制面无限扩大），
 * 或让未过期条目提前作废（抑制失效 → 错误降级）。{@link System#nanoTime()} 单调递增，
 * 因此本类的所有过期判定都基于「{@code now - recordedAt > ttl}」的相对差，
 * <b>内部不存任何绝对截止时间</b>。测试用注入的假时钟推进，全程不 sleep。</p>
 *
 * <h3>三、为什么淘汰要按批次</h3>
 * <p>{@code maxTrackedFingerprints} 默认 10000。若每次写入只淘汰一条，
 * 一旦写入速率持续高于淘汰速率，就会变成「每次写入都触发一次 O(1) 淘汰」的高频抖动；
 * 反过来若溢出就整体 {@code clear()}，则会让所有已积累的「曾经坏过」事实一起消失
 * （放大漏报）。分批淘汰到容量的 90% 是两者之间的折中（NFR-4 / FC-02）。</p>
 */
@DisplayName("负向计划记忆（SF-3：悲观记忆不可被成功采样撤销）")
class NegativePlanMemoryTest { // NOPMD UseUtilityClass JUnit 测试类须可实例化且非 final

    private static final String DIGEST = "sha256:deadbeef";
    private static final String OTHER_DIGEST = "sha256:cafebabe";

    // ------------------------------------------------------------------
    // 辅助（必须在所有内部类之前定义，满足 InnerTypeLastCheck）
    // ------------------------------------------------------------------

    /** 默认配置（负向记忆 TTL 1800s、容量 10000）的记忆表。 */
    private static NegativePlanMemory newMemory(NanoClock clock) {
        return new NegativePlanMemory(ExplainConfig.builder().build(), clock);
    }

    // ------------------------------------------------------------------
    // 基本语义
    // ------------------------------------------------------------------

    @Test
    @DisplayName("从未记录过的指纹不被抑制（唯一允许降级的路径）")
    void unknownFingerprintIsNotSuppressed() {
        NegativePlanMemory memory = newMemory(new FakeNanoClock());

        assertThat(memory.isSuppressed(DIGEST)).isFalse();
        assertThat(memory.size()).isZero();
        assertThat(memory.getSuppressions()).isZero();
        assertThat(memory.isSuppressed(null)).isFalse();
    }

    @Test
    @DisplayName("recordNoIndex 后立即被抑制，且抑制查询计数可观测")
    void recordNoIndexSuppresses() {
        FakeNanoClock clock = new FakeNanoClock();
        NegativePlanMemory memory = newMemory(clock);

        memory.recordNoIndex(DIGEST);

        assertThat(memory.isSuppressed(DIGEST)).isTrue();
        assertThat(memory.isSuppressed(DIGEST)).isTrue();
        assertThat(memory.getSuppressions()).isEqualTo(2L);
        assertThat(memory.getNegativeRecords()).isEqualTo(1L);
        assertThat(memory.size()).isEqualTo(1);
    }

    @Test
    @DisplayName("抑制是按指纹隔离的：一个指纹被抑制不影响另一个")
    void suppressionIsPerFingerprint() {
        FakeNanoClock clock = new FakeNanoClock();
        NegativePlanMemory memory = newMemory(clock);

        memory.recordNoIndex(DIGEST);
        memory.recordIndexed(OTHER_DIGEST);

        assertThat(memory.isSuppressed(DIGEST)).isTrue();
        assertThat(memory.isSuppressed(OTHER_DIGEST)).isFalse();
    }

    @Test
    @DisplayName("recordIndexed 会留下「已知但未被抑制」的条目，同样计入容量")
    void recordIndexedCreatesNonSuppressingEntry() {
        NegativePlanMemory memory = newMemory(new FakeNanoClock());

        memory.recordIndexed(DIGEST);

        assertThat(memory.isSuppressed(DIGEST)).isFalse();
        assertThat(memory.size()).isEqualTo(1);
        assertThat(memory.getSuppressions()).isZero();
        assertThat(memory.getNegativeRecords()).isZero();
    }

    @Test
    @DisplayName("null 指纹不记录、不抑制，也不抛异常（fail-open）")
    void nullDigestIsIgnored() {
        FakeNanoClock clock = new FakeNanoClock();
        NegativePlanMemory memory = newMemory(clock);

        memory.recordNoIndex(null);
        memory.recordIndexed(null);

        assertThat(memory.size()).isZero();
        assertThat(memory.isSuppressed(null)).isFalse();
    }

    // ------------------------------------------------------------------
    // 核心安全不变量
    // ------------------------------------------------------------------

    @Test
    @DisplayName("【核心】recordNoIndex 之后连续多次 recordIndexed，仍必须被抑制")
    void recordIndexedNeverClearsNegativeMemory() {
        FakeNanoClock clock = new FakeNanoClock();
        NegativePlanMemory memory = newMemory(clock);

        memory.recordNoIndex(DIGEST);
        for (int i = 0; i < 20; i++) {
            // 每次「成功采样」都间隔一段时间（远小于 TTL），模拟真实的反复观测
            clock.advanceSeconds(10L);
            memory.recordIndexed(DIGEST);
            assertThat(memory.isSuppressed(DIGEST)).as("第 %s 次成功采样后仍应抑制", i).isTrue();
        }
        assertThat(memory.size()).isEqualTo(1);
    }

    @Test
    @DisplayName("【核心】成功采样不刷新负向记忆的时间戳（否则不断采样就能无限延长抑制）")
    void recordIndexedDoesNotExtendNegativeMemory() {
        FakeNanoClock clock = new FakeNanoClock();
        NegativePlanMemory memory = newMemory(clock);

        memory.recordNoIndex(DIGEST);
        // 记录后 1700s（TTL 1800s 内）发生一次成功采样
        clock.advanceSeconds(1_700L);
        memory.recordIndexed(DIGEST);
        assertThat(memory.isSuppressed(DIGEST)).isTrue();

        // 再过 200s（距最初的不利观测 1900s > 1800s）：必须已经过期，
        // 若成功采样刷新了时间戳，这里会错误地继续抑制
        clock.advanceSeconds(200L);
        assertThat(memory.isSuppressed(DIGEST)).isFalse();
    }

    @Test
    @DisplayName("【核心】对同一指纹重复 recordNoIndex 不缩短也不重复计数")
    void repeatedRecordNoIndexKeepsFirstTimestamp() {
        FakeNanoClock clock = new FakeNanoClock();
        NegativePlanMemory memory = newMemory(clock);

        memory.recordNoIndex(DIGEST);
        clock.advanceSeconds(1_000L);
        memory.recordNoIndex(DIGEST);

        assertThat(memory.size()).isEqualTo(1);
        // 仍以首次观测计时：再过 900s（累计 1900s）应过期
        clock.advanceSeconds(900L);
        assertThat(memory.isSuppressed(DIGEST)).isFalse();
    }

    // ------------------------------------------------------------------
    // TTL（假时钟，不 sleep）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("TTL 未到期仍抑制；越过 TTL 后自动解除（重新允许降级）")
    void entryExpiresAfterTtl() {
        FakeNanoClock clock = new FakeNanoClock();
        NegativePlanMemory memory = newMemory(clock);
        memory.recordNoIndex(DIGEST);

        clock.advanceSeconds(1_799L);
        assertThat(memory.isSuppressed(DIGEST)).isTrue();

        clock.advanceSeconds(2L);
        assertThat(memory.isSuppressed(DIGEST)).isFalse();
        assertThat(memory.size()).isZero();
        assertThat(memory.getExpirations()).isEqualTo(1L);
    }

    @Test
    @DisplayName("TTL 取 ExplainConfig.negativeMemoryTtlSeconds（默认 1800s）")
    void ttlComesFromConfig() {
        FakeNanoClock clock = new FakeNanoClock();
        NegativePlanMemory memory = new NegativePlanMemory(
                ExplainConfig.builder().negativeMemoryTtlSeconds(60L).cacheTtlSeconds(10L).build(), clock);
        memory.recordNoIndex(DIGEST);

        clock.advanceSeconds(59L);
        assertThat(memory.isSuppressed(DIGEST)).isTrue();
        clock.advanceSeconds(2L);
        assertThat(memory.isSuppressed(DIGEST)).isFalse();
    }

    @Test
    @DisplayName("过期条目不占容量：过期后 size 归零，新写入不受影响")
    void expiredEntriesAreReclaimedFromCapacity() {
        FakeNanoClock clock = new FakeNanoClock();
        NegativePlanMemory memory = new NegativePlanMemory(
                ExplainConfig.builder().cacheTtlSeconds(10L).negativeMemoryTtlSeconds(60L)
                        .maxTrackedFingerprints(100).build(), clock);
        memory.recordNoIndex("sha256:a");
        memory.recordNoIndex("sha256:b");

        clock.advanceSeconds(61L);

        // 查询即惰性回收：两条过期条目被物理移除，不再占容量
        memory.isSuppressed("sha256:a");
        memory.isSuppressed("sha256:b");
        assertThat(memory.size()).isZero();
        assertThat(memory.getExpirations()).isEqualTo(2L);

        memory.recordNoIndex(DIGEST);
        assertThat(memory.size()).isEqualTo(1);
    }

    // ------------------------------------------------------------------
    // 构造期安全守卫
    // ------------------------------------------------------------------

    @Test
    @DisplayName("记忆 TTL <= 计划缓存 TTL 时构造失败（SF-3 的 TTL 数量关系必须成立）")
    void ttlNotGreaterThanCacheTtlIsRejected() {
        FakeNanoClock clock = new FakeNanoClock();
        ExplainConfig equalTtl = ExplainConfig.builder().cacheTtlSeconds(300L).negativeMemoryTtlSeconds(300L).build();
        ExplainConfig smallerTtl = ExplainConfig.builder().cacheTtlSeconds(300L).negativeMemoryTtlSeconds(60L).build();

        assertThatThrownBy(() -> new NegativePlanMemory(equalTtl, clock))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("negativeMemoryTtlSeconds");
        assertThatThrownBy(() -> new NegativePlanMemory(smallerTtl, clock))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("cacheTtlSeconds");
    }

    @Test
    @DisplayName("默认配置满足 TTL 守卫：1800s > 300s 可正常构造")
    void defaultConfigPassesTtlGuard() {
        ExplainConfig defaults = ExplainConfig.builder().build();

        assertThat(defaults.getNegativeMemoryTtlSeconds()).isEqualTo(1800L);
        assertThat(defaults.getCacheTtlSeconds()).isEqualTo(300L);
        assertThat(newMemory(new FakeNanoClock())).isNotNull();
    }

    @Test
    @DisplayName("容量/TTL 非法或时钟为 null 时构造失败（配置错误必须早暴露）")
    void illegalArgumentsAreRejected() {
        FakeNanoClock clock = new FakeNanoClock();
        ExplainConfig noCapacity = ExplainConfig.builder().maxTrackedFingerprints(0).build();
        ExplainConfig noTtl = ExplainConfig.builder().cacheTtlSeconds(10L).negativeMemoryTtlSeconds(0L).build();

        assertThatThrownBy(() -> new NegativePlanMemory(noCapacity, clock)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new NegativePlanMemory(noTtl, clock)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new NegativePlanMemory(null, clock)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new NegativePlanMemory(ExplainConfig.builder().build(), null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ------------------------------------------------------------------
    // 批量淘汰
    // ------------------------------------------------------------------

    @Test
    @DisplayName("容量 100 插入 150：按批淘汰到约 90%（不是每写一次只淘汰一条）")
    void evictionHappensInBatches() {
        ExplainConfig config = ExplainConfig.builder().maxTrackedFingerprints(100).build();
        NegativePlanMemory memory = new NegativePlanMemory(config, new FakeNanoClock());

        for (int i = 0; i < 150; i++) {
            memory.recordNoIndex("sha256:k" + i);
        }

        // 150 个新指纹，容量 100、保留水位 floor(100 * 0.9) = 90：
        //   s=1..100 写满不淘汰；s=101 先批量淘汰 10 条到 90，再写回 1 条 -> 91；
        //   之后 s=92..100 共 9 次写入仍不越界；s=101 再次触发批次淘汰……
        // 即每 10 次新写入只做 1 次批次动作 —— 这正是「批量」与「逐条淘汰」的可观测差别
        //（逐条淘汰会是 rounds=50）。
        assertThat(memory.getEvictionRounds()).isEqualTo(5L);
        assertThat(memory.getEvictions()).isEqualTo(50L);
        assertThat(memory.size()).isEqualTo(100);
        assertThat(memory.getRetainEntries()).isEqualTo(90);
        // 最近写入的条目（LRU 尾部）一定还在
        assertThat(memory.isSuppressed("sha256:k149")).isTrue();
        // 最早的条目（LRU 头部）已被批量淘汰
        assertThat(memory.isSuppressed("sha256:k0")).isFalse();
    }

    @Test
    @DisplayName("首次越界就淘汰一整批（10 条），而不是只淘汰 1 条")
    void evictionRemovesABatchNotOneEntry() {
        ExplainConfig config = ExplainConfig.builder().maxTrackedFingerprints(100).build();
        NegativePlanMemory memory = new NegativePlanMemory(config, new FakeNanoClock());

        // 恰好写满容量：不应发生任何淘汰
        for (int i = 0; i < 100; i++) {
            memory.recordNoIndex("sha256:b" + i);
        }
        assertThat(memory.size()).isEqualTo(100);
        assertThat(memory.getEvictions()).isZero();
        assertThat(memory.getEvictionRounds()).isZero();

        // 写第 101 条：一次性淘汰 10 条（100 -> 90），再加上刚写入的那 1 条
        memory.recordNoIndex("sha256:b100");

        assertThat(memory.getEvictionRounds()).isEqualTo(1L);
        assertThat(memory.getEvictions()).isEqualTo(10L);
        assertThat(memory.size()).isEqualTo(91);
    }

    @Test
    @DisplayName("容量退化场景（容量 1）：水位托底到 capacity-1=0，表长恒 <= 1 且不无界增长")
    void tinyCapacityStaysBounded() {
        ExplainConfig config = ExplainConfig.builder().maxTrackedFingerprints(1).build();
        NegativePlanMemory memory = new NegativePlanMemory(config, new FakeNanoClock());

        // 水位恒 < 容量，否则「已满时先淘汰」的循环一次都不执行，表会无界增长
        assertThat(memory.getRetainEntries()).isZero();

        memory.recordNoIndex("sha256:a");
        memory.recordNoIndex("sha256:b");
        memory.recordNoIndex("sha256:c");

        assertThat(memory.size()).isLessThanOrEqualTo(1);
        assertThat(memory.isSuppressed("sha256:c")).isTrue();
        assertThat(memory.getEvictionRounds()).isEqualTo(2L);
    }

    // ------------------------------------------------------------------
    // 手动清除（JMX 兜底入口）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("clear 清空全部抑制（JMX 确认索引已修复后的兜底路径）")
    void clearRemovesAllSuppressions() {
        FakeNanoClock clock = new FakeNanoClock();
        NegativePlanMemory memory = newMemory(clock);
        memory.recordNoIndex(DIGEST);
        memory.recordNoIndex(OTHER_DIGEST);

        memory.clear();

        assertThat(memory.isSuppressed(DIGEST)).isFalse();
        assertThat(memory.isSuppressed(OTHER_DIGEST)).isFalse();
        assertThat(memory.size()).isZero();
    }

    @Test
    @DisplayName("clear(String) 只移除指定指纹的抑制")
    void clearSingleFingerprint() {
        FakeNanoClock clock = new FakeNanoClock();
        NegativePlanMemory memory = newMemory(clock);
        memory.recordNoIndex(DIGEST);
        memory.recordNoIndex(OTHER_DIGEST);

        memory.clear(DIGEST);

        assertThat(memory.isSuppressed(DIGEST)).isFalse();
        assertThat(memory.isSuppressed(OTHER_DIGEST)).isTrue();
    }

    // ------------------------------------------------------------------
    // 并发
    // ------------------------------------------------------------------

    @Test
    @DisplayName("并发 recordNoIndex 后，被记录的指纹一律保持抑制（写入不被并发成功采样覆盖）")
    void concurrentRecordsKeepSuppression() throws Exception {
        FakeNanoClock clock = new FakeNanoClock();
        NegativePlanMemory memory = new NegativePlanMemory(
                ExplainConfig.builder().maxTrackedFingerprints(1000).build(), clock);
        int threads = 4;
        int perThread = 200;
        CountDownLatch start = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
        AtomicBoolean negativeSeen = new AtomicBoolean(false);
        ExecutorService pool = Executors.newFixedThreadPool(threads); // NOPMD CloseResource 见下方 finally 的 shutdownNow
        try {
            List<Future<?>> futures = new ArrayList<Future<?>>();
            for (int t = 0; t < threads; t++) {
                futures.add(pool.submit(
                        new MemoryHammer(memory, start, failure, negativeSeen, t, perThread)));
            }
            start.countDown();
            for (Future<?> f : futures) {
                f.get(30, TimeUnit.SECONDS);
            }
        } finally {
            // 目标为 Java 8 字节码（maven.compiler.release=8），ExecutorService 尚未实现
            // AutoCloseable，因此不能用 try-with-resources；此处 finally + shutdownNow 等价保证释放
            pool.shutdownNow();
        }

        assertThat(failure.get()).isNull();
        assertThat(negativeSeen.get()).isTrue();
        // 所有 40 个指纹都被 recordNoIndex 过，并发下的 recordIndexed 不得抹掉任何一个
        for (int i = 0; i < 40; i++) {
            assertThat(memory.isSuppressed("sha256:c" + i)).as("sha256:c%s", i).isTrue();
        }
    }

    @Test
    @DisplayName("NanoClock 默认实现即 System.nanoTime（生产路径用单调时钟）")
    void defaultClockIsMonotonicNanoTime() {
        long first = NanoClock.SYSTEM.nanoTime();
        long second = NanoClock.SYSTEM.nanoTime();

        assertThat(second).isGreaterThanOrEqualTo(first);
    }

    // ==================================================================
    // 内部类型（必须置于所有方法与字段之后，满足 InnerTypeLastCheck）
    // ==================================================================

    /** 可控的单调时钟（秒级推进，与 TTL 单位一致，避免毫秒换算噪音）。 */
    static final class FakeNanoClock implements NanoClock {

        private long nanos;

        @Override
        public long nanoTime() {
            return nanos;
        }

        void advanceSeconds(long seconds) {
            nanos += TimeUnit.SECONDS.toNanos(seconds);
        }
    }

    /**
     * 并发记录的执行单元：对同一批指纹交替 {@code recordNoIndex} / {@code recordIndexed}。
     *
     * <p>用命名静态类而不是匿名 {@code Runnable}：SpotBugs
     * {@code SIC_INNER_SHOULD_BE_STATIC_ANON} 会指摘匿名内部类应改为命名静态类。</p>
     */
    static final class MemoryHammer implements Runnable {

        private final NegativePlanMemory memory;
        private final CountDownLatch start;
        private final AtomicReference<Throwable> failure;
        private final AtomicBoolean negativeSeen;
        private final int offset;
        private final int iterations;

        MemoryHammer(NegativePlanMemory targetMemory, CountDownLatch startSignal,
                     AtomicReference<Throwable> failureSink, AtomicBoolean suppressionSink,
                     int keyOffset, int iterations) {
            this.memory = targetMemory;
            this.start = startSignal;
            this.failure = failureSink;
            this.negativeSeen = suppressionSink;
            this.offset = keyOffset;
            this.iterations = iterations;
        }

        @Override
        public void run() {
            try {
                start.await();
                for (int i = 0; i < iterations; i++) {
                    String digest = "sha256:c" + ((offset + i) % 40);
                    memory.recordNoIndex(digest);
                    memory.recordIndexed(digest);
                    if (memory.isSuppressed(digest)) {
                        negativeSeen.set(true);
                    }
                }
            } catch (Exception e) {
                // 并发测试的约定出口：任意线程失败都记录下来，由主线程断言（fail-closed）。
                // 只捕获 Exception 而不捕获 Throwable：Error（OOM/StackOverflow）不应被静默吞掉
                // （PMD AvoidCatchingThrowable 的口径一致）。
                failure.compareAndSet(null, e);
            }
        }
    }
}
