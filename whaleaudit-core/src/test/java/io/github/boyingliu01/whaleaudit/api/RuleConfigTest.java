package io.github.boyingliu01.whaleaudit.api;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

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

    // ---------- 标识符引号归一化（白名单逃生门的正确性地基） ----------

    @Test
    void stripIdentifierQuotesRemovesDoubleAndBackQuotes() {
        // PG 用双引号、MySQL 用反引号；两种写法都必须剥掉
        assertThat(RuleConfig.stripIdentifierQuotes("\"AuditLog\"")).isEqualTo("AuditLog");
        assertThat(RuleConfig.stripIdentifierQuotes("`t_order`")).isEqualTo("t_order");
        // 无引号原样返回
        assertThat(RuleConfig.stripIdentifierQuotes("plain")).isEqualTo("plain");
        // null 不得抛异常（表名提取失败时可能为 null）
        assertThat(RuleConfig.stripIdentifierQuotes(null)).isNull();
    }

    @Test
    void stripIdentifierQuotesKeepsInnerCharacters() {
        // 只剥首尾，中间的同名符号必须保留 —— 否则模式名/表名会被破坏
        assertThat(RuleConfig.stripIdentifierQuotes("\"a.b\""))
                .isEqualTo("a.b");
        // schema 限定的带引号写法：只有整体首尾的引号被剥掉
        assertThat(RuleConfig.stripIdentifierQuotes("\"public\".\"t_order\""))
                .isEqualTo("public\".\"t_order");
        // 空串 / 全是引号的极端输入不得越界
        assertThat(RuleConfig.stripIdentifierQuotes("")).isEmpty();
        assertThat(RuleConfig.stripIdentifierQuotes("\"\"")).isEmpty();
    }

    @Test
    void whitelistMatchesQuotedIdentifiersEitherWay() {
        // 这是白名单最容易失效的场景：Prisma 等 ORM 生成的 PG SQL 恒带引号。
        // 配置里写不带引号的表名、SQL 里带引号（或反过来）都必须命中，
        // 否则「加了白名单却不生效」——功能看着正常，只是逃生门失效了。
        RuleConfig quotedConfig = new RuleConfig(
                "WH001", ViolationLevel.ERROR, false, true,
                new HashSet<String>(Arrays.asList("\"AuditLog\"")),
                new HashMap<String, String>());

        assertThat(quotedConfig.isTableWhitelisted("AuditLog"))
                .as("配置带引号、SQL 不带引号，应命中").isTrue();
        assertThat(quotedConfig.isTableWhitelisted("\"AuditLog\""))
                .as("两侧都带引号，应命中").isTrue();
        assertThat(quotedConfig.isTableWhitelisted("`AuditLog`"))
                .as("配置用双引号、SQL 用反引号，归一化后应命中").isTrue();
        assertThat(quotedConfig.isTableWhitelisted("auditlog"))
                .as("归一化后仍应大小写不敏感").isTrue();

        RuleConfig plainConfig = new RuleConfig(
                "WH001", ViolationLevel.ERROR, false, true,
                new HashSet<String>(Arrays.asList("AuditLog")),
                new HashMap<String, String>());
        assertThat(plainConfig.isTableWhitelisted("\"AuditLog\""))
                .as("配置不带引号、SQL 带引号，必须命中").isTrue();
    }

    @Test
    void whitelistIgnoresNullAndBlankEntries() {
        // 配置里混入 null / 空串 / 纯空白不应让整个白名单构造失败
        Set<String> raw = new HashSet<String>(Arrays.asList("t_real", null, "", "   "));

        RuleConfig cfg = new RuleConfig("WH001", ViolationLevel.ERROR, false, true,
                raw, new HashMap<String, String>());

        assertThat(cfg.getTableWhitelist()).as("无效条目应被丢弃，只留下真实表名")
                .containsExactly("t_real");
        assertThat(cfg.isTableWhitelisted("t_real")).isTrue();
        assertThat(cfg.isTableWhitelisted("")).as("空表名不应命中").isFalse();
    }

    @Test
    void whitelistEntriesAreTrimmed() {
        // 配置文件里常见的多余空格不应破坏匹配
        RuleConfig cfg = new RuleConfig("WH001", ViolationLevel.ERROR, false, true,
                new HashSet<String>(Arrays.asList("  t_order  ")),
                new HashMap<String, String>());

        assertThat(cfg.isTableWhitelisted("t_order")).isTrue();
    }
}
