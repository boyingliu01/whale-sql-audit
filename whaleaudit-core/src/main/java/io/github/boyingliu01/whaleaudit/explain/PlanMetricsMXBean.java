package io.github.boyingliu01.whaleaudit.explain;

import java.util.Map;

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
 */
public interface PlanMetricsMXBean {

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

    /** 按失败分类的计数（键 = {@link PlanCollector.FailureKind} 名字）。 */
    Map<String, Long> getFailedByKind();

    /** 命中计划缓存的次数（命中则不重复 EXPLAIN）。 */
    long getCacheHits();

    /** 未命中计划缓存的次数。 */
    long getCacheMisses();

    /** 因熔断打开而跳过采集的次数。 */
    long getCircuitOpen();

    /** 因每秒限额被跳过的次数。 */
    long getRateLimited();

    /** 方言不支持而跳过的次数（区别于「没启用」）。 */
    long getUnsupportedDialect();

    /** 非 SELECT 语句被跳过的次数（只对 SELECT 采集计划）。 */
    long getNonSelectSkipped();

    /** SQL 取不到摘要（{@code sqlDigest} 为空）的次数。 */
    long getSqlUnavailable();

    /** 指纹表换表（超上限淘汰）的次数。 */
    long getFingerprintTableEvicted();

    /** 指纹表换表时丢弃的计数量（用于判断阈值判定是否在「遗忘」）。 */
    long getFingerprintCountsDiscarded();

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
}
