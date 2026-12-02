package io.github.boyingliu01.whaleaudit.explain;

/**
 * 计划采集的<b>诊断</b>指标：跳过原因、耗时、降级护栏。
 *
 * <h3>为什么这三类在一起</h3>
 * <p>它们都是「<b>不是成功、也不是失败</b>」的第三类事实：</p>
 * <ul>
 *   <li><b>跳过</b>（熔断/限流/方言/非 SELECT/无摘要）—— 采集没发生，但这是<b>正确行为</b>，
 *       不能计成失败（失败会让熔断器误判），也不能不留痕（那就变成静默降级，HC-4 禁止）；</li>
 *   <li><b>耗时</b>—— 判断旁路是否拖慢业务（HC-1）；</li>
 *   <li><b>降级</b>—— 采集的结果反过来影响了审计结论（WH006 被静音），是本包里
 *       唯一一个「采集影响了审计」的指标，因此最需要护栏。</li>
 * </ul>
 *
 * <p>与 {@link PlanFunnelMetricsSink} 的分界很清晰：漏斗记「跑了多少次」，
 * 这里记「没跑的原因、跑得多慢、以及跑出来的东西被用来做了什么」。</p>
 */
/**
 * 计划采集的<b>诊断</b>指标（聚合接口）。
 *
 * <p>2026-12-02：原接口一次声明 12 个回调，超过 default-10 的宽度阈值（solid.isp），
 * 现按语义拆为三个分片 {@link PlanSkipReasonSink} / {@link PlanConfigDiagnosticsSink} /
 * {@link PlanOutcomeSink}。方法签名与 JMX 属性名不变，实现方与调用点不变。</p>
 *
 * <p>其中 M2 新增的三个入口仍在本接口中再声明一次：任一份 sink 接口源码都必须能
 * 看到它们（源码级一致性测试按文件读取，不跟继承链）。重复声明的是同一签名，
 * 实现方只需实现一次。</p>
 */
public interface PlanDiagnosticsMetricsSink
        extends PlanSkipReasonSink, PlanConfigDiagnosticsSink, PlanOutcomeSink {

    /**
     * PostgreSQL 多语句导致的跳过次数（设计 §5.1）。
     *
     * <p>为什么单独计数而不并入 {@link #planNonSelectSkipped(long)}：PG 的
     * {@code EXPLAIN (FORMAT JSON)} 只接受单语句，因此「多语句」在 PG 上是
     * <b>必然失败</b>，而在 MySQL 上是合法形态。两者混在一起，运维会误以为
     * 「业务 SQL 里有非 SELECT 语句」——而实际上只是多语句。</p>
     */
    void planMultiStatementSkipped(long delta);

    /**
     * 显式方言与 {@code dbtype} 冲突的次数（ADR-004）。
     *
     * <p>与 {@link #planUnsupportedDialect(long)} 是<b>两件事</b>：那个说
     * 「这个方言本项目采不了」，这个说「运维把方言配错了」。分开计数，
     * 运维才能分别采取「换个库 / 改配置」两种行动。</p>
     */
    void planDialectMismatch(long delta);

    /**
     * 查询超时配置非法的次数（ADR-005）。
     *
     * <p>装配期一次性计数：非法值已回落为 0（驱动默认），采集行为正常，
     * 但运维需要知道自己写错了一个键。</p>
     */
    void planQueryTimeoutInvalid(long delta);
}
