package io.github.boyingliu01.whaleaudit.explain;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * WH009 阈值配置与指标（REQ-004 / REQ-005 / AC-008 / AC-009）。
 */
@DisplayName("WH009 阈值配置 + RuleViolations 指标")
class PlanRuleConfigTest { // NOPMD UseUtilityClass JUnit 测试类须可实例化且非 final

    private static final String KEY = ExplainConfig.KEY_RULE_FULL_SCAN_ROWS_THRESHOLD;

    @Test
    @DisplayName("默认阈值 10000")
    void defaultThreshold() {
        ExplainConfig c = ExplainConfig.fromProperties(new Properties());

        assertThat(c.getFullScanRowsThreshold()).isEqualTo(10_000L);
    }

    @Test
    @DisplayName("显式阈值生效")
    void explicitThreshold() {
        Properties p = new Properties();
        p.setProperty(KEY, "50000");

        assertThat(ExplainConfig.fromProperties(p).getFullScanRowsThreshold()).isEqualTo(50_000L);
    }

    @Test
    @DisplayName("非法阈值回落默认（fail-safe，不抛异常）")
    void invalidThresholdFallsBack() {
        Properties p = new Properties();
        p.setProperty(KEY, "not-a-number");

        assertThat(ExplainConfig.fromProperties(p).getFullScanRowsThreshold()).isEqualTo(10_000L);
    }

    @Test
    @DisplayName("非正阈值回落默认")
    void nonPositiveFallsBack() {
        Properties p = new Properties();
        p.setProperty(KEY, "0");

        assertThat(ExplainConfig.fromProperties(p).getFullScanRowsThreshold()).isEqualTo(10_000L);
    }

    @Test
    @DisplayName("PlanMetrics 暴露 RuleViolations 且随命中增长")
    void metricsRuleViolations() {
        PlanMetrics m = new PlanMetrics("rtest", true);

        assertThat(m.getRuleViolations()).isZero();
        m.planRuleViolations(3L);
        assertThat(m.getRuleViolations()).isEqualTo(3L);
    }
}
