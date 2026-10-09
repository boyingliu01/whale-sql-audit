package io.github.boyingliu01.whaleaudit.config;

import com.alibaba.druid.DbType;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class AuditConfigTest {

    @Test
    void defaultsMatchDesign() {
        AuditConfig cfg = new AuditConfig(
                true, true, AuditConfig.Env.PROD, DbType.mysql,
                AuditConfig.DEFAULT_CACHE_MAX_ENTRIES,
                AuditConfig.DEFAULT_NEGATIVE_CACHE_MAX_ENTRIES,
                AuditConfig.DEFAULT_NEGATIVE_CACHE_TTL_SECONDS,
                AuditConfig.ParseFailAction.ALLOW,
                1L);

        assertThat(cfg.isEnabled()).isTrue();
        assertThat(cfg.isShadow()).isTrue();
        assertThat(cfg.getEnv()).isEqualTo(AuditConfig.Env.PROD);
        assertThat(cfg.getDbType()).isEqualTo(DbType.mysql);
        assertThat(cfg.getCacheMaxEntries()).isEqualTo(10000);
        assertThat(cfg.getNegativeCacheMaxEntries()).isEqualTo(1000);
        assertThat(cfg.getNegativeCacheTtlSeconds()).isEqualTo(300);
        assertThat(cfg.getParseFailAction()).isEqualTo(AuditConfig.ParseFailAction.ALLOW);
        assertThat(cfg.getConfigVersion()).isEqualTo(1L);
    }

    @Test
    void killSwitchAndShadowConfigurable() {
        AuditConfig cfg = new AuditConfig(
                false, false, AuditConfig.Env.DEV, DbType.oracle,
                100, 50, 10,
                AuditConfig.ParseFailAction.BLOCK,
                2L);
        assertThat(cfg.isEnabled()).isFalse();
        assertThat(cfg.isShadow()).isFalse();
        assertThat(cfg.getEnv()).isEqualTo(AuditConfig.Env.DEV);
        assertThat(cfg.getDbType()).isEqualTo(DbType.oracle);
        assertThat(cfg.getParseFailAction()).isEqualTo(AuditConfig.ParseFailAction.BLOCK);
        assertThat(cfg.getConfigVersion()).isEqualTo(2L);
    }

    @Test
    void blockingEffectiveSemantics() {
        // dev + shadow=false → 阻断真实生效
        AuditConfig devBlocking = new AuditConfig(
                true, false, AuditConfig.Env.DEV, DbType.mysql, 10, 10, 10,
                AuditConfig.ParseFailAction.ALLOW, 1L);
        assertThat(devBlocking.isBlockingEffective()).isTrue();

        // test + shadow=false → 同样生效
        AuditConfig testBlocking = new AuditConfig(
                true, false, AuditConfig.Env.TEST, DbType.mysql, 10, 10, 10,
                AuditConfig.ParseFailAction.ALLOW, 1L);
        assertThat(testBlocking.isBlockingEffective()).isTrue();

        // prod + shadow=true → 不生效
        AuditConfig prodShadow = new AuditConfig(
                true, true, AuditConfig.Env.PROD, DbType.mysql, 10, 10, 10,
                AuditConfig.ParseFailAction.ALLOW, 1L);
        assertThat(prodShadow.isBlockingEffective()).isFalse();

        // prod 下即使构造出 shadow=false 也恒 false（G1 语义兜底）
        AuditConfig prodForced = new AuditConfig(
                true, false, AuditConfig.Env.PROD, DbType.mysql, 10, 10, 10,
                AuditConfig.ParseFailAction.ALLOW, 1L);
        assertThat(prodForced.isBlockingEffective()).isFalse();

        // null env 按 prod 兜底
        AuditConfig nullEnv = new AuditConfig(
                true, false, null, DbType.mysql, 10, 10, 10,
                AuditConfig.ParseFailAction.ALLOW, 1L);
        assertThat(nullEnv.getEnv()).isEqualTo(AuditConfig.Env.PROD);
        assertThat(nullEnv.isBlockingEffective()).isFalse();
    }
}
