package io.github.boyingliu01.whaleaudit.explain;

import java.util.Map;

/**
 * 计划采集 JMX 视图之「<b>跳过原因</b>」：采集为什么没发生。
 *
 * <p>这些计数都表示<b>采集没有执行</b>，但每一个都是<b>正确行为</b>，不是故障：
 * 熔断打开时不采、限流时不采、方言不支持时不采、非 SELECT 不采、拿不到 SQL 不采。
 * 它们因此不该计入失败（{@code Failed}），但也绝不能不留痕 —— 后者就是 HC-4
 * 禁止的「静默降级为无计划」。</p>
 *
 * <p><b>为什么单独成接口</b>：判断「要不要处理」的阈值完全不同。熔断/限流的增长
 * 说明负载或后端有问题（需要调参或修后端）；方言不支持与 SQL 无摘要的增长说明
 * <b>部署配置或调用方式与预期不符</b>（需要改配置）；非 SELECT 跳过是设计如此
 * （HC-7），几乎不需要看。把五者混在一个数字里只能得到一个"跳过了一堆"的结论。</p>
 */
public interface PlanSkipMXBean {

    /** 因熔断打开而跳过采集的次数。 */
    long getCircuitOpen();

    /** 因每秒限额被跳过的次数。 */
    long getRateLimited();

    /** 方言不支持而跳过的次数（区别于「没启用」）。 */
    long getUnsupportedDialect();

    /** 非 SELECT 语句被跳过的次数（只对 SELECT 采集计划）。 */
    long getNonSelectSkipped();

    /** PostgreSQL 多语句被跳过的次数（{@code EXPLAIN (FORMAT JSON)} 只接受单语句）。 */
    long getMultiStatementSkipped();

    /** SQL 取不到摘要（{@code sqlDigest} 为空）的次数。 */
    long getSqlUnavailable();

    /** 显式方言与 {@code dbtype} 冲突的次数（配置问题，每实例 × 数据源一次）。 */
    long getDialectMismatch();

    /** 查询超时配置非法的次数（配置问题，每实例一次）。 */
    long getQueryTimeoutInvalid();

    /**
     * 查询超时<b>护栏没能生效</b>的次数（配置合法但驱动拒绝 {@code setQueryTimeout}）。
     *
     * <p>与 {@link #getQueryTimeoutInvalid()} 分开：那个是「配置写错」，
     * 这个是「装不上」—— 后者意味着 EXPLAIN 可能长时间跑、占住采样线程。</p>
     */
    long getQueryTimeoutGuardrailDisabled();

    /** 按失败分类的计数（键 = {@link PlanCollector.FailureKind} 名字）。 */
    Map<String, Long> getFailedByKind();
}
