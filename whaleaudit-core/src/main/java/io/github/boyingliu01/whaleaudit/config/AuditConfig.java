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

    /**
     * 病态 SQL 规模阈值默认值（D-07 / issue #50）。
     *
     * <p>D-07 复现样本为 268,931 B、20,000 个 {@code OR} 项的单条语句，Druid 解析时
     * 抛 {@code StackOverflowError}。字节上限取 256 KiB 留出余量；布尔项上限取 10,000
     * （复现样本的一半）；括号深度 200 覆盖正常的多表 JOIN 与子查询。三者任一超限即
     * 不解析、走 fail-open + 负缓存，并计入独立的 {@code OversizeSkipCount}。</p>
     *
     * <p>取值 {@code <= 0} 表示关闭该维度（只用于排障对照，不推荐生产关闭）。</p>
     */
    public static final int DEFAULT_MAX_SQL_BYTES = 256 * 1024;
    public static final int DEFAULT_MAX_BOOLEAN_TERMS = 10000;
    public static final int DEFAULT_MAX_PAREN_DEPTH = 200;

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

    /**
     * 应用名（REQ-003，配置键 {@code whale.audit.appName}）：例外四元组的应用身份维。
     * 未配置为 {@code null}——此时所有例外不生效（fail-closed，见 {@link ExemptionAppNameGuard}）。
     * 经 {@link Builder} 设置；既有 telescoping 构造器留空（null）以兼容存量调用方。
     */
    private final String appName;

    /** 病态 SQL 规模阈值（D-07 / issue #50）：超限不解析，直接 fail-open + 负缓存。 */
    private final int maxSqlBytes;
    private final int maxBooleanTerms;
    private final int maxParenDepth;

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
        this(new Builder()
                .enabled(enabled).shadow(shadow).env(env).dbType(dbType)
                .cacheMaxEntries(cacheMaxEntries).negativeCacheMaxEntries(negativeCacheMaxEntries)
                .negativeCacheTtlSeconds(negativeCacheTtlSeconds).parseFailAction(parseFailAction)
                .summaryLogEnabled(summaryLogEnabled).governanceMode(governanceMode)
                .configVersion(configVersion).attributionConfig(attributionConfig));
    }

    /**
     * 规范构造（Builder 唯一入口）：appName 经 {@link Builder} 设置，
     * 不再扩第 13 个构造参数（:110「next addition must use a builder」契约，REQ-003 / Fork6A）。
     * 既有 4 个 telescoping 公共构造器逐级 delegate 至此，appName 留空（null）兼容存量。
     */
    private AuditConfig(Builder b) {
        this.enabled = b.enabled;
        this.shadow = b.shadow;
        this.env = b.env == null ? Env.PROD : b.env;
        this.dbType = b.dbType;
        this.cacheMaxEntries = b.cacheMaxEntries;
        this.negativeCacheMaxEntries = b.negativeCacheMaxEntries;
        this.negativeCacheTtlSeconds = b.negativeCacheTtlSeconds;
        this.parseFailAction = b.parseFailAction;
        this.summaryLogEnabled = b.summaryLogEnabled;
        this.governanceMode = b.governanceMode == null ? GovernanceMode.OFF : b.governanceMode;
        this.configVersion = b.configVersion;
        this.attributionConfig = b.attributionConfig == null ? new AttributionConfig() : b.attributionConfig;
        this.appName = b.appName;
        this.maxSqlBytes = b.maxSqlBytes;
        this.maxBooleanTerms = b.maxBooleanTerms;
        this.maxParenDepth = b.maxParenDepth;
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

    /**
     * 应用名（REQ-003）。未配置 {@code whale.audit.appName} 时为 {@code null}，
     * 此时所有例外不生效（fail-closed，见 {@link ExemptionAppNameGuard}）。
     */
    public String getAppName() {
        return appName;
    }

    /** 单条 SQL 的 UTF-8 字节数上限（{@code <= 0} 表示不限；D-07 / issue #50）。 */
    public int getMaxSqlBytes() {
        return maxSqlBytes;
    }

    /** 单条 SQL 的 OR/IN/AND 布尔项数上限（{@code <= 0} 表示不限；D-07 / issue #50）。 */
    public int getMaxBooleanTerms() {
        return maxBooleanTerms;
    }

    /** 单条 SQL 的括号嵌套深度上限（{@code <= 0} 表示不限；D-07 / issue #50）。 */
    public int getMaxParenDepth() {
        return maxParenDepth;
    }

    @Override
    public String toString() {
        return "AuditConfig{enabled=" + enabled + ", shadow=" + shadow + ", env=" + env + ", dbType=" + dbType
                + ", cacheMaxEntries=" + cacheMaxEntries + ", negativeCacheMaxEntries=" + negativeCacheMaxEntries
                + ", negativeCacheTtlSeconds=" + negativeCacheTtlSeconds
                + ", parseFailAction=" + parseFailAction + ", summaryLogEnabled=" + summaryLogEnabled
                + ", governanceMode=" + governanceMode
                + ", configVersion=" + configVersion
                + ", appName=" + appName
                + ", maxSqlBytes=" + maxSqlBytes + ", maxBooleanTerms=" + maxBooleanTerms
                + ", maxParenDepth=" + maxParenDepth
                + ", attribution=" + attributionConfig + '}';
    }

    /** 创建 Builder（REQ-003：新增字段一律经 Builder，不再扩构造参数）。 */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * {@link AuditConfig} 构建器（Effective Java Item 2）。
     *
     * <p>默认值与既有构造器口径一致：env=null→PROD、governanceMode=null→OFF、
     * attributionConfig=null→默认、appName=null（未配置）。其余标量给出保守默认，
     * 生产加载器 {@code RuleConfigLoader.build()} 会显式设置全部字段。</p>
     */
    public static final class Builder {
        private boolean enabled = true;
        private boolean shadow = true;
        private Env env;
        private DbType dbType;
        private int cacheMaxEntries = DEFAULT_CACHE_MAX_ENTRIES;
        private int negativeCacheMaxEntries = DEFAULT_NEGATIVE_CACHE_MAX_ENTRIES;
        private int negativeCacheTtlSeconds = DEFAULT_NEGATIVE_CACHE_TTL_SECONDS;
        private ParseFailAction parseFailAction = ParseFailAction.ALLOW;
        private boolean summaryLogEnabled = true;
        private GovernanceMode governanceMode;
        private long configVersion;
        private AttributionConfig attributionConfig;
        private String appName;
        private int maxSqlBytes = DEFAULT_MAX_SQL_BYTES;
        private int maxBooleanTerms = DEFAULT_MAX_BOOLEAN_TERMS;
        private int maxParenDepth = DEFAULT_MAX_PAREN_DEPTH;

        public Builder enabled(boolean v) {
            this.enabled = v;
            return this;
        }

        public Builder shadow(boolean v) {
            this.shadow = v;
            return this;
        }

        public Builder env(Env v) {
            this.env = v;
            return this;
        }

        public Builder dbType(DbType v) {
            this.dbType = v;
            return this;
        }

        public Builder cacheMaxEntries(int v) {
            this.cacheMaxEntries = v;
            return this;
        }

        public Builder negativeCacheMaxEntries(int v) {
            this.negativeCacheMaxEntries = v;
            return this;
        }

        public Builder negativeCacheTtlSeconds(int v) {
            this.negativeCacheTtlSeconds = v;
            return this;
        }

        public Builder parseFailAction(ParseFailAction v) {
            this.parseFailAction = v;
            return this;
        }

        public Builder summaryLogEnabled(boolean v) {
            this.summaryLogEnabled = v;
            return this;
        }

        public Builder governanceMode(GovernanceMode v) {
            this.governanceMode = v;
            return this;
        }

        public Builder configVersion(long v) {
            this.configVersion = v;
            return this;
        }

        public Builder attributionConfig(AttributionConfig v) {
            this.attributionConfig = v;
            return this;
        }

        public Builder appName(String v) {
            this.appName = v;
            return this;
        }

        public Builder maxSqlBytes(int v) {
            this.maxSqlBytes = v;
            return this;
        }

        public Builder maxBooleanTerms(int v) {
            this.maxBooleanTerms = v;
            return this;
        }

        public Builder maxParenDepth(int v) {
            this.maxParenDepth = v;
            return this;
        }

        public AuditConfig build() {
            return new AuditConfig(this);
        }
    }
}
