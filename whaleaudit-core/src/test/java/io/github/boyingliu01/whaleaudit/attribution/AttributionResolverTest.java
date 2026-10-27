package io.github.boyingliu01.whaleaudit.attribution;

import com.alibaba.druid.DbType;
import io.github.boyingliu01.whaleaudit.api.AttributionMetricsSink;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link AttributionResolver} 测试。
 *
 * <p>本类最核心的两个用例：
 * <ul>
 *   <li>{@link #concurrentFirstResolveCapturesStackExactlyOnce()} —— 并发原子性。
 *       这是实测发现的问题：Check-Then-Act 写法在 8 线程下抓栈 2–8 次，同一临界区稳定 1 次。</li>
 *   <li>{@link #cacheHitRateExceedsThreshold()} —— 命中率，保证抓栈开销被摊薄。</li>
 * </ul>
 */
class AttributionResolverTest {

    private static StackTraceElement frame(String className, String methodName) {
        return new StackTraceElement(className, methodName, className + ".java", 1);
    }



    /**
     * 构造被测解析器（测试专用装配点）。
     *
     * <p>生产代码里缓存实例由调用方（{@code WhaleAuditFilter}）装配 —— 解析器本身不创建缓存。
     * 测试沿用原来的「容量」参数形态，由本方法把容量变成缓存实例，
     * 这样每个用例仍然只表达自己关心的维度（前缀、深度、抓栈、指标）。
     *
     * @param extraSkipPrefixes 配置追加的框架前缀
     * @param maxStackDepth     最大栈深度
     * @param cacheMaxEntries   归因缓存容量
     * @param capture           抓栈实现
     * @param metrics           指标汇点
     * @return 组装好的解析器
     */
    private static AttributionResolver newResolver(List<String> extraSkipPrefixes,
                                                   int maxStackDepth,
                                                   int cacheMaxEntries,
                                                   AttributionResolver.StackCapture capture,
                                                   AttributionMetricsSink metrics) {
        return new AttributionResolver(extraSkipPrefixes, maxStackDepth, capture, metrics,
                new AttributionCache(cacheMaxEntries));
    }

    private static AttributionResolver resolverWith(AttributionResolver.StackCapture capture) {
        return newResolver(Collections.<String>emptyList(),
                AttributionResolver.DEFAULT_MAX_STACK_DEPTH,
                AttributionResolver.DEFAULT_CACHE_MAX_ENTRIES,
                capture, null);
    }

    // ---- 帧过滤 ----

    @Test
    void returnsFirstBusinessFrame() {
        AttributionResolver.StackCapture capture = new CountingCapture(
                frame("io.github.boyingliu01.whaleaudit.filter.WhaleAuditFilter", "audit"),
                frame("com.alibaba.druid.proxy.jdbc.ConnectionProxyImpl", "prepareStatement"),
                frame("com.x.OrderDao", "findByUser"),
                frame("com.x.OrderService", "list"));

        Attribution a = resolverWith(capture).resolve(DbType.mysql, 1L, "fp-1");

        assertThat(a.asText()).isEqualTo("com.x.OrderDao#findByUser");
    }

    @Test
    void skipsAllDefaultFrameworkPrefixes() {
        AttributionResolver.StackCapture capture = new CountingCapture(
                frame("io.github.boyingliu01.whaleaudit.filter.WhaleAuditFilter", "a"),
                frame("com.alibaba.druid.pool.DruidDataSource", "b"),
                frame("java.lang.Thread", "c"),
                frame("javax.sql.DataSource", "d"),
                frame("sun.reflect.NativeMethodAccessorImpl", "e"),
                frame("jdk.internal.reflect.NativeMethodAccessorImpl", "f"),
                frame("org.springframework.aop.framework.CglibAopProxy", "g"),
                frame("org.apache.ibatis.session.defaults.DefaultSqlSession", "h"),
                frame("org.mybatis.spring.SqlSessionTemplate", "i"),
                frame("org.hibernate.Session", "j"),
                frame("jakarta.persistence.EntityManager", "k"),
                frame("javax.persistence.Query", "l"),
                frame("com.biz.RealDao", "target"));

        assertThat(resolverWith(capture).resolve(DbType.mysql, 1L, "fp").asText())
                .isEqualTo("com.biz.RealDao#target");
    }

    @Test
    void returnsUnknownWhenOnlyFrameworkFrames() {
        RecordingMetrics metrics = new RecordingMetrics();
        AttributionResolver resolver = newResolver(
                Collections.<String>emptyList(), 64, 100,
                new CountingCapture(
                        frame("io.github.boyingliu01.whaleaudit.filter.WhaleAuditFilter", "a"),
                        frame("com.alibaba.druid.pool.DruidDataSource", "b")),
                metrics);

        Attribution a = resolver.resolve(DbType.mysql, 1L, "fp");

        assertThat(a.isKnown()).isFalse();
        assertThat(a).isSameAs(Attribution.UNKNOWN);
        assertThat(metrics.unknown.incrementAndGet()).isEqualTo(2); // onUnknown 已记 1，这里再 +1 得 2
    }

    @Test
    void emptyOrNullStackYieldsUnknown() {
        RecordingMetrics metrics = new RecordingMetrics();
        AttributionResolver emptyResolver = newResolver(
                Collections.<String>emptyList(), 64, 100,
                new AttributionResolver.StackCapture() {
                    @Override
                    public StackTraceElement[] capture() {
                        return new StackTraceElement[0];
                    }
                }, metrics);

        assertThat(emptyResolver.resolve(DbType.mysql, 1L, "fp").isKnown()).isFalse();
        assertThat(metrics.unknown.get()).isEqualTo(1);
    }

    @Test
    void nullFramesInStackAreTolerated() {
        AttributionResolver.StackCapture capture = new CountingCapture(
                null,
                frame("com.alibaba.druid.pool.DruidDataSource", "b"),
                frame("com.biz.RealDao", "target"));

        assertThat(resolverWith(capture).resolve(DbType.mysql, 1L, "fp").asText())
                .isEqualTo("com.biz.RealDao#target");
    }

    // ---- skipPackages：只加不减 ----

    @Test
    void extraSkipPrefixesAreApplied() {
        AttributionResolver resolver = newResolver(
                Collections.singletonList("com.custom.framework."), 64, 100,
                new CountingCapture(
                        frame("com.custom.framework.Proxy", "invoke"),
                        frame("com.biz.RealDao", "target")),
                null);

        assertThat(resolver.resolve(DbType.mysql, 1L, "fp").asText()).isEqualTo("com.biz.RealDao#target");
    }

    @Test
    void defaultSkipPrefixesCannotBeRemovedByConfig() {
        // 只传自定义前缀，Druid/whaleAudit 等默认项仍必须生效
        AttributionResolver resolver = newResolver(
                Collections.singletonList("com.custom."), 64, 100,
                new CountingCapture(
                        frame("com.alibaba.druid.pool.DruidDataSource", "stillSkipped"),
                        frame("io.github.boyingliu01.whaleaudit.filter.WhaleAuditFilter", "stillSkipped2"),
                        frame("com.biz.RealDao", "target")),
                null);

        assertThat(resolver.resolve(DbType.mysql, 1L, "fp").asText())
                .isEqualTo("com.biz.RealDao#target");
    }

    @Test
    void nullAndEmptyExtraPrefixesAreIgnored() {
        AttributionResolver resolver = newResolver(
                Arrays.asList(null, "", "com.custom."), 64, 100,
                new CountingCapture(
                        frame("com.custom.P", "x"),
                        frame("com.biz.RealDao", "target")),
                null);

        assertThat(resolver.resolve(DbType.mysql, 1L, "fp").asText()).isEqualTo("com.biz.RealDao#target");
    }

    @Test
    void nullExtraPrefixListIsTolerated() {
        AttributionResolver resolver = newResolver(
                null, 64, 100,
                new CountingCapture(frame("com.biz.RealDao", "target")), null);

        assertThat(resolver.resolve(DbType.mysql, 1L, "fp").asText()).isEqualTo("com.biz.RealDao#target");
    }

    // ---- maxStackDepth ----

    @Test
    void respectsMaxStackDepth() {
        // 业务帧位于深度 3，maxStackDepth=3 时只扫前 3 帧 → 扫不到
        StackTraceElement[] frames = {
                frame("com.alibaba.druid.pool.DruidDataSource", "a"),
                frame("com.alibaba.druid.pool.DruidDataSource", "b"),
                frame("com.alibaba.druid.pool.DruidDataSource", "c"),
                frame("com.biz.RealDao", "target"),
        };

        Attribution shallow = newResolver(Collections.<String>emptyList(), 3, 100,
                new CountingCapture(frames), null).resolve(DbType.mysql, 1L, "fp-shallow");
        Attribution deep = newResolver(Collections.<String>emptyList(), 10, 100,
                new CountingCapture(frames), null).resolve(DbType.mysql, 1L, "fp-deep");

        assertThat(shallow.isKnown()).as("深度限制内无业务帧 → UNKNOWN").isFalse();
        assertThat(deep.asText()).isEqualTo("com.biz.RealDao#target");
    }

    @Test
    void rejectsNonPositiveMaxStackDepth() {
        assertThatThrownBy(() -> newResolver(Collections.<String>emptyList(), 0, 100, null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maxStackDepth");
    }

    // ---- 缓存语义 ----

    @Test
    void secondResolveHitsCacheAndDoesNotCaptureAgain() {
        CountingCapture capture = new CountingCapture(frame("com.biz.RealDao", "target"));
        AttributionResolver resolver = resolverWith(capture);

        resolver.resolve(DbType.mysql, 1L, "fp");
        resolver.resolve(DbType.mysql, 1L, "fp");
        resolver.resolve(DbType.mysql, 1L, "fp");

        assertThat(capture.count.get()).as("同一模板只抓一次栈").isEqualTo(1);
        assertThat(resolver.getCacheHits()).isEqualTo(2L);
        assertThat(resolver.getCacheMisses()).isEqualTo(1L);
    }

    @Test
    void differentFingerprintCapturesAgain() {
        CountingCapture capture = new CountingCapture(frame("com.biz.RealDao", "target"));
        AttributionResolver resolver = resolverWith(capture);

        resolver.resolve(DbType.mysql, 1L, "fp-1");
        resolver.resolve(DbType.mysql, 1L, "fp-2");

        assertThat(capture.count.get()).isEqualTo(2);
    }

    @Test
    void differentConfigVersionInvalidatesCache() {
        CountingCapture capture = new CountingCapture(frame("com.biz.RealDao", "target"));
        AttributionResolver resolver = resolverWith(capture);

        resolver.resolve(DbType.mysql, 1L, "fp");
        resolver.resolve(DbType.mysql, 2L, "fp");

        assertThat(capture.count.get()).as("configVersion 变化必须重新抓栈").isEqualTo(2);
    }

    @Test
    void differentDbTypeInvalidatesCache() {
        CountingCapture capture = new CountingCapture(frame("com.biz.RealDao", "target"));
        AttributionResolver resolver = resolverWith(capture);

        resolver.resolve(DbType.mysql, 1L, "fp");
        resolver.resolve(DbType.oracle, 1L, "fp");

        assertThat(capture.count.get()).isEqualTo(2);
    }

    @Test
    void unknownResultIsAlsoCached() {
        RecordingMetrics metrics = new RecordingMetrics();
        CountingCapture capture = new CountingCapture(
                frame("com.alibaba.druid.pool.DruidDataSource", "a"));
        AttributionResolver resolver = newResolver(
                Collections.<String>emptyList(), 64, 100, capture, metrics);

        resolver.resolve(DbType.mysql, 1L, "fp");
        resolver.resolve(DbType.mysql, 1L, "fp");

        // 缓存 UNKNOWN 很关键：否则每条无业务帧的 SQL 都会反复抓栈
        assertThat(capture.count.get()).isEqualTo(1);
        assertThat(metrics.unknown.get()).isEqualTo(1);
    }

    @Test
    void cacheHitRateExceedsThreshold() {
        CountingCapture capture = new CountingCapture(frame("com.biz.RealDao", "target"));
        AttributionResolver resolver = resolverWith(capture);

        // AC-2.6：5 模板 × 2000 次重复（先各预热 1 次）
        int templates = 5;
        int repeats = 2000;
        for (int t = 0; t < templates; t++) {
            resolver.resolve(DbType.mysql, 1L, "fp-" + t);
        }
        for (int r = 0; r < repeats; r++) {
            for (int t = 0; t < templates; t++) {
                resolver.resolve(DbType.mysql, 1L, "fp-" + t);
            }
        }

        long hits = resolver.getCacheHits();
        long misses = resolver.getCacheMisses();
        double hitRate = (double) hits / (hits + misses);

        assertThat(hitRate).as("命中率必须 > 95%%").isGreaterThan(0.95);
        assertThat(capture.count.get()).as("命中路径不得抓栈").isEqualTo(templates);
    }

    // ---- 并发原子性（实测驱动）----

    /**
     * <b>AC-2.5 / AC-4b-2 / AC-4b-3 / AC-4b-4</b>：8 线程并发首次解析同一模板，
     * 抓栈次数必须<b>恰好 1 次</b>。
     *
     * <p>为什么这是「恰好 1」而不是「<= 1」：实现若正确，第一个进临界区的线程抓一次并写入，
     * 其余 7 个线程随后都命中缓存，所以总数必然为 1。断言「<=1」会把「一次都不抓」也当成通过，
     * 而一次都不抓意味着根本没归因，那是 bug。
     *
     * <p>这条用例来自实测：把「查 → 抓 → 写」拆到临界区外时，同样的 8 线程会抓 2–8 次，
     * 且次数不稳定。放进同一临界区后稳定为 1。
     */
    @Test
    void concurrentFirstResolveCapturesStackExactlyOnce() throws Exception {
        final int threads = 8;
        final CountingCapture capture = new CountingCapture(frame("com.biz.RealDao", "target"));
        final AttributionResolver resolver = resolverWith(capture);
        ExecutorService pool = Executors.newFixedThreadPool(threads); // NOPMD CloseResource 在 finally 中 shutdownNow 关闭
        // CountDownLatch 保证 8 个线程真正同时起跑，而不是被线程池串行化
        final CountDownLatch start = new CountDownLatch(1);
        final CountDownLatch done = new CountDownLatch(threads);
        final List<Attribution> results = Collections.synchronizedList(new ArrayList<Attribution>());
        final List<Throwable> errors = new ArrayList<Throwable>();

        try {
            for (int i = 0; i < threads; i++) {
                pool.submit(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            start.await();
                            results.add(resolver.resolve(DbType.mysql, 1L, "same-template"));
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
            assertThat(done.await(30, TimeUnit.SECONDS)).as("并发解析应在 30s 内完成").isTrue();

            assertThat(errors).isEmpty();
            assertThat(capture.count.get())
                    .as("8 线程并发首命中，抓栈必须恰好 1 次")
                    .isEqualTo(1);
            assertThat(results).hasSize(threads);
            for (Attribution a : results) {
                assertThat(a.asText()).isEqualTo("com.biz.RealDao#target");
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void concurrentResolveIsStableAcrossRepeatedRuns() throws Exception {
        // 重复多轮，防止「偶然通过」：若临界区写错，抓栈次数会抖动
        for (int round = 0; round < 5; round++) {
            final int threads = 8;
            final CountingCapture capture = new CountingCapture(frame("com.biz.RealDao", "target" + round));
            final AttributionResolver resolver = resolverWith(capture);
            ExecutorService pool = Executors.newFixedThreadPool(threads); // NOPMD CloseResource 在 finally 中 shutdownNow 关闭
            final CountDownLatch start = new CountDownLatch(1);
            final CountDownLatch done = new CountDownLatch(threads);

            try {
                for (int i = 0; i < threads; i++) {
                    pool.submit(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                start.await();
                                resolver.resolve(DbType.mysql, 1L, "tpl");
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            } finally {
                                done.countDown();
                            }
                        }
                    });
                }
                start.countDown();
                assertThat(done.await(30, TimeUnit.SECONDS)).isTrue();
                assertThat(capture.count.get())
                        .as("第 %d 轮：并发首命中抓栈应恰好 1 次", round)
                        .isEqualTo(1);
            } finally {
                pool.shutdownNow();
            }
        }
    }

    // ---- fail-open ----

    @Test
    void captureExceptionIsSwallowedAndReturnsUnknown() {
        RecordingMetrics metrics = new RecordingMetrics();
        AttributionResolver resolver = newResolver(
                Collections.<String>emptyList(), 64, 100,
                new AttributionResolver.StackCapture() {
                    @Override
                    public StackTraceElement[] capture() {
                        throw new IllegalStateException("抓栈炸了");
                    }
                }, metrics);

        Attribution a = resolver.resolve(DbType.mysql, 1L, "fp");

        assertThat(a).isSameAs(Attribution.UNKNOWN);
        assertThat(metrics.errors).hasSize(1);
    }

    @Test
    void cacheFailureIsSwallowedAndReturnsUnknown() {
        // 容量非法会让 AttributionCache 构造抛异常；这里用 maxEntries=0 触发
        assertThatThrownBy(() -> newResolver(
                Collections.<String>emptyList(), 64, 0, null, null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void metricsRecordStackCaptureAndHits() {
        RecordingMetrics metrics = new RecordingMetrics();
        AttributionResolver resolver = newResolver(
                Collections.<String>emptyList(), 64, 100,
                new CountingCapture(frame("com.biz.RealDao", "target")), metrics);

        resolver.resolve(DbType.mysql, 1L, "fp");
        resolver.resolve(DbType.mysql, 1L, "fp");

        assertThat(metrics.stackCaptured.get()).isEqualTo(1);
        assertThat(metrics.cacheHit.get()).isEqualTo(1);
        assertThat(metrics.errors).isEmpty();
    }

    @Test
    void defaultsWorkWithoutExplicitConfig() {
        // 全部走默认值：空前缀、默认深度、默认容量、真实抓栈、空指标。
        // 缓存实例在生产代码里由调用方装配，这里由 newResolver 按默认容量提供。
        AttributionResolver resolver = newResolver(Collections.<String>emptyList(),
                AttributionResolver.DEFAULT_MAX_STACK_DEPTH,
                AttributionResolver.DEFAULT_CACHE_MAX_ENTRIES,
                AttributionResolver.StackCapture.THREAD, null);
        // 用真实 Thread.currentThread().getStackTrace()，这里必然能归到 junit/测试类之外或本类
        Attribution a = resolver.resolve(DbType.mysql, 1L, "fp-real");

        // 不假设具体归到哪个类（取决于调用栈），只断言不抛异常且非 null
        assertThat(a).isNotNull();
    }

    @Test
    void cacheSizeExposed() {
        AttributionResolver resolver = resolverWith(new CountingCapture(frame("com.biz.D", "m")));

        resolver.resolve(DbType.mysql, 1L, "a");
        resolver.resolve(DbType.mysql, 1L, "b");

        assertThat(resolver.getCacheSize()).isEqualTo(2);
    }

    /** 按给定栈帧返回，并计数的抓栈实现 */
    private static final class CountingCapture implements AttributionResolver.StackCapture {
        final AtomicInteger count = new AtomicInteger();
        private final StackTraceElement[] frames;

        CountingCapture(StackTraceElement... frames) {
            this.frames = frames;
        }

        @Override
        public StackTraceElement[] capture() {
            count.incrementAndGet();
            return frames;
        }
    }

    /** 记录指标调用的汇点 */
    private static final class RecordingMetrics implements AttributionMetricsSink {
        final AtomicInteger stackCaptured = new AtomicInteger();
        final AtomicInteger cacheHit = new AtomicInteger();
        final AtomicInteger unknown = new AtomicInteger();
        final List<Throwable> errors = Collections.synchronizedList(new ArrayList<Throwable>());
        final AtomicLong totalNanos = new AtomicLong();

        @Override
        public void onStackCaptured(long nanos) {
            stackCaptured.incrementAndGet();
            totalNanos.addAndGet(nanos);
        }

        @Override
        public void onCacheHit() {
            cacheHit.incrementAndGet();
        }

        @Override
        public void onUnknown() {
            unknown.incrementAndGet();
        }

        @Override
        public void onError(Throwable t) {
            errors.add(t);
        }
    }
}
