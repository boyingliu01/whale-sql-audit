package io.github.boyingliu01.whaleaudit.config;

import com.alibaba.druid.DbType;
import io.github.boyingliu01.whaleaudit.api.GovernanceMode;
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

    // ---------- REQ-003 / AC-003-02：Builder + appName（Builder 路径 + telescoping delegate 兼容存量调用方；ParameterNumberCheck 0 problem 由静态门禁保证）----------

    @Test
    void builderSetsAllFieldsIncludingAppName() {
        AttributionConfig attr = new AttributionConfig();
        AuditConfig cfg = AuditConfig.builder()
                .enabled(false).shadow(false).env(AuditConfig.Env.DEV).dbType(DbType.oracle)
                .cacheMaxEntries(100).negativeCacheMaxEntries(50).negativeCacheTtlSeconds(10)
                .parseFailAction(AuditConfig.ParseFailAction.BLOCK)
                .summaryLogEnabled(false).governanceMode(GovernanceMode.BASELINE)
                .configVersion(7L).attributionConfig(attr).appName("nightly-job")
                .build();

        assertThat(cfg.isEnabled()).isFalse();
        assertThat(cfg.isShadow()).isFalse();
        assertThat(cfg.getEnv()).isEqualTo(AuditConfig.Env.DEV);
        assertThat(cfg.getDbType()).isEqualTo(DbType.oracle);
        assertThat(cfg.getCacheMaxEntries()).isEqualTo(100);
        assertThat(cfg.getNegativeCacheMaxEntries()).isEqualTo(50);
        assertThat(cfg.getNegativeCacheTtlSeconds()).isEqualTo(10);
        assertThat(cfg.getParseFailAction()).isEqualTo(AuditConfig.ParseFailAction.BLOCK);
        assertThat(cfg.isSummaryLogEnabled()).isFalse();
        assertThat(cfg.getGovernanceMode()).isEqualTo(GovernanceMode.BASELINE);
        assertThat(cfg.getConfigVersion()).isEqualTo(7L);
        assertThat(cfg.getAttributionConfig()).isSameAs(attr);
        assertThat(cfg.getAppName()).isEqualTo("nightly-job");
    }

    @Test
    void builderDefaultsMatchLegacyConstructor() {
        AuditConfig built = AuditConfig.builder().dbType(DbType.mysql).configVersion(1L).build();
        AuditConfig legacy = new AuditConfig(
                true, true, AuditConfig.Env.PROD, DbType.mysql,
                AuditConfig.DEFAULT_CACHE_MAX_ENTRIES,
                AuditConfig.DEFAULT_NEGATIVE_CACHE_MAX_ENTRIES,
                AuditConfig.DEFAULT_NEGATIVE_CACHE_TTL_SECONDS,
                AuditConfig.ParseFailAction.ALLOW, 1L);

        assertThat(built.isEnabled()).isEqualTo(legacy.isEnabled());
        assertThat(built.isShadow()).isEqualTo(legacy.isShadow());
        assertThat(built.getEnv()).isEqualTo(legacy.getEnv());
        assertThat(built.getCacheMaxEntries()).isEqualTo(legacy.getCacheMaxEntries());
        assertThat(built.getParseFailAction()).isEqualTo(legacy.getParseFailAction());
        assertThat(built.isSummaryLogEnabled()).isEqualTo(legacy.isSummaryLogEnabled());
        assertThat(built.getGovernanceMode()).isEqualTo(legacy.getGovernanceMode());
        assertThat(built.getAppName()).isNull();
        assertThat(legacy.getAppName()).isNull();
    }

    @Test
    void appNameEchoedInToStringAndNullWhenUnset() {
        AuditConfig cfg = AuditConfig.builder().appName("nightly-job").build();
        assertThat(cfg.getAppName()).isEqualTo("nightly-job");
        assertThat(cfg.toString()).contains("appName=nightly-job");
        assertThat(AuditConfig.builder().build().getAppName()).isNull();
    }

    @Test
    void legacyConstructorsDelegateWithNullAppName() {
        AuditConfig c9 = new AuditConfig(
                true, true, AuditConfig.Env.DEV, DbType.mysql, 10, 10, 10,
                AuditConfig.ParseFailAction.ALLOW, 1L);
        assertThat(c9.getAppName()).isNull();
        assertThat(c9.isSummaryLogEnabled()).isTrue();
        assertThat(c9.getGovernanceMode()).isEqualTo(GovernanceMode.OFF);
    }
}
