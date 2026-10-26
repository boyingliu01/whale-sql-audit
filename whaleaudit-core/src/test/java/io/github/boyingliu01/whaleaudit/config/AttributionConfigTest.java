package io.github.boyingliu01.whaleaudit.config;

import com.alibaba.druid.DbType;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link AttributionConfig} 测试。
 *
 * <p>重点是三件事：默认值必须安全（归因开、染色关）、非法值必须 fail-fast、
 * 以及「染色实际生效」这个组合判断不能写错。
 */
class AttributionConfigTest {

    @Test
    void defaultsAreSafe() {
        AttributionConfig cfg = new AttributionConfig();

        // 归因只写日志，默认开
        assertThat(cfg.isEnabled()).isTrue();
        // 染色改写业务 SQL，默认关
        assertThat(cfg.isMarkingEnabled()).isFalse();
        assertThat(cfg.isMarkingEffective()).isFalse();
        assertThat(cfg.getMarkingDialects()).containsExactly(DbType.mysql);
        assertThat(cfg.isMarkingAllowNonSelect()).isFalse();
        assertThat(cfg.getCacheMaxEntries()).isEqualTo(AttributionConfig.DEFAULT_CACHE_MAX_ENTRIES);
        assertThat(cfg.getMaxStackDepth()).isEqualTo(AttributionConfig.DEFAULT_MAX_STACK_DEPTH);
        assertThat(cfg.getMaxLength()).isEqualTo(AttributionConfig.DEFAULT_MAX_LENGTH);
        assertThat(cfg.getSkipPackages()).isEmpty();
    }

    @Test
    void constantsMatchDocumentedDefaults() {
        // 这些数字会写进用户手册，钉死防止文档与代码漂移
        assertThat(AttributionConfig.DEFAULT_CACHE_MAX_ENTRIES).isEqualTo(2000);
        assertThat(AttributionConfig.DEFAULT_MAX_STACK_DEPTH).isEqualTo(64);
        assertThat(AttributionConfig.DEFAULT_MAX_LENGTH).isEqualTo(200);
        assertThat(AttributionConfig.DEFAULT_ENABLED).isTrue();
        assertThat(AttributionConfig.DEFAULT_MARKING_ENABLED).isFalse();
        assertThat(AttributionConfig.DEFAULT_MARKING_ALLOW_NON_SELECT).isFalse();
    }

    // ---- 染色实际生效：两个开关都开才算 ----

    @Test
    void markingEffectiveRequiresBothSwitches() {
        // 归因关 + 染色开 → 不染色（归因整体关闭时不该改写 SQL）
        assertThat(new AttributionConfig(false, 100, 64, null, true,
                null, 200, false).isMarkingEffective()).isFalse();

        // 归因开 + 染色关 → 不染色
        assertThat(new AttributionConfig(true, 100, 64, null, false,
                null, 200, false).isMarkingEffective()).isFalse();

        // 两个都开 → 染色
        assertThat(new AttributionConfig(true, 100, 64, null, true,
                null, 200, false).isMarkingEffective()).isTrue();
    }

    // ---- fail-fast ----

    @Test
    void rejectsNonPositiveCacheMaxEntries() {
        assertThatThrownBy(() -> new AttributionConfig(true, 0, 64, null, false, null, 200, false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("cacheMaxEntries")
                .hasMessageContaining("0");
    }

    @Test
    void rejectsNonPositiveMaxStackDepth() {
        assertThatThrownBy(() -> new AttributionConfig(true, 100, 0, null, false, null, 200, false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maxStackDepth");
    }

    @Test
    void rejectsNonPositiveMaxLength() {
        assertThatThrownBy(() -> new AttributionConfig(true, 100, 64, null, false, null, -1, false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maxLength");
    }

    // ---- 集合字段的防御性拷贝 ----

    @Test
    void skipPackagesIsImmutableCopy() {
        java.util.List<String> mutable = new java.util.ArrayList<String>(Arrays.asList("com.a."));
        AttributionConfig cfg = new AttributionConfig(true, 100, 64, mutable, false, null, 200, false);

        mutable.add("com.b."); // 外部改动不应影响配置

        assertThat(cfg.getSkipPackages()).containsExactly("com.a.");
        assertThatThrownBy(() -> cfg.getSkipPackages().add("com.c."))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void nullOrEmptySkipPackagesBecomesEmpty() {
        assertThat(new AttributionConfig(true, 100, 64, null, false, null, 200, false)
                .getSkipPackages()).isEmpty();
        assertThat(new AttributionConfig(true, 100, 64, Collections.<String>emptyList(), false, null, 200, false)
                .getSkipPackages()).isEmpty();
    }

    @Test
    void nullOrEmptyDialectsFallsBackToDefault() {
        assertThat(new AttributionConfig(true, 100, 64, null, true, null, 200, false)
                .getMarkingDialects()).containsExactly(DbType.mysql);
        assertThat(new AttributionConfig(true, 100, 64, null, true,
                Collections.<DbType>emptyList(), 200, false)
                .getMarkingDialects()).containsExactly(DbType.mysql);
    }

    @Test
    void customDialectsArePreserved() {
        AttributionConfig cfg = new AttributionConfig(true, 100, 64, null, true,
                Arrays.asList(DbType.mysql, DbType.oracle), 200, false);

        assertThat(cfg.getMarkingDialects()).containsExactly(DbType.mysql, DbType.oracle);
    }

    @Test
    void toStringMentionsKeySwitches() {
        String s = new AttributionConfig().toString();

        assertThat(s).contains("enabled=true").contains("markingEnabled=false");
    }
}
