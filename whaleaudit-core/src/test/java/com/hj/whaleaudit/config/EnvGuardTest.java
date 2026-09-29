package com.hj.whaleaudit.config;

import org.junit.jupiter.api.Test;

import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * G1 环境感知 fail-closed 验收测试（specification.yaml REQ-11）。
 *
 * <p>验收口径：
 * <ol>
 *   <li>prod + 显式 shadow=false → 启动失败（fail-fast IllegalArgumentException）；</li>
 *   <li>dev + shadow=false → 阻断生效（isBlockingEffective()==true）；</li>
 *   <li>未配置任何 shadow → 出厂默认 shadow=true；</li>
 *   <li>env=prod 强制 shadow=true；无法识别的 env 值按 prod 处理。</li>
 * </ol></p>
 */
class EnvGuardTest {

    private static RuleConfigLoader loaderOf(String... kv) {
        Properties p = new Properties();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            p.setProperty(kv[i], kv[i + 1]);
        }
        return new RuleConfigLoader("no-such-whale-audit.properties", p);
    }

    // ---------- 验收 1：prod + shadow=false → 启动失败 ----------

    @Test
    void prodWithExplicitShadowFalseFailsFast() {
        RuleConfigLoader loader = loaderOf(
                "whale.audit.env", "prod",
                "whale.audit.shadow", "false");
        assertThatThrownBy(loader::load)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("prod")
                .hasMessageContaining("shadow");
    }

    @Test
    void prodWithExplicitShadowFalseViaJdbcParamsFailsFast() {
        // JDBC 参数三级覆盖路径同样 fail-fast
        java.util.Properties jdbc = new java.util.Properties();
        jdbc.setProperty("whale.audit.env", "prod");
        jdbc.setProperty("whale.audit.shadow", "false");
        RuleConfigLoader loader = new RuleConfigLoader("no-such-whale-audit.properties", jdbc);
        assertThatThrownBy(loader::load).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void unrecognizedEnvTreatedAsProdFailsFastOnShadowFalse() {
        // 无法识别的 env 值（如 uat）按 prod 处理 → shadow=false 同样拒绝启动
        RuleConfigLoader loader = loaderOf(
                "whale.audit.env", "uat",
                "whale.audit.shadow", "false");
        assertThatThrownBy(loader::load)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("prod");
    }

    // ---------- 验收 2：dev + shadow=false → 阻断生效 ----------

    @Test
    void devWithShadowFalseAllowsBlocking() {
        RuleConfigLoader.LoadedConfig loaded = loaderOf(
                "whale.audit.env", "dev",
                "whale.audit.shadow", "false").load();
        assertThat(loaded.getAuditConfig().getEnv()).isEqualTo(AuditConfig.Env.DEV);
        assertThat(loaded.getAuditConfig().isShadow()).isFalse();
        assertThat(loaded.getAuditConfig().isBlockingEffective()).isTrue();
    }

    @Test
    void testEnvWithShadowFalseAllowsBlocking() {
        RuleConfigLoader.LoadedConfig loaded = loaderOf(
                "whale.audit.env", "TEST",
                "whale.audit.shadow", "false").load();
        assertThat(loaded.getAuditConfig().getEnv()).isEqualTo(AuditConfig.Env.TEST);
        assertThat(loaded.getAuditConfig().isBlockingEffective()).isTrue();
    }

    // ---------- 验收 3：未配置任何 shadow → 默认 true ----------

    @Test
    void shadowDefaultsTrueWhenNotConfigured() {
        RuleConfigLoader.LoadedConfig loaded = loaderOf("whale.audit.env", "dev").load();
        assertThat(loaded.getAuditConfig().isShadow()).isTrue();
        assertThat(loaded.getAuditConfig().isBlockingEffective()).isFalse();
    }

    @Test
    void shadowDefaultsTrueWhenNothingConfigured() {
        RuleConfigLoader.LoadedConfig loaded = loaderOf().load();
        // 未配置 env → 按 prod；未配置 shadow → 出厂默认 true
        assertThat(loaded.getAuditConfig().getEnv()).isEqualTo(AuditConfig.Env.PROD);
        assertThat(loaded.getAuditConfig().isShadow()).isTrue();
        assertThat(loaded.getAuditConfig().isBlockingEffective()).isFalse();
    }

    // ---------- 补充：prod 强制 shadow ----------

    @Test
    void prodForcesShadowTrueEvenWhenExplicitlyTrue() {
        RuleConfigLoader.LoadedConfig loaded = loaderOf(
                "whale.audit.env", "prod",
                "whale.audit.shadow", "true").load();
        assertThat(loaded.getAuditConfig().isShadow()).isTrue();
        assertThat(loaded.getAuditConfig().isBlockingEffective()).isFalse();
    }

    @Test
    void prodForcesRuleLevelShadowTrue() {
        // 纵深防御：prod 下规则级 shadow=false 被强制为 true（不 fail-fast，WARN 提示）
        RuleConfigLoader.LoadedConfig loaded = loaderOf(
                "whale.audit.env", "prod",
                "whale.audit.rule.WH001.shadow", "false").load();
        assertThat(loaded.getAuditConfig().isShadow()).isTrue();
        assertThat(loaded.getRuleConfig("WH001").isShadow()).isTrue();
    }

    @Test
    void envValueCaseInsensitive() {
        RuleConfigLoader.LoadedConfig loaded = loaderOf(
                "whale.audit.env", "DEV",
                "whale.audit.shadow", "false").load();
        assertThat(loaded.getAuditConfig().getEnv()).isEqualTo(AuditConfig.Env.DEV);
        assertThat(loaded.getAuditConfig().isBlockingEffective()).isTrue();
    }
}
