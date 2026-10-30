package io.github.boyingliu01.whaleaudit.explain;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 计划采集旁路：<b>单线程 daemon + 有界队列 + 阈值采样 + 限流</b>
 * （设计 §3.1 / §4.3.1 / §5.5；REQ-E4）。
 *
 * <h3>一、主路径（{@link #submit(PlanRequest)}）为什么必须 O(1) 且绝不阻塞</h3>
 * <p>{@code submit} 会在 <b>业务线程的 {@code audit()} 里</b>被调用（S6 接线后）。
 * 任何阻塞都会顺着调用栈把延迟加到业务 SQL 上，这是本特性最不能出现的失败模式。</p>
 * <ul>
 *   <li>入队用 {@link BlockingQueue#offer(Object)}：<b>绝不用 {@code put()}</b> ——
 *       {@code put()} 在队列满时无限等待，等于把「采集跟不上」变成「业务被拖死」；</li>
 *   <li>队列满 → 丢弃 + 计 {@code planDropped}。丢弃是<b>正确</b>的处置：采集是旁路增强，
 *       丢一条计划最坏结果是「这次没证据」，而阻塞的最坏结果是「业务超时」；</li>
 *   <li>返回前不做任何 I/O、不加锁、不做摘要计算（摘要由调用方在提交前算好，
 *       见 {@link PlanRequest} 的类注释）。</li>
 * </ul>
 *
 * <h3>二、阈值采样为什么是「采样侧判定」而不是「主路径判定」</h3>
 * <p>设计 §4.3.1 明确要求：主路径只做 {@code computeIfAbsent(key).increment()}，
 * <b>阈值判定在采样侧完成</b>。理由是主路径上的分支越多，热路径越难保证 O(1)；
 * 而采样侧每毫秒有几百次空闲轮询，多一次整数比较毫无成本。</p>
 * <p>因此 {@link #submit(PlanRequest)} 只做两件事：累加指纹计数（无锁 {@link PlanFingerprintTable}）
 * 与入队。采样线程取出后再判 {@code 累计次数 >= sampleThreshold}。</p>
 *
 * <h3>三、enabled=false 时「零 I/O、零线程」（AC-1 / NFR-3 / HC-5）</h3>
 * <p>{@code enabled=false} 时：</p>
 * <ul>
 *   <li><b>不创建线程池</b>（{@code executor} 为 null）；</li>
 *   <li><b>不创建队列</b>（{@code queue} 为 null）；</li>
 *   <li>{@link #submit(PlanRequest)} 直接返回（甚至不计数 —— 关闭态不该产生任何状态变化）；</li>
 *   <li>{@link #start()} / {@link #close()} 都是安全的空操作。</li>
 * </ul>
 * <p>这样 S6 的「零线程零连接」断言可以只数线程数，不必区分「线程创建了但没干活」。
 * 反过来如果建了一个空转的线程池，NFR-3 的「零额外线程」就已经被破坏了。</p>
 *
 * <h3>四、关闭（{@link #close()}）为什么必须幂等且 &le; 1s</h3>
 * <p>{@code WhaleAuditFilter.destroy()} 会调用它（S6），而 destroy 可能在容器停止的
 * 关键路径上。约束：</p>
 * <ul>
 *   <li><b>幂等</b>：第二次调用必须无异常、无副作用（{@code isClosed} 的 CAS 保证）；</li>
 *   <li><b>有界等待</b>：{@code shutdownNow()} + {@code awaitTermination(1, SECONDS)}。
 *       超时就算了 —— 线程是 daemon，不会阻止 JVM 退出；</li>
 *   <li><b>清空队列</b>：未采的请求直接丢弃（关闭时再去执行 EXPLAIN 毫无意义，
 *       而且此时 Druid 池可能正在销毁，见设计 §5.5 的关闭顺序约束）。</li>
 * </ul>
 *
 * <h3>五、线程模型</h3>
 * <p>单线程：采集器内部（{@link PlanCollector}）持有的是<b>非线程安全</b>的限流窗口，
 * 而 {@link PlanCache} / {@link NegativePlanMemory} 自身synchronized。单线程让
 * 「限流窗口」与「顺序性」（先采的先进缓存）都成为确定性行为，也让日志顺序可读。</p>
 */
public final class ExplainSidecar {

    private static final Logger LOG = LoggerFactory.getLogger(ExplainSidecar.class);

    /** 线程名前缀（运维辨识 + S6「零线程」断言的匹配依据）。 */
    static final String THREAD_NAME = "whale-explain-sidecar";

    /** 关闭时等待采集中断的最长毫秒数（超时不阻塞，daemon 线程不阻止 JVM 退出）。 */
    static final long CLOSE_TIMEOUT_MILLIS = 1_000L;

    /** 采样线程空闲轮询间隔（毫秒）：队列空时也周期性醒来，用于响应中断与关闭。 */
    private static final long POLL_TIMEOUT_MILLIS = 100L;

    private final ExplainConfig config;
    private final PlanCollector collector;
    private final PlanFingerprintTable fingerprintTable;
    private final NanoClock clock;
    private final PlanMetricsSink metrics;

    /** 有界队列；{@code enabled=false} 时为 null（不分配）。 */
    private final BlockingQueue<PlanRequest> queue;

    /** 采样线程池；{@code enabled=false} 时为 null（不分配）。 */
    private final ExecutorService executor;

    /** 限流器（CLOSED 时才放行；单线程独占使用，无需同步）。 */
    private final PlanRateLimiter rateLimiter;

    private final AtomicBoolean started = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);

    /** 旁路自身的计数（丢弃/采样/跳过）：独立于指标存在，便于无指标实现时也能观测。 */
    private final SidecarCounters counters = new SidecarCounters();

    /**
     * 上次已上报给指标的指纹表淘汰快照（<b>只在采样线程里访问</b>，故用普通 long）。
     *
     * <p>用普通字段而非 volatile：写读都发生在采样线程（{@link #process} 与其调用的
     * {@link #syncFingerprintMetrics}），单线程不存在可见性问题；无必要为此付 volatile 的代价。</p>
     */
    private long reportedEvictions;

    /** 上次已上报给指标的「换表时丢弃的计数之和」快照（同上，仅采样线程访问）。 */
    private long reportedDiscarded;

    /**
     * 用默认协作对象构造（{@code ExplainPlanParser} 无状态，可全进程共享一个实例）。
     *
     * @param config 配置，不可为 null
     * @param collector 采集器，不可为 null
     * @param clock 单调时钟，不可为 null
     * @param metrics 指标钩子，可为 null（等价 {@link PlanMetricsSink#noop()}）
     * @throws IllegalArgumentException 关键依赖为 null
     */
    public ExplainSidecar(ExplainConfig config, PlanCollector collector, NanoClock clock,
                          PlanMetricsSink metrics) {
        requireNonNull(config, "config");
        requireNonNull(collector, "collector");
        requireNonNull(clock, "clock");
        this.config = config;
        this.collector = collector;
        this.clock = clock;
        this.metrics = metrics == null ? PlanMetricsSink.noop() : metrics;
        this.fingerprintTable = new PlanFingerprintTable(config.getMaxTrackedFingerprints());
        this.rateLimiter = new PlanRateLimiter(config.getRateLimitPerSecond(), clock);
        // 关闭态：queue / executor 保持 null，不分配任何队列与线程池（NFR-3「零额外线程」）
        this.queue = config.isEnabled()
                ? new ArrayBlockingQueue<PlanRequest>(config.getQueueSize()) : null;
        this.executor = config.isEnabled()
                ? Executors.newSingleThreadExecutor(new SidecarThreadFactory()) : null;
    }

    private static void requireNonNull(Object value, String name) {
        if (value == null) {
            throw new IllegalArgumentException(name + " 不得为 null");
        }
    }

    // ------------------------------------------------------------------
    // 主路径
    // ------------------------------------------------------------------

    /**
     * 提交一条采集请求（<b>业务线程调用，O(1)、绝不阻塞、绝不抛异常</b>）。
     *
     * <p>顺序：关闭态/未启动 → 直接返回；否则累加指纹计数并入队。</p>
     *
     * <p>为什么「未启动」也直接返回：{@link #start()} 之前队列无人消费，
     * 此时入队只会占满队列并把后续请求全判为 dropped，制造虚假的 {@code planDropped}。
     * 与关闭态同口径处理，语义更干净。</p>
     *
     * @param request 请求，可为 null（静默忽略）
     */
    public void submit(PlanRequest request) {
        if (request == null || !isRunning()) {
            return;
        }
        long seen = fingerprintTable.observe(request.sqlDigest());
        if (seen == 0L) {
            // 没有可用的 sqlDigest：这条请求连阈值都没法判，不入队
            metrics.planSqlUnavailable(1L);
            return;
        }
        metrics.planSubmitted(1L);
        if (queue.offer(request)) {
            return;
        }
        counters.incDropped();
        metrics.planDropped(1L);
    }

    /**
     * 用<b>本 sidecar 注入的时钟</b>打时间戳后提交（供 {@code filter} 层的旁路适配调用）。
     *
     * <p>存在理由：{@link PlanRequest#observedAtNanos()} 的语义是「提交时刻」，且
     * {@link PlanEvidence} 的 TTL 判定与 {@link PlanCache} 用同一个 {@link NanoClock}。
     * 若调用方自行取 {@code System.nanoTime()}，就绕过了可注入时钟 —— 测试注入假时钟时，
     * 证据时间戳会与判定时钟不同源。把取时刻收在本类内，时钟来源只有一处。</p>
     *
     * @param sqlDigest     内容摘要（计划缓存键）
     * @param dbType        方言名，可为 null
     * @param schemaVersion planKey 的 schema 段，可为空串
     * @param configVersion 配置版本
     * @param sql           原始 SQL
     */
    public void submitWithClock(String sqlDigest, String dbType, String schemaVersion,
                                String configVersion, String sql) {
        submit(new PlanRequest(sqlDigest, dbType, schemaVersion, configVersion, sql,
                clock.nanoTime()));
    }

    /**
     * 是否处于「已启动且未关闭」的可入队状态。
     *
     * <p>{@code enabled=false} 时 {@code queue == null}，本方法恒 false —— 这是
     * 「关闭态零状态变化」的实现点。</p>
     */
    private boolean isRunning() {
        return queue != null && started.get() && !closed.get();
    }

    // ------------------------------------------------------------------
    // 生命周期
    // ------------------------------------------------------------------

    /**
     * 启动采样线程（幂等；关闭态或重复调用都是空操作）。
     *
     * <p>为什么不在构造器里启动：构造与启动分离后，S6 可以先构造、再做单测断言
     * （例如「构造后线程数未增加」），也可以在 init 失败路径上直接丢弃对象而无需
     * 先停线程。这是「半初始化对象」的防线（REQ-E6「init 失败时 sidecar 被回收」）。</p>
     *
     * <p><b>可能抛 {@link RejectedExecutionException}</b>：仅在池已被外部关闭时发生。
     * 本方法<b>不</b>在内部吞掉它 —— 调用方（S6 的 {@code init()}）已有 fail-open 兜底，
     * 而在这里静默会让「线程根本没起来」变成不可观测的事实。</p>
     */
    public void start() {
        if (executor == null || closed.get() || !started.compareAndSet(false, true)) {
            return;
        }
        executor.execute(new SamplingLoop());
        if (LOG.isInfoEnabled()) {
            LOG.info("whaleAudit 计划采集旁路已启动 thread={} queueSize={} sampleThreshold={} rateLimit={}/s",
                    THREAD_NAME, config.getQueueSize(), config.getSampleThreshold(),
                    config.getRateLimitPerSecond());
        }
    }

    /**
     * 测试专用：置「已启动」状态但<b>不</b>拉起采样线程，使队列可入队而
     * {@link #drainForTest()} 成为唯一执行者。
     *
     * <p>为什么需要它：{@code submit()} 用 {@code isRunning()}（要求
     * {@code started=true}）守住队列，而 {@code started} 只有 {@link #start()}
     * 能置位 —— 可 start() 又必然拉起采样线程。于是「阈值 / 限流」这类
     * <b>单线程语义</b>的用例被迫与采样线程并发，断言值取决于谁先处理：
     * 反向断言（如「未达阈值时采样数为 0」）会因采样线程抢先处理而随机失败
     * （实测 samplesOnlyAtThreshold、rateLimitWindowResetsAfterClockAdvance、
     * droppedIsReported 均有此问题）。本入口让执行者唯一，断言恢复确定性。</p>
     *
     * <p>与 {@link #drainForTest()} 配套使用；生产路径不调用它。</p>
     */
    void startWithoutSamplingLoopForTest() {
        started.set(true);
    }

    /**
     * 停止采样并释放线程（<b>幂等：第二次调用无异常、无副作用</b>）。
     *
     * <p>顺序：置 closed → 清队列 → shutdownNow → 有界等待。
     * 先置 closed 是为了让并发的 {@link #submit(PlanRequest)} 立即变成空操作，
     * 避免「关闭过程中又有新请求进来」这种无意义的尾部队列。</p>
     */
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        if (queue != null) {
            queue.clear();
        }
        ExecutorService pool = executor; // NOPMD CloseResource 紧随其后即 shutdownNow + awaitTermination（第 232-233 行）
        if (pool == null) {
            return;
        }
        // Java 8 字节码下 ExecutorService 未实现 AutoCloseable，不能用 try-with-resources；
        // 这里显式 shutdownNow + awaitTermination 等价保证释放（daemon 线程不会阻止 JVM 退出）
        pool.shutdownNow();
        awaitTerminationQuietly(pool);
        if (LOG.isInfoEnabled()) {
            LOG.info("whaleAudit 计划采集旁路已停止 sampled={} skipped={} dropped={}",
                    counters.sampledCount(), counters.skippedCount(), counters.droppedCount());
        }
    }

    /**
     * 有界等待线程结束（<b>超时/中断都不外抛</b>）。
     *
     * <p>{@link #close()} 的契约是「不抛异常」（它会在容器停止路径上被调用），
     * 而 {@code awaitTermination} 会抛 {@link InterruptedException}。
     * 把「等待」这段单独抽出来的另一个好处是：主关闭流程保持「置标志 → 清队列 →
     * shutdownNow → 等」四步平坦结构，便于审阅者核对顺序。</p>
     */
    private static void awaitTerminationQuietly(ExecutorService pool) {
        try {
            if (!pool.awaitTermination(CLOSE_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)) {
                LOG.warn("whaleAudit 计划采集旁路关闭超时（{}ms），线程为 daemon，不阻塞 JVM 退出",
                        CLOSE_TIMEOUT_MILLIS);
            }
        } catch (InterruptedException e) {
            // 关闭路径被中断：恢复中断标志后立即返回，不向外抛 —— close() 的契约是「不抛」
            Thread.currentThread().interrupt();
        }
    }

    // ------------------------------------------------------------------
    // 采样线程
    // ------------------------------------------------------------------

    /**
     * 采样循环（单线程执行）。
     *
     * <p>循环体本身<b>不捕获</b>异常 —— 异常由 {@code PlanCollector.collect} 内部
     * 全量兜底（fail-open 铁律），此处若再包一层 try 只会掩盖「采集器兜底失效」这一缺陷。
     * 唯一需要处理的是 {@link InterruptedException}：它来自关闭时的 {@code shutdownNow}，
     * 是正常退出信号。</p>
     */
    private void samplingLoop() {
        while (!closed.get() && !Thread.currentThread().isInterrupted()) {
            PlanRequest request = poll();
            if (request != null) {
                process(request);
            }
        }
    }

    /** 从队列取一条（带超时，保证关闭时能及时响应中断）。 */
    private PlanRequest poll() {
        try {
            return queue.poll(POLL_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            // 关闭信号：恢复中断标志，由循环条件退出
            Thread.currentThread().interrupt();
            return null;
        }
    }

    /**
     * 处理一条请求：阈值判定 → 限流判定 → 交给采集器。
     *
     * <p>阈值判定用 {@link PlanFingerprintTable#countOf(String)} 而不是「取走计数」：
     * 计数保持单调累加，跨过阈值后<b>每次</b>都可能被采样（再由限流与缓存 TTL 收敛频率）。
     * 若取走计数（清零），则「出现过 10 次的 SQL」只会在第 10、20、30… 次时被采样，
     * 一旦那几次恰好被限流跳过，就会等到第 20 次才有机会 —— 低频 SQL 可能永远采不到。</p>
     */
    private void process(PlanRequest request) {
        syncFingerprintMetrics();
        String digest = request.sqlDigest();
        if (fingerprintTable.countOf(digest) < config.getSampleThreshold()) {
            return;
        }
        metrics.planEligible(1L);
        if (!rateLimiter.tryAcquire()) {
            counters.incSkipped();
            metrics.planRateLimited(1L);
            return;
        }
        counters.incSampled();
        metrics.planSampled(1L);
        collector.collect(request);
    }

    /**
     * 把指纹表的淘汰计数同步进指标（<b>按差值</b>，不是按当前值）。
     *
     * <p>为什么按差值而不是每轮上报总量：指标入口的语义是 {@code delta}，直接上报累计值
     * 会让计数器被反复叠加成天文数字。差值用本类持有的「上次已上报快照」计算，只在
     * 采样线程里访问，单线程无竞争。</p>
     *
     * <p>为什么放在 {@link #process(PlanRequest)} 开头：淘汰发生在 {@code submit()} 路径上的
     * 新指纹插入，而 {@code submit()} 必须保持 O(1)、不能碰指标。放在采样线程里同步，
     * 代价被摊到「已经决定要采样的请求」上，主路径零成本。代价是淘汰指标最多滞后
     * 「下一批采样」才可见 —— 对观测用途完全可接受。</p>
     */
    private void syncFingerprintMetrics() {
        long evictionsNow = fingerprintTable.getEvictions();
        if (evictionsNow > reportedEvictions) {
            metrics.planFingerprintTableEvicted(evictionsNow - reportedEvictions);
            reportedEvictions = evictionsNow;
        }
        long discardedNow = fingerprintTable.getDiscardedCounts();
        if (discardedNow > reportedDiscarded) {
            metrics.planFingerprintCountsDiscarded(discardedNow - reportedDiscarded);
            reportedDiscarded = discardedNow;
        }
    }

    // ------------------------------------------------------------------
    // 观测入口（测试 / S6 生命周期 / S5 指标）
    // ------------------------------------------------------------------

    /** 是否已启动。 */
    public boolean isStarted() {
        return started.get();
    }

    /** 是否已关闭（幂等标记）。 */
    public boolean isClosed() {
        return closed.get();
    }

    /** 是否启用（{@code enabled=false} 时无队列、无线程）。 */
    public boolean isEnabled() {
        return config.isEnabled();
    }

    /** 当前队列深度；关闭态为 0。 */
    public int getQueueDepth() {
        return queue == null ? 0 : queue.size();
    }

    /** 队列容量；关闭态为 0（未分配）。 */
    public int getQueueCapacity() {
        return queue == null ? 0 : config.getQueueSize();
    }

    /** 因队列满被丢弃的提交数。 */
    public long getDroppedCount() {
        return counters.droppedCount();
    }

    /** 实际执行 EXPLAIN 的次数。 */
    public long getSampledCount() {
        return counters.sampledCount();
    }

    /** 达到阈值但被限流/熔断跳过的次数。 */
    public long getSkippedCount() {
        return counters.skippedCount();
    }

    /**
     * 按 SQL 指纹查询已缓存的计划证据（REQ-E7 计划佐证的唯一数据入口）。
     *
     * <p>为什么按指纹而不是按缓存键：降级佐证发生在规则判定处，那里只有
     * {@code sqlDigest}（由 SQL 文本算出），拿不到 schemaVersion / configVersion，
     * 拼不出完整缓存键。详见 {@link PlanCache#peekByDigest}。</p>
     *
     * <p>委托给采集器：本类不直接持有缓存，因为缓存写入必须与指纹记忆保持在同一处
     * （{@link PlanCollector#reportOutcome}），否则两条写路径迟早会分叉。</p>
     *
     * <p>供 filter 层的 {@link PlanCorroborator} 使用：<b>只读</b>，不触发采集、
     * 不改变任何计数、不抛异常。</p>
     *
     * @param sqlDigest SQL 指纹，null 时返回 null
     * @return 计划证据；未缓存/已过期返回 null
     */
    public PlanEvidence findPlanByDigest(String sqlDigest) {
        return collector.findCachedPlanByDigest(sqlDigest);
    }

    /**
     * 该指纹是否被悲观记忆抑制降级（REQ-E7 / SF-3）。
     *
     * <p>供 filter 层的 {@link PlanCorroborator} 判定使用。<b>只读</b>：
     * 不写记忆、不触发采集、不抛异常。</p>
     *
     * @param sqlDigest SQL 指纹，null 时返回 false（无从判断 → 不抑制，但也查不到证据）
     * @return true 表示该指纹曾观测到未走索引的计划
     */
    public boolean isDowngradeSuppressed(String sqlDigest) {
        return collector.isDowngradeSuppressedByMemory(sqlDigest);
    }

    /** 被限流器拒绝的累计次数。 */
    long getRateLimitedCount() {
        return rateLimiter.getLimitedCount();
    }

    /** 指纹计数表（测试与 S5 指标用）。 */
    PlanFingerprintTable getFingerprintTable() {
        return fingerprintTable;
    }

    /** 配置。 */
    public ExplainConfig getConfig() {
        return config;
    }

    /** 时钟（测试推进假时钟用）。 */
    NanoClock getClock() {
        return clock;
    }

    /**
     * 同步处理队列中<b>当前</b>已存在的全部元素（测试专用：把「等到线程跑完」的 sleep
     * 换成确定性调用）。
     *
     * <p>为什么需要它：采样线程与测试线程并发运行，断言「阈值未到不采样」必须先把
     * 队列排空到某一确定状态。靠 {@code Thread.sleep} 等线程跑完既慢又不稳
     * （CI 上负载抖动会让"500ms 后应该已处理完"变成间歇性失败）。
     * 本方法由测试线程自己执行同一套 {@link #process(PlanRequest)} 逻辑，
     * 结果与采样线程执行完全一致（限流器与采集器都是单线程语义，
     * 测试期间采样线程通常尚未启动，或在断言前已 {@link #close()}）。</p>
     *
     * <p>返回处理的条目数，便于测试断言「确实排空了」。</p>
     *
     * @return 实际处理的请求数
     */
    int drainForTest() {
        if (queue == null) {
            return 0;
        }
        List<PlanRequest> drained = new ArrayList<PlanRequest>(queue.size());
        queue.drainTo(drained);
        for (PlanRequest request : drained) {
            process(request);
        }
        return drained.size();
    }

    // ==================================================================
    // 内部类型（必须置于所有成员之后，满足 InnerTypeLastCheck）
    // ==================================================================

    /**
     * 采样线程工厂：<b>daemon</b>，线程名固定为 {@value #THREAD_NAME}。
     *
     * <p>为什么必须 daemon：设计 §5.5 的 R5 缓解措施。若采样线程不是 daemon，
     * 一个忘了调用 {@code destroy()} 的部署会让 JVM <b>永远退不出去</b> ——
     * 这是「旁路能力拖垮宿主应用」的最严重形态。</p>
     * <p>为什么要固定线程名：S6 的「{@code enabled=false} 时零额外线程」断言、
     * 以及线上 jstack 排障，都依赖这个可辨识的名字。</p>
     */
    private static final class SidecarThreadFactory implements ThreadFactory {

        private final AtomicInteger sequence = new AtomicInteger();

        @Override
        public Thread newThread(Runnable runnable) {
            Thread thread = new Thread(runnable, THREAD_NAME + '-' + sequence.incrementAndGet());
            thread.setDaemon(true);
            // 明确给出普通优先级：继承创建者线程的优先级会把「调用方线程恰好是高优先级」
            // 变成采集线程的隐藏属性，在多租户容器里会放大抢占
            thread.setPriority(Thread.NORM_PRIORITY);
            return thread;
        }
    }

    /**
     * 采样循环的 {@link Runnable} 载体。
     *
     * <p>用命名类而不是 lambda / 匿名类：SpotBugs
     * {@code SIC_INNER_SHOULD_BE_STATIC_ANON} 会指摘匿名内部类应改为命名静态类；
     * 命名后还能在栈里直接看到「这是采样循环」。</p>
     */
    private final class SamplingLoop implements Runnable {

        @Override
        public void run() {
            samplingLoop();
        }
    }
}
