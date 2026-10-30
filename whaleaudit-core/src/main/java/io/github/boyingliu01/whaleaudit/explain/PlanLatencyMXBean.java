package io.github.boyingliu01.whaleaudit.explain;

/**
 * 计划采集 JMX 视图之「<b>耗时与降级护栏</b>」。
 *
 * <p>两条互不相关、但都属于「采集对系统的影响」的属性：</p>
 * <ul>
 *   <li><b>耗时</b>（样本数 / 最近值 / 均值 / P95）：判断采集是否"太重"。
 *       HC-1 要求采集不得拖慢业务主路径；虽然 EXPLAIN 在独立采样线程上执行，
 *       但它与业务共用连接池，耗时过长会间接影响业务取连接。</li>
 *   <li><b>降级</b>（{@code Downgraded}）：<b>本组最重要的属性</b>。
 *       降级会削弱告警，该值异常升高说明 WH006 正被大面积静音，
 *       必须人工复核采样与解析是否正常（REQ-E7）。</li>
 * </ul>
 *
 * <p>两者放在一起的理由：它们都是「采集跑起来<b>之后</b>才产生的观察」，
 * 与「为什么没跑」({@link PlanSkipMXBean}) 分属不同阶段。排查顺序通常是
 * 先看跳过原因，确认采集在跑，再看这里的耗时与降级。</p>
 */
public interface PlanLatencyMXBean {

    /** EXPLAIN 执行耗时的样本数。 */
    long getCollectLatencyCount();

    /** 最近一次 EXPLAIN 耗时（毫秒）。 */
    long getLastCollectLatencyMillis();

    /** EXPLAIN 耗时的均值（毫秒，无样本时为 0）。 */
    double getAverageCollectLatencyMillis();

    /** EXPLAIN 耗时的 P95 近似值（毫秒，基于有界直方图）。 */
    long getP95CollectLatencyMillis();

    /**
     * WH006 因执行计划佐证而降级为 INFO 的次数（REQ-E7）。
     *
     * <p>护栏用途：该值异常升高说明降级面失控（WH006 正被大面积静音），
     * 应人工复核采样与解析是否正常。</p>
     */
    long getDowngraded();

    /**
     * WH009 因执行计划判定为全表扫描而产出的违规次数（REQ-005）。
     *
     * <p>与 {@link #getDowngraded()} 同属「采集结果反过来影响了审计结论」的护栏：
     * 该值持续增长说明大表全表扫描在扩散，应检查索引或业务 SQL。</p>
     */
    long getRuleViolations();
}
