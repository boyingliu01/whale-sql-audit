package io.github.boyingliu01.whaleaudit.api;

/**
 * 全局治理模式（设计 §3.1，REQ-G1）。
 *
 * <ul>
 *   <li>{@link #OFF}：治理关闭，组件行为与 v0.1 完全一致，且屏蔽一切运行期 override；</li>
 *   <li>{@link #BASELINE}：治理开启（观测期），未提升为 enforced 的规则有效级别封顶
 *       WARN（ERROR→WARN，OFF/WARN 不变）——先告警、不阻断。</li>
 * </ul>
 *
 * <p>配置键 {@code whale.audit.governance.mode}；缺省 OFF；非法值 fail-fast。
 * 注意：治理封顶与 G1 fail-closed 正交——封顶只降级别，永不绕过 prod 强制 shadow。</p>
 */
public enum GovernanceMode {
    OFF,
    BASELINE
}
