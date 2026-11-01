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
public interface PlanDiagnosticsMetricsSink {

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
