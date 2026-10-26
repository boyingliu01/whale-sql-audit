package io.github.boyingliu01.whaleaudit.config;

import com.alibaba.druid.DbType;
import io.github.boyingliu01.whaleaudit.api.GovernanceMode;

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
    /** 全局治理模式（REQ-G1）：OFF 行为与 v0.1 一致；BASELINE 时未提升规则有效级别封顶 WARN */
    private final GovernanceMode governanceMode;
    /** 配置版本号：仅在配置内容真实变化时递增，参与缓存键，热加载内容变化后缓存整体失效 */
    private final long configVersion;

    /**
     * 归因与染色配置（v0.5.0）。
     *
     * <p>用组合而非继续加构造参数：{@code AuditConfig} 已有 11 个参数，
     * 归因是内聚的子领域（8 个开关），独立成 {@link AttributionConfig} 后，
     * 这里只多一个字段，既有构造器也不必再增加重载。
     * 永远非 {@code null}（缺省用全默认值），调用方无需判空。
     */
    private final AttributionConfig attributionConfig;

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
        this(enabled, shadow, env, dbType, cacheMaxEntries, negativeCacheMaxEntries,
                negativeCacheTtlSeconds, parseFailAction, summaryLogEnabled,
                GovernanceMode.OFF, configVersion);
    }

    // -@cs[ParameterNumberCheck] keep 11-param public ctor for 0.1 and 0.2 API compat, builder planned later
    public AuditConfig(boolean enabled,
                       boolean shadow,
                       Env env,
                       DbType dbType,
                       int cacheMaxEntries,
                       int negativeCacheMaxEntries,
                       int negativeCacheTtlSeconds,
                       ParseFailAction parseFailAction,
                       boolean summaryLogEnabled,
                       GovernanceMode governanceMode,
                       long configVersion) {
        this(enabled, shadow, env, dbType, cacheMaxEntries, negativeCacheMaxEntries,
                negativeCacheTtlSeconds, parseFailAction, summaryLogEnabled, governanceMode,
                configVersion, null);
    }

    /**
     * 完整构造（含归因配置）。
     *
     * <p>{@code attributionConfig} 传 {@code null} 时使用全默认值 —— 这样 0.4.x 的调用方
     * 无需改动即可继续工作，归因能力以「默认开启归因、默认关闭染色」的形态自动就位。
     *
     * @param attributionConfig 归因与染色配置；{@code null} 表示使用默认值
     */
    // -@cs[ParameterNumberCheck] 12 params is the readability ceiling; next addition must use a builder
    public AuditConfig(boolean enabled,
                       boolean shadow,
                       Env env,
                       DbType dbType,
                       int cacheMaxEntries,
                       int negativeCacheMaxEntries,
                       int negativeCacheTtlSeconds,
                       ParseFailAction parseFailAction,
                       boolean summaryLogEnabled,
                       GovernanceMode governanceMode,
                       long configVersion,
                       AttributionConfig attributionConfig) {
        this.enabled = enabled;
        this.shadow = shadow;
        this.env = env == null ? Env.PROD : env;
        this.dbType = dbType;
        this.cacheMaxEntries = cacheMaxEntries;
        this.negativeCacheMaxEntries = negativeCacheMaxEntries;
        this.negativeCacheTtlSeconds = negativeCacheTtlSeconds;
        this.parseFailAction = parseFailAction;
        this.summaryLogEnabled = summaryLogEnabled;
        this.governanceMode = governanceMode == null ? GovernanceMode.OFF : governanceMode;
        this.configVersion = configVersion;
        this.attributionConfig = attributionConfig == null ? new AttributionConfig() : attributionConfig;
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

    /** 全局治理模式（REQ-G1），缺省 OFF */
    public GovernanceMode getGovernanceMode() {
        return governanceMode;
    }

    public long getConfigVersion() {
        return configVersion;
    }

    /**
     * 归因与染色配置。永不为 {@code null}（未显式配置时为默认值）。
     *
     * @return 归因配置
     */
    public AttributionConfig getAttributionConfig() {
        return attributionConfig;
    }

    @Override
    public String toString() {
        return "AuditConfig{enabled=" + enabled + ", shadow=" + shadow + ", env=" + env + ", dbType=" + dbType
                + ", cacheMaxEntries=" + cacheMaxEntries + ", negativeCacheMaxEntries=" + negativeCacheMaxEntries
                + ", negativeCacheTtlSeconds=" + negativeCacheTtlSeconds
                + ", parseFailAction=" + parseFailAction + ", summaryLogEnabled=" + summaryLogEnabled
                + ", governanceMode=" + governanceMode
                + ", configVersion=" + configVersion
                + ", attribution=" + attributionConfig + '}';
    }
}
