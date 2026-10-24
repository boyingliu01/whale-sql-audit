package io.github.boyingliu01.whaleaudit.metrics;

import java.util.Map;

/**
 * 审计 JMX 视图之「<b>覆盖盲区与自检</b>」。
 *
 * <p>这三个属性都是「我们<b>没看到</b>的东西」，与「看到了什么」（
 * {@link AuditVerdictMXBean}）性质完全不同，因此单独成接口：</p>
 * <ul>
 *   <li>{@code CallbackCoverageGapCount} —— 回调拿到了调用但取不到 SQL，
 *       意味着有一部分 SQL 从没被审计过；</li>
 *   <li>{@code UnknownNodeCounts} —— AST 里出现了规则不认识的节点类型，
 *       那些分支下的 SQL 结构不会被判定（G4 覆盖审计）；</li>
 *   <li>{@code ProbeMismatchCount} —— 配置的 dbType 与真实库产品不一致，
 *       解析方言可能与真实语法不匹配；</li>
 *   <li>{@code InternalErrorCount} —— 审计器自身的异常，都是 fail-open 放行的。</li>
 * </ul>
 * <p>它们的共同点是：<b>非零不等于故障，但持续增长一定意味着审计有效性在下降</b>。
 * 这与「有违规」（说明审计在工作）是相反方向的信号，混在同一接口里容易读反。</p>
 */
public interface AuditCoverageMXBean {

    /** 回调覆盖审计计数：取不到 SQL 的回调调用（盲区信号） */
    long getCallbackCoverageGapCount();

    /** 未知 AST 节点计数（G4）：键 = 节点简单类名 */
    Map<String, Long> getUnknownNodeCounts();

    /** dbType 探测不匹配次数（配置 dbType 与真实库产品不符，仅告警不阻断） */
    long getProbeMismatchCount();

    /** 审计器内部异常次数（fail-open 计数） */
    long getInternalErrorCount();
}
