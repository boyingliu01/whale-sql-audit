package io.github.boyingliu01.whaleaudit.explain;

/**
 * 计划采集的<b>指标上报钩子</b>（S4 定契约，S5 接 JMX / 周期日志）。
 *
 * <h3>一、为什么 S4 就要把钩子定下来</h3>
 * <p>S5 的交付物是 {@code PlanMetrics}（JMX + 周期日志）。若 S4 把计数散落在
 * {@code PlanCollector} / {@code ExplainSidecar} 的私有 {@code LongAdder} 上，
 * S5 就只能回头改 S4 的每一处调用点 —— 那是「为了可观测性去动采集语义」，
 * 最容易在改动中弄错 fail-open 边界。把<b>全部计数出口</b>收敛到一个接口后，
 * S5 只需提供一个 {@code PlanMetricsSink} 实现并注入，<b>S4 代码零改动</b>。</p>
 *
 * <h3>二、为什么接口方法全是 {@code long} 入参（含定值 1）</h3>
 * <p>三个理由：</p>
 * <ol>
 *   <li><b>批量计数</b>：指纹表淘汰会一次性清掉上千条计数，回收的「失守观测数」必须能
 *       按批量上报，否则 S5 的 {@code planFingerprintTableEvicted} 只能数「事件」不能数「规模」；</li>
 *   <li><b>契约稳定</b>：若今天是 {@code void planSampled()}、明天为了批量改成
 *       {@code planSampled(long)}，所有实现与调用点都要改；一开始就带 {@code long} 则永不破。</li>
 *   <li><b>零依赖</b>：不返回任何自定义类型，S5 可以直接映射成 {@code LongAdder.add(n)}。</li>
 * </ol>
 *
 * <h3>三、为什么默认实现必须全部是空方法体</h3>
 * <p>本接口的默认实现（{@link #noop()}）是 S4 在<b>没有任何指标实现</b>时的形态。
 * 空方法体不是「偷懒」，而是明确表达「S4 不对可观测性做任何承诺，只承诺语义与计数正确」。
 * 采集线程与主路径都必须能在这套空实现下完整跑通（单元测试即以此形态覆盖）。</p>
 *
 * <h3>四、fail-open 约束（对实现方的硬要求）</h3>
 * <p>实现方<b>不得抛出任何异常</b>：这些方法是在采集路径与主路径入队路径上被调用，
 * 抛出的异常会被 {@link PlanCollector} / {@link ExplainSidecar} 的兜底捕获，
 * 但那会让「指标故障」变成「采集故障」噪音。S5 的实现须内部吞掉自身异常并降级。</p>
 *
 * <h3>五、线程安全</h3>
 * <p>会被主路径（多业务线程）与旁路线程并发调用，实现必须线程安全且<b>无阻塞</b>
 * （主路径 P99 &lt; 50µs 的口径同样约束这里）。</p>
 */
public interface PlanMetricsSink {

    /** 计入采集队列的提交次数（{@link #noop()} 单例的入口，见接口注释「四」）。 */
    void planSubmitted(long delta);

    /** 队列满或其他原因被丢弃的提交次数（{@code > 0} 说明阈值/容量配置过小）。 */
    void planDropped(long delta);

    /** 通过阈值过滤且未命中缓存的请求真正被计为「待采样」的次数。 */
    void planEligible(long delta);

    /** 实际命中缓存、因此<b>没有</b>执行 EXPLAIN 的次数（省下的采集成本）。 */
    void planCacheHit(long delta);

    /** 缓存未命中、必须执行 EXPLAIN 的次数（{@code planEligible} 除去缓存命中部分）。 */
    void planCacheMiss(long delta);

    /** 实际执行了 EXPLAIN 的次数（{@code planCacheMiss} 中扣掉限流/熔断跳过后的部分）。 */
    void planSampled(long delta);

    /** 采集成功（拿到并解析出计划）的次数。 */
    void planSucceeded(long delta);

    /** 采集失败的次数（按 {@link PlanCollector.FailureKind} 再细分）。 */
    void planFailed(long delta);

    /** 按失败分类计数，{@code kind} 永不为 null。 */
    void planFailed(PlanCollector.FailureKind kind, long delta);

    /** 因熔断器 OPEN 而跳过采样的次数（设计 §3.3.1 的 {@code planCircuitOpen}）。 */
    void planCircuitOpen(long delta);

    /** 因令牌限流而跳过采样的次数（NFR-2 的负载护栏）。 */
    void planRateLimited(long delta);

    /** 方言不支持导致的跳过次数（HC-4：不得静默降级为「无计划」）。 */
    void planUnsupportedDialect(long delta);

    /** 非 SELECT 语句导致的跳过次数（HC-7）。 */
    void planNonSelectSkipped(long delta);

    /** SQL 文本缺失/无法摘要导致的跳过次数。 */
    void planSqlUnavailable(long delta);

    /** 指纹计数表淘汰事件的<b>发生次数</b>（NFR-4 的 {@code planFingerprintTableEvicted}）。 */
    void planFingerprintTableEvicted(long delta);

    /** 上述淘汰事件中<b>被丢弃的观测计数总和</b>（淘汰规模的量化）。 */
    void planFingerprintCountsDiscarded(long delta);

    /** 单个请求的采集耗时（毫秒）；S5 用它维护固定桶直方图（P50/P95/P99/max）。 */
    void planCollectLatency(long millis);

    /**
     * WH006 因计划佐证而降级为 INFO 的次数（REQ-E7 指标护栏）。
     *
     * <p>为什么需要这个指标：降级会削弱告警。若某次发版后这个数字突然从 0 涨到
     * 每条 SQL 都降级，说明降级面过大（计划缓存里几乎是 EFFECTIVE），
     * 需要人工复核是不是采样/解析出了问题 —— 否则 WH006 会静悄悄地失效。</p>
     */
    void planDowngraded(long delta);

    /** 空实现单例：S4 的默认形态，也是所有测试的默认注入值。 */
    static PlanMetricsSink noop() {
        return NoopPlanMetricsSink.INSTANCE;
    }
}
