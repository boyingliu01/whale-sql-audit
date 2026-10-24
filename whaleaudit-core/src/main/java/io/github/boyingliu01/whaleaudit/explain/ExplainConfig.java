package io.github.boyingliu01.whaleaudit.explain;

import java.util.Locale;
import java.util.Properties;

/**
 * 执行计划采集配置（不可变，全部字段带默认值，<b>默认关闭</b>）。
 *
 * <p><b>为什么用 Builder 而不是一个 10 参构造器</b>：本类有 10 个配置项，
 * 若堆成构造器会重演 {@code AuditConfig} 的 11 参构造器问题（该项目唯一的
 * 参数个数豁免条目）。Builder 让调用点自解释
 * （{@code builder().enabled(true).sampleThreshold(5)}），
 * 也避免了「同类型 boolean 参数相邻导致传错顺序」的经典缺陷。</p>
 *
 * <p><b>为什么 {@link #fromProperties(Properties)} 对非法值只回落默认、绝不抛异常</b>
 * （REQ-E6 明确要求，与 {@code RuleConfigLoader} 的 fail-fast 口径刻意不同）：
 * 计划采集是<b>旁路增强能力</b>，不是审计正确性的必要条件。
 * 若配置写错就阻断 Filter 初始化，等于让一个「默认关闭的可选特性」把整个审计链路拖垮 ——
 * 这是拿主流程的可用性为配置笔误买单。反之，回落默认值（关闭/保守参数）的最坏结果是
 * 「特性没生效」，与用户本来就没配置几乎等价，风险完全可控。
 * 因此本方法遵循 fail-safe：<b>缺失 → 默认值；非法 → 默认值；绝不抛异常</b>。
 * 非法值的告警不在这里打（本方法可能被测试/离线工具批量调用），
 * 由调用方按需记一次 WARN，避免日志刷屏。</p>
 */
public final class ExplainConfig {

    /** 配置键前缀（设计 §6）。 */
    public static final String PREFIX = "whale.audit.explain.";

    public static final String KEY_ENABLED = PREFIX + "enabled";
    public static final String KEY_CORROBORATE = PREFIX + "corroborate";
    public static final String KEY_DIALECT = PREFIX + "dialect";
    public static final String KEY_SAMPLE_THRESHOLD = PREFIX + "sample-threshold";
    public static final String KEY_RATE_LIMIT = PREFIX + "rate-limit";
    public static final String KEY_QUEUE_SIZE = PREFIX + "queue-size";
    public static final String KEY_CACHE_TTL_SECONDS = PREFIX + "cache-ttl-seconds";
    public static final String KEY_CACHE_MAX_ENTRIES = PREFIX + "cache-max-entries";
    public static final String KEY_NEGATIVE_MEMORY_TTL_SECONDS = PREFIX + "negative-memory-ttl-seconds";
    public static final String KEY_MAX_TRACKED_FINGERPRINTS = PREFIX + "max-tracked-fingerprints";

    /** 唯一支持的方言（DR-001：MySQL 做深，其余显式不支持，不静默降级）。 */
    public static final String DEFAULT_DIALECT = "mysql";
    public static final int DEFAULT_SAMPLE_THRESHOLD = 10;
    public static final int DEFAULT_RATE_LIMIT_PER_SECOND = 10;
    public static final int DEFAULT_QUEUE_SIZE = 1024;
    public static final long DEFAULT_CACHE_TTL_SECONDS = 300L;
    public static final int DEFAULT_CACHE_MAX_ENTRIES = 2000;
    public static final long DEFAULT_NEGATIVE_MEMORY_TTL_SECONDS = 1800L;
    public static final int DEFAULT_MAX_TRACKED_FINGERPRINTS = 10000;

    private final boolean enabled;
    private final boolean corroborate;
    private final String dialect;
    private final int sampleThreshold;
    private final int rateLimitPerSecond;
    private final int queueSize;
    private final long cacheTtlSeconds;
    private final int cacheMaxEntries;
    private final long negativeMemoryTtlSeconds;
    private final int maxTrackedFingerprints;

    /**
     * 从 Builder 快照构造（唯一构造入口）。
     *
     * <p>用 {@link Values} 而不是逐字段入参：本类有 10 个配置项，摊平会触发
     * Checkstyle {@code ParameterNumberCheck}（max=10）。快照同时把「构建时就地固定」
     * 语义写进类型系统 —— 调用方永远拿不到可变引用。</p>
     */
    private ExplainConfig(Values v) {
        this.enabled = v.enabled;
        this.corroborate = v.corroborate;
        this.dialect = v.dialect;
        this.sampleThreshold = v.sampleThreshold;
        this.rateLimitPerSecond = v.rateLimitPerSecond;
        this.queueSize = v.queueSize;
        this.cacheTtlSeconds = v.cacheTtlSeconds;
        this.cacheMaxEntries = v.cacheMaxEntries;
        this.negativeMemoryTtlSeconds = v.negativeMemoryTtlSeconds;
        this.maxTrackedFingerprints = v.maxTrackedFingerprints;
    }

    public static Builder builder() {
        return new Builder();
    }

    /**
     * 从 {@code whale.audit.explain.*} 前缀的 Properties 构建配置，<b>fail-safe</b>。
     *
     * <p>逐键独立解析：某一个键非法只影响它自己，其余键照常生效 ——
     * 避免「一个笔误把用户显式开启的其他配置一并回滚」。
     * 键名大小写不敏感（{@code Properties} 的常见书写差异），值一律 trim。</p>
     *
     * @param props 配置源，可为 null（等同全部缺失）
     * @return 永不为 null 的配置对象
     */
    public static ExplainConfig fromProperties(Properties props) {
        Builder b = builder();
        if (props == null) {
            return b.build();
        }
        b.enabled(readBoolean(props, KEY_ENABLED, false));
        b.corroborate(readBoolean(props, KEY_CORROBORATE, false));
        b.dialect(readDialect(props));
        b.sampleThreshold(readPositiveInt(props, KEY_SAMPLE_THRESHOLD, DEFAULT_SAMPLE_THRESHOLD));
        b.rateLimitPerSecond(readPositiveInt(props, KEY_RATE_LIMIT, DEFAULT_RATE_LIMIT_PER_SECOND));
        b.queueSize(readPositiveInt(props, KEY_QUEUE_SIZE, DEFAULT_QUEUE_SIZE));
        b.cacheTtlSeconds(readPositiveLong(props, KEY_CACHE_TTL_SECONDS, DEFAULT_CACHE_TTL_SECONDS));
        b.cacheMaxEntries(readPositiveInt(props, KEY_CACHE_MAX_ENTRIES, DEFAULT_CACHE_MAX_ENTRIES));
        b.negativeMemoryTtlSeconds(readPositiveLong(props, KEY_NEGATIVE_MEMORY_TTL_SECONDS,
                DEFAULT_NEGATIVE_MEMORY_TTL_SECONDS));
        b.maxTrackedFingerprints(readPositiveInt(props, KEY_MAX_TRACKED_FINGERPRINTS,
                DEFAULT_MAX_TRACKED_FINGERPRINTS));
        return b.build();
    }

    /**
     * 取原始值：键名大小写不敏感 + trim；空白视为未配置（返回 null）。
     * 单独成方法是为了让「缺失」与「非法」在内层解析里共用同一条默认值出口。
     */
    private static String raw(Properties props, String key) {
        String value = lookupIgnoreCase(props, key);
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /**
     * 键名大小写不敏感的查找。
     *
     * <p>为什么需要：{@link Properties} 的键通常大小写敏感，但运维书写
     * （YAML 转 properties、环境变量回灌）常混用大小写，直接 {@code getProperty}
     * 会静默取不到值 —— 而「取不到」在这里意味着配置被无视，属难以发现的故障。</p>
     */
    private static String lookupIgnoreCase(Properties props, String key) {
        String value = props.getProperty(key);
        if (value != null) {
            return value;
        }
        for (String name : props.stringPropertyNames()) {
            if (key.equalsIgnoreCase(name)) {
                return props.getProperty(name);
            }
        }
        return null;
    }

    /** 布尔：仅接受 true/false（大小写不敏感）；其他写法一律回落默认（fail-safe）。 */
    private static boolean readBoolean(Properties props, String key, boolean defaultValue) {
        String value = raw(props, key);
        if (value == null) {
            return defaultValue;
        }
        if ("true".equalsIgnoreCase(value)) {
            return true;
        }
        if ("false".equalsIgnoreCase(value)) {
            return false;
        }
        return defaultValue;
    }

    /** 正整数：非数字、<=0 一律回落默认（0 会让令牌桶/队列失去意义，属非法而非「禁用」）。 */
    private static int readPositiveInt(Properties props, String key, int defaultValue) {
        String value = raw(props, key);
        if (value == null) {
            return defaultValue;
        }
        try {
            int parsed = Integer.parseInt(value);
            return parsed > 0 ? parsed : defaultValue;
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    private static long readPositiveLong(Properties props, String key, long defaultValue) {
        String value = raw(props, key);
        if (value == null) {
            return defaultValue;
        }
        try {
            long parsed = Long.parseLong(value);
            return parsed > 0 ? parsed : defaultValue;
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    /**
     * 方言规范化：trim + 小写（{@code MySQL} 与 {@code mysql} 等价）。
     * 本期<b>不在此处做「仅支持 mysql」的校验</b>：不支持的方言必须在采集侧
     * 显式计 {@code planUnsupportedDialect} 并一次性 WARN（HC-4「不得静默降级」），
     * 若在这里静默回落到 mysql，反而会把 PG/Oracle 的库当 MySQL 去解析，得到错误的「无计划」。
     */
    private static String readDialect(Properties props) {
        String value = raw(props, KEY_DIALECT);
        return value == null ? DEFAULT_DIALECT : value.toLowerCase(Locale.ROOT);
    }

    /** 总开关；默认 false（AC-1：关闭时与 v0.3.4 行为完全一致）。 */
    public boolean isEnabled() {
        return enabled;
    }

    /** 是否用计划佐证 WH006（默认 false，§5.1.2-1 要求显式开启）。 */
    public boolean isCorroborate() {
        return corroborate;
    }

    /** 采集方言，已规范化小写；默认 {@code mysql}。仅接受 mysql（mariadb 同义）由采集侧判定。 */
    public String getDialect() {
        return dialect;
    }

    /** 同一指纹出现 N 次才采样（默认 10）—— 只对高频 SQL 付采集成本。 */
    public int getSampleThreshold() {
        return sampleThreshold;
    }

    /** 令牌桶限流：每秒最大 EXPLAIN 次数（默认 10）。 */
    public int getRateLimitPerSecond() {
        return rateLimitPerSecond;
    }

    /** 采集队列容量（默认 1024），满则丢弃并计数，绝不阻塞主路径。 */
    public int getQueueSize() {
        return queueSize;
    }

    /** 计划缓存 TTL 秒（默认 300）。 */
    public long getCacheTtlSeconds() {
        return cacheTtlSeconds;
    }

    /** 计划缓存容量（默认 2000，LRU）。 */
    public int getCacheMaxEntries() {
        return cacheMaxEntries;
    }

    /** 悲观记忆 TTL 秒（默认 1800）；必须大于缓存 TTL 才能保证「同一份缓存计划不会时而降级时而不降级」（AC-8）。 */
    public long getNegativeMemoryTtlSeconds() {
        return negativeMemoryTtlSeconds;
    }

    /** 指纹计数表容量上限（默认 10000），溢出时分批淘汰。 */
    public int getMaxTrackedFingerprints() {
        return maxTrackedFingerprints;
    }

    @Override
    public String toString() {
        return "ExplainConfig{enabled=" + enabled + ", corroborate=" + corroborate
                + ", dialect='" + dialect + "', sampleThreshold=" + sampleThreshold
                + ", rateLimitPerSecond=" + rateLimitPerSecond + ", queueSize=" + queueSize
                + ", cacheTtlSeconds=" + cacheTtlSeconds + ", cacheMaxEntries=" + cacheMaxEntries
                + ", negativeMemoryTtlSeconds=" + negativeMemoryTtlSeconds
                + ", maxTrackedFingerprints=" + maxTrackedFingerprints + '}';
    }

    /**
     * {@link ExplainConfig} 的构建器（所有 setter 均带默认值语义）。
     *
     * <p>非线程安全且有意一次性使用：每个调用点 {@code builder()...build()} 现建现用，
     * 不做复用，避免「共享 builder 被并发改写」的隐性缺陷。</p>
     */
    public static final class Builder {

        private boolean enabled;
        private boolean corroborate;
        private String dialect = DEFAULT_DIALECT;
        private int sampleThreshold = DEFAULT_SAMPLE_THRESHOLD;
        private int rateLimitPerSecond = DEFAULT_RATE_LIMIT_PER_SECOND;
        private int queueSize = DEFAULT_QUEUE_SIZE;
        private long cacheTtlSeconds = DEFAULT_CACHE_TTL_SECONDS;
        private int cacheMaxEntries = DEFAULT_CACHE_MAX_ENTRIES;
        private long negativeMemoryTtlSeconds = DEFAULT_NEGATIVE_MEMORY_TTL_SECONDS;
        private int maxTrackedFingerprints = DEFAULT_MAX_TRACKED_FINGERPRINTS;

        private Builder() {
        }

        public Builder enabled(boolean enabled) {
            this.enabled = enabled;
            return this;
        }

        public Builder corroborate(boolean corroborate) {
            this.corroborate = corroborate;
            return this;
        }

        /** null/空白视为默认 mysql，避免 null 传播到采集侧的方言判定。 */
        public Builder dialect(String dialect) {
            String normalized = dialect == null ? "" : dialect.trim();
            this.dialect = normalized.isEmpty() ? DEFAULT_DIALECT : normalized.toLowerCase(Locale.ROOT);
            return this;
        }

        public Builder sampleThreshold(int sampleThreshold) {
            this.sampleThreshold = sampleThreshold;
            return this;
        }

        public Builder rateLimitPerSecond(int rateLimitPerSecond) {
            this.rateLimitPerSecond = rateLimitPerSecond;
            return this;
        }

        public Builder queueSize(int queueSize) {
            this.queueSize = queueSize;
            return this;
        }

        public Builder cacheTtlSeconds(long cacheTtlSeconds) {
            this.cacheTtlSeconds = cacheTtlSeconds;
            return this;
        }

        public Builder cacheMaxEntries(int cacheMaxEntries) {
            this.cacheMaxEntries = cacheMaxEntries;
            return this;
        }

        public Builder negativeMemoryTtlSeconds(long negativeMemoryTtlSeconds) {
            this.negativeMemoryTtlSeconds = negativeMemoryTtlSeconds;
            return this;
        }

        public Builder maxTrackedFingerprints(int maxTrackedFingerprints) {
            this.maxTrackedFingerprints = maxTrackedFingerprints;
            return this;
        }

        public ExplainConfig build() {
            // 只传一个快照对象而非 10 个参数：ExplainConfig 有 10 个字段，
            // 若摊成 10 参构造器会触发 Checkstyle ParameterNumberCheck（max=10），
            // 与 AuditConfig 的 11 参构造器问题同源。传快照既守住「参数个数」约束，
            // 又让 build() 与不可变语义自洽（快照在 build 瞬间固定，后续改 builder 无影响）。
            return new ExplainConfig(new Values(this));
        }
    }

    /**
     * Builder 值的不可变快照（唯一用途：把 {@link ExplainConfig} 的 10 个字段
     * 从「10 个构造器参数」收敛成「1 个参数」，不触发 {@code ParameterNumberCheck}）。
     */
    private static final class Values {

        private final boolean enabled;
        private final boolean corroborate;
        private final String dialect;
        private final int sampleThreshold;
        private final int rateLimitPerSecond;
        private final int queueSize;
        private final long cacheTtlSeconds;
        private final int cacheMaxEntries;
        private final long negativeMemoryTtlSeconds;
        private final int maxTrackedFingerprints;

        private Values(Builder b) {
            this.enabled = b.enabled;
            this.corroborate = b.corroborate;
            this.dialect = b.dialect;
            this.sampleThreshold = b.sampleThreshold;
            this.rateLimitPerSecond = b.rateLimitPerSecond;
            this.queueSize = b.queueSize;
            this.cacheTtlSeconds = b.cacheTtlSeconds;
            this.cacheMaxEntries = b.cacheMaxEntries;
            this.negativeMemoryTtlSeconds = b.negativeMemoryTtlSeconds;
            this.maxTrackedFingerprints = b.maxTrackedFingerprints;
        }
    }
}
