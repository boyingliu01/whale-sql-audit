package io.github.boyingliu01.whaleaudit.governance;

/**
 * 治理控制器 JMX 接口（REQ-G7）。
 *
 * <p>ObjectName：{@code whale.audit:type=Governance,ds=<dataSourceId>}；
 * 全部方法为 String/boolean/void 简单类型，保证 MXBean 类型兼容。
 * 注册失败降级为仅内存（控制器 API 仍可用），不阻断组件初始化。</p>
 */
public interface GovernanceControllerMXBean {

    /** 每规则状态一览（多行文本，每行一条规则） */
    String getGovernanceStatus();

    /** 运营汇总报告：总计 / 已清零 / 已提升 + 每规则状态 */
    String getGovernanceRollupReport();

    boolean isBaselineCaptured();

    /** 拍基线快照：以当前各规则 WARN 计数为基线 */
    void captureBaseline();

    /** 重拍/清除基线：清空快照回到未拍状态 */
    void resetBaseline();

    /**
     * 运行期热操作（REQ-G6）：phase ∈ {baseline, enforced, auto}；
     * auto 表示清除 override 恢复跟随文件配置。非法值抛 IllegalArgumentException。
     */
    void setRuleGovernance(String ruleId, String phase);

    /** 规则当前生效的治理阶段名（含 override） */
    String getRuleGovernance(String ruleId);
}
