package io.github.boyingliu01.whaleaudit.metrics;

/**
 * 归因与染色的 JMX 视图（ObjectName = {@code whale.audit:type=Attribution,ds="<dataSourceId>"}）。
 *
 * <p><b>为什么单独一个 MBean</b>：归因与染色是「看不见收益」的能力——它们不改变任何审计结论，
 * 只让违规日志多一个字段、让库端 SQL 多一段注释。没有指标就无法回答三个必须回答的问题：</p>
 * <ol>
 *   <li>归因到底成功了没有？{@code UnknownCount} 持续增长说明栈里全是框架帧，
 *       配置或代码结构有问题，此时日志里的 {@code attribution} 字段没有价值；</li>
 *   <li>抓栈开销有多大？{@code StackCaptureCount × StackCaptureAvgMicros}；
 *       由于按 SQL 指纹缓存，抓栈次数应<b>远小于</b> SQL 总数。</li>
 *   <li>染色被拦了多少？{@code HighEntropyRejectedCount} 非零说明有人把每请求变化的值
 *       （traceId / UUID）注入了归因文本，这类值会击穿库端的 prepared statement 缓存。</li>
 * </ol>
 *
 * <p>本接口只读；归因与染色的开关不在这里，改配置后靠热加载或重建数据源生效
 * （见使用手册 §9.3）。</p>
 */
public interface AttributionMXBean {

    /** 抓栈次数（按 SQL 指纹缓存，应远小于 SQL 总数）。 */
    long getStackCaptureCount();

    /** 抓栈总耗时（纳秒）；用于换算总开销。 */
    long getStackCaptureNanosTotal();

    /** 平均单次抓栈耗时（微秒，整数）；未抓过栈时为 0。 */
    long getStackCaptureAvgMicros();

    /** 归因缓存命中次数。命中率高说明配置热加载没有频繁清空缓存。 */
    long getCacheHitCount();

    /** 无法归因次数（栈中找不到业务帧）。持续增长 = 归因失效，见使用手册 §9.7。 */
    long getUnknownCount();

    /** 实际染色次数。开启染色后应接近 SELECT 的 prepare 次数。 */
    long getMarkedCount();

    /** 因 {@code marking.enabled=false} 而跳过染色次数。 */
    long getSkippedDisabledCount();

    /** 因方言不在 {@code marking.dialects} 而跳过次数。 */
    long getSkippedDialectCount();

    /** 因非 SELECT 而跳过次数（DML 默认不染，属正常现象）。 */
    long getSkippedNonSelectCount();

    /**
     * 因 SQL 无法被当前方言解析而跳过染色的次数（issue #28）。
     *
     * <p>与 {@link #getSkippedNonSelectCount()} 分开：后者是「本来就不该染」（正常），
     * 本项是「不知道这是什么语句」——<b>非 0 时应排查</b>（方言不支持、语法新特性、SQL 本身有问题）。
     * 染色本身的 fail-open 行为不变：解析不了就不染，SQL 原样执行。</p>
     */
    long getSkippedUnparsableCount();

    /** 因 SQL 已带染色注释而跳过次数（幂等保护）。 */
    long getAlreadyMarkedCount();

    /** 因归因文本含高熵值（UUID / 长数字串）而拒绝染色次数。<b>非 0 需处理。</b> */
    long getHighEntropyRejectedCount();

    /** 因归因文本非法/不可用而跳过次数；可能需要调整 {@code skipPackages}。 */
    long getInvalidTextCount();

    /** 归因/染色内部异常次数（已 fail-open 吞掉）。应恒为 0。 */
    long getErrorCount();
}
