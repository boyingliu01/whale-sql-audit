package io.github.boyingliu01.whaleaudit.api;

import java.util.Collections;
import java.util.Map;
import java.util.Set;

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
                ? Collections.<String>emptySet() : Collections.unmodifiableSet(tableWhitelist);
        this.params = params == null
                ? Collections.<String, String>emptyMap() : Collections.unmodifiableMap(params);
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

    /** 表名是否在白名单内（大小写不敏感） */
    public boolean isTableWhitelisted(String tableName) {
        if (tableName == null || tableWhitelist.isEmpty()) {
            return false;
        }
        return tableWhitelist.contains(tableName)
                || tableWhitelist.contains(tableName.toUpperCase())
                || tableWhitelist.contains(tableName.toLowerCase());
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
