package io.github.boyingliu01.whaleaudit.explain;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Properties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 熔断参数的配置面（issue #65）。
 *
 * <p>此前 {@code FAILURE_THRESHOLD} 是编译期常量、退避 30s/5min 写死在工厂里，
 * 生产装配无从调整。本类锁定三件事：默认值与原常量一致（升级不改变既有行为）、
 * 显式配置生效、非法值回落默认而不是让熔断退化。</p>
 */
@DisplayName("ExplainConfig 熔断参数（issue #65）")
class ExplainConfigCircuitTest { // NOPMD UseUtilityClass JUnit 测试类须可实例化且非 final

    private static ExplainConfig configOf(Properties props) {
        return ExplainConfig.fromProperties(props);
    }

    @Test
    @DisplayName("未配置时默认值与设计 §3.3.1 一致（5 次 / 30s / 5min）")
    void defaultsMatchDesign() {
        ExplainConfig config = configOf(new Properties());

        assertThat(config.getCircuitFailureThreshold()).isEqualTo(5);
        assertThat(config.getCircuitInitialBackoffMillis()).isEqualTo(30_000L);
        assertThat(config.getCircuitMaxBackoffMillis()).isEqualTo(300_000L);
    }

    @Test
    @DisplayName("三个参数均可通过 properties 覆盖")
    void propertiesOverrideCircuitSettings() {
        Properties props = new Properties();
        props.setProperty(ExplainConfig.KEY_CIRCUIT_FAILURE_THRESHOLD, "12");
        props.setProperty(ExplainConfig.KEY_CIRCUIT_INITIAL_BACKOFF_MILLIS, "2000");
        props.setProperty(ExplainConfig.KEY_CIRCUIT_MAX_BACKOFF_MILLIS, "60000");

        ExplainConfig config = configOf(props);

        assertThat(config.getCircuitFailureThreshold()).isEqualTo(12);
        assertThat(config.getCircuitInitialBackoffMillis()).isEqualTo(2_000L);
        assertThat(config.getCircuitMaxBackoffMillis()).isEqualTo(60_000L);
    }

    @Test
    @DisplayName("非法值回落默认：非数字、零、负数都不能让熔断退化")
    void invalidValuesFallBackToDefaults() {
        for (String bad : new String[] {"abc", "0", "-3", " "}) {
            Properties props = new Properties();
            props.setProperty(ExplainConfig.KEY_CIRCUIT_FAILURE_THRESHOLD, bad);
            props.setProperty(ExplainConfig.KEY_CIRCUIT_INITIAL_BACKOFF_MILLIS, bad);
            props.setProperty(ExplainConfig.KEY_CIRCUIT_MAX_BACKOFF_MILLIS, bad);

            ExplainConfig config = configOf(props);

            assertThat(config.getCircuitFailureThreshold())
                    .as("阈值 '%s' 必须回落默认", bad).isEqualTo(5);
            assertThat(config.getCircuitInitialBackoffMillis())
                    .as("初始退避 '%s' 必须回落默认", bad).isEqualTo(30_000L);
            assertThat(config.getCircuitMaxBackoffMillis())
                    .as("退避上限 '%s' 必须回落默认", bad).isEqualTo(300_000L);
        }
    }
}
