package io.github.boyingliu01.whaleaudit.explain;

import io.github.boyingliu01.whaleaudit.probe.InternalSqlMarker;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * {@link ExplainSidecar} 的行为测试：队列、阈值、限流、生命周期、递归防护。
 *
 * <h3>为什么这些用例不能用「sleep 一下再断言」</h3>
 * <p>采样线程与测试线程并发执行，{@code Thread.sleep(500)} 之后断言
 * 「应该已经采完了」在 CI 负载抖动时会变成间歇性失败，而间歇性失败的代价是
 * 团队不再信任这个测试。因此本类遵循两条纪律：
 * <ol>
 *   <li>需要「把队列跑完」时用 {@link ExplainSidecar#drainForTest()}（由测试线程同步执行同一套
 *       {@code process} 逻辑），而不是等线程；</li>
 *   <li>确需验证线程真实行为（启动/停止）时，用 {@link PlanTestFixtures#awaitTrue} 配合
 *       明确的超时上限，而不是固定 sleep。</li>
 * </ol>
 *
 * <h3>为什么每个用例都关两次</h3>
 * <p>{@link AfterEach} 统一再关一次，顺带把「{@code close()} 幂等」这条契约在每个用例里
 * 都免费验证一遍 —— 它在容器停止路径上会被调用，重复调用不得抛异常。
 */
@DisplayName("计划采集旁路（队列 / 阈值 / 限流 / 生命周期 / 递归防护）")
class ExplainSidecarTest { // NOPMD UseUtilityClass JUnit 测试类须可实例化且非 final

    private static final long AWAIT_MILLIS = 5000L;

    private PlanTestFixtures.FakeProvider provider;
    private PlanTestFixtures.FakeNanoClock clock;
    private PlanTestFixtures.RecordingMetricsSink metrics;
    private ExplainSidecar sidecar;

    /**
     * 固定 SQL 的请求：多次提交会落到<b>同一指纹</b>，才能累计到阈值。
     *
     * <p>踩过的坑：一开始每次提交都拼不同的 {@code id}，结果每条 SQL 的
     * {@code sqlDigest} 都不同，每个指纹只累计 1 次，永远达不到阈值 ——
     * 断言全部失败。阈值语义是「同一个指纹出现 N 次」，测试必须复用一个实例。</p>
     */
    private PlanRequest sameRequest;

    /** 与 {@link #sameRequest} 同指纹的第二个实例（验证「按指纹而非按对象」计数）。 */
    private PlanRequest repeatRequest;

    @BeforeEach
    void setUp() {
        provider = PlanTestFixtures.provider();
        clock = new PlanTestFixtures.FakeNanoClock();
        metrics = new PlanTestFixtures.RecordingMetricsSink();
        InternalSqlMarker.clear();
        String sql = "SELECT * FROM t_order WHERE created_at > '2026-01-01'";
        sameRequest = PlanTestFixtures.selectRequest(sql);
        repeatRequest = PlanTestFixtures.selectRequest(sql);
    }

    @AfterEach
    void tearDown() {
        if (sidecar != null) {
            sidecar.close();
            // 幂等性：第二次关闭不得抛异常（在容器停止路径上会被调用两次）
            assertThatCode(sidecar::close).doesNotThrowAnyException();
            sidecar = null;
        }
        InternalSqlMarker.clear();
    }

    // ------------------------------------------------------------------
    // 关闭态：零 I/O、零线程
    // ------------------------------------------------------------------

    @Test
    @DisplayName("enabled=false 时不分配队列与线程池，submit 零 I/O")
    void disabledConfigDoesNoIo() {
        sidecar = newSidecar(ExplainConfig.builder().enabled(false).build());
        sidecar.startWithoutSamplingLoopForTest();
        sidecar.submit(sameRequest);
        sidecar.drainForTest();

        assertThat(provider.borrowCount()).as("关闭态不得借连接").isZero();
        assertThat(metrics.events()).as("关闭态不得上报任何指标").isEmpty();
    }

    @Test
    @DisplayName("enabled=false 时 start() 不拉起任何线程（NFR-3 零额外线程）")
    void disabledConfigSpawnsNoThread() {
        // 这条是用户手册与 README 对外的核心承诺：「默认零线程零连接零 I/O」。
        // 此前只有注释这么写，没有任何用例真的数过线程 —— 承诺比测试强，
        // 等于这条承诺没人守。这里直接数「以 THREAD_NAME 开头的存活线程」。
        assertThat(countSidecarThreads()).as("前置条件：本用例开始时不应已有 sidecar 线程").isZero();

        sidecar = newSidecar(ExplainConfig.builder().enabled(false).build());
        // 走真实的 start()（而非测试专用钩子）：要验证的正是 start() 在关闭态的行为
        sidecar.start();
        sidecar.submit(sameRequest);

        assertThat(countSidecarThreads())
                .as("enabled=false 时 start() 必须直接返回，不得创建 whale-explain-sidecar 线程")
                .isZero();
        // 同一时刻再校验一次，排除「线程刚创建还没来得及结束」的竞态误判
        sidecar.start();
        assertThat(countSidecarThreads()).as("重复 start() 也不得起线程").isZero();
    }

    @Test
    @DisplayName("enabled=true 时 start() 确实拉起线程（对照组，证明上一个用例不是假绿）")
    void enabledConfigDoesSpawnThread() {
        // 没有这个对照组，disabledConfigSpawnsNoThread 在「线程名拼错」或
        // 「countSidecarThreads 永远返回 0」时会永远通过 —— 那是一种假绿。
        sidecar = newSidecar(ExplainConfig.builder().enabled(true).build());
        sidecar.start();

        assertThat(PlanTestFixtures.awaitTrue(
                () -> countSidecarThreads() > 0, AWAIT_MILLIS))
                .as("enabled=true 时必须真的能看到 whale-explain-sidecar 线程").isTrue();
    }

    @Test
    @DisplayName("start() 之前 submit 不入队（避免制造虚假 planDropped）")
    void submitBeforeStartIsIgnored() {
        // 必须 enabled(true)：否则测的是「关闭态不采集」而非「未启动不入队」
        sidecar = newSidecar(ExplainConfig.builder().enabled(true).build());
        sidecar.submit(sameRequest);

        assertThat(sidecar.drainForTest()).as("未启动时队列应保持为空").isZero();
        assertThat(sidecar.getDroppedCount()).as("不应误计为丢弃").isZero();
        assertThat(provider.borrowCount()).isZero();
    }

    // ------------------------------------------------------------------
    // 主路径 O(1) 不阻塞
    // ------------------------------------------------------------------

    @Test
    @Timeout(10)
    @DisplayName("队列满后 submit 立即返回并计 dropped（绝不阻塞业务线程）")
    void submitNeverBlocksWhenQueueFull() throws Exception {
        // 期望值全部由这两个量推出，避免断言与配置各自硬编码、改一处漏一处
        final int queueCapacity = 2;
        final int attempts = 50;
        sidecar = newSidecar(ExplainConfig.builder().enabled(true)
                .queueSize(queueCapacity).sampleThreshold(1).build());
        // 不拉起消费者：start() 下采样线程会与 flood 抢队列，消费够快时队列永不填满，
        // Dropped 可能是 0（CI 2026-11-02 实测）。无消费者时容量才是确定上界，
        // 而「offer 若被换成 put 就会卡死」这一点不依赖消费者，断言强度不变。
        sidecar.startWithoutSamplingLoopForTest();

        Runnable flood = () -> {
            for (int i = 0; i < attempts; i++) {
                sidecar.submit(sameRequest);
            }
        };
        // 带超时的 Future 证明「不阻塞」：若 offer 被换成 put，这里会超时失败
        ExecutorService caller = Executors.newSingleThreadExecutor(); // NOPMD CloseResource 本轮 try/finally 即 shutdownNow（Java 8 下 ExecutorService 非 AutoCloseable）
        try {
            Future<?> f = caller.submit(flood);
            f.get(2, TimeUnit.SECONDS);
        } finally {
            caller.shutdownNow();
        }

        // 无消费者时容量是确定上界：前 queueCapacity 条入队，其余全部丢弃。
        long queued = sidecar.drainForTest();
        assertThat(queued).as("入队条数应等于队列容量").isEqualTo((long) queueCapacity);
        assertThat(sidecar.getDroppedCount()).as("超容量部分应被丢弃")
                .isEqualTo((long) (attempts - queueCapacity));
        // 入队 + 丢弃必须等于提交总数：若有请求走进 submit 的提前返回分支
        // （sqlDigest 缺失），两者之和会变小，上面两条断言就不足以发现
        assertThat(queued + sidecar.getDroppedCount())
                .as("每条提交要么入队要么被丢弃，不得有其他去向").isEqualTo((long) attempts);
    }

    // ------------------------------------------------------------------
    // 阈值采样
    // ------------------------------------------------------------------

    @Test
    @DisplayName("未达阈值不采样，达到阈值才采样一次")
    void samplesOnlyAtThreshold() {
        sidecar = newSidecar(ExplainConfig.builder().enabled(true).sampleThreshold(10).build());
        sidecar.startWithoutSamplingLoopForTest();

        for (int i = 1; i <= 9; i++) {
            sidecar.submit(sameRequest);
        }
        sidecar.drainForTest();
        assertThat(sidecar.getSampledCount()).as("第 9 次仍未采样").isZero();
        assertThat(provider.borrowCount()).isZero();

        // 第 10 次达到阈值（用同指纹的另一实例，证明按指纹而非按对象计数）
        sidecar.submit(repeatRequest);
        sidecar.drainForTest();
        assertThat(sidecar.getSampledCount()).as("第 10 次应采样").isEqualTo(1L);
    }

    @Test
    @DisplayName("阈值采样按 sqlDigest 分组：不同指纹互不干扰")
    void thresholdIsPerFingerprint() {
        sidecar = newSidecar(ExplainConfig.builder().enabled(true).sampleThreshold(2).build());
        sidecar.startWithoutSamplingLoopForTest();
        PlanRequest other = PlanTestFixtures.selectRequest("SELECT * FROM t_order WHERE name = 'x'");

        sidecar.submit(sameRequest);
        sidecar.submit(other);
        sidecar.drainForTest();
        assertThat(sidecar.getSampledCount()).as("两个指纹各 1 次，都未达阈值 2").isZero();

        sidecar.submit(repeatRequest);
        sidecar.drainForTest();
        assertThat(sidecar.getSampledCount()).as("该指纹达到 2 次才采样").isEqualTo(1L);
    }

    // ------------------------------------------------------------------
    // 限流
    // ------------------------------------------------------------------

    @Test
    @DisplayName("每秒限额生效：超出限额的请求被限流跳过")
    void rateLimitCapsSamples() {
        // 限额 1/秒：同一秒内第二条即使达到阈值也应被限流
        sidecar = newSidecar(ExplainConfig.builder().enabled(true)
                .sampleThreshold(1).rateLimitPerSecond(1).build());
        sidecar.startWithoutSamplingLoopForTest();

        sidecar.submit(sameRequest);
        sidecar.drainForTest();
        sidecar.submit(repeatRequest);
        sidecar.drainForTest();

        assertThat(sidecar.getSampledCount()).as("同一秒只允许 1 次").isEqualTo(1L);
        assertThat(sidecar.getRateLimitedCount()).as("第二条应被限流").isEqualTo(1L);
    }

    @Test
    @DisplayName("时钟推进后可再次采样（限额按秒窗口重置）")
    void rateLimitWindowResetsAfterClockAdvance() {
        sidecar = newSidecar(ExplainConfig.builder().enabled(true)
                .sampleThreshold(1).rateLimitPerSecond(1).build());
        sidecar.startWithoutSamplingLoopForTest();

        sidecar.submit(sameRequest);
        sidecar.drainForTest();
        clock.advanceMillis(2000L);
        sidecar.submit(repeatRequest);
        sidecar.drainForTest();

        assertThat(sidecar.getSampledCount()).as("新窗口内应能再次采样").isEqualTo(2L);
    }

    // ------------------------------------------------------------------
    // 递归采集防护（本项目最易踩的坑）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("采样期间置内部 SQL 标记，采样结束后复位（防递归采集）")
    void internalSqlMarkerIsSetDuringSamplingAndClearedAfter() {
        sidecar = newSidecar(ExplainConfig.builder().enabled(true).sampleThreshold(1).build());
        sidecar.start();

        sidecar.submit(sameRequest);
        // submit 要求 started=true（start() 才能入队），而 start() 又必然拉起采样线程，
        // 于是这条请求有两个可能的执行者：采样线程或 drainForTest()。两者执行的都是同一套
        // process() 逻辑，对本用例的断言等价 —— 所以这里不去争"由谁执行"，而是两者并用
        // 直到确实执行过：先 drain（测试线程同步跑），不够再等采样线程跑完。
        sidecar.drainForTest();
        assertThat(PlanTestFixtures.awaitTrue(() -> !provider.markedAtExec().isEmpty(), AWAIT_MILLIS))
                .as("采样请求应被执行（采样线程或 drainForTest）").isTrue();

        List<Boolean> marked = provider.markedAtExec();
        assertThat(marked).as("应确实执行过 EXPLAIN").isNotEmpty();
        assertThat(marked).as("执行 EXPLAIN 时必须已置内部标记，否则会被 Filter 再次审计形成递归")
                .allMatch(Boolean.TRUE::equals);
        // 标记复位也依赖采样真正结束：等采样线程把标记清掉后再断言，
        // 否则"采样还在进行中"会让这条断言随机失败（而它验证的是"结束后复位"）
        assertThat(PlanTestFixtures.awaitTrue(() -> !InternalSqlMarker.isInternalSql(), AWAIT_MILLIS))
                .as("采样结束后内部标记应复位").isTrue();
        assertThat(InternalSqlMarker.isInternalSql())
                .as("采样结束后必须复位，否则后续业务 SQL 会被误判为内部 SQL 而跳过审计")
                .isFalse();
    }

    @Test
    @DisplayName("采样抛异常后内部 SQL 标记仍被复位（try/finally 生效）")
    void internalSqlMarkerClearedEvenWhenSamplingThrows() {
        provider.borrowThrowsRuntime();
        sidecar = newSidecar(ExplainConfig.builder().enabled(true).sampleThreshold(1).build());
        sidecar.start();

        sidecar.submit(sameRequest);
        sidecar.drainForTest();
        // 同上：执行者可能是采样线程，等它把 finally 里的复位跑完再断言
        assertThat(PlanTestFixtures.awaitTrue(() -> !InternalSqlMarker.isInternalSql(), AWAIT_MILLIS))
                .as("异常路径同样必须复位标记").isTrue();
        assertThat(InternalSqlMarker.isInternalSql())
                .as("异常路径同样必须复位标记")
                .isFalse();
    }

    // ------------------------------------------------------------------
    // 生命周期
    // ------------------------------------------------------------------

    @Test
    @DisplayName("start() 后采样线程真实存在并能处理请求")
    void startedSidecarProcessesRequests() {
        sidecar = newSidecar(ExplainConfig.builder().enabled(true).sampleThreshold(1).build());
        sidecar.start();

        sidecar.submit(sameRequest);

        assertThat(PlanTestFixtures.awaitTrue(() -> sidecar.getSampledCount() >= 1L, AWAIT_MILLIS))
                .as("采样线程应在超时内处理完这条请求")
                .isTrue();
    }

    @Test
    @DisplayName("close() 后不再处理新请求")
    void closedSidecarIgnoresSubmissions() {
        sidecar = newSidecar(ExplainConfig.builder().enabled(true).sampleThreshold(1).build());
        sidecar.start();
        sidecar.close();
        long sampledBefore = sidecar.getSampledCount();

        sidecar.submit(repeatRequest);
        assertThat(sidecar.drainForTest()).as("关闭后队列应清空且不再入队").isZero();
        assertThat(sidecar.getSampledCount()).isEqualTo(sampledBefore);
    }

    @Test
    @DisplayName("start() 重复调用只启动一个采样线程")
    void repeatedStartIsIdempotent() {
        sidecar = newSidecar(ExplainConfig.builder().enabled(true).sampleThreshold(1).build());
        sidecar.start();
        sidecar.start();
        sidecar.start();

        sidecar.submit(sameRequest);
        assertThat(PlanTestFixtures.awaitTrue(() -> sidecar.getSampledCount() >= 1L, AWAIT_MILLIS))
                .isTrue();
        // 只处理一次：若启动了多个线程，同一请求可能被重复消费
        sidecar.drainForTest();
        assertThat(sidecar.getSampledCount()).as("同一请求不得被重复采样").isEqualTo(1L);
    }

    @Test
    @DisplayName("close() 反复调用都不抛异常（契约：close 不抛异常）")
    void closeNeverThrows() {
        sidecar = newSidecar(ExplainConfig.builder().build());
        sidecar.start();

        assertThatCode(() -> {
            sidecar.close();
            sidecar.close();
            sidecar.close();
        }).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("未 start() 就 close() 也不抛异常")
    void closeWithoutStartIsSafe() {
        sidecar = newSidecar(ExplainConfig.builder().enabled(true).sampleThreshold(1).build());

        assertThatCode(sidecar::close).doesNotThrowAnyException();
    }

    // ------------------------------------------------------------------
    // 构造参数
    // ------------------------------------------------------------------

    @Test
    @DisplayName("关键依赖为 null 时构造失败")
    void nullDependenciesAreRejected() {
        ExplainConfig config = ExplainConfig.builder().build();
        PlanCollector collector = newCollector(config);

        assertThatCode(() -> new ExplainSidecar(null, collector, clock, metrics))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatCode(() -> new ExplainSidecar(config, null, clock, metrics))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatCode(() -> new ExplainSidecar(config, collector, null, metrics))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("metrics 为 null 时退化为 noop，不影响采集")
    void nullMetricsFallsBackToNoop() {
        ExplainConfig config = ExplainConfig.builder().enabled(true).sampleThreshold(1).build();
        sidecar = new ExplainSidecar(config, newCollector(config), clock, null);
        sidecar.startWithoutSamplingLoopForTest();
        sidecar.submit(sameRequest);
        sidecar.drainForTest();

        assertThat(sidecar.getSampledCount()).as("无指标实现时仍应正常采样").isEqualTo(1L);
    }

    // ------------------------------------------------------------------
    // 指标：提交 / 采样 / 丢弃
    // ------------------------------------------------------------------

    @Test
    @DisplayName("每条提交计 planSubmitted，采样计 planSampled")
    void submittedAndSampledAreReported() {
        sidecar = newSidecar(ExplainConfig.builder().enabled(true).sampleThreshold(1).build());
        sidecar.startWithoutSamplingLoopForTest();
        sidecar.submit(sameRequest);
        sidecar.drainForTest();

        assertThat(metrics.deltaOf("planSubmitted")).as("提交应计数").isEqualTo(1L);
        assertThat(metrics.deltaOf("planSampled")).as("采样应计数").isEqualTo(1L);
    }

    @Test
    @DisplayName("无 sqlDigest 的请求计 planSqlUnavailable 且不入队")
    void missingDigestIsReportedAsUnavailable() {
        sidecar = newSidecar(ExplainConfig.builder().enabled(true).sampleThreshold(1).build());
        sidecar.startWithoutSamplingLoopForTest();
        // 直接把空白摘要塞进 PlanRequest：PlanRequest 会把空白归一为 null，
        // 模拟「取不到 SQL 文本/计算不出摘要」的真实场景（S6 里 DataSourceProxy 拿不到 SQL 时）
        sidecar.submit(new PlanRequest("  ", "mysql", "schema-1", "config-1", "SELECT 1", 1_000L));
        sidecar.drainForTest();

        assertThat(metrics.deltaOf("planSqlUnavailable")).as("无摘要应单独计数，而不是静默丢弃").isEqualTo(1L);
        assertThat(sidecar.getSampledCount()).isZero();
    }

    @Test
    @DisplayName("队列满时计 planDropped")
    void droppedIsReported() {
        sidecar = newSidecar(ExplainConfig.builder().enabled(true).queueSize(1).sampleThreshold(999).build());
        sidecar.startWithoutSamplingLoopForTest();
        // 采样线程与测试线程并发：它可能在两次 submit 之间把队列里那条取走，队列重新变空，
        // 于是"提交两条就必丢一条"并不成立（实测约 1/25 概率红）。
        // 本用例要验证的语义是「队列满则丢弃并计数」，与采样线程何时取走无关 ——
        // 因此持续提交直到确实观察到丢弃，再断言计数与丢弃行为一致。
        int attempts = 0;
        while (metrics.deltaOf("planDropped") == 0L && attempts < 200) {
            sidecar.submit(sameRequest);
            attempts++;
        }

        assertThat(metrics.deltaOf("planDropped"))
                .as("持续提交到容量 1 的队列，应至少观察到一个丢弃（%d 次提交内）", attempts)
                .isGreaterThanOrEqualTo(1L);
        assertThat(metrics.deltaOf("planSubmitted"))
                .as("丢弃数不得超过提交数")
                .isGreaterThanOrEqualTo(metrics.deltaOf("planDropped"));
    }

    @Test
    @DisplayName("限流时计 planRateLimited 而非 planSampled")
    void rateLimitedIsReported() {
        sidecar = newSidecar(ExplainConfig.builder().enabled(true)
                .sampleThreshold(1).rateLimitPerSecond(1).build());
        sidecar.startWithoutSamplingLoopForTest();
        sidecar.submit(sameRequest);
        sidecar.drainForTest();
        sidecar.submit(repeatRequest);
        sidecar.drainForTest();

        assertThat(metrics.deltaOf("planRateLimited")).as("第二条应被限流并计数").isEqualTo(1L);
        assertThat(metrics.deltaOf("planSampled")).isEqualTo(1L);
    }

    // ------------------------------------------------------------------
    // 辅助
    // ------------------------------------------------------------------

    private ExplainSidecar newSidecar(ExplainConfig config) {
        return new ExplainSidecar(config, newCollector(config), clock, metrics);
    }

    private PlanCollector newCollector(ExplainConfig config) {
        PlanCache cache = new PlanCache(config, clock);
        NegativePlanMemory memory = new NegativePlanMemory(config, clock);
        // 与 PlanCollectorTest 同构：breaker 的退避参数由配置外的独立构造器给出
        PlanCollectionCircuitBreaker breaker = new PlanCollectionCircuitBreaker(clock, 1_000L, 4_000L);
        return new PlanCollector(config, provider, new ExplainPlanParser(), cache, memory,
                breaker, clock, metrics, EffectiveDialect.of(EffectiveDialect.MYSQL));
    }

    /**
     * 统计以 {@link ExplainSidecar#THREAD_NAME} 开头的存活线程数。
     *
     * <p>用线程名而不是线程池状态来判断，是因为「线程池对象建了但线程没起来」与
     * 「根本没建线程池」对操作系统的差别正是这里关心的：NFR-3 承诺的是<b>不产生线程</b>，
     * 不是「不产生对象」。</p>
     */
    private static long countSidecarThreads() {
        long count = 0L;
        for (Thread t : Thread.getAllStackTraces().keySet()) {
            if (t.isAlive() && t.getName().startsWith(ExplainSidecar.THREAD_NAME)) {
                count++;
            }
        }
        return count;
    }
}
