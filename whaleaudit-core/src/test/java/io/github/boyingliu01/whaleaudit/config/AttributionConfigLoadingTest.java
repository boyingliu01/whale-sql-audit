package io.github.boyingliu01.whaleaudit.config;

import com.alibaba.druid.DbType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 归因/染色配置的端到端解析测试（8 个 {@code whale.audit.attribution.*} 键）。
 *
 * <p>为什么单独一个文件而不是继续往 {@code RuleConfigLoaderTest} 里加：
 * 那个文件已有 387 行、覆盖 3 级配置来源与 G1 fail-closed，本组用例关心的是
 * 另一件事（归因子系统的默认值与 fail-fast），混在一起会淹没两边。
 */
class AttributionConfigLoadingTest {

    private static final String SYS_PROP = RuleConfigLoader.SYS_PROP_CONFIG_PATH;
    private static final String NO_CLASSPATH = "no-such-whale-audit.properties";

    @TempDir
    Path tmpDir;

    @AfterEach
    void cleanSystemProperty() {
        System.clearProperty(SYS_PROP);
    }

    /** 写一个外部配置文件并让 loader 读它 */
    private void useExternal(Properties props) throws IOException {
        Path file = tmpDir.resolve("attr-ext.properties");
        try (OutputStream out = Files.newOutputStream(file)) {
            props.store(out, "attribution test");
        }
        System.setProperty(SYS_PROP, file.toAbsolutePath().toString());
    }

    private AttributionConfig load() {
        return new RuleConfigLoader(NO_CLASSPATH, null).load().getAuditConfig().getAttributionConfig();
    }

    // ---- 默认值 ----

    @Test
    void defaultsWhenNotConfigured() {
        AttributionConfig cfg = load();

        assertThat(cfg.isEnabled()).isTrue();
        assertThat(cfg.isMarkingEnabled()).isFalse();
        assertThat(cfg.isMarkingEffective()).isFalse();
        assertThat(cfg.getCacheMaxEntries()).isEqualTo(2000);
        assertThat(cfg.getMaxStackDepth()).isEqualTo(64);
        assertThat(cfg.getMaxLength()).isEqualTo(200);
        assertThat(cfg.getSkipPackages()).isEmpty();
        assertThat(cfg.getMarkingDialects()).containsExactly(DbType.mysql);
        assertThat(cfg.isMarkingAllowNonSelect()).isFalse();
    }

    // ---- 逐键生效 ----

    @Test
    void allEightKeysAreHonoured() throws IOException {
        Properties p = new Properties();
        p.setProperty(RuleConfigLoader.KEY_ATTRIBUTION_ENABLED, "true");
        p.setProperty(RuleConfigLoader.KEY_ATTRIBUTION_CACHE_MAX_ENTRIES, "512");
        p.setProperty(RuleConfigLoader.KEY_ATTRIBUTION_MAX_STACK_DEPTH, "32");
        p.setProperty(RuleConfigLoader.KEY_ATTRIBUTION_SKIP_PACKAGES, "com.acme., com.acme.tiny.");
        p.setProperty(RuleConfigLoader.KEY_MARKING_ENABLED, "true");
        p.setProperty(RuleConfigLoader.KEY_MARKING_DIALECTS, "mysql,oracle");
        p.setProperty(RuleConfigLoader.KEY_MARKING_MAX_LENGTH, "120");
        p.setProperty(RuleConfigLoader.KEY_MARKING_DML, "true");
        useExternal(p);

        AttributionConfig cfg = load();

        assertThat(cfg.isEnabled()).isTrue();
        assertThat(cfg.getCacheMaxEntries()).isEqualTo(512);
        assertThat(cfg.getMaxStackDepth()).isEqualTo(32);
        assertThat(cfg.getSkipPackages()).containsExactly("com.acme.", "com.acme.tiny.");
        assertThat(cfg.isMarkingEnabled()).isTrue();
        assertThat(cfg.isMarkingEffective()).isTrue();
        assertThat(cfg.getMarkingDialects()).containsExactly(DbType.mysql, DbType.oracle);
        assertThat(cfg.getMaxLength()).isEqualTo(120);
        assertThat(cfg.isMarkingAllowNonSelect()).isTrue();
    }

    @Test
    void attributionCanBeTurnedOff() throws IOException {
        Properties p = new Properties();
        p.setProperty(RuleConfigLoader.KEY_ATTRIBUTION_ENABLED, "false");
        p.setProperty(RuleConfigLoader.KEY_MARKING_ENABLED, "true"); // 即便染色开，归因关则整体不染色
        useExternal(p);

        AttributionConfig cfg = load();

        assertThat(cfg.isEnabled()).isFalse();
        assertThat(cfg.isMarkingEffective()).isFalse();
    }

    @Test
    void skipPackagesToleratesSpacesAndEmptyItems() throws IOException {
        Properties p = new Properties();
        p.setProperty(RuleConfigLoader.KEY_ATTRIBUTION_SKIP_PACKAGES, " com.a. , ,com.b. ");
        useExternal(p);

        assertThat(load().getSkipPackages()).containsExactly("com.a.", "com.b.");
    }

    @Test
    void dialectsAreCaseInsensitive() throws IOException {
        Properties p = new Properties();
        p.setProperty(RuleConfigLoader.KEY_MARKING_DIALECTS, "MySQL,ORACLE");
        useExternal(p);

        assertThat(load().getMarkingDialects()).containsExactly(DbType.mysql, DbType.oracle);
    }

    // ---- fail-fast ----

    @Test
    void unknownDialectFailsFast() throws IOException {
        Properties p = new Properties();
        p.setProperty(RuleConfigLoader.KEY_MARKING_DIALECTS, "mysql,mysq1"); // 数字 1，典型手误
        useExternal(p);

        assertThatThrownBy(this::load)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("mysq1");
    }

    @Test
    void nonPositiveCacheMaxEntriesFailsFast() throws IOException {
        Properties p = new Properties();
        p.setProperty(RuleConfigLoader.KEY_ATTRIBUTION_CACHE_MAX_ENTRIES, "0");
        useExternal(p);

        assertThatThrownBy(this::load).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void nonPositiveMaxStackDepthFailsFast() throws IOException {
        Properties p = new Properties();
        p.setProperty(RuleConfigLoader.KEY_ATTRIBUTION_MAX_STACK_DEPTH, "-5");
        useExternal(p);

        assertThatThrownBy(this::load).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void nonPositiveMaxLengthFailsFast() throws IOException {
        Properties p = new Properties();
        p.setProperty(RuleConfigLoader.KEY_MARKING_MAX_LENGTH, "0");
        useExternal(p);

        assertThatThrownBy(this::load).isInstanceOf(IllegalArgumentException.class);
    }

    // ---- 与 AuditConfig 的组合 ----

    @Test
    void auditConfigAlwaysExposesNonNullAttributionConfig() {
        // 老调用方走 11 参构造器：归因配置不得为 null
        AuditConfig ac = new AuditConfig(true, true, AuditConfig.Env.PROD, DbType.mysql,
                10000, 1000, 300, AuditConfig.ParseFailAction.ALLOW, true, 1L);

        assertThat(ac.getAttributionConfig()).isNotNull();
        assertThat(ac.getAttributionConfig().isEnabled()).isTrue();
        assertThat(ac.getAttributionConfig().isMarkingEnabled()).isFalse();
    }

    @Test
    void auditConfigCarriesExplicitAttributionConfig() {
        AttributionConfig attr = new AttributionConfig(false, 10, 8, null, false, null, 50, false);
        AuditConfig ac = new AuditConfig(true, true, AuditConfig.Env.PROD, DbType.mysql,
                10000, 1000, 300, AuditConfig.ParseFailAction.ALLOW, true,
                io.github.boyingliu01.whaleaudit.api.GovernanceMode.OFF, 1L, attr);

        assertThat(ac.getAttributionConfig()).isSameAs(attr);
        assertThat(ac.getAttributionConfig().isEnabled()).isFalse();
    }

    @Test
    void auditConfigToStringIncludesAttribution() {
        AuditConfig ac = new AuditConfig(true, true, AuditConfig.Env.PROD, DbType.mysql,
                10000, 1000, 300, AuditConfig.ParseFailAction.ALLOW, true, 1L);

        assertThat(ac.toString()).contains("attribution=");
    }
}
