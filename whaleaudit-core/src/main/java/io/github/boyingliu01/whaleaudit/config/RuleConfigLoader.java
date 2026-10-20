package io.github.boyingliu01.whaleaudit.config;

import com.alibaba.druid.DbType;
import io.github.boyingliu01.whaleaudit.api.GovernanceMode;
import io.github.boyingliu01.whaleaudit.api.RuleConfig;
import io.github.boyingliu01.whaleaudit.api.RuleGovernance;
import io.github.boyingliu01.whaleaudit.api.ViolationLevel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;

/**
 * 三级覆盖配置加载器。
 *
 * <p>优先级：classpath 默认（whale-audit.properties）
 * ← 外部文件（系统属性 {@code whale.audit.config.path} 指定）
 * ← JDBC 参数 Properties 同名键覆盖。</p>
 *
 * <p>非法值 fail-fast 抛 {@link IllegalArgumentException}；
 * {@link #reload()} 热加载失败时保留旧配置并返回 false。</p>
 */
public final class RuleConfigLoader {

    private static final Logger LOG = LoggerFactory.getLogger(RuleConfigLoader.class);

    public static final String DEFAULT_CLASSPATH_RESOURCE = "whale-audit.properties";
    public static final String SYS_PROP_CONFIG_PATH = "whale.audit.config.path";

    public static final String KEY_ENABLED = "whale.audit.enabled";
    public static final String KEY_SHADOW = "whale.audit.shadow";
    public static final String KEY_ENV = "whale.audit.env";
    public static final String KEY_DB_TYPE = "whale.audit.dbtype";
    public static final String KEY_CACHE_MAX_ENTRIES = "whale.audit.cacheMaxEntries";
    public static final String KEY_NEG_CACHE_MAX_ENTRIES = "whale.audit.negativeCacheMaxEntries";
    public static final String KEY_NEG_TTL_SECONDS = "whale.audit.negativeCacheTtlSeconds";
    public static final String KEY_PARSE_FAIL_ACTION = "whale.audit.parseFailAction";
    public static final String KEY_SUMMARY_LOG_ENABLED = "whale.audit.summaryLogEnabled";
    /** 全局治理模式（REQ-G1）：off|baseline，缺省 off，非法值 fail-fast */
    public static final String KEY_GOVERNANCE_MODE = "whale.audit.governance.mode";
    public static final String RULE_KEY_PREFIX = "whale.audit.rule.";

    private static final Set<String> SUPPORTED_DB_TYPES;

    static {
        Set<String> s = new LinkedHashSet<String>();
        s.add(DbType.oracle.name());
        s.add(DbType.mysql.name());
        s.add(DbType.postgresql.name());
        SUPPORTED_DB_TYPES = Collections.unmodifiableSet(s);
    }

    /** MVP 规则默认级别（设计 §4） */
    private static final Map<String, ViolationLevel> DEFAULT_RULE_LEVELS;

    static {
        Map<String, ViolationLevel> m = new LinkedHashMap<String, ViolationLevel>();
        m.put("WH001", ViolationLevel.ERROR);
        m.put("WH002", ViolationLevel.WARN);
        m.put("WH003", ViolationLevel.ERROR);
        m.put("WH004", ViolationLevel.WARN);
        m.put("WH005", ViolationLevel.WARN);
        m.put("WH006", ViolationLevel.WARN);
        m.put("WH007", ViolationLevel.WARN);
        m.put("WH008", ViolationLevel.OFF);
        DEFAULT_RULE_LEVELS = Collections.unmodifiableMap(m);
    }

    private static final String PROP_LEVEL = "level";
    private static final String PROP_ENABLED = "enabled";
    private static final String PROP_SHADOW = "shadow";
    private static final String PROP_TABLE_WHITELIST = "tableWhitelist";
    /** 规则级治理阶段（REQ-G2）：baseline|enforced，缺省由全局 mode 推导 */
    private static final String PROP_GOVERNANCE = "governance";

    private final String classpathResource;
    private final Properties jdbcParams;

    private volatile LoadedConfig current;
    private long versionCounter = 0;
    /** 上次成功加载的 merged 配置内容签名（F3：仅内容真实变化时递增 configVersion） */
    private String lastMergedSignature;

    public RuleConfigLoader() {
        this(null);
    }

    public RuleConfigLoader(Properties jdbcParams) {
        this(DEFAULT_CLASSPATH_RESOURCE, jdbcParams);
    }

    /** 包内可见构造器，供测试注入自定义 classpath 资源名 */
    RuleConfigLoader(String classpathResource, Properties jdbcParams) {
        this.classpathResource = classpathResource;
        this.jdbcParams = jdbcParams;
    }

    /** 加载（或首次调用后的当前）配置；每次成功调用 configVersion 递增 */
    public synchronized LoadedConfig load() {
        this.current = doLoad();
        return this.current;
    }

    /**
     * 热加载：重新读取外部文件等来源构建新配置。
     * 成功则整体替换并返回 true；失败保留旧配置返回 false。
     */
    @SuppressFBWarnings(value = "CRLF_INJECTION_LOGS", justification = "CRLF_INJECTION_LOGS 日志实参为内部状态/配置值/异常消息，非外部不可信输入，无日志注入面")
    public synchronized boolean reload() {
        try {
            this.current = doLoad();
            return true;
        } catch (RuntimeException e) {
            if (LOG.isWarnEnabled()) {
                LOG.warn("whaleAudit 配置热加载失败，保留旧配置 (version={})",
                        this.current == null ? 0 : this.current.getAuditConfig().getConfigVersion(), e);
            }
            return false;
        }
    }

    /** 当前配置（未加载过时触发首次加载） */
    public LoadedConfig current() { // NOPMD DoubleCheckedLocking current 已 volatile，DCL 语义正确
        // DCL 线程安全说明：current 字段为 volatile，锁外读可见性有保证；
        // 双重检查仅为避免配置热路径每次加锁，锁内二次读防止与并发 load 交错
        LoadedConfig c = this.current;
        if (c == null) {
            synchronized (this) {
                c = this.current;
                if (c == null) {
                    c = load();
                }
            }
        }
        return c;
    }

    private LoadedConfig doLoad() {
        Properties merged = new Properties();
        // ① classpath 默认
        loadFromClasspath(merged);
        // ② 外部文件覆盖
        String path = System.getProperty(SYS_PROP_CONFIG_PATH);
        if (path != null && !path.trim().isEmpty()) {
            loadFromFile(merged, path.trim());
        }
        // ③ JDBC 参数同名键覆盖
        if (jdbcParams != null) {
            for (String name : jdbcParams.stringPropertyNames()) {
                String value = jdbcParams.getProperty(name);
                if (value != null) {
                    merged.setProperty(name, value);
                }
            }
        }
        // F3：仅当合并后的配置内容（外部文件 + JDBC 参数覆盖后）与上次真实不同时递增版本，
        // 避免 30s 周期 reload 把无变化加载误判为新版本（清空缓存 + 缓存键漂移）
        String signature = mergedSignature(merged);
        if (this.current == null || !signature.equals(lastMergedSignature)) {
            versionCounter++;
            lastMergedSignature = signature;
        }
        return build(merged, versionCounter);
    }

    /** merged Properties 的内容摘要：键排序后 key=value 逐行拼接（注释/顺序变化不影响） */
    private static String mergedSignature(Properties merged) {
        StringBuilder sb = new StringBuilder(256);
        for (String name : new TreeSet<String>(merged.stringPropertyNames())) {
            sb.append(name).append('=').append(merged.getProperty(name)).append('\n');
        }
        return sb.toString();
    }

    private void loadFromClasspath(Properties merged) {
        try (InputStream in = openClasspathStream()) {
            if (in == null) {
                return;
            }
            merged.load(in);
        } catch (IOException e) {
            throw new IllegalArgumentException("classpath 配置 " + classpathResource + " 读取失败", e);
        }
    }

    /** 三级探测顺序取 classpath 配置流：线程上下文类加载器 → 自身类加载器兜底 */
    private InputStream openClasspathStream() {
        InputStream in = Thread.currentThread().getContextClassLoader() == null
                ? RuleConfigLoader.class.getResourceAsStream("/" + classpathResource)
                : Thread.currentThread().getContextClassLoader().getResourceAsStream(classpathResource);
        if (in == null) {
            in = RuleConfigLoader.class.getResourceAsStream("/" + classpathResource);
        }
        return in;
    }

    @SuppressFBWarnings(value = "CRLF_INJECTION_LOGS", justification = "CRLF_INJECTION_LOGS 日志实参为内部状态/配置值/异常消息，非外部不可信输入，无日志注入面")
    private void loadFromFile(Properties merged, String path) {
        File file = new File(path);
        if (!file.isFile()) {
            LOG.warn("whaleAudit 外部配置文件不存在，跳过: {}", path);
            return;
        }
        try (InputStream in = new FileInputStream(file)) {
            merged.load(in);
        } catch (IOException e) {
            throw new IllegalArgumentException("外部配置文件读取失败: " + path, e);
        }
    }

    private LoadedConfig build(Properties props, long configVersion) {
        boolean enabled = parseBoolean(KEY_ENABLED, props, true);
        AuditConfig.Env env = parseEnv(props);
        boolean shadow = resolveShadow(props, env);
        DbType dbType = parseDbType(props);
        int cacheMaxEntries = parsePositiveInt(KEY_CACHE_MAX_ENTRIES, props, AuditConfig.DEFAULT_CACHE_MAX_ENTRIES);
        int negCacheMaxEntries = parsePositiveInt(KEY_NEG_CACHE_MAX_ENTRIES, props, AuditConfig.DEFAULT_NEGATIVE_CACHE_MAX_ENTRIES);
        int negTtlSeconds = parsePositiveInt(KEY_NEG_TTL_SECONDS, props, AuditConfig.DEFAULT_NEGATIVE_CACHE_TTL_SECONDS);
        AuditConfig.ParseFailAction parseFailAction = parseFailAction(props);
        boolean summaryLogEnabled = parseBoolean(KEY_SUMMARY_LOG_ENABLED, props, true);
        GovernanceMode governanceMode = parseGovernanceMode(props);

        AuditConfig auditConfig = new AuditConfig(enabled, shadow, env, dbType,
                cacheMaxEntries, negCacheMaxEntries, negTtlSeconds, parseFailAction,
                summaryLogEnabled, governanceMode, configVersion);

        Map<String, RuleConfig> rules = buildRuleConfigs(props, env, governanceMode);
        return new LoadedConfig(auditConfig, rules);
    }

    /**
     * 全局治理模式解析（REQ-G1）：缺省 OFF（治理关闭行为与 v0.1 一致）；
     * 非法值 fail-fast（fail-closed：拒绝带病配置启动）。
     */
    private GovernanceMode parseGovernanceMode(Properties props) {
        String v = props.getProperty(KEY_GOVERNANCE_MODE);
        if (v == null || v.trim().isEmpty()) {
            return GovernanceMode.OFF;
        }
        return parseGovernanceModeStrict(KEY_GOVERNANCE_MODE, v);
    }

    private static GovernanceMode parseGovernanceModeStrict(String key, String raw) {
        String name = raw.trim().toLowerCase(Locale.ROOT);
        if (GovernanceMode.OFF.name().equalsIgnoreCase(name)) {
            return GovernanceMode.OFF;
        }
        if (GovernanceMode.BASELINE.name().equalsIgnoreCase(name)) {
            return GovernanceMode.BASELINE;
        }
        throw new IllegalArgumentException(key + " 非法值: " + raw + "（支持 off/baseline）");
    }

    /**
     * G1 fail-closed：解析运行环境。
     * 缺省按 prod（保守）；dev/test/prod 大小写不敏感；无法识别的值按 prod 处理并 WARN。
     */
    @SuppressFBWarnings(value = "CRLF_INJECTION_LOGS", justification = "CRLF_INJECTION_LOGS 日志实参为内部状态/配置值/异常消息，非外部不可信输入，无日志注入面")
    private AuditConfig.Env parseEnv(Properties props) {
        String v = props.getProperty(KEY_ENV);
        if (v == null || v.trim().isEmpty()) {
            return AuditConfig.Env.PROD;
        }
        String name = v.trim().toLowerCase(Locale.ROOT);
        if ("dev".equals(name)) {
            return AuditConfig.Env.DEV;
        }
        if ("test".equals(name)) {
            return AuditConfig.Env.TEST;
        }
        if ("prod".equals(name)) {
            return AuditConfig.Env.PROD;
        }
        LOG.warn("whaleAudit {} 无法识别的值: {}（支持 dev/test/prod），按 prod 处理（fail-closed）", KEY_ENV, v);
        return AuditConfig.Env.PROD;
    }

    /**
     * G1 fail-closed：shadow 解析与 prod 强制。
     * <ul>
     *   <li>出厂默认 shadow=true：用户未显式配置时解析为 true 并记 INFO 日志；</li>
     *   <li>env=prod 强制 shadow=true（无视用户配置）；</li>
     *   <li>用户显式 prod+shadow=false → fail-fast 抛 {@link IllegalArgumentException} 拒绝启动。</li>
     * </ul>
     */
    private boolean resolveShadow(Properties props, AuditConfig.Env env) {
        String raw = props.getProperty(KEY_SHADOW);
        boolean explicit = raw != null && !raw.trim().isEmpty();
        boolean shadow = explicit ? parseStrictBoolean(KEY_SHADOW, raw) : true;
        if (!explicit) {
            LOG.info("whaleAudit {} 未显式配置，出厂默认 shadow=true（保守）", KEY_SHADOW);
        }
        if (env == AuditConfig.Env.PROD) {
            if (explicit && !shadow) {
                throw new IllegalArgumentException(
                        "fail-closed: " + KEY_ENV + "=prod 禁止 " + KEY_SHADOW + "=false，拒绝启动"
                                + "（如需观测期灰度请使用 dev/test 环境）");
            }
            shadow = true;
        }
        return shadow;
    }

    private static boolean parseStrictBoolean(String key, String raw) {
        String v = raw.trim();
        if ("true".equalsIgnoreCase(v) || "false".equalsIgnoreCase(v)) {
            return Boolean.parseBoolean(v);
        }
        throw new IllegalArgumentException(key + " 非法布尔值: " + raw);
    }

    private Map<String, RuleConfig> buildRuleConfigs(Properties props, AuditConfig.Env env, GovernanceMode mode) {
        Map<String, Map<String, String>> byRule = groupRulePropertiesByRuleId(props);

        Map<String, RuleConfig> rules = new LinkedHashMap<String, RuleConfig>();
        // 已知规则即使无配置也给默认 RuleConfig
        for (String known : DEFAULT_RULE_LEVELS.keySet()) {
            Map<String, String> m = byRule.remove(known);
            rules.put(known, buildRuleConfig(known, m, env, mode));
        }
        // 未知规则 ID：有 level 就接受，无 level fail-fast；
        // 例外（S10 孤儿无害）：仅配 governance（如状态文件遗留键回灌）时静默跳过
        for (Map.Entry<String, Map<String, String>> e : byRule.entrySet()) {
            Map<String, String> m = e.getValue();
            if (!m.containsKey(PROP_LEVEL) && m.containsKey(PROP_GOVERNANCE) && m.size() == 1) {
                continue;
            }
            rules.put(e.getKey(), buildRuleConfig(e.getKey(), m, env, mode));
        }
        return rules;
    }

    /** 按 ruleId 归集 whale.audit.rule.* 配置键（拆分自 buildRuleConfigs）：归集顺序与键格式 fail-fast 时机不变 */
    private static Map<String, Map<String, String>> groupRulePropertiesByRuleId(Properties props) {
        Map<String, Map<String, String>> byRule = new TreeMap<String, Map<String, String>>();
        for (String key : props.stringPropertyNames()) {
            if (!key.startsWith(RULE_KEY_PREFIX)) {
                continue;
            }
            String rest = key.substring(RULE_KEY_PREFIX.length());
            int dot = rest.indexOf('.');
            if (dot <= 0 || dot == rest.length() - 1) {
                throw new IllegalArgumentException("非法规则配置键: " + key);
            }
            String ruleId = rest.substring(0, dot);
            String prop = rest.substring(dot + 1);
            Map<String, String> m = byRule.get(ruleId);
            if (m == null) {
                m = new LinkedHashMap<String, String>();
                byRule.put(ruleId, m);
            }
            m.put(prop, props.getProperty(key));
        }
        return byRule;
    }

    private RuleConfig buildRuleConfig(String ruleId, Map<String, String> m, AuditConfig.Env env, GovernanceMode mode) {
        if (m == null) {
            m = Collections.emptyMap();
        }
        ViolationLevel level = resolveRuleLevel(ruleId, m);
        boolean enabled = parseRuleBoolean(ruleId, PROP_ENABLED, m.get(PROP_ENABLED), true);
        boolean shadow = resolveRuleShadow(ruleId, env, m);
        RuleGovernance governance = resolveRuleGovernance(ruleId, m, mode);
        Set<String> whitelist = parseTableWhitelist(m);
        Map<String, String> params = extractRuleParams(m);
        return new RuleConfig(ruleId, level, shadow, enabled, whitelist, governance, params);
    }

    /**
     * 规则级别解析（拆分自 buildRuleConfig）：显式 level 优先；
     * 已知规则回退默认级别，未知规则缺 level fail-fast 抛 {@link IllegalArgumentException}。
     */
    @SuppressFBWarnings(value = "CRLF_INJECTION_LOGS", justification = "CRLF_INJECTION_LOGS 日志实参为内部状态/配置值/异常消息，非外部不可信输入，无日志注入面")
    private static ViolationLevel resolveRuleLevel(String ruleId, Map<String, String> m) {
        String levelStr = m.get(PROP_LEVEL);
        if (levelStr != null) {
            return parseLevel(ruleId, levelStr);
        }
        ViolationLevel def = DEFAULT_RULE_LEVELS.get(ruleId);
        if (def == null) {
            throw new IllegalArgumentException("规则 " + ruleId + " 缺少 " + RULE_KEY_PREFIX + ruleId + "." + PROP_LEVEL + " 配置");
        }
        return def;
    }

    /**
     * 规则 shadow 解析（拆分自 buildRuleConfig）。
     * G1 fail-closed：prod 环境规则级 shadow 一律强制 true（纵深防御，不 fail-fast），降级时 WARN。
     */
    @SuppressFBWarnings(value = "CRLF_INJECTION_LOGS", justification = "CRLF_INJECTION_LOGS 日志实参为内部状态/配置值/异常消息，非外部不可信输入，无日志注入面")
    private boolean resolveRuleShadow(String ruleId, AuditConfig.Env env, Map<String, String> m) {
        boolean ruleShadow = parseRuleBoolean(ruleId, PROP_SHADOW, m.get(PROP_SHADOW), false);
        boolean shadow = env == AuditConfig.Env.PROD ? true : ruleShadow;
        if (env == AuditConfig.Env.PROD && ruleShadow != shadow) {
            LOG.warn("whaleAudit 规则 {} 配置的 shadow=false 在 prod 环境被强制为 true（fail-closed）", ruleId);
        }
        return shadow;
    }

    /** 治理阶段解析（拆分自 buildRuleConfig，REQ-G2）：显式配置 > 全局 mode 默认推导（baseline→BASELINE，否则 ENFORCED） */
    private static RuleGovernance resolveRuleGovernance(String ruleId, Map<String, String> m, GovernanceMode mode) {
        String govStr = m.get(PROP_GOVERNANCE);
        if (govStr != null && !govStr.trim().isEmpty()) {
            return parseRuleGovernance(ruleId, govStr);
        }
        return mode == GovernanceMode.BASELINE ? RuleGovernance.BASELINE : RuleGovernance.ENFORCED;
    }

    /** 表白名单解析（拆分自 buildRuleConfig）：逗号分隔，去空白项，大小写不敏感 TreeSet；条目引用符剥除由 RuleConfig 构造器统一归一化 */
    private static Set<String> parseTableWhitelist(Map<String, String> m) {
        Set<String> whitelist = new TreeSet<String>(String.CASE_INSENSITIVE_ORDER);
        String wl = m.get(PROP_TABLE_WHITELIST);
        if (wl != null && !wl.trim().isEmpty()) {
            for (String t : wl.split(",")) {
                if (!t.trim().isEmpty()) {
                    whitelist.add(t.trim());
                }
            }
        }
        return whitelist;
    }

    /** 保留键以外的参数透传（拆分自 buildRuleConfig）：保持 entrySet 迭代顺序，跳过 5 个结构化键 */
    private static Map<String, String> extractRuleParams(Map<String, String> m) {
        Map<String, String> params = new LinkedHashMap<String, String>();
        for (Map.Entry<String, String> e : m.entrySet()) {
            String k = e.getKey();
            if (PROP_LEVEL.equals(k) || PROP_ENABLED.equals(k) || PROP_SHADOW.equals(k)
                    || PROP_TABLE_WHITELIST.equals(k) || PROP_GOVERNANCE.equals(k)) {
                continue;
            }
            params.put(k, e.getValue());
        }
        return params;
    }

    private static RuleGovernance parseRuleGovernance(String ruleId, String value) {
        String name = value.trim().toLowerCase(Locale.ROOT);
        if (RuleGovernance.BASELINE.name().equalsIgnoreCase(name)) {
            return RuleGovernance.BASELINE;
        }
        if (RuleGovernance.ENFORCED.name().equalsIgnoreCase(name)) {
            return RuleGovernance.ENFORCED;
        }
        throw new IllegalArgumentException("规则 " + ruleId + " governance 非法值: " + value
                + "（支持 baseline/enforced）");
    }

    private static ViolationLevel parseLevel(String ruleId, String value) {
        try {
            return ViolationLevel.valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("规则 " + ruleId + " level 非法值: " + value, e);
        }
    }

    private static boolean parseRuleBoolean(String ruleId, String prop, String value, boolean defaultValue) {
        if (value == null || value.trim().isEmpty()) {
            return defaultValue;
        }
        String v = value.trim();
        if ("true".equalsIgnoreCase(v) || "false".equalsIgnoreCase(v)) {
            return Boolean.parseBoolean(v);
        }
        throw new IllegalArgumentException("规则 " + ruleId + " " + prop + " 非法布尔值: " + value);
    }

    private static boolean parseBoolean(String key, Properties props, boolean defaultValue) {
        String v = props.getProperty(key);
        if (v == null || v.trim().isEmpty()) {
            return defaultValue;
        }
        if ("true".equalsIgnoreCase(v.trim()) || "false".equalsIgnoreCase(v.trim())) {
            return Boolean.parseBoolean(v.trim());
        }
        throw new IllegalArgumentException(key + " 非法布尔值: " + v);
    }

    private static DbType parseDbType(Properties props) {
        String v = props.getProperty(KEY_DB_TYPE);
        if (v == null || v.trim().isEmpty()) {
            return DbType.mysql;
        }
        String name = v.trim().toLowerCase(Locale.ROOT);
        if (!SUPPORTED_DB_TYPES.contains(name)) {
            throw new IllegalArgumentException(KEY_DB_TYPE + " 非法值: " + v + "（支持 " + SUPPORTED_DB_TYPES + "）");
        }
        return DbType.valueOf(name);
    }

    private static int parsePositiveInt(String key, Properties props, int defaultValue) {
        String v = props.getProperty(key);
        if (v == null || v.trim().isEmpty()) {
            return defaultValue;
        }
        int value;
        try {
            value = Integer.parseInt(v.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(key + " 非法整数值: " + v, e);
        }
        if (value <= 0) {
            throw new IllegalArgumentException(key + " 必须为正整数: " + v);
        }
        return value;
    }

    private static AuditConfig.ParseFailAction parseFailAction(Properties props) {
        String v = props.getProperty(KEY_PARSE_FAIL_ACTION);
        if (v == null || v.trim().isEmpty()) {
            return AuditConfig.ParseFailAction.ALLOW;
        }
        try {
            return AuditConfig.ParseFailAction.valueOf(v.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(KEY_PARSE_FAIL_ACTION + " 非法值: " + v, e);
        }
    }

    /** 一次成功加载的不可变结果：全局配置 + 规则配置表 */
    public static final class LoadedConfig {

        private final AuditConfig auditConfig;
        private final Map<String, RuleConfig> rules;

        private LoadedConfig(AuditConfig auditConfig, Map<String, RuleConfig> rules) {
            this.auditConfig = auditConfig;
            this.rules = Collections.unmodifiableMap(rules);
        }

        public AuditConfig getAuditConfig() {
            return auditConfig;
        }

        public Map<String, RuleConfig> getRules() {
            return rules;
        }

        public RuleConfig getRuleConfig(String ruleId) {
            return rules.get(ruleId);
        }
    }
}
