package io.github.boyingliu01.whaleaudit.explain;

/**
 * 计划采集 JMX 视图之「<b>吞吐与漏斗</b>」：提交 → 资格 → 采样 → 成功/失败。
 *
 * <h3>为什么把 MXBean 拆成三段</h3>
 * <p>原先是一个 22 个方法的 {@code PlanMetricsMXBean}。22 个只读属性本身不算多，
 * 但它们回答的是<b>三类互不相关的问题</b>，而运维排查时只会问其中一类：</p>
 * <ol>
 *   <li>{@link PlanThroughputMXBean}（本接口）——「采集有没有在跑？漏斗在哪一层掉量？」</li>
 *   <li>{@link PlanCacheMXBean} ——「缓存有没有效？指纹表有没有在遗忘？」</li>
 *   <li>{@link PlanDiagnosticsMXBean} ——「为什么没采？慢不慢？有没有把告警静音了？」</li>
 * </ol>
 * <p>拆开之后每个接口都是「一组相关属性」，符合接口隔离：只看漏斗的人不必接触
 * 延迟分位数，只看降级护栏的人不必接触缓存统计。三个接口由同一个
 * {@link PlanMetrics} 实现，JMX 侧仍旧是一个 MBean（{@code ObjectName} 不变），
 * <b>运维看到的名字一个都没少</b> —— 这是拆分的前提，否则就是破坏既有契约。</p>
 *
 * <h3>JMX 命名约束</h3>
 * <p>MXBean 的属性名由 getter 推导：{@code getSampled()} → 属性 {@code Sampled}。
 * 因此这里的方法名必须保持现状；拆接口<b>不能</b>改名，否则 Dashboard / 告警规则
 * 里引用的属性名会一起失效。</p>
 */
public interface PlanThroughputMXBean {

    /** 是否启用采集（{@code false} 时其余计数恒为 0）。 */
    boolean isEnabled();

    /** 提交到旁路的次数（不含因 SQL 无摘要而未入队的）。 */
    long getSubmitted();

    /** 因队列满被丢弃的提交数（<b>非零即说明旁路跟不上</b>，应调大队列或降低采样）。 */
    long getDropped();

    /** 达到采样阈值、进入资格判定的次数。 */
    long getEligible();

    /** 实际执行了 EXPLAIN 的次数。 */
    long getSampled();

    /** EXPLAIN 成功次数。 */
    long getSucceeded();

    /** EXPLAIN 失败总次数（含权限拒绝、连接失败、方言不支持）。 */
    long getFailed();
}
