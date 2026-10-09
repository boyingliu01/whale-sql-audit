package io.github.boyingliu01.whaleaudit.api;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RuleConfigTest {

    @Test
    void fieldsAccessible() {
        RuleConfig cfg = new RuleConfig(
                "WH001", ViolationLevel.ERROR, true, true,
                new HashSet<String>(Arrays.asList("t_log", "T_ARCHIVE")),
                new HashMap<String, String>());

        assertThat(cfg.getRuleId()).isEqualTo("WH001");
        assertThat(cfg.getLevel()).isEqualTo(ViolationLevel.ERROR);
        assertThat(cfg.isShadow()).isTrue();
        assertThat(cfg.isEnabled()).isTrue();
        assertThat(cfg.getTableWhitelist()).containsExactlyInAnyOrder("t_log", "T_ARCHIVE");
    }

    @Test
    void tableWhitelistCaseInsensitive() {
        RuleConfig cfg = new RuleConfig(
                "WH001", ViolationLevel.ERROR, false, true,
                new HashSet<String>(Arrays.asList("t_log_history")),
                new HashMap<String, String>());

        assertThat(cfg.isTableWhitelisted("t_log_history")).isTrue();
        assertThat(cfg.isTableWhitelisted("T_LOG_HISTORY")).isTrue();
        assertThat(cfg.isTableWhitelisted("t_other")).isFalse();
        assertThat(cfg.isTableWhitelisted(null)).isFalse();
    }

    @Test
    void whitelistImmutable() {
        RuleConfig cfg = new RuleConfig(
                "WH001", ViolationLevel.ERROR, false, true,
                new HashSet<String>(Arrays.asList("t1")),
                new HashMap<String, String>());
        assertThatThrownBy(() -> cfg.getTableWhitelist().add("t2"))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void longParamTypedAccess() {
        Map<String, String> params = new HashMap<String, String>();
        params.put("maxOffset", "5000");
        RuleConfig cfg = new RuleConfig("WH005", ViolationLevel.WARN, false, true, null, params);

        assertThat(cfg.getLongParam("maxOffset", 10000)).isEqualTo(5000L);
        assertThat(cfg.getLongParam("missing", 10000)).isEqualTo(10000L);
        assertThat(cfg.getIntParam("maxOffset", 10000)).isEqualTo(5000);
    }

    @Test
    void longParamFailFastOnBadValue() {
        Map<String, String> params = new HashMap<String, String>();
        params.put("maxOffset", "abc");
        RuleConfig cfg = new RuleConfig("WH005", ViolationLevel.WARN, false, true, null, params);
        assertThatThrownBy(() -> cfg.getLongParam("maxOffset", 10000))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void booleanParamTypedAccess() {
        Map<String, String> params = new HashMap<String, String>();
        params.put("flag", "true");
        RuleConfig cfg = new RuleConfig("WH005", ViolationLevel.WARN, false, true, null, params);

        assertThat(cfg.getBooleanParam("flag", false)).isTrue();
        assertThat(cfg.getBooleanParam("missing", false)).isFalse();
    }

    @Test
    void booleanParamFailFastOnBadValue() {
        Map<String, String> params = new HashMap<String, String>();
        params.put("flag", "yes");
        RuleConfig cfg = new RuleConfig("WH005", ViolationLevel.WARN, false, true, null, params);
        assertThatThrownBy(() -> cfg.getBooleanParam("flag", false))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void nullCollectionsBecomeEmpty() {
        RuleConfig cfg = new RuleConfig("WH005", ViolationLevel.WARN, false, true, null, null);
        assertThat(cfg.getTableWhitelist()).isEmpty();
        assertThat(cfg.getStringParam("any")).isNull();
    }
}
