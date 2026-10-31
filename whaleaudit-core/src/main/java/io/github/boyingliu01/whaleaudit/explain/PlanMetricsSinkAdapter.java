package io.github.boyingliu01.whaleaudit.explain;

/**
 * {@link PlanMetricsSink} 的<b>计数器侧实现</b>：把 19 个 sink 回调逐个转成
 * {@link PlanFunnelCounters} / {@link PlanCacheCounters} / {@link PlanDiagnosticsCounters}
 * / {@link PlanLatencyHistogram} 的累加。
 *
 * <h3>为什么从 {@link PlanMetrics} 拆出来</h3>
 * <p>这 19 个方法在 {@code PlanMetrics} 里是彻底的样板：每个方法体只有一行委托，
 * 却占据类体近 110 行。它们与 MXBean 注册、摘要日志线程、getter 暴露混在一起时，
 * {@code PlanMetrics} 的真实职责（「一个被 JMX 观察的计数聚合体」）完全看不出来 ——
 * 读代码的人会以为它自己实现了一套计数逻辑。</p>
 *
 * <p>抽出来后职责变得正交：本类只负责「回调 → 计数器」的映射，
 * {@code PlanMetrics} 只负责「持有计数器 + JMX 注册 + 摘要日志」。</p>
 *
 * <h3>为什么持有而不是继承</h3>
 * <p>{@code PlanMetrics} 需要同时是 {@link PlanMetricsSink}（给采集侧注入）和
 * {@link PlanMetricsMXBean}（给 JMX 读）。若本类改为「继承」，两个角色会挤进一条
 * 继承链，而 JMX 接口的分组（{@code PlanThroughputMXBean} 等）与 sink 的分组
 * 并非一一对应 —— 那会逼出一堆转发方法，又回到原来的问题。组合是唯一
 * 让「写」与「读」两条通道各自独立演化的形态。</p>
 *
 * <h3>计数语义的两条不变量（写在这里而不是散落在 19 个方法上）</h3>
 * <ol>
 *   <li><b>{@code planFailed(long)} 不碰分类表</b>：它代表「不知道原因的一次失败」，
 *       只加总数。若它顺手往 {@code UNKNOWN} 里加，{@code total == sum(byKind)}
 *       看起来成立，但 {@code UNKNOWN} 会混入两种来源（明确的 UNKNOWN 分类 +
 *       未分类失败），运维无法区分「规则没分类」与「分类器缺失」。</li>
 *   <li><b>{@code planFailed(kind, delta)} 同时加总数与分类</b>：调用方只调一个方法，
 *       避免「分类加了、总数忘了加」的不对称 bug。{@code kind == null} 归入
 *       {@code UNKNOWN} 而不是丢弃 —— 丢弃会让 total 与 byKind 之和不相等。</li>
 * </ol>
 *
 * @see PlanMetrics
 */
final class PlanMetricsSinkAdapter implements PlanMetricsSink {

    private final PlanFunnelCounters funnel;
    private final PlanCacheCounters cache;
    private final PlanDiagnosticsCounters diagnostics;
    private final PlanLatencyHistogram latency;

    /**
     * @param funnel      漏斗计数
     * @param cache       缓存与指纹表计数
     * @param diagnostics 诊断与降级计数
     * @param latency     采集耗时直方图
     */
    PlanMetricsSinkAdapter(PlanFunnelCounters funnel, PlanCacheCounters cache,
                           PlanDiagnosticsCounters diagnostics, PlanLatencyHistogram latency) {
        this.funnel = funnel;
        this.cache = cache;
        this.diagnostics = diagnostics;
        this.latency = latency;
    }

    @Override
    public void planSubmitted(long delta) {
        funnel.addSubmitted(delta);
    }

    @Override
    public void planDropped(long delta) {
        funnel.addDropped(delta);
    }

    @Override
    public void planEligible(long delta) {
        funnel.addEligible(delta);
    }

    @Override
    public void planCacheHit(long delta) {
        cache.addCacheHit(delta);
    }

    @Override
    public void planCacheMiss(long delta) {
        cache.addCacheMiss(delta);
    }

    @Override
    public void planSampled(long delta) {
        funnel.addSampled(delta);
    }

    @Override
    public void planSucceeded(long delta) {
        funnel.addSucceeded(delta);
    }

    /**
     * 未分类失败：<b>只加总数，不碰分类表</b>（见类注释不变量一）。
     *
     * @param delta 增量
     */
    @Override
    public void planFailed(long delta) {
        funnel.addUnclassifiedFailure(delta);
    }

    /**
     * 按分类计失败：<b>同时加总数与分类</b>（见类注释不变量二）。
     *
     * @param kind  失败分类；null 归入 {@code UNKNOWN}
     * @param delta 增量
     */
    @Override
    public void planFailed(PlanCollector.FailureKind kind, long delta) {
        funnel.addFailed(kind == null ? null : kind.name(), delta);
    }

    @Override
    public void planCircuitOpen(long delta) {
        diagnostics.addCircuitOpen(delta);
    }

    @Override
    public void planRateLimited(long delta) {
        diagnostics.addRateLimited(delta);
    }

    @Override
    public void planUnsupportedDialect(long delta) {
        diagnostics.addUnsupportedDialect(delta);
    }

    @Override
    public void planNonSelectSkipped(long delta) {
        diagnostics.addNonSelectSkipped(delta);
    }

    @Override
    public void planMultiStatementSkipped(long delta) {
        diagnostics.addMultiStatementSkipped(delta);
    }

    @Override
    public void planSqlUnavailable(long delta) {
        diagnostics.addSqlUnavailable(delta);
    }

    @Override
    public void planDialectMismatch(long delta) {
        diagnostics.addDialectMismatch(delta);
    }

    @Override
    public void planQueryTimeoutInvalid(long delta) {
        diagnostics.addQueryTimeoutInvalid(delta);
    }

    @Override
    public void planQueryTimeoutGuardrailDisabled(long delta) {
        diagnostics.addQueryTimeoutGuardrailDisabled(delta);
    }

    @Override
    public void planFingerprintTableEvicted(long delta) {
        cache.addFingerprintTableEvicted(delta);
    }

    @Override
    public void planFingerprintCountsDiscarded(long delta) {
        cache.addFingerprintCountsDiscarded(delta);
    }

    /**
     * 记录一次 EXPLAIN 耗时（委托 {@link PlanLatencyHistogram}）。
     *
     * <p>负值按 0 记：{@code nanoTime} 差值理论上不会为负，但若调用方传入了负数，
     * 让它进直方图会污染 P95 的计算（下标越界或挤进第 0 桶都算「数据说谎」）。
     * 观测数据宁可按 0 处理也不要抛异常 —— 指标绝不能反向打断采集。</p>
     *
     * @param millis 耗时毫秒
     */
    @Override
    public void planCollectLatency(long millis) {
        latency.record(millis);
    }

    /**
     * WH006 因计划佐证降级为 INFO 的次数（REQ-E7 指标护栏）。
     *
     * <p>异常升高的含义：降级面失控（WH006 正在被大面积静音）。这条指标是
     * 「降级功能本身是否健康」的唯一观测口 —— 没有它，一次解析器错误的
     * 「全部 EFFECTIVE」会让 WH006 悄悄消失而没人发现。</p>
     *
     * @param delta 增量
     */
    @Override
    public void planDowngraded(long delta) {
        diagnostics.addDowngraded(delta);
    }

    @Override
    public void planRuleViolations(long delta) {
        diagnostics.addRuleViolations(delta);
    }
}
