package io.github.boyingliu01.whaleaudit.explain;


/**
 * 跳过原因（SPI 分片 1/3）：采集「没发生」的各种原因。
 *
 * <p>2026-12-02 从 PlanDiagnosticsMetricsSink 拆出：原接口一次声明 12 个回调，
 * 超过 default-10 的宽度阈值（solid.isp）。拆分只改接口宽度，
 * 方法签名与 JMX 属性名都不变；实现方仍通过 PlanDiagnosticsMetricsSink 一次拿到全部回调。</p>
 */
public interface PlanSkipReasonSink {

    /** 因熔断器 OPEN 而跳过采样的次数（设计 §3.3.1 的 {@code planCircuitOpen}）。 */
    void planCircuitOpen(long delta);

    /** 因令牌限流而跳过采样的次数（NFR-2 的负载护栏）。 */
    void planRateLimited(long delta);

    /** 方言不支持导致的跳过次数（HC-4：不得静默降级为「无计划」）。 */
    void planUnsupportedDialect(long delta);

    /** 非 SELECT 语句导致的跳过次数（HC-7）。 */
    void planNonSelectSkipped(long delta);

    /**
     * PostgreSQL 多语句导致的跳过次数（设计 §5.1）。
     *
     * <p>为什么单独计数而不并入 {@link #planNonSelectSkipped(long)}：PG 的
     * {@code EXPLAIN (FORMAT JSON)} 只接受单语句，因此「多语句」在 PG 上是
     * <b>必然失败</b>，而在 MySQL 上是合法形态。两者混在一起，运维会误以为
     * 「业务 SQL 里有非 SELECT 语句」——而实际上只是多语句。</p>
     */
    void planMultiStatementSkipped(long delta);

    /** SQL 文本缺失/无法摘要导致的跳过次数。 */
    void planSqlUnavailable(long delta);
}
