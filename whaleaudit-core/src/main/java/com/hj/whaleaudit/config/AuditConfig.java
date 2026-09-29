package com.hj.whaleaudit.config;

import com.alibaba.druid.DbType;

/**
 * 全局审计配置（不可变；热加载时整体替换）。
 */
public final class AuditConfig {

    /** 解析失败处置动作 */
    public enum ParseFailAction {
        ALLOW,
        BLOCK
    }

    public static final int DEFAULT_CACHE_MAX_ENTRIES = 10000;
    public static final int DEFAULT_NEGATIVE_CACHE_MAX_ENTRIES = 1000;
    public static final int DEFAULT_NEGATIVE_CACHE_TTL_SECONDS = 300;

    private final boolean enabled;
    private final boolean shadow;
    private final DbType dbType;
    private final int cacheMaxEntries;
    private final int negativeCacheMaxEntries;
    private final int negativeCacheTtlSeconds;
    private final ParseFailAction parseFailAction;
    /** 配置版本号：每次成功加载/热加载递增，参与缓存键，热加载后缓存整体失效 */
    private final long configVersion;

    public AuditConfig(boolean enabled,
                       boolean shadow,
                       DbType dbType,
                       int cacheMaxEntries,
                       int negativeCacheMaxEntries,
                       int negativeCacheTtlSeconds,
                       ParseFailAction parseFailAction,
                       long configVersion) {
        this.enabled = enabled;
        this.shadow = shadow;
        this.dbType = dbType;
        this.cacheMaxEntries = cacheMaxEntries;
        this.negativeCacheMaxEntries = negativeCacheMaxEntries;
        this.negativeCacheTtlSeconds = negativeCacheTtlSeconds;
        this.parseFailAction = parseFailAction;
        this.configVersion = configVersion;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public boolean isShadow() {
        return shadow;
    }

    public DbType getDbType() {
        return dbType;
    }

    public int getCacheMaxEntries() {
        return cacheMaxEntries;
    }

    public int getNegativeCacheMaxEntries() {
        return negativeCacheMaxEntries;
    }

    public int getNegativeCacheTtlSeconds() {
        return negativeCacheTtlSeconds;
    }

    public ParseFailAction getParseFailAction() {
        return parseFailAction;
    }

    public long getConfigVersion() {
        return configVersion;
    }

    @Override
    public String toString() {
        return "AuditConfig{enabled=" + enabled + ", shadow=" + shadow + ", dbType=" + dbType
                + ", cacheMaxEntries=" + cacheMaxEntries + ", negativeCacheMaxEntries=" + negativeCacheMaxEntries
                + ", negativeCacheTtlSeconds=" + negativeCacheTtlSeconds
                + ", parseFailAction=" + parseFailAction + ", configVersion=" + configVersion + '}';
    }
}
