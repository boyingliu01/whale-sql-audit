package io.github.boyingliu01.whaleaudit.bench;

import com.alibaba.druid.DbType;
import io.github.boyingliu01.whaleaudit.api.Violation;
import io.github.boyingliu01.whaleaudit.cache.LruCache;
import io.github.boyingliu01.whaleaudit.cache.TemplateCache;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 模板缓存命中基准（单线程）。
 *
 * <p>{@code LruCache} 的读写都 {@code synchronized}，命中路径也要进入临界区。
 * 单线程数字决定基线，锁竞争的影响见 {@link CacheContentionBenchmark}。</p>
 *
 * <p>只测命中：未命中会执行规则评估，属于另一条路径；未命中率由 NFR-02 的
 * 高基数用例覆盖。</p>
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(1)
@State(Scope.Benchmark)
public class CacheBenchmark {

    private static final int KEY_COUNT = 1024;

    private TemplateCache cache;
    private String[] keys;
    private int index;

    @Setup(Level.Trial)
    public void setup() {
        cache = new TemplateCache(KEY_COUNT * 2);
        keys = new String[KEY_COUNT];
        for (int i = 0; i < KEY_COUNT; i++) {
            keys[i] = TemplateCache.buildKey(DbType.mysql, "1.2.25", 1L, "fp-" + i);
            cache.put(keys[i], Collections.<Violation>emptyList());
        }
    }

    private String nextKey() {
        index = (index + 1) & (KEY_COUNT - 1);
        return keys[index];
    }

    @Benchmark
    public List<Violation> getHit() {
        return cache.get(nextKey());
    }

    @Benchmark
    public List<Violation> getOrLoadHit() {
        return cache.getOrLoad(nextKey(), new LruCache.Loader<List<Violation>>() {
            @Override
            public List<Violation> load() {
                return Collections.emptyList();
            }
        });
    }
}
