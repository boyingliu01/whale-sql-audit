package io.github.boyingliu01.whaleaudit.metrics;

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
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;

/**
 * 审计运行时指标（设计 §3.4）。
 *
 * <p>JMX：{@code whale.audit:type=Metrics,ds=<dataSourceId>}（ObjectName 带数据源标识，
 * 避免多数据源注册冲突）；注册失败（如 ObjectName 冲突）降级为仅周期日志，不阻断。
 * 周期汇总日志：单线程 ScheduledExecutor（daemon），5 分钟一次，可关闭。</p>
 *
 * <p>计数器全部 {@link AtomicLong} / {@link ConcurrentHashMap}——回调线程并发读写，
 * 读取为最终一致快照（观测口径，无需强一致）。</p>
 */
public class AuditMetrics implements AuditMetricsMXBean {

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(AuditMetrics.class);

    /** parse-fail 占比告警阈值（覆盖率塌缩信号，设计 §3.4） */
    static final double PARSE_FAIL_RATE_WARN_THRESHOLD = 0.05;

    /** 周期汇总日志间隔（分钟） */
    public static final long SUMMARY_PERIOD_MINUTES = 5;

    private final String dataSourceId;
    private final ObjectName objectName;

    private final AtomicLong totalEvaluations = new AtomicLong();
    private final AtomicLong shadowCount = new AtomicLong();
    private final AtomicLong blockedCount = new AtomicLong();
    private final AtomicLong parseFailCount = new AtomicLong();
    /** RETURNING 剥离恢复次数（issue #12：直接解析失败、剥离顶层 RETURNING 后重试成功） */
    private final AtomicLong parseRecoveredCount = new AtomicLong();
    private final AtomicLong callbackCoverageGapCount = new AtomicLong();
    private final AtomicLong negativeCacheHits = new AtomicLong();
    private final AtomicLong cacheHits = new AtomicLong();
    private final AtomicLong cacheMisses = new AtomicLong();
    private final AtomicLong cacheEvictions = new AtomicLong();
    private final AtomicLong internalErrorCount = new AtomicLong();
    /** dbType 探测不匹配（首连校验发现配置方言与真实库不符） */
    private final AtomicLong probeMismatchCount = new AtomicLong();

    /** 违规量：键 = ruleId|level（如 WH002|WARN） */
    private final ConcurrentMap<String, AtomicLong> violationCounts = new ConcurrentHashMap<String, AtomicLong>();
    /** 未知 AST 节点计数（G4）：键 = 节点简单类名 */
    private final ConcurrentMap<String, AtomicLong> unknownNodeCounts = new ConcurrentHashMap<String, AtomicLong>();

    private volatile ScheduledExecutorService scheduler;

    @SuppressFBWarnings(value = "REC_CATCH_EXCEPTION", justification = "构造期初始化兜底：捕获宽异常保证指标对象构造成功（fail-open）")
    public AuditMetrics(String dataSourceId) {
        this.dataSourceId = dataSourceId == null || dataSourceId.isEmpty() ? "default" : dataSourceId;
        ObjectName name = null;
        try {
            name = new ObjectName("whale.audit:type=Metrics,ds=" + ObjectName.quote(this.dataSourceId));
        } catch (Exception e) {
            // 理论不可达（quote 后必合法）；保底走 null，register 时降级
            name = null;
        }
        this.objectName = name;
    }

    // ---------- 计数入口（filter 层调用） ----------

    public void incTotalEvaluations() {
        totalEvaluations.incrementAndGet();
    }

    public void incViolation(String ruleId, io.github.boyingliu01.whaleaudit.api.ViolationLevel level) {
        String key = ruleId + "|" + level.name();
        AtomicLong c = violationCounts.get(key);
        if (c == null) {
            c = violationCounts.computeIfAbsent(key, k -> new AtomicLong());
        }
        c.incrementAndGet();
    }

    public void incShadow() {
        shadowCount.incrementAndGet();
    }

    public void incBlocked() {
        blockedCount.incrementAndGet();
    }

    public void incParseFail() {
        parseFailCount.incrementAndGet();
    }

    /** RETURNING 剥离恢复计数（issue #12 恢复路径命中，非 fail-open） */
    public void incParseRecovered() {
        parseRecoveredCount.incrementAndGet();
    }

    /** 回调覆盖审计计数：取不到 SQL 的回调调用（盲区信号） */
    public void incCallbackCoverageGap() {
        callbackCoverageGapCount.incrementAndGet();
    }

    public void incNegativeCacheHit() {
        negativeCacheHits.incrementAndGet();
    }

    public void incCacheHit() {
        cacheHits.incrementAndGet();
    }

    public void incCacheMiss() {
        cacheMisses.incrementAndGet();
    }

    public void incCacheEviction() {
        cacheEvictions.incrementAndGet();
    }

    /** 按差值增量计数（filter 层依据 TemplateCache LRU 淘汰计数同步） */
    public void incCacheEviction(long delta) {
        if (delta > 0) {
            cacheEvictions.addAndGet(delta);
        }
    }

    /** 审计器内部异常（fail-open 时同步计数） */
    public void incInternalError() {
        internalErrorCount.incrementAndGet();
    }

    /** dbType 探测不匹配计数（首连校验告警，不阻断） */
    public void incProbeMismatch() {
        probeMismatchCount.incrementAndGet();
    }

    /** 未知 AST 节点计数（G4，经 RuleAuditHook 注入） */
    @SuppressFBWarnings(value = "CRLF_INJECTION_LOGS", justification = "CRLF_INJECTION_LOGS 日志实参为内部状态/配置值/异常消息，非外部不可信输入，无日志注入面")
    public void onUnknownNode(String nodeType) {
        String key = nodeType == null ? "null" : nodeType;
        AtomicLong c = unknownNodeCounts.get(key);
        if (c == null) {
            c = unknownNodeCounts.computeIfAbsent(key, k -> new AtomicLong());
        }
        c.incrementAndGet();
    }

    // ---------- JMX ----------

    /** 注册到 platform MBeanServer；成功 true；失败（含冲突）false 降级为仅周期日志 */
    @SuppressFBWarnings(value = "CRLF_INJECTION_LOGS", justification = "CRLF_INJECTION_LOGS 日志实参为内部状态/配置值/异常消息，非外部不可信输入，无日志注入面")
    public synchronized boolean register() {
        if (objectName == null) {
            LOG.warn("whaleAudit 指标 ObjectName 构建失败，降级为仅周期日志: ds={}", dataSourceId);
            return false;
        }
        try {
            MBeanServer mbs = ManagementFactory.getPlatformMBeanServer();
            if (mbs.isRegistered(objectName)) {
                LOG.warn("whaleAudit 指标 ObjectName 已被占用，降级为仅周期日志: {}", objectName);
                return false;
            }
            mbs.registerMBean(this, objectName);
            return true;
        } catch (Exception e) {
            if (LOG.isWarnEnabled()) {
                LOG.warn("whaleAudit 指标 JMX 注册失败，降级为仅周期日志: {} ({})", objectName, e.getMessage());
            }
            return false;
        }
    }

    /** 注销 MBean；未注册/重复调用安全 */
    @SuppressFBWarnings(value = "CRLF_INJECTION_LOGS", justification = "CRLF_INJECTION_LOGS 日志实参为内部状态/配置值/异常消息，非外部不可信输入，无日志注入面")
    public synchronized void unregister() {
        if (objectName == null) {
            return;
        }
        try {
            MBeanServer mbs = ManagementFactory.getPlatformMBeanServer();
            if (mbs.isRegistered(objectName)) {
                mbs.unregisterMBean(objectName);
            }
        } catch (Exception e) {
            if (LOG.isDebugEnabled()) {
                LOG.debug("whaleAudit 指标 JMX 注销失败: {}", e.getMessage());
            }
        }
    }

    public ObjectName getObjectName() {
        return objectName;
    }

    // ---------- 周期汇总日志 ----------

    /** 启动 5 分钟周期汇总日志（daemon 单线程）；重复调用幂等 */
    @SuppressFBWarnings(value = "CRLF_INJECTION_LOGS", justification = "CRLF_INJECTION_LOGS 日志实参为内部状态/配置值/异常消息，非外部不可信输入，无日志注入面")
    public synchronized void startSummaryLog() {
        if (scheduler != null) {
            return;
        }
        scheduler = Executors.newSingleThreadScheduledExecutor(new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "whale-audit-metrics-" + dataSourceId);
                t.setDaemon(true);
                return t;
            }
        });
        scheduler.scheduleWithFixedDelay(new Runnable() {
            @Override
            @SuppressFBWarnings(value = "CRLF_INJECTION_LOGS",
                    justification = "日志实参为异常消息，非外部不可信输入，无日志注入面")
            public void run() {
                try {
                    logSummary();
                } catch (Throwable t) { // NOPMD AvoidCatchingThrowable 有意的 fail-open 安全网：汇总日志异常不影响调度线程
                    if (LOG.isDebugEnabled()) {
                        LOG.debug("whaleAudit 指标汇总日志异常: {}", t.getMessage());
                    }
                }
            }
        }, SUMMARY_PERIOD_MINUTES, SUMMARY_PERIOD_MINUTES, TimeUnit.MINUTES);
    }

    @SuppressFBWarnings(value = "CRLF_INJECTION_LOGS", justification = "CRLF_INJECTION_LOGS 日志实参为内部状态/配置值/异常消息，非外部不可信输入，无日志注入面")
    public synchronized void stopSummaryLog() {
        ScheduledExecutorService s = this.scheduler; // NOPMD CloseResource 生命周期对象，stopSummaryLog 中统一关闭
        this.scheduler = null;
        if (s != null) {
            s.shutdownNow();
        }
    }

    /** 立即输出一次汇总（周期任务与测试共用） */
    @Override
    @SuppressFBWarnings(value = "CRLF_INJECTION_LOGS", justification = "CRLF_INJECTION_LOGS 日志实参为内部状态/配置值/异常消息，非外部不可信输入，无日志注入面")
    public void logSummary() {
        long total = totalEvaluations.get();
        double rate = total == 0 ? 0.0 : (double) parseFailCount.get() / total;
        if (LOG.isInfoEnabled()) {
            LOG.info("whaleAudit metrics[ds={}] total={}, violations={}, shadow={}, blocked={}, "
                            + "parseFail={}({}), parseRecovered={}, negCacheHit={}, cacheHit={}/miss={}, cacheEvict={}, "
                            + "callbackGap={}, internalErr={}, probeMismatch={}, unknownNodes={}",
                    dataSourceId, total, violationCounts, shadowCount.get(), blockedCount.get(),
                    parseFailCount.get(), String.format(Locale.ROOT, "%.1f%%", rate * 100),
                    parseRecoveredCount.get(),
                    negativeCacheHits.get(), cacheHits.get(), cacheMisses.get(), cacheEvictions.get(),
                    callbackCoverageGapCount.get(), internalErrorCount.get(), probeMismatchCount.get(), unknownNodeCounts);
        }
        if (rate > PARSE_FAIL_RATE_WARN_THRESHOLD) {
            if (LOG.isWarnEnabled()) {
                LOG.warn("whaleAudit parse-fail 率 {} 超过 {} 阈值（审计覆盖率塌缩信号，检查方言配置与未支持语法）",
                        String.format(Locale.ROOT, "%.1f%%", rate * 100),
                        String.format(Locale.ROOT, "%.0f%%", PARSE_FAIL_RATE_WARN_THRESHOLD * 100));
            }
        }
    }

    // ---------- MXBean 只读视图 ----------

    @Override
    public long getTotalEvaluations() {
        return totalEvaluations.get();
    }

    @Override
    public Map<String, Long> getViolationCounts() {
        ConcurrentMap<String, Long> snapshot = new ConcurrentHashMap<String, Long>();
        for (Map.Entry<String, AtomicLong> e : violationCounts.entrySet()) {
            snapshot.put(e.getKey(), e.getValue().get());
        }
        return snapshot;
    }

    @Override
    public long getShadowCount() {
        return shadowCount.get();
    }

    @Override
    public long getBlockedCount() {
        return blockedCount.get();
    }

    @Override
    public long getParseFailCount() {
        return parseFailCount.get();
    }

    /** RETURNING 剥离恢复次数（issue #12：方言盲区兜底命中，非 fail-open） */
    @Override
    public long getParseRecoveredCount() {
        return parseRecoveredCount.get();
    }

    @Override
    public double getParseFailRate() {
        long total = totalEvaluations.get();
        return total == 0 ? 0.0 : (double) parseFailCount.get() / total;
    }

    @Override
    public long getCallbackCoverageGapCount() {
        return callbackCoverageGapCount.get();
    }

    @Override
    public long getNegativeCacheHits() {
        return negativeCacheHits.get();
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
    public long getCacheEvictions() {
        return cacheEvictions.get();
    }

    @Override
    public long getInternalErrorCount() {
        return internalErrorCount.get();
    }

    @Override
    public long getProbeMismatchCount() {
        return probeMismatchCount.get();
    }

    @Override
    public Map<String, Long> getUnknownNodeCounts() {
        ConcurrentMap<String, Long> snapshot = new ConcurrentHashMap<String, Long>();
        for (Map.Entry<String, AtomicLong> e : unknownNodeCounts.entrySet()) {
            snapshot.put(e.getKey(), e.getValue().get());
        }
        return snapshot;
    }

    public String getDataSourceId() {
        return dataSourceId;
    }
}
