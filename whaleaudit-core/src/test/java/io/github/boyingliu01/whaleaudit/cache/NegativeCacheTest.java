package io.github.boyingliu01.whaleaudit.cache;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;

class NegativeCacheTest {

    @Test
    void keyIsSha256OfRawSql() {
        String k1 = NegativeCache.keyOf("SELECT ??? broken");
        String k2 = NegativeCache.keyOf("SELECT ??? broken");
        String k3 = NegativeCache.keyOf("SELECT ??? broken2");
        assertThat(k1).hasSize(64).matches("[0-9a-f]{64}");
        assertThat(k1).isEqualTo(k2);
        assertThat(k1).isNotEqualTo(k3);
    }

    @Test
    void hitWithinTtlMissAfterLazyExpiry() throws InterruptedException {
        NegativeCache cache = new NegativeCache(10, 50);
        String key = NegativeCache.keyOf("bad sql one");

        assertThat(cache.get(key)).isFalse();
        cache.put(key);
        assertThat(cache.get(key)).isTrue();

        Thread.sleep(80);

        // 惰性过期：命中时发现过期 → miss 且条目移除
        assertThat(cache.get(key)).isFalse();
        assertThat(cache.size()).isEqualTo(0);
        assertThat(cache.getMisses()).isEqualTo(2);
        assertThat(cache.getHits()).isEqualTo(1);
    }

    @Test
    void lruEvictionWithCounters() {
        NegativeCache cache = new NegativeCache(2, 60_000);
        String k1 = NegativeCache.keyOf("sql-1");
        String k2 = NegativeCache.keyOf("sql-2");
        String k3 = NegativeCache.keyOf("sql-3");

        cache.put(k1);
        cache.put(k2);
        cache.put(k3);

        assertThat(cache.get(k1)).isFalse();
        assertThat(cache.get(k2)).isTrue();
        assertThat(cache.get(k3)).isTrue();
        assertThat(cache.getEvictions()).isEqualTo(1);
        assertThat(cache.getPuts()).isEqualTo(3);
        assertThat(cache.size()).isEqualTo(2);
    }

    @Test
    void defaultCacheParameters() {
        NegativeCache cache = NegativeCache.defaultCache();
        String key = NegativeCache.keyOf("x");
        cache.put(key);
        assertThat(cache.get(key)).isTrue();
    }

    @Test
    void invalidParametersRejected() {
        try {
            new NegativeCache(0, 1000);
            throw new AssertionError("期望拒绝 0 容量");
        } catch (IllegalArgumentException expected) {
            // expected
        }
        try {
            new NegativeCache(10, 0);
            throw new AssertionError("期望拒绝 0 TTL");
        } catch (IllegalArgumentException expected) {
            // expected
        }
    }

    @Test
    @SuppressFBWarnings(value = "SIC_INNER_SHOULD_BE_STATIC_ANON", justification = "匿名类捕获外部实例状态，改静态会破坏封装")
    void concurrentAccessNoExceptionConsistentCounters() throws Exception {
        final NegativeCache cache = new NegativeCache(100, 60_000);
        final int threads = 8;
        final int opsPerThread = 1000;

        ExecutorService pool = Executors.newFixedThreadPool(threads); // NOPMD CloseResource 测试结束后 finally 中统一关闭
        final CountDownLatch start = new CountDownLatch(1);
        final CountDownLatch done = new CountDownLatch(threads);

        for (int t = 0; t < threads; t++) {
            final int tid = t;
            pool.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        start.await();
                        for (int i = 0; i < opsPerThread; i++) {
                            String key = NegativeCache.keyOf("bad-sql-" + tid + "-" + i);
                            if (!cache.get(key)) {
                                cache.put(key);
                            }
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        done.countDown();
                    }
                }
            });
        }
        start.countDown();
        try {
            assertThat(done.await(60, TimeUnit.SECONDS)).isTrue();
        } finally {
            pool.shutdownNow();
        }

        assertThat(cache.size()).isLessThanOrEqualTo(100);
        assertThat(cache.getHits() + cache.getMisses()).isEqualTo((long) threads * opsPerThread);
        assertThat(cache.getPuts()).isEqualTo((long) threads * opsPerThread);
        assertThat(cache.getEvictions()).isEqualTo(cache.getPuts() - cache.size());
    }
}
