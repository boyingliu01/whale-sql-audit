package io.github.boyingliu01.whaleaudit.metrics;

import java.util.Map;

/**
 * 审计指标 JMX MXBean（ObjectName=whale.audit:type=Metrics,ds=&lt;dataSourceId&gt;）。
 */
public interface AuditMetricsMXBean {

    /** 评估总量（kill switch/内部标记跳过的不计） */
    long getTotalEvaluations();

    /** 违规量：键 = ruleId|level（如 WH002|WARN） */
    Map<String, Long> getViolationCounts();

    /** shadow 计数（error 级未真实阻断的观测计数） */
    long getShadowCount();

    /** 阻断量（真实抛 SQLException 的次数） */
    long getBlockedCount();

    /** 解析失败次数（含负缓存命中路径） */
    long getParseFailCount();

    /** RETURNING 剥离恢复次数（issue #12：直接解析失败、剥离顶层 RETURNING 后重试成功） */
    long getParseRecoveredCount();

    /** parse-fail 占比 = parseFail / totalEvaluations */
    double getParseFailRate();

    /** 回调覆盖审计计数：取不到 SQL 的回调调用（盲区信号） */
    long getCallbackCoverageGapCount();

    /** 负缓存命中数 */
    long getNegativeCacheHits();

    long getCacheHits();

    long getCacheMisses();

    long getCacheEvictions();

    /** 审计器内部异常次数（fail-open 计数） */
    long getInternalErrorCount();

    /** 未知 AST 节点计数（G4）：键 = 节点简单类名 */
    Map<String, Long> getUnknownNodeCounts();

    /** dbType 探测不匹配次数（配置 dbType 与真实库产品不符，仅告警不阻断） */
    long getProbeMismatchCount();

    /** 立即输出一次周期汇总日志 */
    void logSummary();
}
