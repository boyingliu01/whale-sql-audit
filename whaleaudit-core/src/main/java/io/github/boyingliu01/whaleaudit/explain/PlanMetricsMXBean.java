package io.github.boyingliu01.whaleaudit.explain;

/**
 * 计划采集指标 JMX 只读视图（设计 §5.2）。
 *
 * <p>为什么单独抽一个 {@code *MXBean} 接口而不是直接把实现类注册进 MBeanServer：
 * JMX 对「非 MXBean、非 DynamicMBean」的普通对象要求<b>全部</b>公开方法都可映射为
 * 属性/操作，而 {@link PlanMetrics} 还需要 {@code register()}、{@code startSummaryLog()}
 * 这类带副作用的方法。把只读视图收进 MXBean 接口，等于给「什么可以被运维看到」
 * 划一条明确的线，也避免运维在 jconsole 里误点一个「重置计数」之类的方法。</p>
 *
 * <p>返回的 {@code Map} 一律是新快照（不是内部容器）：JMX 客户端拿到后可能在别的
 * 线程里遍历，直接暴露内部 {@code ConcurrentMap} 虽不抛异常，但会让「快照」语义
 * 变得含糊（读的过程中仍在变）。</p>
 *
 * <h3>为什么这里只剩继承、没有自己的属性</h3>
 * <p>属性按「运维会问的问题」分成三组，各自成接口：</p>
 * <ul>
 *   <li>{@link PlanThroughputMXBean} —— 采集有没有在跑，漏斗在哪一层掉量；</li>
 *   <li>{@link PlanCacheMXBean} —— 缓存记住了什么、指纹表忘了什么；</li>
 *   <li>{@link PlanDiagnosticsMXBean} —— 为什么没采、慢不慢、有没有把告警静音。</li>
 * </ul>
 * <p>三段合成一个 MBean 注册，{@code ObjectName} 与全部属性名保持不变 ——
 * 拆分只改变「谁会看到哪些属性」的组织方式，不改变运维面。</p>
 *
 * <p><b>保留本接口</b>的意义不只是历史兼容：它是 JMX 注册与
 * {@link PlanMetrics} 之间的<b>单一类型锚点</b>。若哪天要加第四个属性组，
 * 只需让它再继承一个接口，注册点与调用方都不必改。</p>
 */
public interface PlanMetricsMXBean
        extends PlanThroughputMXBean, PlanCacheMXBean, PlanDiagnosticsMXBean {
}
