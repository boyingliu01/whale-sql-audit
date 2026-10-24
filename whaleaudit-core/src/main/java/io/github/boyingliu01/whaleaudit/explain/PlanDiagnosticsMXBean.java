package io.github.boyingliu01.whaleaudit.explain;

/**
 * 计划采集 JMX 视图之「<b>诊断与护栏</b>」。
 *
 * <p>这组属性回答的是「<b>为什么没采到，以及这件事有没有在悄悄伤害审计</b>」：</p>
 * <ul>
 *   <li>{@link PlanSkipMXBean} —— 跳过原因（熔断/限流/方言/非 SELECT/无摘要）与失败分类。
 *       不是故障，但要知道量级；其中 {@code UnsupportedDialect} 与 {@code SqlUnavailable}
 *       若持续增长，说明部署配置或调用方式与预期不符；</li>
 *   <li>{@link PlanLatencyMXBean} —— 耗时分布，以及本组最重要的 {@code Downgraded}
 *       降级护栏（该值异常升高说明 WH006 正被大面积静音）。</li>
 * </ul>
 *
 * <p>与 {@link PlanThroughputMXBean} 的分界：那里是「跑了多少次」，这里是
 * 「跑得怎么样、以及跑不了的时候说明了什么」。同一份计数不会同时出现在两边 ——
 * 唯一的例外是 {@code FailedByKind}，它按 <b>失败原因</b> 拆解
 * {@code Failed} 这个总数，放在漏斗侧无法自解释。</p>
 */
public interface PlanDiagnosticsMXBean extends PlanSkipMXBean, PlanLatencyMXBean {
}
