package io.github.boyingliu01.whaleaudit.explain;

/**
 * 采集<b>漏斗</b>指标：主路径入队 → 采样 → 成败。
 *
 * <p>这一组属性的顺序就是一条 SQL 经过旁路时的顺序，因此可以逐级相减看掉量：</p>
 * <pre>
 *   Submitted
 *     ├─ Dropped              队列满（旁路跟不上）
 *     └─ Eligible             通过阈值过滤且未命中缓存
 *          ├─ Sampled         真的执行了 EXPLAIN
 *          └─ (各种 skip)     见 {@link PlanDiagnosticsMetricsSink}
 * </pre>
 *
 * <p>注意 {@code Submitted} 与 {@code Eligible} <b>不是</b>直接相减的关系：
 * 中间还有阈值过滤与缓存命中（后者记在 {@link PlanCacheMetricsSink#planCacheHit}）。
 * 想算「阈值过滤掉了多少」需要三者一起看 —— 这也是为什么把它们放在同一批接口里
 * 而不是散落到实现类字段上。</p>
 */
public interface PlanFunnelMetricsSink {

    /** 计入采集队列的提交次数。 */
    void planSubmitted(long delta);

    /** 队列满或其他原因被丢弃的提交次数（{@code > 0} 说明阈值/容量配置过小）。 */
    void planDropped(long delta);

    /** 通过阈值过滤且未命中缓存的请求真正被计为「待采样」的次数。 */
    void planEligible(long delta);

    /** 实际执行了 EXPLAIN 的次数（{@code planCacheMiss} 中扣掉限流/熔断跳过后的部分）。 */
    void planSampled(long delta);

    /** 采集成功（拿到并解析出计划）的次数。 */
    void planSucceeded(long delta);

    /** 采集失败的次数（按 {@link PlanCollector.FailureKind} 再细分）。 */
    void planFailed(long delta);

    /** 按失败分类计数，{@code kind} 永不为 null。 */
    void planFailed(PlanCollector.FailureKind kind, long delta);
}
