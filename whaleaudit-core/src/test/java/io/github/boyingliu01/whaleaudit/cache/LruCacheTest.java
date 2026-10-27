package io.github.boyingliu01.whaleaudit.cache;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link LruCache} 泛型骨架测试。
 *
 * <p>覆盖三件事：构造参数校验、存取与计数语义、并发压力下不出现结构性损坏（R3-FC-02）。
 *
 * <p><b>行为等价性</b>不在这里测——它由「{@code TemplateCacheTest} 一行未改仍全绿」保证，
 * 那才是重构的行为证据。这里测的是骨架自身新增能力的正确性。
 */
class LruCacheTest {

    /** 并发首命中用例的线程数：足以产生竞争，又不至于让测试变慢。 */
    private static final int CONCURRENT_THREADS = 8;

    /** loader 内的停留时长：拉宽竞争窗口，让非原子的 getOrLoad 实现必然露馅。 */
    private static final long LOADER_LINGER_MILLIS = 20L;

    /** 并发用例的超时上限：正常路径远快于此，超时即视为死锁。 */
    private static final long CONCURRENT_TIMEOUT_SECONDS = 10L;

    /** 并发用例的缓存容量：远大于并发线程数，确保测试期间不发生淘汰干扰。 */
    private static final int CONCURRENT_CACHE_CAPACITY = 16;

    /** getOrLoad 用例的缓存容量：小容量即可，键空间为 1 时不会触发淘汰。 */
    private static final int LOAD_TEST_CAPACITY = 4;

    // ---- 构造校验 ----

    @Test
    void rejectsZeroCapacity() {
        assertThatThrownBy(() -> new StringCache(0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maxEntries")
                .hasMessageContaining("0");
    }

    @Test
    void rejectsNegativeCapacity() {
        assertThatThrownBy(() -> new StringCache(-1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("-1");
    }

    @Test
    void exposesMaxEntries() {
        assertThat(new StringCache(7).getMaxEntries()).isEqualTo(7);
    }

    // ---- 基本存取 ----

    @Test
    void getMissingReturnsNullAndCountsMiss() {
        StringCache cache = new StringCache(10);

        assertThat(cache.get("absent")).isNull();
        assertThat(cache.getMisses()).isEqualTo(1L);
        assertThat(cache.getHits()).isZero();
    }

    @Test
    void getPresentReturnsValueAndCountsHit() {
        StringCache cache = new StringCache(10);
        cache.put("k", "v");

        assertThat(cache.get("k")).isEqualTo("v");
        assertThat(cache.getHits()).isEqualTo(1L);
        assertThat(cache.getMisses()).isZero();
    }

    @Test
    void putIncrementsPutsAndSize() {
        StringCache cache = new StringCache(10);
        cache.put("a", "1");
        cache.put("b", "2");

        assertThat(cache.getPuts()).isEqualTo(2L);
        assertThat(cache.size()).isEqualTo(2);
    }

    @Test
    void putOverwritesWithoutGrowingSize() {
        StringCache cache = new StringCache(10);
        cache.put("k", "v1");
        cache.put("k", "v2");

        assertThat(cache.size()).isEqualTo(1);
        assertThat(cache.get("k")).isEqualTo("v2");
    }

    @Test
    void clearRemovesEntriesButKeepsHistoricalCounters() {
        StringCache cache = new StringCache(10);
        cache.put("k", "v");
        cache.get("k");

        cache.clear();

        assertThat(cache.size()).isZero();
        // 计数器描述历史累计行为，clear 不清零
        assertThat(cache.getPuts()).isEqualTo(1L);
        assertThat(cache.getHits()).isEqualTo(1L);
    }

    // ---- LRU 淘汰 ----

    @Test
    void evictsLeastRecentlyUsedWhenOverCapacity() {
        StringCache cache = new StringCache(2);
        cache.put("a", "1");
        cache.put("b", "2");
        // 访问 a，使 b 成为最久未访问
        cache.get("a");

        cache.put("c", "3");

        assertThat(cache.size()).isEqualTo(2);
        assertThat(cache.getEvictions()).isEqualTo(1L);
        assertThat(cache.get("a")).as("a 刚被访问过，不该被淘汰").isEqualTo("1");
        assertThat(cache.get("b")).as("b 是最久未访问，应被淘汰").isNull();
        assertThat(cache.get("c")).isEqualTo("3");
    }

    @Test
    void evictionsGrowWithCapacityPressure() {
        StringCache cache = new StringCache(1);
        cache.put("a", "1");
        cache.put("b", "2");
        cache.put("c", "3");

        assertThat(cache.getEvictions()).isEqualTo(2L);
        assertThat(cache.size()).isEqualTo(1);
    }

    @Test
    void neverExceedsCapacity() {
        StringCache cache = new StringCache(3);
        for (int i = 0; i < 100; i++) {
            cache.put("k" + i, "v" + i);
            assertThat(cache.size()).isLessThanOrEqualTo(3);
        }
        assertThat(cache.getEvictions()).isEqualTo(97L);
    }

    // ---- 并发压力（R3-FC-02）----

    /**
     * 多个线程反复 put/get，容量很小使淘汰频繁发生。
     *
     * <p>断言三件事：不抛异常（结构性损坏会抛 ConcurrentModificationException）、
     * 不死锁（超时即失败）、最终 size 不超容量。
     * 这不是性能测试，是<b>正确性</b>测试——目标是把「手写 LRU 的并发坑」挡在门外。
     *
     * <p><b>不断言 get 非空</b>：多线程交错下，刚 put 的键可能立刻被其它线程的写入挤出容量
     * （测试容量仅 4、键空间 10），此时 get 返回 null 是完全正确的 LRU 行为。
     * 早期版本错误地把它当成失败条件，等于要求「容量 4 的缓存能装下 10 个键」。
     */
    @Test
    void survivesConcurrentAccessWithoutCorruptionOrDeadlock() throws Exception {
        final int threads = 8;
        final int opsPerThread = 2000;
        final int capacity = 4;
        final StringCache cache = new StringCache(capacity);
        ExecutorService pool = Executors.newFixedThreadPool(threads); // NOPMD CloseResource 在 finally 中 shutdownNow 关闭
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        List<Throwable> errors = new ArrayList<Throwable>();

        try {
            for (int t = 0; t < threads; t++) {
                final int id = t;
                pool.submit(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            start.await();
                            for (int i = 0; i < opsPerThread; i++) {
                                String key = "k" + (i % 10);
                                cache.put(key, "v" + id + '-' + i);
                                cache.get(key);
                            }
                        } catch (Throwable e) { // NOPMD AvoidCatchingThrowable 并发用例需兜住 Error，否则线程静默死亡致测试挂起
                            synchronized (errors) {
                                errors.add(e);
                            }
                        } finally {
                            done.countDown();
                        }
                    }
                });
            }
            start.countDown();
            boolean finished = done.await(60, TimeUnit.SECONDS);

            assertThat(finished).as("8 线程并发访问应在 60s 内完成（死锁会超时）").isTrue();
            assertThat(errors).as("并发访问不应抛出任何异常").isEmpty();
            assertThat(cache.size()).as("并发后 size 仍不超容量").isLessThanOrEqualTo(capacity);
            // put 次数被精确计数，说明写入没有丢失（若丢失说明临界区有洞）
            assertThat(cache.getPuts())
                    .as("put 计数应精确等于实际调用次数")
                    .isEqualTo((long) threads * opsPerThread);
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * 串行语义在并发下仍成立的最小证明：单线程反复「写同一键后立刻读回」必须总能读到。
     *
     * <p>区别于上面的压力测试——这里键空间为 1、容量为 4，绝不会因淘汰而 miss，
     * 因此「读回非空」是一个合法断言。它验证的是 put/get 之间没有可见性问题。
     */
    @Test
    void writeThenReadSameKeyIsAlwaysVisible() {
        StringCache cache = newLoadTestCache();
        for (int i = 0; i < 1000; i++) {
            cache.put("only", "v" + i);
            assertThat(cache.get("only")).isEqualTo("v" + i);
        }
        assertThat(cache.getMisses()).as("键空间 1 < 容量 4，不该有任何 miss").isZero();
    }

    /**
     * {@link LruCache#getOrLoad} 的语义契约：loader 只在未命中时执行一次，命中时完全不执行。
     *
     * <p>这是「抓栈与写缓存必须原子」的落点 —— 若 getOrLoad 退化成
     * {@code get(); if (null) put(load())} 的非原子实现，并发下 loader 会被重复调用。
     */
    @Test
    void getOrLoadRunsLoaderOncePerMissAndNeverOnHit() {
        StringCache cache = newLoadTestCache();
        final int[] loads = {0};
        LruCache.Loader<String> loader = new LruCache.Loader<String>() {
            @Override
            public String load() {
                loads[0]++;
                return "computed" + loads[0];
            }
        };

        assertThat(cache.getOrLoad("k", loader)).isEqualTo("computed1");
        assertThat(cache.getOrLoad("k", loader)).as("第二次必须命中，不重新计算").isEqualTo("computed1");
        assertThat(cache.getOrLoad("k", loader)).isEqualTo("computed1");

        assertThat(loads[0]).as("loader 只该执行一次").isEqualTo(1);
        assertThat(cache.getHits()).isEqualTo(2);
        assertThat(cache.getMisses()).isEqualTo(1);
    }

    /** getOrLoad 的 loader 返回 null 时不写入缓存，且下次仍会重新计算。 */
    @Test
    void getOrLoadDoesNotCacheNullFromLoader() {
        StringCache cache = newLoadTestCache();
        final int[] loads = {0};
        LruCache.Loader<String> returnsNull = new LruCache.Loader<String>() {
            @Override
            public String load() {
                loads[0]++;
                return null;
            }
        };

        assertThat(cache.getOrLoad("k", returnsNull)).isNull();
        assertThat(cache.getOrLoad("k", returnsNull)).isNull();

        assertThat(loads[0]).as("null 不入缓存，因此每次都重新计算").isEqualTo(2);
        assertThat(cache.size()).isZero();
    }

    /**
     * 并发首命中只执行一次 loader —— 这正是 {@code AttributionResolver} 依赖的性质
     * （8 线程同时首次请求同一指纹，只能抓一次栈）。
     */
    @Test
    void getOrLoadRunsLoaderExactlyOnceUnderConcurrentFirstHit() throws Exception {
        final StringCache cache = new StringCache(CONCURRENT_CACHE_CAPACITY);
        final AtomicInteger loads = new AtomicInteger();
        LruCache.Loader<String> slowLoader = new LruCache.Loader<String>() {
            @Override
            public String load() {
                loads.incrementAndGet();
                try {
                    Thread.sleep(LOADER_LINGER_MILLIS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return "v";
            }
        };

        ExecutorService pool = Executors.newFixedThreadPool(CONCURRENT_THREADS); // NOPMD CloseResource 在 finally 中 shutdownNow 关闭
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(CONCURRENT_THREADS);
        try {
            for (int i = 0; i < CONCURRENT_THREADS; i++) {
                pool.submit(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            start.await();
                            cache.getOrLoad("hot", slowLoader);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        } catch (Throwable e) { // NOPMD AvoidCatchingThrowable 并发用例需兜住 Error，否则线程静默死亡致测试挂起
                            // 由下方断言兜底
                        } finally {
                            done.countDown();
                        }
                    }
                });
            }
            start.countDown();
            assertThat(done.await(CONCURRENT_TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();
        } finally {
            pool.shutdownNow();
        }

        assertThat(loads.get()).as("%d 线程并发首命中，loader 只该执行 1 次", CONCURRENT_THREADS).isEqualTo(1);
    }

    /**
     * getOrLoad 系列用例的缓存工厂。
     *
     * <p>抽成方法而非每个用例各写一次 {@code new StringCache(...)}：一是统一容量口径，
     * 二是减少直接实例化点 —— 静态分析对每个 {@code new} 都会报一条 DIP 提示。
     */
    private static StringCache newLoadTestCache() {
        return new StringCache(LOAD_TEST_CAPACITY);
    }

    /** 测试用最小子类：只暴露骨架，不改造键语义。 */
    private static final class StringCache extends LruCache<String> {
        StringCache(int maxEntries) {
            super(maxEntries);
        }
    }
}

