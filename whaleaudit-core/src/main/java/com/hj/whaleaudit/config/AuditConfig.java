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

    /**
     * 运行环境（G1 fail-closed 防护）。
     * 配置键 whale.audit.env：dev / test / prod（大小写不敏感）；
     * 缺省按 prod（保守口径）；无法识别的值按 prod 处理并 WARN。
     */
    public enum Env {
        DEV,
        TEST,
        PROD
    }

    public static final int DEFAULT_CACHE_MAX_ENTRIES = 10000;
    public static final int DEFAULT_NEGATIVE_CACHE_MAX_ENTRIES = 1000;
    public static final int DEFAULT_NEGATIVE_CACHE_TTL_SECONDS = 300;

    private final boolean enabled;
    private final boolean shadow;
    private final Env env;
    private final DbType dbType;
    private final int cacheMaxEntries;
    private final int negativeCacheMaxEntries;
    private final int negativeCacheTtlSeconds;
    private final ParseFailAction parseFailAction;
    /** 周期指标汇总日志开关（F5）：false 时 filter 不调度汇总线程 */
    private final boolean summaryLogEnabled;
    /** 配置版本号：仅在配置内容真实变化时递增，参与缓存键，热加载内容变化后缓存整体失效 */
    private final long configVersion;

    public AuditConfig(boolean enabled,
                       boolean shadow,
                       Env env,
                       DbType dbType,
                       int cacheMaxEntries,
                       int negativeCacheMaxEntries,
                       int negativeCacheTtlSeconds,
                       ParseFailAction parseFailAction,
                       long configVersion) {
        this(enabled, shadow, env, dbType, cacheMaxEntries, negativeCacheMaxEntries,
                negativeCacheTtlSeconds, parseFailAction, true, configVersion);
    }

    public AuditConfig(boolean enabled,
                       boolean shadow,
                       Env env,
                       DbType dbType,
                       int cacheMaxEntries,
                       int negativeCacheMaxEntries,
                       int negativeCacheTtlSeconds,
                       ParseFailAction parseFailAction,
                       boolean summaryLogEnabled,
                       long configVersion) {
        this.enabled = enabled;
        this.shadow = shadow;
        this.env = env == null ? Env.PROD : env;
        this.dbType = dbType;
        this.cacheMaxEntries = cacheMaxEntries;
        this.negativeCacheMaxEntries = negativeCacheMaxEntries;
        this.negativeCacheTtlSeconds = negativeCacheTtlSeconds;
        this.parseFailAction = parseFailAction;
        this.summaryLogEnabled = summaryLogEnabled;
        this.configVersion = configVersion;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public boolean isShadow() {
        return shadow;
    }

    public Env getEnv() {
        return env;
    }

    /**
     * 阻断是否真实生效（error 级规则会真正抛 SQLException）。
     * env=prod 恒为 false（prod 强制 shadow=true，G1 fail-closed）。
     */
    public boolean isBlockingEffective() {
        return !shadow && env != Env.PROD;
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

    public boolean isSummaryLogEnabled() {
        return summaryLogEnabled;
    }

    public long getConfigVersion() {
        return configVersion;
    }

    @Override
    public String toString() {
        return "AuditConfig{enabled=" + enabled + ", shadow=" + shadow + ", env=" + env + ", dbType=" + dbType
                + ", cacheMaxEntries=" + cacheMaxEntries + ", negativeCacheMaxEntries=" + negativeCacheMaxEntries
                + ", negativeCacheTtlSeconds=" + negativeCacheTtlSeconds
                + ", parseFailAction=" + parseFailAction + ", summaryLogEnabled=" + summaryLogEnabled
                + ", configVersion=" + configVersion + '}';
    }
}
