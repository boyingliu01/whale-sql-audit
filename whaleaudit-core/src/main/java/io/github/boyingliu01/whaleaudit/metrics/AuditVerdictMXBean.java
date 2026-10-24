package io.github.boyingliu01.whaleaudit.metrics;

/**
 * 审计 JMX 视图之「<b>结论与处置</b>」：评了多少条 SQL，得出什么结论，拦了什么。
 *
 * <p>这是运维最先看的一组：{@code TotalEvaluations} 掉到 0 说明审计没在跑；
 * {@code ViolationCounts} 是业务最关心的规则命中分布；{@code BlockedCount}
 * 与 {@code ShadowCount} 一起回答「到底有没有真的拦住东西」。</p>
 *
 * <p><b>为什么把 shadow 和 blocked 放在同一接口</b>：两者是同一个 ERROR 级违规的
 * 两种结局（真实阻断 vs 强制观测），分开看会误判——只看 blocked 为 0 会以为
 * "没有严重问题"，其实可能是 shadow 模式把全部阻断都记成了观测。</p>
 */
public interface AuditVerdictMXBean {

    /** 评估总量（kill switch/内部标记跳过的不计） */
    long getTotalEvaluations();

    /** 违规量：键 = ruleId|level（如 WH002|WARN） */
    java.util.Map<String, Long> getViolationCounts();

    /** shadow 计数（error 级未真实阻断的观测计数） */
    long getShadowCount();

    /** 阻断量（真实抛 SQLException 的次数） */
    long getBlockedCount();
}
