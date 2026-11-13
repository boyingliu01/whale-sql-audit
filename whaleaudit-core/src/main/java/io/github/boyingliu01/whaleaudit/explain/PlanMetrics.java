package io.github.boyingliu01.whaleaudit.explain;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import io.github.boyingliu01.whaleaudit.metrics.SummaryLogSupport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.management.MBeanServer;
import javax.management.ObjectName;
import java.lang.management.ManagementFactory;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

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
 * 这里用固定 20 个桶的直方图（对数刻度，见 {@link PlanLatencyHistogram}）近似 P95：
 * 内存恒定、无锁、误差界为「一个桶宽」，对「EXPLAIN 是否拖慢业务」这个判断完全够用。桶的
 * 定义与 P95 的插值规则整体在 {@link PlanLatencyHistogram} 中，本类只暴露 MXBean 属性。</p>
 * <h3>四、为什么这个类的方法数看起来很多（54 个真实方法）</h3>
 * <p>其中 39 个是<b>接口契约面</b>，不是自选逻辑：{@link PlanMetricsSink} 声明 19 个回调
 * （采集侧注入这一个对象就必须实现），{@link PlanMetricsMXBean} 及其父接口声明 20 个只读属性
 * （JMX 属性名就是方法名，无法合并）。这 39 个方法体全是单行委托，真正的决策逻辑
 * 已经下沉到 {@link PlanFunnelCounters} / {@link PlanCacheCounters} /
 * {@link PlanDiagnosticsCounters} / {@link PlanLatencyHistogram} /
 * {@link PlanMetricsSinkAdapter}。剩余 15 个是本类自己的职责（构造、JMX 注册/注销、
 * 周期摘要日志线程、开关）。</p>
 * <p>换句话说：这里的「方法多」是<b>两个外部契约在一个实现上叠加</b>的结果，
 * 不是职责发散。把它按接口再拆成两个类并不能减少总方法数，只会让调用方需要
 * 同时持两个对象（而 JMX 侧要求它们共享同一份计数器）。</p>
 */
public class PlanMetrics implements PlanMetricsSink, PlanMetricsMXBean {
    /** 比率展示的 epsilon：低于 0.1 视为 0，避免汇总日志里出现 0.03% 这类噪声精度。 */
    private static final double SUMMARY_RATE_EPSILON = 0.1d;

    private static final Logger LOG = LoggerFactory.getLogger(PlanMetrics.class);

    /** 周期汇总日志间隔（分钟），与 {@code AuditMetrics} 保持一致。 */
    public static final long SUMMARY_PERIOD_MINUTES = 5;

    private final String dataSourceId;
    private final boolean enabled;
    private final ObjectName objectName;

    /** 全部标量计数与失败分类（并发语义集中于此）。 */
    private final PlanFunnelCounters funnel = new PlanFunnelCounters();
    private final PlanCacheCounters cache = new PlanCacheCounters();
    private final PlanDiagnosticsCounters diagnostics = new PlanDiagnosticsCounters();

    /** 采集耗时分布（有界直方图，P95 的近似的唯一实现处）。 */
    private final PlanLatencyHistogram latency = new PlanLatencyHistogram();
    /** 19 个 sink 回调 → 计数器的映射（样板委托集中于此）。 */
    private final PlanMetricsSinkAdapter sink =
            new PlanMetricsSinkAdapter(funnel, cache, diagnostics, latency);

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
     * @param enabled      采集是否启用（仅作配置意图的只读快照，供 {@link #isEnabled()}
     *                     与摘要日志标注；<b>不</b>拦截 sink 计数 —— 关闭态下采集链路本身
     *                     不产生调用，计数自然为 0，热路径无需再加一个分支）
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

    // ------------------------------------------------------------------
    // PlanMetricsSink：计数入口（采集线程调用，必须无阻塞）
    //
    // 19 个回调的实现全部委托给 sink 字段：本类之所以仍然亲自实现 PlanMetricsSink，
    // 是因为它必须能直接注入给采集侧（PlanCollectorFactory 传的是 PlanMetrics 实例）。
    // 把方法体让给 PlanMetricsSinkAdapter 之后，这里的每个方法都只剩一行转发，
    // 「回调 → 计数器」的映射规则（尤其 planFailed 两条不变量的差异）只在适配器里定义一次。
    // ------------------------------------------------------------------

    @Override
    public void planSubmitted(long delta) {
        sink.planSubmitted(delta);
    }

    @Override
    public void planDropped(long delta) {
        sink.planDropped(delta);
    }

    @Override
    public void planEligible(long delta) {
        sink.planEligible(delta);
    }

    @Override
    public void planCacheHit(long delta) {
        sink.planCacheHit(delta);
    }

    @Override
    public void planCacheMiss(long delta) {
        sink.planCacheMiss(delta);
    }

    @Override
    public void planSampled(long delta) {
        sink.planSampled(delta);
    }

    @Override
    public void planSucceeded(long delta) {
        sink.planSucceeded(delta);
    }

    @Override
    public void planFailed(long delta) {
        sink.planFailed(delta);
    }

    @Override
    public void planFailed(PlanCollector.FailureKind kind, long delta) {
        sink.planFailed(kind, delta);
    }

    @Override
    public void planCircuitOpen(long delta) {
        sink.planCircuitOpen(delta);
    }

    @Override
    public void planRateLimited(long delta) {
        sink.planRateLimited(delta);
    }

    @Override
    public void planUnsupportedDialect(long delta) {
        sink.planUnsupportedDialect(delta);
    }

    @Override
    public void planNonSelectSkipped(long delta) {
        sink.planNonSelectSkipped(delta);
    }

    @Override
    public void planMultiStatementSkipped(long delta) {
        sink.planMultiStatementSkipped(delta);
    }

    @Override
    public void planSqlUnavailable(long delta) {
        sink.planSqlUnavailable(delta);
    }

    @Override
    public void planDialectMismatch(long delta) {
        sink.planDialectMismatch(delta);
    }

    @Override
    public void planQueryTimeoutInvalid(long delta) {
        sink.planQueryTimeoutInvalid(delta);
    }

    @Override
    public void planQueryTimeoutGuardrailDisabled(long delta) {
        sink.planQueryTimeoutGuardrailDisabled(delta);
    }

    @Override
    public void planFingerprintTableEvicted(long delta) {
        sink.planFingerprintTableEvicted(delta);
    }

    @Override
    public void planFingerprintCountsDiscarded(long delta) {
        sink.planFingerprintCountsDiscarded(delta);
    }

    @Override
    public void planCollectLatency(long millis) {
        sink.planCollectLatency(millis);
    }

    @Override
    public void planDowngraded(long delta) {
        sink.planDowngraded(delta);
    }

    @Override
    public void planRuleViolations(long delta) {
        sink.planRuleViolations(delta);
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
        scheduler = Executors.newSingleThreadScheduledExecutor(
                SummaryLogSupport.daemonThreadFactory("whale-audit-plan-metrics-" + dataSourceId));
        scheduler.scheduleWithFixedDelay(
                SummaryLogSupport.failOpenPeriodicTask(new Runnable() {
                    @Override
                    public void run() {
                        logSummary();
                    }
                }, "采集指标"),
                SummaryLogSupport.periodMinutes(), SummaryLogSupport.periodMinutes(),
                SummaryLogSupport.periodUnit());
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
        long sampledCount = funnel.sampled();
        if (LOG.isInfoEnabled()) {
            LOG.info("whaleAudit planMetrics[ds={}] enabled={}, submitted={}, dropped={}, eligible={}, sampled={}, "
                            + "ok={}, fail={}{}, cacheHit={}/miss={}, circuitOpen={}, rateLimited={}, "
                            + "unsupportedDialect={}, dialectMismatch={}, nonSelect={}, multiStatement={}, "
                            + "sqlUnavailable={}, queryTimeoutInvalid={}, timeoutGuardrailDisabled={}, "
                            + "fpEvicted={}, fpDiscarded={}, "
                            + "latency(n={}, last={}ms, avg={}ms, p95={}ms)",
                    dataSourceId, enabled, funnel.submitted(), funnel.dropped(), funnel.eligible(), sampledCount,
                    funnel.succeeded(), funnel.failed(), funnel.failedByKindSnapshot(), cache.cacheHits(), cache.cacheMisses(),
                    diagnostics.circuitOpen(), diagnostics.rateLimited(), diagnostics.unsupportedDialect(),
                    diagnostics.dialectMismatch(), diagnostics.nonSelectSkipped(), diagnostics.multiStatementSkipped(),
                    diagnostics.sqlUnavailable(), diagnostics.queryTimeoutInvalid(),
                    diagnostics.queryTimeoutGuardrailDisabled(),
                    cache.fingerprintTableEvicted(), cache.fingerprintCountsDiscarded(),
                    latency.count(), latency.lastMillis(),
                    String.format(Locale.ROOT, "%.2f", getAverageCollectLatencyMillis()),
                    getP95CollectLatencyMillis());
        }
        logDroppedWarning();
    }

    /** 丢弃率过高是「旁路跟不上」的唯一直接信号，单独告警一次。 */
    private void logDroppedWarning() {
        long submittedCount = funnel.submitted();
        long droppedCount = funnel.dropped();
        if (submittedCount <= 0L) {
            return;
        }
        double rate = (double) droppedCount / submittedCount;
        if (rate <= SUMMARY_RATE_EPSILON) {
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
        return funnel.submitted();
    }

    @Override
    public long getDropped() {
        return funnel.dropped();
    }

    @Override
    public long getEligible() {
        return funnel.eligible();
    }

    @Override
    public long getSampled() {
        return funnel.sampled();
    }

    @Override
    public long getSucceeded() {
        return funnel.succeeded();
    }

    @Override
    public long getFailed() {
        return funnel.failed();
    }

    @Override
    public Map<String, Long> getFailedByKind() {
        return funnel.failedByKindSnapshot();
    }

    @Override
    public long getCacheHits() {
        return cache.cacheHits();
    }

    @Override
    public long getCacheMisses() {
        return cache.cacheMisses();
    }

    @Override
    public long getCircuitOpen() {
        return diagnostics.circuitOpen();
    }

    @Override
    public long getRateLimited() {
        return diagnostics.rateLimited();
    }

    @Override
    public long getUnsupportedDialect() {
        return diagnostics.unsupportedDialect();
    }

    @Override
    public long getNonSelectSkipped() {
        return diagnostics.nonSelectSkipped();
    }

    @Override
    public long getMultiStatementSkipped() {
        return diagnostics.multiStatementSkipped();
    }

    @Override
    public long getSqlUnavailable() {
        return diagnostics.sqlUnavailable();
    }

    @Override
    public long getDialectMismatch() {
        return diagnostics.dialectMismatch();
    }

    @Override
    public long getQueryTimeoutInvalid() {
        return diagnostics.queryTimeoutInvalid();
    }

    @Override
    public long getQueryTimeoutGuardrailDisabled() {
        return diagnostics.queryTimeoutGuardrailDisabled();
    }

    @Override
    public long getFingerprintTableEvicted() {
        return cache.fingerprintTableEvicted();
    }

    @Override
    public long getFingerprintCountsDiscarded() {
        return cache.fingerprintCountsDiscarded();
    }

    @Override
    public long getDowngraded() {
        return diagnostics.downgraded();
    }

    @Override
    public long getRuleViolations() {
        return diagnostics.ruleViolations();
    }

    @Override
    public long getCollectLatencyCount() {
        return latency.count();
    }

    @Override
    public long getLastCollectLatencyMillis() {
        return latency.lastMillis();
    }

    @Override
    public double getAverageCollectLatencyMillis() {
        return latency.averageMillis();
    }

    /**
     * P95 近似值：从低桶累加到覆盖 95% 样本的第一个桶，返回该桶上界。
     *
     * <p>实现与「为什么返回桶上界」的完整理由都在 {@link PlanLatencyHistogram#p95Millis()}：
     * 分位数口径随刻度走，二者必须同一处维护。</p>
     */
    @Override
    public long getP95CollectLatencyMillis() {
        return latency.p95Millis();
    }

    public String getDataSourceId() {
        return dataSourceId;
    }
}