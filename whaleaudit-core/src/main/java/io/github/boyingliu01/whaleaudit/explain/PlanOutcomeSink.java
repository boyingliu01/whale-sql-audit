package io.github.boyingliu01.whaleaudit.explain;


/**
 * 采集结果的影响（SPI 分片 3/3）：耗时与「采集结论反过来影响审计」。
 *
 * <p>2026-12-02 从 PlanDiagnosticsMetricsSink 拆出：原接口一次声明 12 个回调，
 * 超过 default-10 的宽度阈值（solid.isp）。拆分只改接口宽度，
 * 方法签名与 JMX 属性名都不变；实现方仍通过 PlanDiagnosticsMetricsSink 一次拿到全部回调。</p>
 */
public interface PlanOutcomeSink {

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

    /**
     * WH009 因全表扫描判定命中的次数（REQ-005 指标护栏）。
     *
     * <p>与 {@link #planDowngraded(long)} 同属「采集影响了审计结论」的一组：
     * 这里不是静音告警，而是<b>新增</b>一条告警。持续增长说明大表全表扫描在扩散。</p>
     */
    void planRuleViolations(long delta);
}
