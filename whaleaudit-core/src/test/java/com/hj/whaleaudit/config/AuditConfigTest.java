package com.hj.whaleaudit.config;

import com.alibaba.druid.DbType;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class AuditConfigTest {

    @Test
    void defaultsMatchDesign() {
        AuditConfig cfg = new AuditConfig(
                true, true, DbType.mysql,
                AuditConfig.DEFAULT_CACHE_MAX_ENTRIES,
                AuditConfig.DEFAULT_NEGATIVE_CACHE_MAX_ENTRIES,
                AuditConfig.DEFAULT_NEGATIVE_CACHE_TTL_SECONDS,
                AuditConfig.ParseFailAction.ALLOW,
                1L);

        assertThat(cfg.isEnabled()).isTrue();
        assertThat(cfg.isShadow()).isTrue();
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
                false, false, DbType.oracle,
                100, 50, 10,
                AuditConfig.ParseFailAction.BLOCK,
                2L);
        assertThat(cfg.isEnabled()).isFalse();
        assertThat(cfg.isShadow()).isFalse();
        assertThat(cfg.getDbType()).isEqualTo(DbType.oracle);
        assertThat(cfg.getParseFailAction()).isEqualTo(AuditConfig.ParseFailAction.BLOCK);
        assertThat(cfg.getConfigVersion()).isEqualTo(2L);
    }
}
