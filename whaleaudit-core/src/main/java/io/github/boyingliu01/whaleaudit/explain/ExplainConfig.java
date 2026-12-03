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

    /** EXPLAIN 查询超时秒数（ADR-005）：0 = 驱动默认；1..86400。 */
    public static final String KEY_QUERY_TIMEOUT_SECONDS = PREFIX + "query-timeout-seconds";
    /** 熔断：连续失败多少次进入 OPEN（issue #65）。 */
    public static final String KEY_CIRCUIT_FAILURE_THRESHOLD = PREFIX + "circuit-failure-threshold";
    /** 熔断：首次退避毫秒数（issue #65）。 */
    public static final String KEY_CIRCUIT_INITIAL_BACKOFF_MILLIS = PREFIX + "circuit-initial-backoff-millis";
    /** 熔断：退避上限毫秒数（issue #65）。 */
    public static final String KEY_CIRCUIT_MAX_BACKOFF_MILLIS = PREFIX + "circuit-max-backoff-millis";

    /** WH009 全表扫描告警的行数阈值（REQ-004）。 */
    public static final String KEY_RULE_FULL_SCAN_ROWS_THRESHOLD = PREFIX + "rule.full-scan-rows-threshold";

    /** 唯一支持的方言（DR-001：MySQL 做深，其余显式不支持，不静默降级）。 */
    public static final String DEFAULT_DIALECT = "mysql";
    public static final int DEFAULT_SAMPLE_THRESHOLD = 10;
    public static final int DEFAULT_RATE_LIMIT_PER_SECOND = 10;
    public static final int DEFAULT_QUEUE_SIZE = 1024;
    public static final long DEFAULT_CACHE_TTL_SECONDS = 300L;
    public static final int DEFAULT_CACHE_MAX_ENTRIES = 2000;
    public static final long DEFAULT_NEGATIVE_MEMORY_TTL_SECONDS = 1800L;
    public static final int DEFAULT_MAX_TRACKED_FINGERPRINTS = 10000;
    /** WH009 全表扫描告警行数阈值默认值（保守：小表全扫不告警）。 */
    public static final long DEFAULT_FULL_SCAN_ROWS_THRESHOLD = 10_000L;

    /** 熔断默认值：与原编译期常量一致（设计 §3.3.1），改默认可覆盖但须同 PR 说明。 */
    public static final int DEFAULT_CIRCUIT_FAILURE_THRESHOLD =
            PlanCollectionCircuitBreaker.FAILURE_THRESHOLD;
    public static final long DEFAULT_CIRCUIT_INITIAL_BACKOFF_MILLIS =
            PlanCollectionCircuitBreaker.DEFAULT_INITIAL_BACKOFF_MILLIS;
    public static final long DEFAULT_CIRCUIT_MAX_BACKOFF_MILLIS =
            PlanCollectionCircuitBreaker.DEFAULT_MAX_BACKOFF_MILLIS;

    private final boolean enabled;
    private final boolean corroborate;
    private final String dialect;
    private final boolean dialectExplicit;
    private final int sampleThreshold;
    private final int rateLimitPerSecond;
    private final int queueSize;
    private final long cacheTtlSeconds;
    private final int cacheMaxEntries;
    private final long negativeMemoryTtlSeconds;
    private final int maxTrackedFingerprints;
    /** WH009 全表扫描行数阈值。 */
    private final long fullScanRowsThreshold;
    /** EXPLAIN 查询超时（值 + 是否非法，ADR-005）。 */
    private final ExplainConfigValues.QueryTimeout queryTimeout;
    /** 熔断：连续失败阈值（issue #65）。 */
    private final int circuitFailureThreshold;
    /** 熔断：首次退避毫秒。 */
    private final long circuitInitialBackoffMillis;
    /** 熔断：退避上限毫秒。 */
    private final long circuitMaxBackoffMillis;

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
        this.dialectExplicit = v.dialectExplicit;
        this.sampleThreshold = v.sampleThreshold;
        this.rateLimitPerSecond = v.rateLimitPerSecond;
        this.queueSize = v.queueSize;
        this.cacheTtlSeconds = v.cacheTtlSeconds;
        this.cacheMaxEntries = v.cacheMaxEntries;
        this.negativeMemoryTtlSeconds = v.negativeMemoryTtlSeconds;
        this.maxTrackedFingerprints = v.maxTrackedFingerprints;
        this.fullScanRowsThreshold = v.fullScanRowsThreshold;
        this.queryTimeout = v.queryTimeout;
        this.circuitFailureThreshold = v.circuitFailureThreshold;
        this.circuitInitialBackoffMillis = v.circuitInitialBackoffMillis;
        this.circuitMaxBackoffMillis = v.circuitMaxBackoffMillis;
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
        b.enabled(ExplainConfigValues.readBoolean(props, KEY_ENABLED, false));
        b.corroborate(ExplainConfigValues.readBoolean(props, KEY_CORROBORATE, false));
        applyDialect(b, props);
        b.sampleThreshold(ExplainConfigValues.readPositiveInt(props, KEY_SAMPLE_THRESHOLD, DEFAULT_SAMPLE_THRESHOLD));
        b.rateLimitPerSecond(ExplainConfigValues.readPositiveInt(props, KEY_RATE_LIMIT, DEFAULT_RATE_LIMIT_PER_SECOND));
        b.queueSize(ExplainConfigValues.readPositiveInt(props, KEY_QUEUE_SIZE, DEFAULT_QUEUE_SIZE));
        b.cacheTtlSeconds(ExplainConfigValues.readPositiveLong(props, KEY_CACHE_TTL_SECONDS, DEFAULT_CACHE_TTL_SECONDS));
        b.cacheMaxEntries(ExplainConfigValues.readPositiveInt(props, KEY_CACHE_MAX_ENTRIES, DEFAULT_CACHE_MAX_ENTRIES));
        b.negativeMemoryTtlSeconds(ExplainConfigValues.readPositiveLong(props, KEY_NEGATIVE_MEMORY_TTL_SECONDS,
                DEFAULT_NEGATIVE_MEMORY_TTL_SECONDS));
        b.maxTrackedFingerprints(ExplainConfigValues.readPositiveInt(props, KEY_MAX_TRACKED_FINGERPRINTS,
                DEFAULT_MAX_TRACKED_FINGERPRINTS));
        b.fullScanRowsThreshold(ExplainConfigValues.readPositiveLong(props, KEY_RULE_FULL_SCAN_ROWS_THRESHOLD,
                DEFAULT_FULL_SCAN_ROWS_THRESHOLD));
        b.queryTimeout(ExplainConfigValues.readQueryTimeoutSeconds(props, KEY_QUERY_TIMEOUT_SECONDS));
        b.circuitFailureThreshold(ExplainConfigValues.readPositiveInt(props, KEY_CIRCUIT_FAILURE_THRESHOLD,
                DEFAULT_CIRCUIT_FAILURE_THRESHOLD));
        b.circuitInitialBackoffMillis(ExplainConfigValues.readPositiveLong(props,
                KEY_CIRCUIT_INITIAL_BACKOFF_MILLIS, DEFAULT_CIRCUIT_INITIAL_BACKOFF_MILLIS));
        b.circuitMaxBackoffMillis(ExplainConfigValues.readPositiveLong(props,
                KEY_CIRCUIT_MAX_BACKOFF_MILLIS, DEFAULT_CIRCUIT_MAX_BACKOFF_MILLIS));
        return b.build();
    }

    /**
     * 应用方言配置（ADR-004）。
     *
     * <p>方言「显式与否」必须与「显式值」分开记录：{@link #getDialect()} 在未配置时
     * 也返回 {@code mysql}，若不留标志，「运维没写」与「运维明确写了 mysql」便无法区分
     * —— 前者应跟随 {@code AuditConfig.dbType}（真正的库是什么就采什么），后者才是
     * 运维的明确意图。装配期解析有效方言时必须知道这个区别，否则 PG 部署会被
     * 默认值拖回 MySQL。</p>
     *
     * <p>未配置时<b>不调用</b> {@link Builder#dialect(String)}：调用即视为显式，
     * 那会把「没写」误记成「写了 mysql」。</p>
     *
     * <p><b>为什么这里用 {@code raw()} 而超时项用 {@code lookupIgnoreCase}</b>：
     * 两者的「空白」含义不同，刻意不对称。方言留空白（{@code explain.dialect=   }）
     * 视为<b>没写</b>，随 {@code AuditConfig.dbType} 走——运维手滑多打了空格不该
     * 把库判成「不支持」；而超时键留空白视为<b>非法</b>（计数 + 告警），因为该键一旦
     * 出现就说明运维想设置超时，写了空白是配置错误，必须让运维看见。
     * 键名大小写不敏感与 trim 两项语义两者一致（{@code raw()} 正是
     * {@code lookupIgnoreCase} + trim + 空白归 null）。</p>
     *
     * @param b     目标 Builder
     * @param props 配置源（此处必非 null）
     */
    private static void applyDialect(Builder b, Properties props) {
        String rawDialect = ExplainConfigValues.raw(props, KEY_DIALECT);
        if (rawDialect != null) {
            b.dialect(rawDialect);
        }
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

    /**
     * 方言是否被<b>显式</b>配置过（ADR-004）。
     *
     * <p>为什么需要这个标志：{@link #getDialect()} 在未配置时也返回 {@code mysql}，
     * 于是「运维没写」与「运维明确写了 mysql」变得无法区分。前者应跟随
     * {@code AuditConfig.dbType}（真正的库是什么就采什么），后者才是运维的明确意图。
     * 装配期解析有效方言时必须知道这个区别，否则 PG 部署会被默认值拖回 MySQL。</p>
     *
     * @return true=显式配置过方言
     */
    public boolean isDialectExplicit() {
        return dialectExplicit;
    }

    /**
     * EXPLAIN 查询超时秒数（ADR-005）。
     *
     * @return 秒数；0 表示「不设超时，沿用驱动默认」，非法值也回落为 0
     */
    public int getQueryTimeoutSeconds() {
        return queryTimeout.seconds();
    }

    /**
     * 查询超时配置是否非法（需要计数 + 告警）。
     *
     * @return true=配置非法
     */
    public boolean isQueryTimeoutInvalid() {
        return queryTimeout.isInvalid();
    }

    /**
     * 非法的超时配置原值（<b>未 trim</b>、截断到 32 字符），供告警文案使用。
     *
     * @return 原值；未非法时为空串
     */
    public String getQueryTimeoutInvalidText() {
        return queryTimeout.rawText();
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

    /** WH009 全表扫描告警的行数阈值（默认 10000）。 */
    /** 熔断连续失败阈值（issue #65：此前为编译期常量，无覆盖路径）。 */
    public int getCircuitFailureThreshold() {
        return circuitFailureThreshold;
    }

    /** 熔断首次退避毫秒。 */
    public long getCircuitInitialBackoffMillis() {
        return circuitInitialBackoffMillis;
    }

    /** 熔断退避上限毫秒。 */
    public long getCircuitMaxBackoffMillis() {
        return circuitMaxBackoffMillis;
    }

    public long getFullScanRowsThreshold() {
        return fullScanRowsThreshold;
    }

    /**
     * 调试用文本表示。
     *
     * <p><b>不是对外契约</b>：本方法只在排障时被人工阅读，没有任何调用方把它写进日志、
     * 指标或报告（因此字段增删不会改变任何外部可观测输出）。字段里只有配置项与布尔标志，
     * 不含 SQL 文本与字面量（HC-4）。</p>
     */
    @Override
    public String toString() {
        return "ExplainConfig{enabled=" + enabled + ", corroborate=" + corroborate
                + ", dialect='" + dialect + "', dialectExplicit=" + dialectExplicit
                + ", sampleThreshold=" + sampleThreshold
                + ", rateLimitPerSecond=" + rateLimitPerSecond + ", queueSize=" + queueSize
                + ", cacheTtlSeconds=" + cacheTtlSeconds + ", cacheMaxEntries=" + cacheMaxEntries
                + ", negativeMemoryTtlSeconds=" + negativeMemoryTtlSeconds
                + ", maxTrackedFingerprints=" + maxTrackedFingerprints
                + ", fullScanRowsThreshold=" + fullScanRowsThreshold
                + ", queryTimeoutSeconds=" + queryTimeout.seconds()
                + ", queryTimeoutInvalid=" + queryTimeout.isInvalid() + '}';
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
        private boolean dialectExplicit;
        private int sampleThreshold = DEFAULT_SAMPLE_THRESHOLD;
        private int rateLimitPerSecond = DEFAULT_RATE_LIMIT_PER_SECOND;
        private int queueSize = DEFAULT_QUEUE_SIZE;
        private long cacheTtlSeconds = DEFAULT_CACHE_TTL_SECONDS;
        private int cacheMaxEntries = DEFAULT_CACHE_MAX_ENTRIES;
        private long negativeMemoryTtlSeconds = DEFAULT_NEGATIVE_MEMORY_TTL_SECONDS;
        private int maxTrackedFingerprints = DEFAULT_MAX_TRACKED_FINGERPRINTS;
        private long fullScanRowsThreshold = DEFAULT_FULL_SCAN_ROWS_THRESHOLD;
        private ExplainConfigValues.QueryTimeout queryTimeout = ExplainConfigValues.QueryTimeout.valid(0);
        private int circuitFailureThreshold = DEFAULT_CIRCUIT_FAILURE_THRESHOLD;
        private long circuitInitialBackoffMillis = DEFAULT_CIRCUIT_INITIAL_BACKOFF_MILLIS;
        private long circuitMaxBackoffMillis = DEFAULT_CIRCUIT_MAX_BACKOFF_MILLIS;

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

        /**
         * 设置方言；<b>显式调用即视为「运维明确指定」</b>（{@code dialectExplicit=true}）。
         *
         * <p>null/空白视为默认 mysql，避免 null 传播到采集侧的方言判定。
         * 注意空白串<b>不</b>算显式配置：那是「写了但没写对」，与「没写」同义。</p>
         *
         * <p><b>没有覆盖链</b>：本 Builder 不提供「清除方言」的方法，
         * 因此 {@code dialectExplicit} 一旦置 true 就保持 true，
         * {@code dialect("pg").dialect("  ")} 会<b>保留</b>先前写入的 pg
         * （空白串直接返回，不做任何修改），而不是把它清回 mysql。
         * 这与「显式调用即视为运维明确指定」的语义一致：
         * 只有「压根没调用过 dialect(...)」才是不显式。</p>
         *
         * @param dialect 方言名
         * @return 本 Builder
         */
        public Builder dialect(String dialect) {
            String normalized = dialect == null ? "" : dialect.trim();
            if (normalized.isEmpty()) {
                return this;
            }
            this.dialect = normalized.toLowerCase(Locale.ROOT);
            this.dialectExplicit = true;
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

        /**
         * WH009 全表扫描行数阈值；{@code <= 0} 时收敛为默认值（fail-safe，避免 0 行误报）。
         */
        public Builder fullScanRowsThreshold(long fullScanRowsThreshold) {
            this.fullScanRowsThreshold = fullScanRowsThreshold > 0L
                    ? fullScanRowsThreshold : DEFAULT_FULL_SCAN_ROWS_THRESHOLD;
            return this;
        }

        /**
         * 设置 EXPLAIN 查询超时（ADR-005）。
         *
         * @param queryTimeout 超时设置；null 视为「合法值 0（驱动默认）」
         * @return 本 Builder
         */
        /** 熔断：连续失败阈值（issue #65）。 */
        public Builder circuitFailureThreshold(int value) {
            this.circuitFailureThreshold = value;
            return this;
        }

        /** 熔断：首次退避毫秒（issue #65）。 */
        public Builder circuitInitialBackoffMillis(long value) {
            this.circuitInitialBackoffMillis = value;
            return this;
        }

        /** 熔断：退避上限毫秒（issue #65）。 */
        public Builder circuitMaxBackoffMillis(long value) {
            this.circuitMaxBackoffMillis = value;
            return this;
        }

        public Builder queryTimeout(ExplainConfigValues.QueryTimeout queryTimeout) {
            this.queryTimeout = queryTimeout == null
                    ? ExplainConfigValues.QueryTimeout.valid(0) : queryTimeout;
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
        private final boolean dialectExplicit;
        private final int sampleThreshold;
        private final int rateLimitPerSecond;
        private final int queueSize;
        private final long cacheTtlSeconds;
        private final int cacheMaxEntries;
        private final long negativeMemoryTtlSeconds;
        private final int maxTrackedFingerprints;
        private final long fullScanRowsThreshold;
        private final ExplainConfigValues.QueryTimeout queryTimeout;
        private final int circuitFailureThreshold;
        private final long circuitInitialBackoffMillis;
        private final long circuitMaxBackoffMillis;

        private Values(Builder b) {
            this.enabled = b.enabled;
            this.corroborate = b.corroborate;
            this.dialect = b.dialect;
            this.dialectExplicit = b.dialectExplicit;
            this.sampleThreshold = b.sampleThreshold;
            this.rateLimitPerSecond = b.rateLimitPerSecond;
            this.queueSize = b.queueSize;
            this.cacheTtlSeconds = b.cacheTtlSeconds;
            this.cacheMaxEntries = b.cacheMaxEntries;
            this.negativeMemoryTtlSeconds = b.negativeMemoryTtlSeconds;
            this.maxTrackedFingerprints = b.maxTrackedFingerprints;
            this.fullScanRowsThreshold = b.fullScanRowsThreshold;
            this.queryTimeout = b.queryTimeout;
            this.circuitFailureThreshold = b.circuitFailureThreshold;
            this.circuitInitialBackoffMillis = b.circuitInitialBackoffMillis;
            this.circuitMaxBackoffMillis = b.circuitMaxBackoffMillis;
        }
    }
}
