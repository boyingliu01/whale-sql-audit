package io.github.boyingliu01.whaleaudit.metrics;

/**
 * 审计指标 JMX MXBean（ObjectName=whale.audit:type=Metrics,ds=&lt;dataSourceId&gt;）。
 *
 * <h3>为什么按「运维会问的问题」拆成三段</h3>
 * <p>原先是一个 16 个方法的扁平接口。属性数不算多，但它们分属三类互不相关的
 * 排查场景，混在一起时最容易犯的错是<b>把相反方向的信号读成同一个方向</b>：</p>
 * <ul>
 *   <li>{@link AuditVerdictMXBean} —— 审计<b>看到了什么</b>：评了多少、命中什么、拦了什么；</li>
 *   <li>{@link AuditParseCacheMXBean} —— <b>解析与缓存</b>表现如何；</li>
 *   <li>{@link AuditCoverageMXBean} —— 审计<b>没看到什么</b>（盲区与自检）；</li>
 *   <li>{@link AuditExemptionHealthMXBean} —— 审计的<b>放行依据</b>还新鲜吗（issue #71）。</li>
 * </ul>
 * <p>共同点是「非零」的含义相反：违规数为 0 是好消息，覆盖盲区为 0 才是好消息。
 * 分段之后，看板与告警可以分别挂在三组上，不会把两者混在一个阈值里。</p>
 *
 * <h3>兼容性</h3>
 * <p>四段合成一个 MBean 注册，{@code ObjectName} 与全部属性名保持不变。
 * 接口拆分只改变组织方式，不改变运维面 —— 这是拆分的前提，
 * 否则 Dashboard 里引用的 {@code getParseFailRate} 等属性名会一起失效。</p>
 *
 * <p>{@code logSummary()} 留在本接口：它是<b>唯一带副作用</b>的成员
 * （立即输出一次周期汇总日志），放在三个只读视图里的任何一个都不合适。
 * 保留在顶层接口也让「MXBean 只读、操作可写」这条界线仍然清晰可辨。</p>
 */
public interface AuditMetricsMXBean
        extends AuditVerdictMXBean, AuditParseCacheMXBean, AuditCoverageMXBean,
                AuditExemptionHealthMXBean {

    /** 立即输出一次周期汇总日志。 */
    void logSummary();
}
