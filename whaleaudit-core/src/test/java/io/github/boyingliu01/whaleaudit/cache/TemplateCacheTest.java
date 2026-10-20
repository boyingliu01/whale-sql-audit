package io.github.boyingliu01.whaleaudit.cache;

import com.alibaba.druid.DbType;
import io.github.boyingliu01.whaleaudit.api.Violation;
import io.github.boyingliu01.whaleaudit.api.ViolationLevel;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;

class TemplateCacheTest {

    private static Violation sample(String ruleId) {
        return Violation.builder().ruleId(ruleId).level(ViolationLevel.WARN).build();
    }

    @Test
    void hitMissAndCounters() {
        TemplateCache cache = new TemplateCache(10);
        String key = TemplateCache.buildKey(DbType.mysql, "1.2.25", 1L, "fp-1");

        assertThat(cache.get(key)).isNull();
        assertThat(cache.getMisses()).isEqualTo(1);

        cache.put(key, Collections.singletonList(sample("WH001")));
        assertThat(cache.get(key)).isNotNull();
        assertThat(cache.getHits()).isEqualTo(1);
        assertThat(cache.getPuts()).isEqualTo(1);
        assertThat(cache.getEvictions()).isEqualTo(0);
        assertThat(cache.size()).isEqualTo(1);
    }

    @Test
    void lruEvictsEldest() {
        TemplateCache cache = new TemplateCache(2);
        String k1 = TemplateCache.buildKey(DbType.mysql, "1.2.25", 1L, "fp-1");
        String k2 = TemplateCache.buildKey(DbType.mysql, "1.2.25", 1L, "fp-2");
        String k3 = TemplateCache.buildKey(DbType.mysql, "1.2.25", 1L, "fp-3");

        cache.put(k1, Collections.<Violation>emptyList());
        cache.put(k2, Collections.<Violation>emptyList());
        cache.put(k3, Collections.<Violation>emptyList());

        // k1 最久未被访问，被淘汰
        assertThat(cache.get(k1)).isNull();
        assertThat(cache.get(k2)).isNotNull();
        assertThat(cache.get(k3)).isNotNull();
        assertThat(cache.getEvictions()).isEqualTo(1);
        assertThat(cache.size()).isEqualTo(2);
    }

    @Test
    void accessOrderRefreshesLru() {
        TemplateCache cache = new TemplateCache(2);
        String k1 = TemplateCache.buildKey(DbType.mysql, "1.2.25", 1L, "fp-1");
        String k2 = TemplateCache.buildKey(DbType.mysql, "1.2.25", 1L, "fp-2");
        String k3 = TemplateCache.buildKey(DbType.mysql, "1.2.25", 1L, "fp-3");

        cache.put(k1, Collections.<Violation>emptyList());
        cache.put(k2, Collections.<Violation>emptyList());
        // 访问 k1 后，k2 变为最久未访问
        cache.get(k1);
        cache.put(k3, Collections.<Violation>emptyList());

        assertThat(cache.get(k1)).isNotNull();
        assertThat(cache.get(k2)).isNull();
        assertThat(cache.getEvictions()).isEqualTo(1);
    }

    @Test
    void storedValueIsImmutableCopy() {
        TemplateCache cache = new TemplateCache(10);
        String key = TemplateCache.buildKey(DbType.mysql, "1.2.25", 1L, "fp-1");
        List<Violation> mutable = new ArrayList<Violation>();
        mutable.add(sample("WH001"));

        cache.put(key, mutable);
        mutable.add(sample("WH002"));

        assertThat(cache.get(key)).hasSize(1);
        assertThat(cache.get(key)).isInstanceOf(List.class);
        List<Violation> returned = cache.get(key);
        try {
            returned.add(sample("WH003"));
            throw new AssertionError("期望返回列表不可变");
        } catch (UnsupportedOperationException expected) {
            // expected
        }
    }

    @Test
    void configVersionChangesKey() {
        String k1 = TemplateCache.buildKey(DbType.mysql, "1.2.25", 1L, "fp-1");
        String k2 = TemplateCache.buildKey(DbType.mysql, "1.2.25", 2L, "fp-1");
        String k3 = TemplateCache.buildKey(DbType.oracle, "1.2.25", 1L, "fp-1");
        String k4 = TemplateCache.buildKey(DbType.mysql, "1.2.26", 1L, "fp-1");
        assertThat(k1).isNotEqualTo(k2).isNotEqualTo(k3).isNotEqualTo(k4);
    }

    @Test
    void nullConclusionBecomesEmptyList() {
        TemplateCache cache = new TemplateCache(10);
        String key = TemplateCache.buildKey(DbType.mysql, "1.2.25", 1L, "fp-ok");
        cache.put(key, null);
        assertThat(cache.get(key)).isNotNull().isEmpty();
    }

    @Test
    void invalidMaxEntriesRejected() {
        try {
            new TemplateCache(0);
            throw new AssertionError("期望拒绝 0 容量");
        } catch (IllegalArgumentException expected) {
            // expected
        }
    }

    @Test
    @SuppressFBWarnings(value = "SIC_INNER_SHOULD_BE_STATIC_ANON", justification = "匿名类捕获外部实例状态，改静态会破坏封装")
    void concurrentPutGetConsistentCounters() throws Exception {
        final TemplateCache cache = new TemplateCache(500);
        final int threads = 8;
        final int opsPerThread = 2000;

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
                            // 线程内键唯一：可以精确断言 evictions == puts - size
                            String key = TemplateCache.buildKey(DbType.mysql, "1.2.25", 1L,
                                    "fp-" + tid + "-" + i);
                            if (cache.get(key) == null) {
                                cache.put(key, Arrays.asList(sample("WH00" + (i % 8 + 1))));
                            }
                            // 额外读写混合：访问邻近键制造竞争
                            String other = TemplateCache.buildKey(DbType.mysql, "1.2.25", 1L,
                                    "fp-" + ((tid + 1) % threads) + "-" + i);
                            cache.get(other);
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

        // 并发期间无异常且计数一致：
        assertThat(cache.size()).isLessThanOrEqualTo(500);
        // 每线程每轮 1 次首查 miss + 1 次混合 get
        assertThat(cache.getHits() + cache.getMisses()).isEqualTo((long) threads * opsPerThread * 2);
        // 线程内唯一键：所有 put 都是新键 → evictions == puts - size
        assertThat(cache.getPuts()).isEqualTo((long) threads * opsPerThread);
        assertThat(cache.getEvictions()).isEqualTo(cache.getPuts() - cache.size());
    }
}
