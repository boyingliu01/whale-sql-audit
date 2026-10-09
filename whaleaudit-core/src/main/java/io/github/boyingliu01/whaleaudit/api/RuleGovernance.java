package io.github.boyingliu01.whaleaudit.api;

/**
 * 单条规则的治理阶段（设计 §3.1，REQ-G2）。
 *
 * <ul>
 *   <li>{@link #BASELINE}：观测期——在 mode=baseline 下有效级别封顶 WARN（先告警）；</li>
 *   <li>{@link #ENFORCED}：已提升——解除封顶，达到配置的真实级别（可真实阻断）。</li>
 * </ul>
 *
 * <p>配置键 {@code whale.audit.rule.&lt;ID&gt;.governance}；缺省由全局 mode 推导
 * （baseline→BASELINE，否则 ENFORCED）；非法值 fail-fast。运行期可经 JMX
 * 热操作在两态间互转（含回退），见 GovernanceController。</p>
 */
public enum RuleGovernance {
    BASELINE,
    ENFORCED
}
