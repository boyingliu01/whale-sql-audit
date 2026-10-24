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
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link PlanCache} 的单元测试（REQ-E3：TTL / LRU / 命中计数 / 失效）。
 *
 * <p><b>全部用注入的假时钟，不 sleep</b>：TTL 单元都是几百秒，真实等待既慢又不稳定。
 * 生产代码里没有 {@code System.nanoTime()} 直调，时钟一律经构造器注入，
 * 因此「时间推进」在测试里就是一次 {@code clock.advanceMillis(...)}。</p>
 *
 * <p><b>为什么单独断言「过期条目必须被移除」</b>：只把它读成 miss 而不删，
 * 过期数据会长期占用 LRU 容量，在高频指纹场景下会把还有效的条目挤出去 ——
 * 这是缓存里最常见、也最难在线下发现的容量泄漏形态。</p>
 */
@DisplayName("计划缓存（REQ-E3：TTL + LRU）")
class PlanCacheTest { // NOPMD UseUtilityClass JUnit 测试类须可实例化且非 final

    private static final String KEY_A = "mysql|sha256:a|s1|c1";
    private static final String KEY_B = "mysql|sha256:b|s1|c1";
    private static final String KEY_C = "mysql|sha256:c|s1|c1";

    // ------------------------------------------------------------------
    // 辅助
    // ------------------------------------------------------------------

    /** 用默认容量（2000）与默认 TTL（300s）构造，绝大多数用例不需要关心容量。 */
    private static PlanCache newCache(NanoClock clock) {
        return new PlanCache(ExplainConfig.builder().build(), clock);
    }

    /** 直接构造证据（不经过缓存），时间戳由假时钟决定。 */
    private static PlanEvidence evidence(NanoClock clock, String digest) {
        return new PlanEvidence(PlanEvidenceTest.EFFECTIVE_PLAN, clock.nanoTime(), digest, 1);
    }

    // ------------------------------------------------------------------
    // 基本读写与计数
    // ------------------------------------------------------------------

    // ------------------------------------------------------------------
    // peek / peekByDigest：降级佐证（REQ-E7）专用只读通道
    //
    // 这两个方法与 get 的差别不是"实现细节"，而是**指标语义**：
    // 它们被业务 SQL 的降级路径调用，若计入 hits/misses，
    // 命中率指标反映的就不再是"采集复用率"，而是"规则触发了几次"。
    // ------------------------------------------------------------------

    @Test
    @DisplayName("peek 能读到已写入的证据")
    void peekReturnsStoredEvidence() {
        TickingClock clock = new TickingClock();
        PlanCache cache = newCache(clock);
        PlanEvidence value = evidence(clock, "sha256:a");
        cache.put(KEY_A, value);

        assertThat(cache.peek(KEY_A)).isSameAs(value);
    }

    @Test
    @DisplayName("peek 不改变 hits/misses 计数（否则命中率指标会被规则触发次数污染）")
    void peekDoesNotTouchCounters() {
        TickingClock clock = new TickingClock();
        PlanCache cache = newCache(clock);
        cache.put(KEY_A, evidence(clock, "sha256:a"));
        long hitsBefore = cache.getHits();
        long missesBefore = cache.getMisses();

        cache.peek(KEY_A);
        cache.peek(KEY_B);

        assertThat(cache.getHits()).as("peek 命中不应计 hits").isEqualTo(hitsBefore);
        assertThat(cache.getMisses()).as("peek 未命中也不应计 misses").isEqualTo(missesBefore);
    }

    @Test
    @DisplayName("peek 未命中和 null 键都返回 null")
    void peekReturnsNullForMissingOrNullKey() {
        TickingClock clock = new TickingClock();
        PlanCache cache = newCache(clock);
        cache.put(KEY_A, evidence(clock, "sha256:a"));

        assertThat(cache.peek(KEY_B)).as("不存在的键").isNull();
        assertThat(cache.peek(null)).as("null 键不应抛 NPE").isNull();
    }

    @Test
    @DisplayName("peek 读到过期条目时返回 null 并清掉它（不留容量泄漏）")
    void peekRemovesExpiredEntry() {
        TickingClock clock = new TickingClock();
        PlanCache cache = newCache(clock);
        cache.put(KEY_A, evidence(clock, "sha256:a"));
        assertThat(cache.size()).isEqualTo(1);

        clock.advanceMillis(301_000L); // 默认 TTL 300s

        assertThat(cache.peek(KEY_A)).as("过期条目应视为未命中").isNull();
        assertThat(cache.size()).as("过期条目应被移除，避免占用 LRU 容量").isZero();
    }

    @Test
    @DisplayName("peek 不刷新 LRU 顺序（窥视者不该挤掉在用的条目）")
    void peekDoesNotRefreshLruOrder() {
        TickingClock clock = new TickingClock();
        PlanCache cache = new PlanCache(
                ExplainConfig.builder().cacheMaxEntries(2).build(), clock);

        cache.put(KEY_A, evidence(clock, "sha256:a"));
        cache.put(KEY_B, evidence(clock, "sha256:b"));

        // 窥视 A，但不应该让它变成"最近使用"
        assertThat(cache.peek(KEY_A)).isNotNull();

        // 写入 C 触发 LRU 淘汰：若 peek 刷新了顺序，被淘汰的会是 B
        cache.put(KEY_C, evidence(clock, "sha256:c"));

        assertThat(cache.peek(KEY_A)).as("A 是最久未真正使用的，应被淘汰（peek 不得刷新 LRU 顺序）").isNull();
        assertThat(cache.peek(KEY_B)).as("B 应保留").isNotNull();
    }

    @Test
    @DisplayName("peekByDigest 按指纹找到证据（调用方只有 digest，没有完整 key）")
    void peekByDigestFindsEvidence() {
        TickingClock clock = new TickingClock();
        PlanCache cache = newCache(clock);
        PlanEvidence value = evidence(clock, "sha256:a");
        cache.put(KEY_A, value);

        assertThat(cache.peekByDigest("sha256:a")).isSameAs(value);
    }

    @Test
    @DisplayName("peekByDigest 同一指纹多份证据时取最后写入的那份")
    void peekByDigestPrefersLatestWrite() {
        TickingClock clock = new TickingClock();
        PlanCache cache = newCache(clock);
        // 同一 digest、不同 schemaVersion → 两个不同 key
        PlanEvidence older = evidence(clock, "sha256:a");
        PlanEvidence newer = evidence(clock, "sha256:a");
        cache.put("mysql|sha256:a|s1|c1", older);
        cache.put("mysql|sha256:a|s2|c1", newer);

        assertThat(cache.peekByDigest("sha256:a"))
                .as("应返回最后写入的那份（最新观测）")
                .isSameAs(newer);
    }

    @Test
    @DisplayName("peekByDigest 无匹配或 null 时返回 null")
    void peekByDigestReturnsNullWhenAbsent() {
        TickingClock clock = new TickingClock();
        PlanCache cache = newCache(clock);
        cache.put(KEY_A, evidence(clock, "sha256:a"));

        assertThat(cache.peekByDigest("sha256:nope")).as("无匹配").isNull();
        assertThat(cache.peekByDigest(null)).as("null 指纹不应抛 NPE").isNull();
    }

    @Test
    @DisplayName("peekByDigest 遇到过期证据返回 null 并移除")
    void peekByDigestRemovesExpiredEvidence() {
        TickingClock clock = new TickingClock();
        PlanCache cache = newCache(clock);
        cache.put(KEY_A, evidence(clock, "sha256:a"));

        clock.advanceMillis(301_000L);

        assertThat(cache.peekByDigest("sha256:a")).as("过期证据应视为未命中").isNull();
        assertThat(cache.size()).as("过期证据应被移除").isZero();
    }

    @Test
    @DisplayName("peekByDigest 不改变 hits/misses 计数")
    void peekByDigestDoesNotTouchCounters() {
        TickingClock clock = new TickingClock();
        PlanCache cache = newCache(clock);
        cache.put(KEY_A, evidence(clock, "sha256:a"));
        long hitsBefore = cache.getHits();
        long missesBefore = cache.getMisses();

        cache.peekByDigest("sha256:a");
        cache.peekByDigest("sha256:nope");

        assertThat(cache.getHits()).isEqualTo(hitsBefore);
        assertThat(cache.getMisses()).isEqualTo(missesBefore);
    }

    @Test
    @DisplayName("put 后 get 命中；miss 与 hit 计数可观测")
    void putThenGetHits() {
        TickingClock clock = new TickingClock();
        PlanCache cache = newCache(clock);
        PlanEvidence value = evidence(clock, "sha256:a");

        assertThat(cache.get(KEY_A)).isNull();
        cache.put(KEY_A, value);

        assertThat(cache.get(KEY_A)).isSameAs(value);
        assertThat(cache.getHits()).isEqualTo(1L);
        assertThat(cache.getMisses()).isEqualTo(1L);
        assertThat(cache.size()).isEqualTo(1);
        assertThat(cache.getPuts()).isEqualTo(1L);
        assertThat(cache.getEvictions()).isZero();
    }

    @Test
    @DisplayName("null 键/值不写入，按 miss 计数（缓存不接受无键数据）")
    void nullKeyOrValueIsRejected() {
        TickingClock clock = new TickingClock();
        PlanCache cache = newCache(clock);

        cache.put(null, evidence(clock, "sha256:a"));
        cache.put(KEY_A, null);

        assertThat(cache.size()).isZero();
        assertThat(cache.get(KEY_A)).isNull();
        assertThat(cache.getMisses()).isEqualTo(1L);
    }

    @Test
    @DisplayName("invalidate 后同键变 miss；clear 清空全部条目")
    void invalidateAndClear() {
        TickingClock clock = new TickingClock();
        PlanCache cache = newCache(clock);
        cache.put(KEY_A, evidence(clock, "sha256:a"));
        cache.put(KEY_B, evidence(clock, "sha256:b"));

        cache.invalidate(KEY_A);
        assertThat(cache.get(KEY_A)).isNull();
        assertThat(cache.size()).isEqualTo(1);

        cache.clear();
        assertThat(cache.size()).isZero();
        assertThat(cache.get(KEY_B)).isNull();
    }

    @Test
    @DisplayName("同键覆盖写入计一次 refreshes，不重复占容量")
    void rePutCountsRefresh() {
        TickingClock clock = new TickingClock();
        PlanCache cache = newCache(clock);

        cache.put(KEY_A, evidence(clock, "sha256:a"));
        cache.put(KEY_A, evidence(clock, "sha256:a"));

        assertThat(cache.getPuts()).isEqualTo(2L);
        assertThat(cache.getRefreshes()).isEqualTo(1L);
        assertThat(cache.size()).isEqualTo(1);
    }

    // ------------------------------------------------------------------
    // TTL
    // ------------------------------------------------------------------

    @Test
    @DisplayName("TTL 未到期仍命中；到期后 get 返回 null 且条目被移除")
    void expiredEntryIsMissAndRemoved() {
        TickingClock clock = new TickingClock();
        PlanCache cache = newCache(clock);
        cache.put(KEY_A, evidence(clock, "sha256:a"));

        // 默认 TTL 300s：走到 299s 仍然是新鲜数据
        clock.advanceMillis(299_000L);
        assertThat(cache.get(KEY_A)).isNotNull();

        // 越过 300s：命中失败，且条目必须被物理移除，不能继续占容量
        clock.advanceMillis(1_001L);
        assertThat(cache.get(KEY_A)).isNull();
        assertThat(cache.size()).isZero();
        assertThat(cache.getHits()).isEqualTo(1L);
        assertThat(cache.getMisses()).isEqualTo(1L);
        assertThat(cache.getExpirations()).isEqualTo(1L);
    }

    @Test
    @DisplayName("过期只影响自己：同批写入的其他条目不受他人过期牵连")
    void expiryIsPerEntry() {
        TickingClock clock = new TickingClock();
        PlanCache cache = newCache(clock);
        cache.put(KEY_A, evidence(clock, "sha256:a"));

        clock.advanceMillis(200_000L);
        cache.put(KEY_B, evidence(clock, "sha256:b"));

        clock.advanceMillis(150_000L);
        // A 已过期（350s），B 仍有 150s 剩余
        assertThat(cache.get(KEY_A)).isNull();
        assertThat(cache.get(KEY_B)).isNotNull();
        assertThat(cache.size()).isEqualTo(1);
    }

    @Test
    @DisplayName("重复 put 刷新 TTL：缓存的是最新一次观测")
    void rePutRefreshesTtl() {
        TickingClock clock = new TickingClock();
        PlanCache cache = newCache(clock);
        cache.put(KEY_A, evidence(clock, "sha256:a"));

        clock.advanceMillis(250_000L);
        PlanEvidence refreshed = evidence(clock, "sha256:a");
        cache.put(KEY_A, refreshed);

        clock.advanceMillis(250_000L);
        assertThat(cache.get(KEY_A)).isSameAs(refreshed);
    }

    @Test
    @DisplayName("TTL 取 ExplainConfig.cacheTtlSeconds（不被硬编码 300 覆盖）")
    void ttlComesFromConfig() {
        TickingClock clock = new TickingClock();
        PlanCache cache = new PlanCache(ExplainConfig.builder().cacheTtlSeconds(10L).build(), clock);
        cache.put(KEY_A, evidence(clock, "sha256:a"));

        clock.advanceMillis(9_000L);
        assertThat(cache.get(KEY_A)).isNotNull();

        clock.advanceMillis(1_500L);
        assertThat(cache.get(KEY_A)).isNull();
    }

    // ------------------------------------------------------------------
    // LRU
    // ------------------------------------------------------------------

    @Test
    @DisplayName("超容量淘汰最久未使用的条目；get 会刷新使用顺序")
    void lruEvictsLeastRecentlyUsed() {
        TickingClock clock = new TickingClock();
        PlanCache cache = new PlanCache(ExplainConfig.builder().cacheMaxEntries(2).build(), clock);
        cache.put(KEY_A, evidence(clock, "sha256:a"));
        cache.put(KEY_B, evidence(clock, "sha256:b"));

        // 访问 A，使 B 成为最久未使用
        assertThat(cache.get(KEY_A)).isNotNull();
        cache.put(KEY_C, evidence(clock, "sha256:c"));

        assertThat(cache.size()).isEqualTo(2);
        assertThat(cache.get(KEY_A)).isNotNull();
        assertThat(cache.get(KEY_B)).isNull();
        assertThat(cache.get(KEY_C)).isNotNull();
        assertThat(cache.getEvictions()).isEqualTo(1L);
    }

    @Test
    @DisplayName("容量取 ExplainConfig.cacheMaxEntries（默认 2000）")
    void maxEntriesComesFromConfig() {
        TickingClock clock = new TickingClock();

        assertThat(newCache(clock).getMaxEntries())
                .isEqualTo(ExplainConfig.DEFAULT_CACHE_MAX_ENTRIES)
                .isEqualTo(2000);
        assertThat(new PlanCache(ExplainConfig.builder().cacheMaxEntries(7).build(), clock).getMaxEntries())
                .isEqualTo(7);
    }

    @Test
    @DisplayName("容量 <= 0 或 config/clock 为 null 的构造入参被拒绝")
    void illegalConfigIsRejected() {
        TickingClock clock = new TickingClock();
        ExplainConfig noCapacity = ExplainConfig.builder().cacheMaxEntries(0).build();
        ExplainConfig noTtl = ExplainConfig.builder().cacheTtlSeconds(0L).build();

        assertThatThrownBy(() -> new PlanCache(noCapacity, clock)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PlanCache(noTtl, clock)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PlanCache(null, clock)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PlanCache(ExplainConfig.builder().build(), null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ------------------------------------------------------------------
    // 并发
    // ------------------------------------------------------------------

    @Test
    @DisplayName("多线程并发读写不抛异常，最终计数守恒（读 = 命中 + 未命中）")
    void concurrentAccessIsSafe() throws Exception {
        TickingClock clock = new TickingClock();
        PlanCache cache = newCache(clock);
        int threads = 4;
        int perThread = 250;
        CountDownLatch start = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
        ExecutorService pool = Executors.newFixedThreadPool(threads); // NOPMD CloseResource 见下方 finally 的 shutdownNow
        try {
            List<Future<?>> futures = new ArrayList<Future<?>>();
            for (int t = 0; t < threads; t++) {
                futures.add(pool.submit(new CacheHammer(cache, start, failure, t, perThread)));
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
        assertThat(cache.size()).isLessThanOrEqualTo(8);
        assertThat(cache.getHits() + cache.getMisses()).isEqualTo((long) threads * perThread);
    }

    // ------------------------------------------------------------------
    // 嵌套类型（置于所有成员之后以满足 InnerTypeLast）
    // ------------------------------------------------------------------

    /** 可控的单调时钟：advanceMillis 即「时间流逝」，统一用 millis 便于阅读 TTL。 */
    static final class TickingClock implements NanoClock {

        private long nanos;

        @Override
        public long nanoTime() {
            return nanos;
        }

        void advanceMillis(long millis) {
            nanos += TimeUnit.MILLISECONDS.toNanos(millis);
        }
    }

    /**
     * 并发读写的执行单元。
     *
     * <p>用命名类而不是匿名 {@code Runnable}：SpotBugs {@code SIC_INNER_SHOULD_BE_STATIC_ANON}
     * 会指摘「匿名内部类应改为命名静态类」，命名类还能被单独阅读与复用。</p>
     */
    static final class CacheHammer implements Runnable {

        private final PlanCache cache;
        private final CountDownLatch start;
        private final AtomicReference<Throwable> failure;
        private final int offset;
        private final int iterations;

        CacheHammer(PlanCache targetCache, CountDownLatch startSignal,
                    AtomicReference<Throwable> failureSink, int keyOffset, int iterations) {
            this.cache = targetCache;
            this.start = startSignal;
            this.failure = failureSink;
            this.offset = keyOffset;
            this.iterations = iterations;
        }

        @Override
        public void run() {
            try {
                start.await();
                for (int i = 0; i < iterations; i++) {
                    String key = "mysql|sha256:k" + ((offset + i) % 8) + "|s1|c1";
                    cache.put(key, new PlanEvidence(PlanEvidenceTest.EFFECTIVE_PLAN, 0L, key, 1));
                    cache.get(key);
                }
            } catch (Exception e) {
                // 并发测试的约定出口：任意线程失败都记录下来，由主线程断言（fail-closed）。
                // 只捕获 Exception 而不捕获 Throwable：Error（OOM/StackOverflow）不应被静默吞掉，
                // 让它直接冒泡比记在 AtomicReference 里更利于定位
                // （PMD AvoidCatchingThrowable 的口径一致）。
                failure.compareAndSet(null, e);
            }
        }
    }
}
