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
import org.openjdk.jmh.annotations.Threads;
import org.openjdk.jmh.annotations.Warmup;

import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 模板缓存 8 线程竞争基准（风险 R03）。
 *
 * <p>缓存所有操作在同一实例锁上，命中也要进临界区。单线程很快不代表多核能扩展；
 * 这里用 8 线程持续命中，观察吞吐是否随线程数线性增长。若吞吐在 8 线程下明显低于
 * 单线程的 8 倍，说明锁竞争已成为高并发系统的吞吐瓶颈，必须在报告中披露。</p>
 */
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.MILLISECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(1)
public class CacheContentionBenchmark {

    private static final int KEY_COUNT = 1024;

    @Benchmark
    @Threads(8)
    public List<Violation> getHit(Shared shared, Local local) {
        return shared.cache.get(local.nextKey(shared.keys));
    }

    @Benchmark
    @Threads(8)
    public List<Violation> getOrLoadHit(Shared shared, Local local) {
        return shared.cache.getOrLoad(local.nextKey(shared.keys), new LruCache.Loader<List<Violation>>() {
            @Override
            public List<Violation> load() {
                return Collections.emptyList();
            }
        });
    }

    /** 共享状态：所有工作线程访问同一个缓存实例 */
    @State(Scope.Benchmark)
    public static class Shared {
        TemplateCache cache;
        String[] keys;

        @Setup(Level.Trial)
        public void setup() {
            cache = new TemplateCache(KEY_COUNT * 2);
            keys = new String[KEY_COUNT];
            for (int i = 0; i < KEY_COUNT; i++) {
                keys[i] = TemplateCache.buildKey(DbType.mysql, "1.2.25", 1L, "fp-" + i);
                cache.put(keys[i], Collections.<Violation>emptyList());
            }
        }
    }

    /** 每线程独立游标，避免用共享随机数发生器测到随机数开销 */
    @State(Scope.Thread)
    public static class Local {
        int index;

        String nextKey(String[] keys) {
            index = (index + 1) & (KEY_COUNT - 1);
            return keys[index];
        }
    }
}
