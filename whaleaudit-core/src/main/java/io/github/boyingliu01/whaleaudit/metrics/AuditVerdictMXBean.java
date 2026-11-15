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

    /**
     * 例外命中量：键 = ruleId（如 WH001），值 = 该规则被豁免放行的次数。
     *
     * <p>与 {@code ViolationCounts} 互斥：命中例外的违规<b>不</b>计入正常违规指标，只计这里。
     * 「条目存在但长期零命中」是 parameterize 漂移致静默失配的排查信号（设计 §3.10）。</p>
     */
    java.util.Map<String, Long> getExemptionHits();

    /**
     * 例外过期量：键 = ruleId，值 = 该规则「台账有匹配条目但 reviewBy 已过期」的命中次数。
     *
     * <p>过期即<b>失效回阻断</b>：这些违规重新计入 {@code ViolationCounts} 并照常处置，
     * 本指标只额外标记「它本可被豁免、但例外已到期」，供运维发现需要续期的台账条目。
     * 按每次匹配持续累加（即便过期 WARN 已按 entry 去重，指标仍逐次可观测）。</p>
     */
    java.util.Map<String, Long> getExemptionExpired();
}
