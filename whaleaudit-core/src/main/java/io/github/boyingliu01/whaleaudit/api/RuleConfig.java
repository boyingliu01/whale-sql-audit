package io.github.boyingliu01.whaleaudit.api;

import java.util.Collections;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * 单条规则运行期配置：级别、影子模式、启用开关、表名白名单（逃生门）、类型安全阈值参数。
 * 不可变；由 RuleConfigLoader 构建并在热加载时整体替换。
 */
public final class RuleConfig {

    private final String ruleId;
    private final ViolationLevel level;
    private final boolean shadow;
    private final boolean enabled;
    private final Set<String> tableWhitelist;
    /** 治理阶段：baseline（观测封顶）/ enforced（已提升）；由加载器推导或显式配置 */
    private final RuleGovernance governance;
    /** 原始参数表（阈值等），通过类型安全 getter 读取 */
    private final Map<String, String> params;

    public RuleConfig(String ruleId,
                      ViolationLevel level,
                      boolean shadow,
                      boolean enabled,
                      Set<String> tableWhitelist,
                      Map<String, String> params) {
        this(ruleId, level, shadow, enabled, tableWhitelist, RuleGovernance.ENFORCED, params);
    }

    public RuleConfig(String ruleId,
                      ViolationLevel level,
                      boolean shadow,
                      boolean enabled,
                      Set<String> tableWhitelist,
                      RuleGovernance governance,
                      Map<String, String> params) {
        this.ruleId = ruleId;
        this.level = level;
        this.shadow = shadow;
        this.enabled = enabled;
        this.governance = governance == null ? RuleGovernance.ENFORCED : governance;
        this.tableWhitelist = tableWhitelist == null
                ? Collections.<String>emptySet() : normalizeWhitelist(tableWhitelist);
        this.params = params == null
                ? Collections.<String, String>emptyMap() : Collections.unmodifiableMap(params);
    }

    /**
     * 白名单条目归一化（单一权威点，所有构造路径一致）：剥引用符（兼容
     * {@code "AuditLog"} 带引号写法——Prisma 等 ORM 生成的 PG SQL 恒带引号，
     * 条目与 SQL 提取的表名两侧必须统一归一化，否则逃生门对带引号标识符失效）
     * 并重建为大小写不敏感序。
     */
    private static Set<String> normalizeWhitelist(Set<String> entries) {
        Set<String> normalized = new TreeSet<String>(String.CASE_INSENSITIVE_ORDER);
        for (String e : entries) {
            if (e == null) {
                continue;
            }
            String stripped = stripIdentifierQuotes(e.trim());
            if (!stripped.isEmpty()) {
                normalized.add(stripped);
            }
        }
        return Collections.unmodifiableSet(normalized);
    }

    public String getRuleId() {
        return ruleId;
    }

    public ViolationLevel getLevel() {
        return level;
    }

    public boolean isShadow() {
        return shadow;
    }

    public boolean isEnabled() {
        return enabled;
    }

    /** 治理阶段（文件配置推导值；运行期 override 由 GovernanceController 管理） */
    public RuleGovernance getGovernance() {
        return governance;
    }

    /** 表名白名单（WH001 逃生门），不可变集合 */
    public Set<String> getTableWhitelist() {
        return tableWhitelist;
    }

    /**
     * 表名是否在白名单内（大小写不敏感，兼容带引号标识符）。
     * Prisma 等 ORM 生成的 PostgreSQL SQL 恒带双引号（如 {@code "AuditLog"}），
     * 匹配前先剥引用符归一化，否则逃生门对带引号标识符失效（dialog-survey 实测发现）。
     */
    public boolean isTableWhitelisted(String tableName) {
        if (tableName == null || tableWhitelist.isEmpty()) {
            return false;
        }
        String normalized = stripIdentifierQuotes(tableName);
        return tableWhitelist.contains(normalized)
                || tableWhitelist.contains(normalized.toUpperCase(Locale.ROOT))
                || tableWhitelist.contains(normalized.toLowerCase(Locale.ROOT));
    }

    /**
     * 剥离标识符首尾的引用符（ANSI 双引号 / MySQL 反引号），中间部分原样保留
     * （PG {@code "a""b"} 的转义写法不做展开——白名单匹配归一化够用，不追求完整 unescape）。
     * 白名单配置条目与 SQL 提取的表名两侧统一走本方法。
     */
    public static String stripIdentifierQuotes(String name) {
        if (name == null) {
            return null;
        }
        int start = 0;
        int end = name.length();
        while (start < end && isQuoteChar(name.charAt(start))) {
            start++;
        }
        while (end > start && isQuoteChar(name.charAt(end - 1))) {
            end--;
        }
        return name.substring(start, end);
    }

    private static boolean isQuoteChar(char c) {
        return c == '"' || c == '`';
    }

    public String getStringParam(String key) {
        return params.get(key);
    }

    /** long 类型阈值；缺失返回默认值；存在但非法 fail-fast */
    public long getLongParam(String key, long defaultValue) {
        String v = params.get(key);
        if (v == null || v.isEmpty()) {
            return defaultValue;
        }
        try {
            return Long.parseLong(v.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("规则 " + ruleId + " 参数 " + key + " 非法数字值: " + v, e);
        }
    }

    /** int 类型阈值；缺失返回默认值；存在但非法 fail-fast */
    public int getIntParam(String key, int defaultValue) {
        return (int) getLongParam(key, defaultValue);
    }

    /** boolean 类型参数；缺失返回默认值；存在但非法 fail-fast */
    public boolean getBooleanParam(String key, boolean defaultValue) {
        String v = params.get(key);
        if (v == null || v.isEmpty()) {
            return defaultValue;
        }
        if ("true".equalsIgnoreCase(v.trim()) || "false".equalsIgnoreCase(v.trim())) {
            return Boolean.parseBoolean(v.trim());
        }
        throw new IllegalArgumentException("规则 " + ruleId + " 参数 " + key + " 非法布尔值: " + v);
    }

    @Override
    public String toString() {
        return "RuleConfig{ruleId='" + ruleId + "', level=" + level + ", shadow=" + shadow
                + ", enabled=" + enabled + ", governance=" + governance
                + ", tableWhitelist=" + tableWhitelist + ", params=" + params + '}';
    }
}
