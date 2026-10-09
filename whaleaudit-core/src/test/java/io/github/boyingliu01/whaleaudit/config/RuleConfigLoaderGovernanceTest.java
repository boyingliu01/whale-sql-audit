package io.github.boyingliu01.whaleaudit.config;

import io.github.boyingliu01.whaleaudit.api.RuleConfig;
import io.github.boyingliu01.whaleaudit.api.RuleGovernance;
import io.github.boyingliu01.whaleaudit.api.GovernanceMode;
import io.github.boyingliu01.whaleaudit.api.ViolationLevel;
import org.junit.jupiter.api.Test;

import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 治理配置解析（specification REQ-G1/REQ-G2，AC-101/AC-201）。
 *
 * <ul>
 *   <li>全局键 whale.audit.governance.mode=off|baseline，缺省 off，非法值 fail-fast；</li>
 *   <li>规则键 whale.audit.rule.&lt;ID&gt;.governance=baseline|enforced，非法值 fail-fast；</li>
 *   <li>默认推导：mode=baseline 时规则默认 BASELINE（先告警），否则默认 ENFORCED；</li>
 *   <li>governance 键剥离不收入 params；未知 ruleId 仅配 governance 时跳过（S10 孤儿无害）。</li>
 * </ul>
 */
class RuleConfigLoaderGovernanceTest {

    private RuleConfigLoader.LoadedConfig load(Properties props) {
        return new RuleConfigLoader(props).load();
    }

    // ---------- 全局 mode ----------

    @Test
    void modeDefaultsToOff() {
        AuditConfig ac = load(new Properties()).getAuditConfig();
        assertThat(ac.getGovernanceMode()).isEqualTo(GovernanceMode.OFF);
    }

    @Test
    void modeBaselineParsed() {
        Properties p = new Properties();
        p.setProperty("whale.audit.governance.mode", "baseline");
        assertThat(load(p).getAuditConfig().getGovernanceMode()).isEqualTo(GovernanceMode.BASELINE);
    }

    @Test
    void modeExplicitOff() {
        Properties p = new Properties();
        p.setProperty("whale.audit.governance.mode", "off");
        assertThat(load(p).getAuditConfig().getGovernanceMode()).isEqualTo(GovernanceMode.OFF);
    }

    @Test
    void modeIllegalValueFailsFast() {
        Properties p = new Properties();
        p.setProperty("whale.audit.governance.mode", "enforce-all");
        assertThatThrownBy(() -> load(p))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("governance.mode");
    }

    // ---------- 规则级 governance ----------

    @Test
    void ruleGovernanceExplicitBaseline() {
        Properties p = new Properties();
        p.setProperty("whale.audit.rule.WH001.governance", "baseline");
        RuleConfig rc = load(p).getRuleConfig("WH001");
        assertThat(rc.getGovernance()).isEqualTo(RuleGovernance.BASELINE);
        assertThat(rc.getLevel()).isEqualTo(ViolationLevel.ERROR);
    }

    @Test
    void ruleGovernanceExplicitEnforced() {
        Properties p = new Properties();
        p.setProperty("whale.audit.rule.WH001.governance", "enforced");
        assertThat(load(p).getRuleConfig("WH001").getGovernance()).isEqualTo(RuleGovernance.ENFORCED);
    }

    @Test
    void ruleGovernanceIllegalValueFailsFast() {
        Properties p = new Properties();
        p.setProperty("whale.audit.rule.WH001.governance", "observe");
        assertThatThrownBy(() -> load(p))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("WH001")
                .hasMessageContaining("governance");
    }

    // ---------- 默认推导（S7 优先级矩阵第三级） ----------

    @Test
    void modeBaselineDerivesDefaultBaselineForAllRules() {
        Properties p = new Properties();
        p.setProperty("whale.audit.governance.mode", "baseline");
        RuleConfigLoader.LoadedConfig lc = load(p);
        for (String id : new String[]{"WH001", "WH002", "WH003", "WH008"}) {
            assertThat(lc.getRuleConfig(id).getGovernance())
                    .as("rule %s", id)
                    .isEqualTo(RuleGovernance.BASELINE);
        }
    }

    @Test
    void modeOffDerivesDefaultEnforced() {
        Properties p = new Properties();
        assertThat(load(p).getRuleConfig("WH001").getGovernance()).isEqualTo(RuleGovernance.ENFORCED);
    }

    @Test
    void explicitGovernanceOverridesDerivedDefault() {
        Properties p = new Properties();
        p.setProperty("whale.audit.governance.mode", "baseline");
        p.setProperty("whale.audit.rule.WH003.governance", "enforced");
        RuleConfigLoader.LoadedConfig lc = load(p);
        assertThat(lc.getRuleConfig("WH001").getGovernance()).isEqualTo(RuleGovernance.BASELINE);
        assertThat(lc.getRuleConfig("WH003").getGovernance()).isEqualTo(RuleGovernance.ENFORCED);
    }

    // ---------- 键剥离与孤儿规则（S10） ----------

    @Test
    void governanceKeyStrippedFromParams() {
        Properties p = new Properties();
        p.setProperty("whale.audit.rule.WH001.governance", "baseline");
        p.setProperty("whale.audit.rule.WH001.maxRows", "1000");
        RuleConfig rc = load(p).getRuleConfig("WH001");
        assertThat(rc.getStringParam("governance")).isNull();
        assertThat(rc.getStringParam("maxRows")).isEqualTo("1000");
    }

    @Test
    void unknownRuleIdWithOnlyGovernanceIsSkipped() {
        Properties p = new Properties();
        p.setProperty("whale.audit.rule.WH099.governance", "baseline");
        RuleConfigLoader.LoadedConfig lc = load(p);
        assertThat(lc.getRuleConfig("WH099")).isNull();
    }

    @Test
    void unknownRuleIdWithoutLevelStillFailsFast() {
        Properties p = new Properties();
        p.setProperty("whale.audit.rule.WH099.maxRows", "10");
        assertThatThrownBy(() -> load(p))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("WH099");
    }
}
