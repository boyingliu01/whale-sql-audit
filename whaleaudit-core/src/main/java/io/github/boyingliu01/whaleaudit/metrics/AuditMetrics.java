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
import java.util.concurrent.atomic.AtomicLong;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;

/**
 * 审计运行时指标（设计 §3.4）。
 *
 * <p>JMX：{@code whale.audit:type=Metrics,ds=<dataSourceId>}（ObjectName 带数据源标识，
 * 避免多数据源注册冲突）；注册失败（如 ObjectName 冲突）降级为仅周期日志，不阻断。
 * 周期汇总日志：单线程 ScheduledExecutor（daemon），5 分钟一次，可关闭。</p>
 *
 * <h3>计数器为什么分成三组值对象</h3>
 * <p>本类原先直接铺着 13 个 {@code AtomicLong} + 2 个 {@code ConcurrentMap}，共 54 个成员。
 * 计数语义因此看不到边界，而边界恰恰是这个类最需要表达的东西 ——
 * 「有违规」（{@link AuditVerdictCounters}）、「解析/缓存表现」
 * （{@link AuditParseCacheCounters}）、「没看到的盲区」（{@link AuditCoverageCounters}）
 * 三者的<b>好坏方向相反</b>，混在一张字段表里极易读反。</p>
 * <p>现在本类只剩「组合 + 生命周期 + JMX 投影」：计数逻辑各归其组，
 * 本类负责把它们拼成一个可注册的 MXBean。并发口径不变 ——
 * 底层仍是 {@link AtomicLong} / {@link ConcurrentHashMap}，读取为最终一致快照
 * （观测口径，无需强一致）。</p>
 */
public class AuditMetrics implements AuditMetricsMXBean {

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(AuditMetrics.class);

    // 注意：本类**只能实现一个 MXBean 接口**。JMX 的 MXBean 约定是「实现多个 MXBean 接口」
    // 直接判定 NotCompliantMBeanException（实测报错原文：「implements more than one MXBean
    // interface」）。因此例外台账健康度以 `AuditExemptionHealthMXBean` 作为
    // `AuditMetricsMXBean` 的**父接口**接入（与 verdict/parseCache/coverage 同一模式），
    // 而不是在这里再 implements 一次。

    /** parse-fail 占比告警阈值（覆盖率塌缩信号，设计 §3.4） */
    static final double PARSE_FAIL_RATE_WARN_THRESHOLD = 0.05;

    /** 周期汇总日志间隔（分钟） */
    public static final long SUMMARY_PERIOD_MINUTES = 5;

    private final String dataSourceId;
    private final ObjectName objectName;

    private final AuditVerdictCounters verdict = new AuditVerdictCounters();
    private final AuditParseCacheCounters parseCache = new AuditParseCacheCounters();
    private final AuditCoverageCounters coverage = new AuditCoverageCounters();

    /** 违规量：键 = ruleId|level（如 WH002|WARN）。跨 ruleId 聚合，故不属三组之一。 */
    private final ConcurrentMap<String, AtomicLong> violationCounts = new ConcurrentHashMap<String, AtomicLong>();

    /** 例外命中量：键 = ruleId。命中例外的违规不计入 violationCounts，只计这里（设计 §3.1）。 */
    private final ConcurrentMap<String, AtomicLong> exemptionHits = new ConcurrentHashMap<String, AtomicLong>();

    /** 例外过期量：键 = ruleId。台账有匹配但 reviewBy 已过期 → 失效回阻断，逐次累加（AC-004-05）。 */
    private final ConcurrentMap<String, AtomicLong> exemptionExpired = new ConcurrentHashMap<String, AtomicLong>();

    private volatile ScheduledExecutorService scheduler;

    /**
     * 例外台账健康度的只读来源（issue #71）。
     *
     * <p>用 {@link LongSupplier} 而不是直接持有 {@code RuleConfigLoader}：metrics 层
     * 不认识 config 层的具体类（架构上 metrics 只依赖 api/cache），而且这里需要的只是
     * 几个「读出来就是当前值」的标量。以供给函数注入，既守住了依赖方向，也让测试
     * 不必造一个真的 loader。为 null 表示未接线（JMX 属性返回 0 / -1，不抛异常）。</p>
     */
    private final java.util.function.LongSupplier exemptionLoadFailures;
    private final java.util.function.LongSupplier exemptionLastSuccessEpochMillis;
    private final java.util.function.LongSupplier exemptionEntryCount;
    private final java.util.function.LongSupplier exemptionExpiredCount;

    /** 台账陈旧阈值（毫秒）：{@code whale.audit.exemptions.staleAlertHours}，默认 7 天（issue #71 FC-02）。 */
    public static final long DEFAULT_STALE_THRESHOLD_HOURS = 168L;
    private static final long MILLIS_PER_HOUR = 3_600_000L;
    private volatile long staleThresholdMillis = DEFAULT_STALE_THRESHOLD_HOURS * MILLIS_PER_HOUR;

    @SuppressFBWarnings(value = "REC_CATCH_EXCEPTION", justification = "构造期初始化兜底：捕获宽异常保证指标对象构造成功（fail-open）")
    public AuditMetrics(String dataSourceId) {
        this(dataSourceId, null, null, null, null);
    }

    /**
     * 接线例外台账健康度来源（issue #71）。
     *
     * <p>参数全部可为 null（未接线时对应 JMX 属性返回 0/-1，不抛异常）——
     * metrics 必须能在「还没有 loader」的早期装配阶段构造出来。</p>
     *
     * @param loadFailures             台账加载累计失败次数
     * @param lastSuccessEpochMillis   当前路径最后一次成功解析时间
     * @param entryCount               当前生效台账条目数
     * @param expiredCount             最近一次过期扫描的过期条目数
     */
    @SuppressFBWarnings(value = "REC_CATCH_EXCEPTION", justification = "构造期初始化兜底：捕获宽异常保证指标对象构造成功（fail-open）")
    public AuditMetrics(String dataSourceId,
                        java.util.function.LongSupplier loadFailures,
                        java.util.function.LongSupplier lastSuccessEpochMillis,
                        java.util.function.LongSupplier entryCount,
                        java.util.function.LongSupplier expiredCount) {
        this.exemptionLoadFailures = loadFailures;
        this.exemptionLastSuccessEpochMillis = lastSuccessEpochMillis;
        this.exemptionEntryCount = entryCount;
        this.exemptionExpiredCount = expiredCount;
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
        verdict.incTotalEvaluations();
    }

    public void incViolation(String ruleId, io.github.boyingliu01.whaleaudit.api.ViolationLevel level) {
        bump(violationCounts, ruleId + "|" + level.name());
    }

    /** 例外命中：按 ruleId 累加（命中例外的违规不走 incViolation）。 */
    public void incExemptionHit(String ruleId) {
        bump(exemptionHits, ruleId);
    }

    /** 例外过期：按 ruleId 累加（失效回阻断，每次匹配都计，即便过期 WARN 已去重）。 */
    public void incExemptionExpired(String ruleId) {
        bump(exemptionExpired, ruleId);
    }

    /** 键计数自增：computeIfAbsent 保证原子建槽，避免「先 get 再 put」的竞态与重复样板。 */
    private static void bump(ConcurrentMap<String, AtomicLong> counters, String key) {
        counters.computeIfAbsent(key, k -> new AtomicLong()).incrementAndGet();
    }

    public void incShadow() {
        verdict.incShadow();
    }

    public void incBlocked() {
        verdict.incBlocked();
    }

    public void incParseFail() {
        parseCache.incParseFail();
    }

    /** RETURNING 剥离恢复计数（issue #12 恢复路径命中，非 fail-open） */
    public void incParseRecovered() {
        parseCache.incParseRecovered();
    }

    /** 回调覆盖审计计数：取不到 SQL 的回调调用（盲区信号） */
    public void incCallbackCoverageGap() {
        coverage.incCallbackCoverageGap();
    }

    public void incNegativeCacheHit() {
        parseCache.incNegativeCacheHit();
    }

    /** 病态 SQL 超限跳过计数（D-07 / issue #50：超阈值不解析，fail-open + 负缓存） */
    public void incOversizeSkip() {
        parseCache.incOversizeSkip();
    }

    public void incCacheHit() {
        parseCache.incCacheHit();
    }

    public void incCacheMiss() {
        parseCache.incCacheMiss();
    }

    public void incCacheEviction() {
        parseCache.incCacheEviction(1L);
    }

    /** 按差值增量计数（filter 层依据 TemplateCache LRU 淘汰计数同步） */
    public void incCacheEviction(long delta) {
        parseCache.incCacheEviction(delta);
    }

    /** 审计器内部异常（fail-open 时同步计数） */
    public void incInternalError() {
        coverage.incInternalError();
    }

    /** dbType 探测不匹配计数（首连校验告警，不阻断） */
    public void incProbeMismatch() {
        coverage.incProbeMismatch();
    }

    /** 未知 AST 节点计数（G4，经 RuleAuditHook 注入） */
    public void onUnknownNode(String nodeType) {
        coverage.onUnknownNode(nodeType == null ? "null" : nodeType);
    }

    // ---------- JMX ----------

    /** 注册到 platform MBeanServer；成功 true；失败（含冲突）false 降级为仅周期日志 */
    @SuppressFBWarnings(value = "CRLF_INJECTION_LOGS", justification = "日志实参为内部状态/配置值/异常消息，非外部不可信输入，无日志注入面")
    public synchronized boolean register() {
        if (objectName == null) {
            return false;
        }
        try {
            MBeanServer server = ManagementFactory.getPlatformMBeanServer();
            if (server.isRegistered(objectName)) {
                warnAlreadyRegistered();
                return false;
            }
            server.registerMBean(this, objectName);
            return true;
        } catch (Exception e) {
            warnRegisterFailed(e);
            return false;
        }
    }

    /** ObjectName 冲突（多为同一 JVM 内二次初始化）：降级为仅周期日志。 */
    private void warnAlreadyRegistered() {
        if (LOG.isWarnEnabled()) {
            LOG.warn("whaleAudit metrics MBean 已注册（ObjectName 冲突），降级为仅周期日志: {}", objectName);
        }
    }

    /** JMX 注册异常（权限 / 实现类不合规等）：降级为仅周期日志，不影响审计主流程。 */
    private void warnRegisterFailed(Exception e) {
        if (LOG.isWarnEnabled()) {
            LOG.warn("whaleAudit metrics JMX 注册失败，降级为仅周期日志: {}", e.toString());
        }
    }

    /** 注销（幂等）；destroy / 初始化失败路径调用 */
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
                LOG.debug("whaleAudit metrics JMX 注销失败（已忽略）: {}", e.toString());
            }
        }
    }

    public ObjectName getObjectName() {
        return objectName;
    }

    // ---------- 周期汇总日志 ----------

    /** 启动周期汇总日志；重复调用无副作用 */
    public synchronized void startSummaryLog() {
        if (scheduler != null) {
            return;
        }
        scheduler = Executors.newSingleThreadScheduledExecutor(
                SummaryLogSupport.daemonThreadFactory("whale-audit-metrics-summary"));
        scheduler.scheduleWithFixedDelay(
                SummaryLogSupport.failOpenPeriodicTask(new Runnable() {
                    @Override
                    public void run() {
                        logSummary();
                    }
                }, "metrics"),
                SummaryLogSupport.periodMinutes(), SummaryLogSupport.periodMinutes(),
                SummaryLogSupport.periodUnit());
    }

    /**
     * 停止周期汇总（幂等）；destroy 阶段调用。
     *
     * <p>本方法就是该 {@link ScheduledExecutorService} 的关闭点（{@code shutdownNow}）；
     * PMD 的 CloseResource 只看「是否在创建处或 try-with-resources 内关闭」，
     * 认不出「成对的生命周期方法」，故在此行标记豁免。</p>
     */
    public synchronized void stopSummaryLog() {
        ScheduledExecutorService s = this.scheduler; // NOPMD CloseResource 关闭点在本方法内（s.shutdownNow），生命周期由 init/destroy 成对管理
        this.scheduler = null;
        if (s != null) {
            s.shutdownNow();
        }
    }

    /** 立即输出一次汇总（周期任务与测试共用） */
    @Override
    @SuppressFBWarnings(value = "CRLF_INJECTION_LOGS", justification = "CRLF_INJECTION_LOGS 日志实参为内部状态/配置值/异常消息，非外部不可信输入，无日志注入面")
    public void logSummary() {
        long total = verdict.totalEvaluations();
        double rate = parseCache.parseFailRate(total);
        if (LOG.isInfoEnabled()) {
            LOG.info("whaleAudit metrics[ds={}] total={}, violations={}, shadow={}, blocked={}, "
                            + "exemptionHits={}, exemptionExpired={}, "
                            + "parseFail={}({}), parseRecovered={}, negCacheHit={}, oversizeSkip={}, "
                            + "cacheHit={}/miss={}, cacheEvict={}, "
                            + "callbackGap={}, internalErr={}, probeMismatch={}, unknownNodes={}",
                    dataSourceId, total, violationCounts, verdict.shadowCount(), verdict.blockedCount(),
                    exemptionHits, exemptionExpired,
                    parseCache.parseFailCount(), String.format(Locale.ROOT, "%.1f%%", rate * 100),
                    parseCache.parseRecoveredCount(),
                    parseCache.negativeCacheHits(), parseCache.oversizeSkipCount(),
                    parseCache.cacheHits(), parseCache.cacheMisses(),
                    parseCache.cacheEvictions(),
                    coverage.callbackCoverageGapCount(), coverage.internalErrorCount(),
                    coverage.probeMismatchCount(), coverage.unknownNodeCountsSnapshot());
        }
        if (rate > PARSE_FAIL_RATE_WARN_THRESHOLD && LOG.isWarnEnabled()) {
            LOG.warn("whaleAudit parse-fail 率 {} 超过 {} 阈值（审计覆盖率塌缩信号，检查方言配置与未支持语法）",
                    String.format(Locale.ROOT, "%.1f%%", rate * 100),
                    String.format(Locale.ROOT, "%.0f%%", PARSE_FAIL_RATE_WARN_THRESHOLD * 100));
        }
    }

    // ---------- 例外台账健康度（issue #71） ----------

    /**
     * 取一个供给值；未接线或供给函数抛异常时返回 fallback。
     *
     * <p>JMX 属性的 getter <b>绝不允许抛异常</b>：一次抛异常会让整个 MBean 属性读取失败，
     * 看板拿到的是「取不到」而不是「异常的大」——后者才是可告警的。故这里统一 fail-soft。</p>
     */
    private long supply(java.util.function.LongSupplier supplier, long fallback) {
        if (supplier == null) {
            return fallback;
        }
        try {
            return supplier.getAsLong();
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    @Override
    public long getExemptionLoadFailureCount() {
        return supply(exemptionLoadFailures, 0L);
    }

    @Override
    public long getLastExemptionSuccessEpochMillis() {
        return supply(exemptionLastSuccessEpochMillis, 0L);
    }

    @Override
    public long getLastExemptionSuccessAgeMillis() {
        long lastSuccess = getLastExemptionSuccessEpochMillis();
        // 0 表示「当前路径从未成功」——此时没有可比较的时间点，返回 -1 而不是
        // 一个巨大的年龄值。混成一个大数会让「刚换路径」被误报成「台账极旧」。
        return lastSuccess == 0L ? -1L : Math.max(0L, System.currentTimeMillis() - lastSuccess);
    }

    @Override
    public int getExemptionEntryCount() {
        return (int) supply(exemptionEntryCount, 0L);
    }

    @Override
    public int getLastExpiredExemptionCount() {
        return (int) supply(exemptionExpiredCount, 0L);
    }

    @Override
    public long getStaleThresholdMillis() {
        return staleThresholdMillis;
    }

    /**
     * 台账健康度粗判（口径见 {@link AuditExemptionHealthMXBean#getExemptionHealth()}）。
     *
     * <p>顺序是判定的关键：<b>先判「从未成功」再判「陈旧」</b>。0 这个值同时意味着
     * 「没有成功记录」与「年龄为负」，若先算年龄会落到无意义的负数分支。</p>
     */
    @Override
    public String getExemptionHealth() {
        long lastSuccess = getLastExemptionSuccessEpochMillis();
        if (lastSuccess == 0L) {
            return "NEVER_LOADED";
        }
        if (getLastExemptionSuccessAgeMillis() > staleThresholdMillis) {
            return "STALE";
        }
        if (getExemptionEntryCount() == 0) {
            return "ALL_FAILING";
        }
        return "OK";
    }

    /** 设置台账陈旧阈值（小时）；非正值忽略并保留默认（issue #71 FC-02）。 */
    public void setStaleThresholdHours(long hours) {
        if (hours > 0L) {
            this.staleThresholdMillis = hours * MILLIS_PER_HOUR;
        }
    }

    // ---------- MXBean 只读视图（全部委派给三组计数器） ----------

    @Override
    public long getTotalEvaluations() {
        return verdict.totalEvaluations();
    }

    @Override
    public Map<String, Long> getViolationCounts() {
        return snapshotOf(violationCounts);
    }

    @Override
    public Map<String, Long> getExemptionHits() {
        return snapshotOf(exemptionHits);
    }

    @Override
    public Map<String, Long> getExemptionExpired() {
        return snapshotOf(exemptionExpired);
    }

    /** 把一组原子计数读成不可变快照（最终一致观测口径，无需强一致）。 */
    private static Map<String, Long> snapshotOf(ConcurrentMap<String, AtomicLong> counters) {
        ConcurrentMap<String, Long> snapshot = new ConcurrentHashMap<String, Long>();
        for (Map.Entry<String, AtomicLong> e : counters.entrySet()) {
            snapshot.put(e.getKey(), e.getValue().get());
        }
        return snapshot;
    }

    @Override
    public long getShadowCount() {
        return verdict.shadowCount();
    }

    @Override
    public long getBlockedCount() {
        return verdict.blockedCount();
    }

    @Override
    public long getParseFailCount() {
        return parseCache.parseFailCount();
    }

    /** RETURNING 剥离恢复次数（issue #12：方言盲区兜底命中，非 fail-open） */
    @Override
    public long getParseRecoveredCount() {
        return parseCache.parseRecoveredCount();
    }

    @Override
    public double getParseFailRate() {
        return parseCache.parseFailRate(verdict.totalEvaluations());
    }

    @Override
    public long getCallbackCoverageGapCount() {
        return coverage.callbackCoverageGapCount();
    }

    @Override
    public long getNegativeCacheHits() {
        return parseCache.negativeCacheHits();
    }

    @Override
    public long getOversizeSkipCount() {
        return parseCache.oversizeSkipCount();
    }

    @Override
    public long getCacheHits() {
        return parseCache.cacheHits();
    }

    @Override
    public long getCacheMisses() {
        return parseCache.cacheMisses();
    }

    @Override
    public long getCacheEvictions() {
        return parseCache.cacheEvictions();
    }

    @Override
    public long getInternalErrorCount() {
        return coverage.internalErrorCount();
    }

    @Override
    public long getProbeMismatchCount() {
        return coverage.probeMismatchCount();
    }

    @Override
    public Map<String, Long> getUnknownNodeCounts() {
        return coverage.unknownNodeCountsSnapshot();
    }

    /** 数据源标识（非 MXBean 属性：getter 无 {@code get} 前缀以外的 JMX 语义，仅内部/测试使用） */
    public String getDataSourceId() {
        return dataSourceId;
    }

    /** 汇总线程工厂：daemon，不阻止 JVM 退出。 */
}
