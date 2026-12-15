package io.github.boyingliu01.whaleaudit.metrics;

/**
 * 审计 JMX 视图之「<b>例外台账健康度</b>」（issue #71）。
 *
 * <h3>为什么它必须从「三个 API / 日志」升成 MXBean</h3>
 * <p>例外台账（豁免）是审计的<b>放行开关</b>。它的健康度有三个独立失效方向，
 * 而每一个在只看「审计有没有在跑」的指标里都是不可见的：</p>
 * <ul>
 *   <li><b>台账坏了</b>——解析失败次数在涨；</li>
 *   <li><b>台账陈了</b>——很久没有成功加载过，实际生效的是「同路径 last-good」的旧内容；</li>
 *   <li><b>台账空了</b>——当前没有生效条目，所有例外失效（可能是应急旁路，也可能是配错路径）。</li>
 * </ul>
 * <p>只靠日志时，这三种状态要等有人主动去翻日志才会被发现。而例外台账的特殊性在于：
 * <b>它坏掉不会让业务出错，只会让审计悄悄失效或悄悄放行</b>——正是最需要主动告警的一类。</p>
 *
 * <h3>为什么单独成一段，而不是并入 {@link AuditCoverageMXBean}</h3>
 * <p>覆盖盲区那组的共同点是「审计没看到什么」。台账健康度问的是另一个问题：
 * 「审计的<b>放行依据</b>还新鲜吗」。两者告警语义不同——覆盖盲区持续增长意味着
 * 规则覆盖不够；台账陈旧意味着可能有一批本该拦下的 SQL 正在被豁免放行。
 * 混在一段里会让看板只能给一个笼统的阈值。</p>
 *
 * <h3>告警阈值（FC-02，issue #71）</h3>
 * <p>本接口只暴露原值，<b>不内置阈值判定</b>——阈值属于接入方的业务判断
 * （不同团队的台账复核周期不同）。但 {@link #getExemptionHealth()} 给出一个
 * 基于<b>明确写死的口径</b>的粗判，用于「没有自建看板也能看见异常」的场景。
 * 口径与阈值都写在返回值里，避免看板作者再猜一遍。</p>
 */
public interface AuditExemptionHealthMXBean {

    /** 台账加载累计失败次数（单调递增）：持续增长说明台账腐化或路径不可达。 */
    long getExemptionLoadFailureCount();

    /**
     * 当前生效台账路径**最后一次成功解析**的 epoch millis；0 = 当前路径从未成功。
     *
     * <p>与 {@code ExemptionEntryCount} 同源（issue #69）：路径切换或取消配置时一并清零，
     * 因此不会出现「当前没有生效条目、最后成功时间却停在很久以前」的矛盾组合。</p>
     */
    long getLastExemptionSuccessEpochMillis();

    /**
     * 距最后一次成功加载的毫秒数；**-1 表示没有同路径成功记录可比较**。
     *
     * <p>-1 不是「很旧」，而是「无从比较」：首次加载失败、或路径刚切换都属此类。
     * 告警规则必须把 -1 当作独立分支处理，否则会把「刚换路径」误报成「台账很旧」。</p>
     */
    long getLastExemptionSuccessAgeMillis();

    /** 当前生效台账条目数：0 且配置了路径 = 全部例外失效（需人工确认是有意旁路还是配错）。 */
    int getExemptionEntryCount();

    /** 最近一次过期扫描发现的已过期条目数（reviewBy 已过 → 失效回阻断）：暴露台账腐化。 */
    int getLastExpiredExemptionCount();

    /**
     * 台账健康度粗判（{@code OK} / {@code STALE} / {@code NEVER_LOADED} / {@code ALL_FAILING}）。
     *
     * <p>判定口径（写死在此，便于看板对读，见 issue #71 FC-02）：</p>
     * <ol>
     *   <li>成功时间为 0 → {@code NEVER_LOADED}（当前路径从未成功，条目数应为 0）；</li>
     *   <li>否则若年龄 &gt; {@link #getStaleThresholdMillis()} → {@code STALE}
     *       （长期停留在同路径 last-good 的旧内容）；</li>
     *   <li>否则若当前生效条目为 0 → {@code ALL_FAILING}（有成功记录但无生效条目）；</li>
     *   <li>其余 → {@code OK}。</li>
     * </ol>
     * <p>顺序刻意如此：先判「从未成功」再判「陈旧」，因为 0 这个值同时是
     * 「从未成功」与「年龄为负」的边界，若先算年龄会得到无意义的负数。</p>
     */
    String getExemptionHealth();

    /** 台账陈旧阈值（毫秒），{@link #getExemptionHealth()} 使用；默认 7 天，可由 {@code whale.audit.exemptions.staleAlertHours} 覆盖。 */
    long getStaleThresholdMillis();
}
