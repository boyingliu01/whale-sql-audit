package io.github.boyingliu01.whaleaudit.explain;


/**
 * 配置诊断（SPI 分片 2/3）：运维写错或装不上的配置项。
 *
 * <p>2026-12-02 从 PlanDiagnosticsMetricsSink 拆出：原接口一次声明 12 个回调，
 * 超过 default-10 的宽度阈值（solid.isp）。拆分只改接口宽度，
 * 方法签名与 JMX 属性名都不变；实现方仍通过 PlanDiagnosticsMetricsSink 一次拿到全部回调。</p>
 */
public interface PlanConfigDiagnosticsSink {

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

    /**
     * 查询超时<b>护栏没能生效</b>的次数（配置合法，但驱动拒绝 {@code setQueryTimeout}）。
     *
     * <p>与 {@link #planQueryTimeoutInvalid(long)} 是<b>两件事</b>，运维要采取的行动也不同：
     * <ul>
     *   <li>本计数 &gt; 0：<b>配置是对的，装不上</b>。每次采集的 EXPLAIN 都可能长时间跑完，
     *       采样线程被占住的风险真实存在。要么换驱动/连接池，要么把超时键摘掉。</li>
     *   <li>{@code planQueryTimeoutInvalid} &gt; 0：<b>配置写错了</b>，已回落为驱动默认。</li>
     * </ul>
     *
     * <p>为什么必须有这个计数：护栏失效是一次性 WARN（同一故障会在每条 SQL 上重复触发，
     * 刷屏毫无信息增量），而 WARN 不带累计次数 —— 运维看得到「有过一次」，却算不出
     * 「敞口有多大」。</p>
     *
     * <p>计数口径：<b>每次护栏失效记一次</b>（不是一次性）。WARN 去重、日志防刷屏，
     * 计数要如实反映发生频次。</p>
     *
     * @param delta 增量
     */
    void planQueryTimeoutGuardrailDisabled(long delta);
}
