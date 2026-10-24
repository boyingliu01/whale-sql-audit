package io.github.boyingliu01.whaleaudit.explain;

/**
 * 计划采集的<b>指标上报钩子</b>（S4 定契约，S5 接 JMX / 周期日志）。
 *
 * <h3>一、为什么 S4 就要把钩子定下来</h3>
 * <p>S5 的交付物是 {@code PlanMetrics}（JMX + 周期日志）。若 S4 把计数散落在
 * {@code PlanCollector} / {@code ExplainSidecar} 的私有 {@code LongAdder} 上，
 * S5 就只能回头改 S4 的每一处调用点 —— 那是「为了可观测性去动采集语义」，
 * 最容易在改动中弄错 fail-open 边界。把<b>全部计数出口</b>收敛到一个接口后，
 * S5 只需提供一个实现并注入，<b>S4 代码零改动</b>。</p>
 *
 * <h3>二、为什么拆成三个接口</h3>
 * <p>原先是一个 18 个方法的扁平接口。方法数本身不算离谱，但它们落在三个不同的
 * <b>生命周期阶段</b>上，而每个阶段只需要其中一段：</p>
 * <ul>
 *   <li>{@link PlanFunnelMetricsSink} —— 主路径入队阶段的漏斗（提交/丢弃/资格/采样/成败）；</li>
 *   <li>{@link PlanCacheMetricsSink} —— 缓存与指纹表；</li>
 *   <li>{@link PlanDiagnosticsMetricsSink} —— 跳过原因、耗时、降级护栏。</li>
 * </ul>
 * <p>拆分的好处是<b>每个调用方只依赖它真正会调的那组</b>：例如只管入队的路径不必
 * 看到「P95 耗时」这类只有采集线程才会写的属性。合成类型 {@code PlanMetricsSink}
 * 仍然继承三者，所以既有注入点与实现类一行都不用改 ——
 * 拆分改变的是「依赖面」，不是「能力面」。</p>
 *
 * <h3>三、为什么接口方法全是 {@code long} 入参（含定值 1）</h3>
 * <p>三个理由：</p>
 * <ol>
 *   <li><b>批量计数</b>：指纹表淘汰会一次性清掉上千条计数，回收的「失守观测数」必须能
 *       按批量上报，否则 S5 的 {@code planFingerprintTableEvicted} 只能数「事件」不能数「规模」；</li>
 *   <li><b>契约稳定</b>：若今天是 {@code void planSampled()}、明天为了批量改成
 *       {@code planSampled(long)}，所有实现与调用点都要改；一开始就带 {@code long} 则永不破。</li>
 *   <li><b>零依赖</b>：不返回任何自定义类型，S5 可以直接映射成 {@code LongAdder.add(n)}。</li>
 * </ol>
 *
 * <h3>四、为什么默认实现必须全部是空方法体</h3>
 * <p>本接口的默认实现（{@link #noop()}）是 S4 在<b>没有任何指标实现</b>时的形态。
 * 空方法体不是「偷懒」，而是明确表达「S4 不对可观测性做任何承诺，只承诺语义与计数正确」。
 * 采集线程与主路径都必须能在这套空实现下完整跑通（单元测试即以此形态覆盖）。</p>
 *
 * <h3>五、fail-open 约束（对实现方的硬要求）</h3>
 * <p>实现方<b>不得抛出任何异常</b>：这些方法是在采集路径与主路径入队路径上被调用，
 * 抛出的异常会被 {@link PlanCollector} / {@link ExplainSidecar} 的兜底捕获，
 * 但那会让「指标故障」变成「采集故障」噪音。S5 的实现须内部吞掉自身异常并降级。</p>
 *
 * <h3>六、线程安全</h3>
 * <p>会被主路径（多业务线程）与旁路线程并发调用，实现必须线程安全且<b>无阻塞</b>
 * （主路径 P99 &lt; 50µs 的口径同样约束这里）。</p>
 */
public interface PlanMetricsSink
        extends PlanFunnelMetricsSink, PlanCacheMetricsSink, PlanDiagnosticsMetricsSink {

    /** 空实现单例：S4 的默认形态，也是所有测试的默认注入值。 */
    static PlanMetricsSink noop() {
        return NoopPlanMetricsSink.INSTANCE;
    }
}
