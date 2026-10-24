package io.github.boyingliu01.whaleaudit.explain;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.management.MBeanServer;
import javax.management.ObjectName;
import java.lang.management.ManagementFactory;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 计划采集指标（设计 §5.2）：{@link PlanMetricsSink} 的落地实现，同时是 JMX MXBean。
 *
 * <h3>一、为什么离线也要可用（不依赖任何库）</h3>
 * <p>本类只依赖 JDK 的 {@code java.util.concurrent}、{@code javax.management} 与 slf4j，
 * <b>不碰数据库、不碰连接池</b>。指标是「观测采集」的手段，它自己不能成为失败点 ——
 * 若指标注册失败就阻断采集初始化，等于为了观测而牺牲被测对象。</p>
 *
 * <h3>二、JMX 注册失败为什么只降级而不抛</h3>
 * <p>常见失败：ObjectName 已被占用（同一 dataSourceId 部署了两份）、安全管理器拒绝。
 * 这两种情况下采集本身仍然有价值，只是少了 JMX 视图；周期日志仍会输出同样的数字。
 * 因此 {@link #register()} 返回 boolean 而不抛异常，调用方（S6 的 Filter）据此决定
 * 是否打 WARN。</p>
 *
 * <h3>三、为什么延迟用有界直方图而不是存全部样本</h3>
 * <p>EXPLAIN 是高频旁路动作，若把所有耗时都存进 {@code List<Long>}，长期运行必然
 * 变成一个持续增长的泄漏点（而且它是「观测数据」，没有保留全部原值的必要）。
 * 这里用固定 20 个桶的直方图（对数刻度，见 {@link #LATENCY_BUCKET_BOUNDS}）近似 P95：
 * 内存恒定、无锁、误差界为「一个桶宽」，对「EXPLAIN 是否拖慢业务」这个判断完全够用。</p>
 */
public class PlanMetrics implements PlanMetricsSink, PlanMetricsMXBean {

    private static final Logger LOG = LoggerFactory.getLogger(PlanMetrics.class);

    /** 周期汇总日志间隔（分钟），与 {@code AuditMetrics} 保持一致。 */
    public static final long SUMMARY_PERIOD_MINUTES = 5;

    /**
     * 延迟直方图上界（毫秒，升序）。
     *
     * <p>刻度选择依据 spike 实测：EXPLAIN 热路径 0.33–0.85 ms，冷启动首次可能到几十毫秒。
     * 因此 1ms 以下切得细（能看出是否有异常），1ms 以上逐步放宽（只关心数量级）。
     * 超过最后一档（1s）的一律计入溢出桶 —— 那已经是「业务可感知」的级别，
     * 具体秒数没有进一步区分价值。</p>
     */
    private static final long[] LATENCY_BUCKET_BOUNDS = {
            1L, 2L, 3L, 5L, 8L, 13L, 21L, 34L, 55L, 89L,
            144L, 233L, 377L, 610L, 987L, 1597L, 2584L, 4181L, 6765L, 1000L * 10
    };

    private final String dataSourceId;
    private final boolean enabled;
    private final ObjectName objectName;

    private final AtomicLong submitted = new AtomicLong();
    private final AtomicLong dropped = new AtomicLong();
    private final AtomicLong eligible = new AtomicLong();
    private final AtomicLong sampled = new AtomicLong();
    private final AtomicLong succeeded = new AtomicLong();
    private final AtomicLong failed = new AtomicLong();
    private final AtomicLong cacheHits = new AtomicLong();
    private final AtomicLong cacheMisses = new AtomicLong();
    private final AtomicLong circuitOpen = new AtomicLong();
    private final AtomicLong rateLimited = new AtomicLong();
    private final AtomicLong unsupportedDialect = new AtomicLong();
    private final AtomicLong nonSelectSkipped = new AtomicLong();
    private final AtomicLong sqlUnavailable = new AtomicLong();
    private final AtomicLong fingerprintTableEvicted = new AtomicLong();
    private final AtomicLong fingerprintCountsDiscarded = new AtomicLong();
    /** WH006 降级为 INFO 的次数（REQ-E7）。 */
    private final AtomicLong downgraded = new AtomicLong();

    /** 按失败分类计数：键 = {@code FailureKind} 名字。 */
    private final ConcurrentMap<String, AtomicLong> failedByKind = new ConcurrentHashMap<String, AtomicLong>();

    /** 延迟直方图：下标 = 桶位（{@link #LATENCY_BUCKET_BOUNDS} 外的归入溢出桶）。 */
    private final AtomicLong[] latencyBuckets = newLatencyBuckets();

    private final AtomicLong latencyCount = new AtomicLong();
    private final AtomicLong latencySumMillis = new AtomicLong();
    private final AtomicLong lastLatencyMillis = new AtomicLong();

    private volatile ScheduledExecutorService scheduler;

    /**
     * 构造指标。
     *
     * @param dataSourceId 数据源标识（用于 ObjectName 与日志区分多数据源；空则回落 {@code default}）
     */
    public PlanMetrics(String dataSourceId) {
        this(dataSourceId, true);
    }

    /**
     * 构造指标。
     *
     * @param dataSourceId 数据源标识
     * @param enabled      采集是否启用（关闭态时 JMX 属性恒 0，便于运维区分「没开」与「开了但没采到」）
     */
    public PlanMetrics(String dataSourceId, boolean enabled) {
        this.dataSourceId = dataSourceId == null || dataSourceId.isEmpty() ? "default" : dataSourceId;
        this.enabled = enabled;
        this.objectName = buildObjectName(this.dataSourceId);
    }

    /**
     * 构造 ObjectName：{@code whale.audit:type=PlanMetrics,ds=<dataSourceId>}。
     *
     * <p>{@code type} 用 {@code PlanMetrics} 而不是复用 {@code Metrics}：两者是不同的 MBean，
     * 复用类型会让 ObjectName 冲突（后者被淘汰），运维也就无法同时看审计指标与采集指标。
     * 命名空间仍用 {@code whale.audit} 便于按前缀一次性枚举。</p>
     */
    private static ObjectName buildObjectName(String dataSourceId) {
        try {
            return new ObjectName("whale.audit:type=PlanMetrics,ds=" + ObjectName.quote(dataSourceId));
        } catch (Exception e) {
            // 理论不可达（quote 后必合法）；保底走 null，register() 时降级为仅周期日志
            return null;
        }
    }

    private static AtomicLong[] newLatencyBuckets() {
        AtomicLong[] buckets = new AtomicLong[LATENCY_BUCKET_BOUNDS.length + 1];
        for (int i = 0; i < buckets.length; i++) {
            buckets[i] = new AtomicLong();
        }
        return buckets;
    }

    // ------------------------------------------------------------------
    // PlanMetricsSink：计数入口（采集线程调用，必须无阻塞）
    // ------------------------------------------------------------------

    @Override
    public void planSubmitted(long delta) {
        submitted.addAndGet(delta);
    }

    @Override
    public void planDropped(long delta) {
        dropped.addAndGet(delta);
    }

    @Override
    public void planEligible(long delta) {
        eligible.addAndGet(delta);
    }

    @Override
    public void planCacheHit(long delta) {
        cacheHits.addAndGet(delta);
    }

    @Override
    public void planCacheMiss(long delta) {
        cacheMisses.addAndGet(delta);
    }

    @Override
    public void planSampled(long delta) {
        sampled.addAndGet(delta);
    }

    @Override
    public void planSucceeded(long delta) {
        succeeded.addAndGet(delta);
    }

    @Override
    public void planFailed(long delta) {
        failed.addAndGet(delta);
    }

    /**
     * 按分类计失败。
     *
     * <p>同时累加总失败数：调用方只需调这一个方法，避免「分类计数了但总数忘了加」
     * 这类不对称 bug（那会让 total != sum(byKind)，运维排查时非常困惑）。
     * null 归为 {@code UNKNOWN} 而不是丢弃 —— 丢弃会让 total 与 byKind 之和不等。</p>
     */
    @Override
    public void planFailed(PlanCollector.FailureKind kind, long delta) {
        failed.addAndGet(delta);
        String key = kind == null ? "UNKNOWN" : kind.name();
        counterFor(failedByKind, key).addAndGet(delta);
    }

    @Override
    public void planCircuitOpen(long delta) {
        circuitOpen.addAndGet(delta);
    }

    @Override
    public void planRateLimited(long delta) {
        rateLimited.addAndGet(delta);
    }

    @Override
    public void planUnsupportedDialect(long delta) {
        unsupportedDialect.addAndGet(delta);
    }

    @Override
    public void planNonSelectSkipped(long delta) {
        nonSelectSkipped.addAndGet(delta);
    }

    @Override
    public void planSqlUnavailable(long delta) {
        sqlUnavailable.addAndGet(delta);
    }

    @Override
    public void planFingerprintTableEvicted(long delta) {
        fingerprintTableEvicted.addAndGet(delta);
    }

    @Override
    public void planFingerprintCountsDiscarded(long delta) {
        fingerprintCountsDiscarded.addAndGet(delta);
    }

    /**
     * 记录一次 EXPLAIN 耗时。
     *
     * <p>负值按 0 记：{@code nanoTime} 差值理论上不会为负，但若调用方传入了负数，
     * 让它进直方图会污染 P95 的计算（下标越界或挤进第 0 桶都算「数据说谎」）。
     * 观测数据宁可按 0 处理也不要抛异常 —— 指标绝不能反向打断采集。</p>
     */
    @Override
    public void planCollectLatency(long millis) {
        long value = Math.max(millis, 0L);
        latencyCount.incrementAndGet();
        latencySumMillis.addAndGet(value);
        lastLatencyMillis.set(value);
        latencyBuckets[bucketOf(value)].incrementAndGet();
    }

    /**
     * WH006 因计划佐证降级为 INFO 的次数（REQ-E7 指标护栏）。
     *
     * <p>异常升高的含义：降级面失控（WH006 正在被大面积静音）。这条指标是
     * 「降级功能本身是否健康」的唯一观测口 —— 没有它，一次解析器错误的
     * 「全部 EFFECTIVE」会让 WH006 悄悄消失而没人发现。</p>
     */
    @Override
    public void planDowngraded(long delta) {
        downgraded.addAndGet(delta);
    }

    /** 取某个计数器（不存在则 CAS 创建）。 */
    private static AtomicLong counterFor(ConcurrentMap<String, AtomicLong> map, String key) {        AtomicLong counter = map.get(key);
        if (counter != null) {
            return counter;
        }
        AtomicLong created = map.putIfAbsent(key, new AtomicLong());
        return created == null ? map.get(key) : created;
    }

    /** 定位耗时所属桶位：第一个「值 <= 上界」的桶，超出全部上界则归入溢出桶。 */
    private static int bucketOf(long millis) {
        for (int i = 0; i < LATENCY_BUCKET_BOUNDS.length; i++) {
            if (millis <= LATENCY_BUCKET_BOUNDS[i]) {
                return i;
            }
        }
        return LATENCY_BUCKET_BOUNDS.length;
    }

    // ------------------------------------------------------------------
    // JMX 生命周期
    // ------------------------------------------------------------------

    /**
     * 注册到 platform MBeanServer。
     *
     * @return true=注册成功；false=降级为仅周期日志（ObjectName 不可用/被占用/安全策略拒绝）
     */
    @SuppressFBWarnings(value = "REC_CATCH_EXCEPTION",
            justification = "注册失败必须降级而非传播：指标是观测手段，不能成为采集初始化的失败点")
    public synchronized boolean register() {
        if (objectName == null) {
            LOG.warn("whaleAudit 采集指标 ObjectName 构建失败，降级为仅周期日志: ds={}", dataSourceId);
            return false;
        }
        try {
            MBeanServer server = ManagementFactory.getPlatformMBeanServer();
            if (server.isRegistered(objectName)) {
                // 同 ds 被部署了两份：后注册的那份降级，不抢别人的视图
                LOG.warn("whaleAudit 采集指标 ObjectName 已被占用，降级为仅周期日志: {}", objectName);
                return false;
            }
            server.registerMBean(this, objectName);
            return true;
        } catch (Exception e) {
            if (LOG.isWarnEnabled()) {
                LOG.warn("whaleAudit 采集指标 JMX 注册失败，降级为仅周期日志: {} ({})", objectName, e.getMessage());
            }
            return false;
        }
    }

    /** 注销 MBean；未注册 / 重复调用安全。 */
    @SuppressFBWarnings(value = "REC_CATCH_EXCEPTION",
            justification = "注销失败只能忽略：destroy 路径不应因指标而抛异常")
    public synchronized void unregister() {
        if (objectName == null) {
            return;
        }
        try {
            MBeanServer server = ManagementFactory.getPlatformMBeanServer();
            if (server.isRegistered(objectName)) {
                server.unregisterMBean(objectName);
            }
        } catch (Exception e) {
            if (LOG.isDebugEnabled()) {
                LOG.debug("whaleAudit 采集指标 JMX 注销失败: {}", e.getMessage());
            }
        }
    }

    /** 是否已注册成功（供 S6 与测试判断当前是否只有周期日志）。 */
    public boolean isRegistered() {
        if (objectName == null) {
            return false;
        }
        try {
            return ManagementFactory.getPlatformMBeanServer().isRegistered(objectName);
        } catch (Exception e) {
            return false;
        }
    }

    public ObjectName getObjectName() {
        return objectName;
    }

    // ------------------------------------------------------------------
    // 周期汇总日志
    // ------------------------------------------------------------------

    /** 启动周期汇总日志（daemon 单线程）；重复调用幂等。 */
    public synchronized void startSummaryLog() {
        if (scheduler != null) {
            return;
        }
        scheduler = Executors.newSingleThreadScheduledExecutor(new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread thread = new Thread(r, "whale-audit-plan-metrics-" + dataSourceId);
                // daemon：指标线程绝不阻止 JVM 退出（与 AuditMetrics 一致）
                thread.setDaemon(true);
                return thread;
            }
        });
        scheduler.scheduleWithFixedDelay(new Runnable() {
            @Override
            public void run() {
                // fail-open 安全网：汇总日志里任何异常都不得让调度线程静默死亡
                try {
                    logSummary();
                } catch (Throwable t) { // NOPMD AvoidCatchingThrowable 有意的 fail-open 安全网：汇总日志异常不影响调度线程
                    if (LOG.isDebugEnabled()) {
                        LOG.debug("whaleAudit 采集指标汇总日志异常: {}", t.getMessage());
                    }
                }
            }
        }, SUMMARY_PERIOD_MINUTES, SUMMARY_PERIOD_MINUTES, TimeUnit.MINUTES);
    }

    /** 停止周期汇总日志；未启动/重复调用安全。 */
    public synchronized void stopSummaryLog() {
        ScheduledExecutorService pool = this.scheduler; // NOPMD CloseResource 生命周期对象，stopSummaryLog 中统一关闭
        this.scheduler = null;
        if (pool != null) {
            pool.shutdownNow();
        }
    }

    /**
     * 立即输出一次汇总（周期任务与测试共用）。
     *
     * <p>日志只输出<b>数字与比例</b>，不输出任何 SQL 文本 —— 采集层的日志会被大量
     * 收集到日志平台，SQL 里可能有业务敏感值（SF-5 / NFR-9）。</p>
     */
    public void logSummary() {
        long sampledCount = sampled.get();
        if (LOG.isInfoEnabled()) {
            LOG.info("whaleAudit planMetrics[ds={}] enabled={}, submitted={}, dropped={}, eligible={}, sampled={}, "
                            + "ok={}, fail={}{}, cacheHit={}/miss={}, circuitOpen={}, rateLimited={}, "
                            + "unsupportedDialect={}, nonSelect={}, sqlUnavailable={}, fpEvicted={}, fpDiscarded={}, "
                            + "latency(n={}, last={}ms, avg={}ms, p95={}ms)",
                    dataSourceId, enabled, submitted.get(), dropped.get(), eligible.get(), sampledCount,
                    succeeded.get(), failed.get(), failedByKind, cacheHits.get(), cacheMisses.get(),
                    circuitOpen.get(), rateLimited.get(), unsupportedDialect.get(), nonSelectSkipped.get(),
                    sqlUnavailable.get(), fingerprintTableEvicted.get(), fingerprintCountsDiscarded.get(),
                    latencyCount.get(), lastLatencyMillis.get(),
                    String.format(Locale.ROOT, "%.2f", getAverageCollectLatencyMillis()),
                    getP95CollectLatencyMillis());
        }
        logDroppedWarning();
    }

    /** 丢弃率过高是「旁路跟不上」的唯一直接信号，单独告警一次。 */
    private void logDroppedWarning() {
        long submittedCount = submitted.get();
        long droppedCount = dropped.get();
        if (submittedCount <= 0L) {
            return;
        }
        double rate = (double) droppedCount / submittedCount;
        if (rate <= 0.1) {
            return;
        }
        if (LOG.isWarnEnabled()) {
            LOG.warn("whaleAudit 采集队列丢弃率 {} 偏高（submitted={}, dropped={}），建议调大队列或降低采样频率",
                    String.format(Locale.ROOT, "%.1f%%", rate * 100), submittedCount, droppedCount);
        }
    }

    // ------------------------------------------------------------------
    // PlanMetricsMXBean：只读视图
    // ------------------------------------------------------------------

    @Override
    public boolean isEnabled() {
        return enabled;
    }

    @Override
    public long getSubmitted() {
        return submitted.get();
    }

    @Override
    public long getDropped() {
        return dropped.get();
    }

    @Override
    public long getEligible() {
        return eligible.get();
    }

    @Override
    public long getSampled() {
        return sampled.get();
    }

    @Override
    public long getSucceeded() {
        return succeeded.get();
    }

    @Override
    public long getFailed() {
        return failed.get();
    }

    @Override
    public Map<String, Long> getFailedByKind() {
        ConcurrentMap<String, Long> snapshot = new ConcurrentHashMap<String, Long>();
        for (Map.Entry<String, AtomicLong> entry : failedByKind.entrySet()) {
            snapshot.put(entry.getKey(), entry.getValue().get());
        }
        return snapshot;
    }

    @Override
    public long getCacheHits() {
        return cacheHits.get();
    }

    @Override
    public long getCacheMisses() {
        return cacheMisses.get();
    }

    @Override
    public long getCircuitOpen() {
        return circuitOpen.get();
    }

    @Override
    public long getRateLimited() {
        return rateLimited.get();
    }

    @Override
    public long getUnsupportedDialect() {
        return unsupportedDialect.get();
    }

    @Override
    public long getNonSelectSkipped() {
        return nonSelectSkipped.get();
    }

    @Override
    public long getSqlUnavailable() {
        return sqlUnavailable.get();
    }

    @Override
    public long getFingerprintTableEvicted() {
        return fingerprintTableEvicted.get();
    }

    @Override
    public long getFingerprintCountsDiscarded() {
        return fingerprintCountsDiscarded.get();
    }

    @Override
    public long getDowngraded() {
        return downgraded.get();
    }

    @Override
    public long getCollectLatencyCount() {
        return latencyCount.get();
    }

    @Override
    public long getLastCollectLatencyMillis() {
        return lastLatencyMillis.get();
    }

    @Override
    public double getAverageCollectLatencyMillis() {
        long count = latencyCount.get();
        return count == 0L ? 0.0 : (double) latencySumMillis.get() / count;
    }

    /**
     * P95 近似值：从低桶累加到覆盖 95% 样本的第一个桶，返回该桶上界。
     *
     * <p>返回值是「桶上界」而非桶内均值：对「有没有长尾」这个判断而言，上界更保守
     * （不会低估）。溢出桶返回最后一档上界 —— 已知会被低估，但那一档已是 10s 量级，
     * 具体多少秒不影响处置决策，且真实数值可由 {@code last} 与 {@code avg} 侧面观察。</p>
     */
    @Override
    public long getP95CollectLatencyMillis() {
        long total = latencyCount.get();
        if (total == 0L) {
            return 0L;
        }
        long target = (long) Math.ceil(total * 0.95d);
        long cumulative = 0L;
        for (int i = 0; i < latencyBuckets.length; i++) {
            cumulative += latencyBuckets[i].get();
            if (cumulative >= target) {
                return i < LATENCY_BUCKET_BOUNDS.length
                        ? LATENCY_BUCKET_BOUNDS[i] : LATENCY_BUCKET_BOUNDS[LATENCY_BUCKET_BOUNDS.length - 1];
            }
        }
        return LATENCY_BUCKET_BOUNDS[LATENCY_BUCKET_BOUNDS.length - 1];
    }

    public String getDataSourceId() {
        return dataSourceId;
    }
}
