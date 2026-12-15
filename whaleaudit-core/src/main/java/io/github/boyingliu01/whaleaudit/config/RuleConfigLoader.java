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
import java.nio.file.InvalidPathException;
import java.nio.file.Paths;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Collections;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicLong;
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

    // ---- 病态 SQL 规模阈值（D-07 / issue #50）----
    /** 单条 SQL 的 UTF-8 字节数上限；缺省 262144，非正整数或 0 以下 fail-fast */
    public static final String KEY_MAX_SQL_BYTES = "whale.audit.maxSqlBytes";
    /** 单条 SQL 的 OR/IN/AND 布尔项数上限；缺省 10000 */
    public static final String KEY_MAX_BOOLEAN_TERMS = "whale.audit.maxBooleanTerms";
    /** 单条 SQL 的括号嵌套深度上限；缺省 200 */
    public static final String KEY_MAX_PAREN_DEPTH = "whale.audit.maxParenDepth";

    public static final String KEY_SUMMARY_LOG_ENABLED = "whale.audit.summaryLogEnabled";
    /** 全局治理模式（REQ-G1）：off|baseline，缺省 off，非法值 fail-fast */
    public static final String KEY_GOVERNANCE_MODE = "whale.audit.governance.mode";
    /** 应用名（REQ-003）：例外四元组的应用身份维；未配置→所有例外不生效（fail-closed） */
    public static final String KEY_APP_NAME = "whale.audit.appName";
    /** 例外台账 YAML 路径（REQ-002）：未配置→例外特性不启用（空台账）；配置后每 reload 周期无条件重读 */
    public static final String KEY_EXEMPTIONS_PATH = "whale.audit.exemptions.path";
    /**
     * 台账陈旧告警阈值（小时，issue #71 FC-02）：JMX {@code ExemptionHealth} 的 {@code STALE} 判据。
     *
     * <p>默认 7 天。取这个数的理由：台账的复核周期由 {@code reviewBy} 驱动，
     * 已有过期扫描兜底；这条阈值管的是另一件事——<b>台账长时间没能成功重载</b>
     * （文件被删、挂载丢失、权限变更），此时实际生效的是同路径 last-good 的旧内容，
     * 而「过期扫描」只对已经加载进来的条目生效，覆盖不到这种情况。</p>
     * <p>运维可调：不同团队的台账变更频率不同，阈值写死在代码里只会让人去改代码。</p>
     */
    public static final String KEY_EXEMPTIONS_STALE_ALERT_HOURS = "whale.audit.exemptions.staleAlertHours";

    // ---- 归因与染色（v0.5.0）----
    /** 归因总开关（默认 true：只写日志，不改 SQL） */
    public static final String KEY_ATTRIBUTION_ENABLED = "whale.audit.attribution.enabled";
    /** 归因缓存容量 */
    public static final String KEY_ATTRIBUTION_CACHE_MAX_ENTRIES = "whale.audit.attribution.cacheMaxEntries";
    /** 抓栈最大深度 */
    public static final String KEY_ATTRIBUTION_MAX_STACK_DEPTH = "whale.audit.attribution.maxStackDepth";
    /** 追加的框架跳过前缀（逗号分隔；只加不减） */
    public static final String KEY_ATTRIBUTION_SKIP_PACKAGES = "whale.audit.attribution.skipPackages";
    /** 染色开关（默认 false：会改写业务 SQL） */
    public static final String KEY_MARKING_ENABLED = "whale.audit.attribution.marking.enabled";
    /** 允许染色的方言白名单（逗号分隔，DbType 名） */
    public static final String KEY_MARKING_DIALECTS = "whale.audit.attribution.marking.dialects";
    /** 走锚点语义的方言（issue #15）；默认只有 postgresql，MySQL 需显式加入。 */
    public static final String KEY_MARKING_ANCHOR_DIALECTS =
            "whale.audit.attribution.marking.anchor-dialects";
    /** 归因文本最大长度 */
    public static final String KEY_MARKING_MAX_LENGTH = "whale.audit.attribution.marking.maxLength";
    /** 是否允许对非 SELECT 染色 */
    public static final String KEY_MARKING_DML = "whale.audit.attribution.marking.dml";
    public static final String RULE_KEY_PREFIX = "whale.audit.rule.";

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
        // WH009 是基于执行计划的规则（filter 层 PlanRuleEvaluator 执行），默认 OFF。
        // 登记在此使 whale.audit.rule.WH009.* 配置与治理 rollup 自动可用；不进 WhaleRules.defaults()。
        m.put("WH009", ViolationLevel.OFF);
        DEFAULT_RULE_LEVELS = Collections.unmodifiableMap(m);
    }

    /**
     * 已知规则 ID 集合（WH001-WH009，不可变视图）：供例外台账 ruleId 校验复用（REQ-001）。
     * 与 {@link #buildRuleConfigs} 的「已知规则」口径同源，避免规则集分叉。
     */
    static Set<String> knownRuleIds() {
        return DEFAULT_RULE_LEVELS.keySet();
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
    /**
     * 「当前生效台账路径的 last-good 快照」（issue #72）。
     *
     * <p><b>为什么是一个对象而不是几个 volatile 字段</b>：台账、路径、成功时间是
     * <b>同一次解析的同一份事实</b>。此前它们是分立的 volatile，靠「只在
     * {@code synchronized load()/reload()} 里成对写、且没有外部读者」这个**约定**保持成对。
     * 约定本身没错，但它有两个问题：①不写下来就没人知道；②一旦有人新增一个非同步
     * 读取入口（比如某个 gauge 直接读字段）、或把某次更新移到锁外，成对性就静默失效，
     * 而症状是「路径不匹配却短暂复用了旧集」——<b>只在并发下出现，测试很难稳定复现</b>。</p>
     *
     * <p>收成一个不可变对象后，成对性变成<b>类型上的保证</b>：读者要么看到旧的完整快照，
     * 要么看到新的完整快照，不存在「新路径 + 旧台账」的中间态。
     * 这与 {@code null}（从未成功）的语义也更清楚——一个 {@code null} 就代表全部失效。</p>
     *
     * <p>写侧仍由 {@code synchronized load()/reload()} 串行化（写入的仍是整份快照，
     * 不依赖 CAS 重试）；本字段的 volatile 只负责<b>安全发布</b>给读侧。</p>
     */
    private volatile LastGood lastGood;

    /**
     * 一次成功解析的快照：台账 + 路径 + 成功时间，三者同源、不可变。
     *
     * <p>把成功时间也放进来（issue #69 的结论）：它就是「这次成功」的一部分，
     * 分开存会重演同一类问题——两个字段必须一起更新才成立。</p>
     */
    private static final class LastGood {
        private final ExemptionSet set;
        private final String path;
        private final long successEpochMillis;

        LastGood(ExemptionSet set, String path, long successEpochMillis) {
            this.set = set;
            this.path = path;
            this.successEpochMillis = successEpochMillis;
        }
    }

    /** 最近一次 reload 过期扫描的过期条目数（REQ-002 / AC-002-06 gauge）：无流量也暴露台账腐化。 */
    private volatile int lastExpiredExemptionCount;
    /** 台账加载累计失败次数（FC-M06 gauge）：暴露台账腐化频率，配合最后成功时间判断复用台账陈旧度。 */
    private final AtomicLong exemptionLoadFailureCount = new AtomicLong();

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
        LoadedConfig built = build(merged, versionCounter);
        scanExpiredExemptions(built.getExemptionSet());
        return built;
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
        boolean enabled = ConfigValueParser.parseBoolean(KEY_ENABLED, props, true);
        AuditConfig.Env env = ConfigValueParser.parseEnv(props);
        boolean shadow = resolveShadow(props, env);
        DbType dbType = ConfigValueParser.parseDbType(props);
        int cacheMaxEntries = ConfigValueParser.parsePositiveInt(KEY_CACHE_MAX_ENTRIES, props, AuditConfig.DEFAULT_CACHE_MAX_ENTRIES);
        int negCacheMaxEntries = ConfigValueParser.parsePositiveInt(KEY_NEG_CACHE_MAX_ENTRIES, props, AuditConfig.DEFAULT_NEGATIVE_CACHE_MAX_ENTRIES);
        int negTtlSeconds = ConfigValueParser.parsePositiveInt(KEY_NEG_TTL_SECONDS, props, AuditConfig.DEFAULT_NEGATIVE_CACHE_TTL_SECONDS);
        int maxSqlBytes = ConfigValueParser.parsePositiveInt(KEY_MAX_SQL_BYTES, props, AuditConfig.DEFAULT_MAX_SQL_BYTES);
        int maxBooleanTerms = ConfigValueParser.parsePositiveInt(KEY_MAX_BOOLEAN_TERMS, props, AuditConfig.DEFAULT_MAX_BOOLEAN_TERMS);
        int maxParenDepth = ConfigValueParser.parsePositiveInt(KEY_MAX_PAREN_DEPTH, props, AuditConfig.DEFAULT_MAX_PAREN_DEPTH);
        AuditConfig.ParseFailAction parseFailAction = ConfigValueParser.parseFailAction(props);
        boolean summaryLogEnabled = ConfigValueParser.parseBoolean(KEY_SUMMARY_LOG_ENABLED, props, true);
        GovernanceMode governanceMode = ConfigValueParser.parseGovernanceMode(props);

        AuditConfig auditConfig = AuditConfig.builder()
                .enabled(enabled).shadow(shadow).env(env).dbType(dbType)
                .cacheMaxEntries(cacheMaxEntries).negativeCacheMaxEntries(negCacheMaxEntries)
                .negativeCacheTtlSeconds(negTtlSeconds).parseFailAction(parseFailAction)
                .summaryLogEnabled(summaryLogEnabled).governanceMode(governanceMode)
                .configVersion(configVersion).attributionConfig(buildAttributionConfig(props))
                .appName(parseAppName(props))
                .maxSqlBytes(maxSqlBytes).maxBooleanTerms(maxBooleanTerms).maxParenDepth(maxParenDepth)
                .build();

        Map<String, RuleConfig> rules = buildRuleConfigs(props, env, governanceMode);
        ExemptionSet exemptions = resolveExemptionSet(props);
        return new LoadedConfig(auditConfig, rules, exemptions);
    }

    /**
     * 解析例外台账（REQ-002 / Fork3A）：每 reload 周期无条件重读重解析（不做 mtime/签名短路）。
     *
     * <p>未配置路径→空台账并清空 lastGood（特性 opt-in / 应急旁路，非错误）；解析成功→记录
     * {@link LastGood} 快照（台账 + 路径 + 成功时间）；解析/IO 失败→{@link #handleExemptionLoadFailure}
     * 隔离（仅同路径复用旧值，否则空台账 + ERROR），<b>不外抛 doLoad</b>，故 rules 仍正常更新不冻结
     * （fail-closed 体现在保留同路径旧台账绝不放行，且绝不复活已切换/取消路径的退役台账）。</p>
     */
    private ExemptionSet resolveExemptionSet(Properties props) {
        String path = parseExemptionsPath(props);
        if (path == null) {
            // 取消配置 = 应急旁路：清空 lastGood，全部例外失效；后续重新配置坏文件不得复活旧台账（MC-01）
            clearLastGood();
            return ExemptionSet.empty();
        }
        try {
            ExemptionSet parsed = ExemptionSet.of(ExemptionsParser.parse(Paths.get(path)));
            // 一次写入整份快照：台账 / 路径 / 成功时间同时生效（issue #72）。
            this.lastGood = new LastGood(parsed, path, System.currentTimeMillis());
            return parsed;
        } catch (IOException | RuntimeException e) {
            return handleExemptionLoadFailure(path, e);
        }
    }

    /**
     * 清空 last-good 快照（issue #69 / #72）：台账 + 路径 + 成功时间一次失效。
     *
     * <p>因为三者现在同属一个不可变对象，这里只剩一次赋值——
     * 「只清了其中两个」这种缺陷在类型上已经写不出来。</p>
     */
    private void clearLastGood() {
        this.lastGood = null;
    }

    /**
     * 台账路径解析：trim 后非空才生效；null/空白→null（未配置，例外特性不启用）。
     *
     * <p><b>生效路径必须规范化（issue #70）</b>：路径字符串不只是「拿来打开文件」，
     * 它还参与 {@code samePath} 判定（见 {@link #handleExemptionLoadFailure}）——
     * 「失败路径是不是上次成功的那一个」。若不做规范化，{@code ./a.yaml} 与
     * {@code a.yaml}、相对路径与绝对路径指向**同一个文件**却被当成两个路径，
     * 结果是不复用 last-good、回落空台账。方向上是 fail-closed（多失效而非多放行），
     * 但它把「同路径坏台账仍保留上一份」这条可用性保证悄悄作废了——
     * 运维只会看到「台账明明没改名，为什么一次失败就全没了」。</p>
     *
     * <p>规范化用 {@code toAbsolutePath().normalize()}：
     * <ul>
     *   <li>{@code toAbsolutePath} 统一相对/绝对两种写法（打印好，便于日志对读）；</li>
     *   <li>{@code normalize} 消解 {@code .} / {@code ..} 与重复分隔符。</li>
     * </ul>
     * <b>刻意不做</b> {@code toRealPath()}：它要求文件存在，而路径解析必须能在
     * 「文件不存在」时正常返回（首次加载不存在的路径正是要报 firstLoad 的情形）。
     * 也不解析符号链接——那会让「运维换了个软链指向」显得与原来同路径，
     * 而软链换指向确实可能是指向另一份台账。</p>
     */
    private static String parseExemptionsPath(Properties props) {
        String raw = props.getProperty(KEY_EXEMPTIONS_PATH);
        if (raw == null || raw.trim().isEmpty()) {
            return null;
        }
        return normalizePath(raw.trim());
    }

    /**
     * 把配置里的路径文本规范化为绝对、无冗余段的路径（issue #70）。
     *
     * <p>路径非法（如含 NUL 字节）时退回原文本：让后续打开文件时报出真实的
     * 文件错误，而不是在解析阶段抛一个与用户操作无关的异常。</p>
     */
    private static String normalizePath(String path) {
        try {
            return Paths.get(path).toAbsolutePath().normalize().toString();
        } catch (InvalidPathException e) {
            return path;
        }
    }

    /**
     * 台账加载失败隔离（REQ-002 / AC-002-05 / DD-010 / MC-01）：仅当失败路径 == 上次成功路径才复用
     * 上一份有效台账（首次/路径切换→空台账），并清空已退役路径的 lastGood。ERROR 带
     * path/exceptionType/reusedLastGood/firstLoad + 累计失败数/复用台账陈旧度/条目数（FC-M06）。
     * 绝不外抛——坏台账爆炸半径仅限例外，rules 热加载不受影响。
     */
    @SuppressFBWarnings(value = "CRLF_INJECTION_LOGS", justification = "CRLF_INJECTION_LOGS 日志实参为台账路径（运维配置）/内部异常类型名/布尔标志/内部计数，非外部不可信输入，无日志注入面")
    private ExemptionSet handleExemptionLoadFailure(String path, Exception e) {
        long failures = this.exemptionLoadFailureCount.incrementAndGet();
        // MC-01：仅同路径失败才复用；路径切换/首次加载一律空台账（fail-closed 对当前配置意图）
        // 一次读整份快照：不会出现「读到的是新路径、拼上的是旧台账」（issue #72）
        LastGood snapshot = this.lastGood;
        boolean samePath = snapshot != null && path.equals(snapshot.path);
        ExemptionSet lastGood = samePath ? snapshot.set : null;
        boolean firstLoad = lastGood == null;
        ExemptionSet result = firstLoad ? ExemptionSet.empty() : lastGood;
        if (!samePath) {
            // 路径已变：丢弃旧路径台账，避免下次同路径失败时复活已退役豁免。
            // 成功时间同属「旧路径的同源数据」，必须一起清（issue #69）——
            // 留着它会让本方法的 lastSuccessAgeMillis 拿上一路径的时间算陈旧度。
            clearLastGood();
        }
        long lastSuccess = samePath && snapshot != null ? snapshot.successEpochMillis : 0L;
        long ageMillis = (!firstLoad && lastSuccess != 0L) ? System.currentTimeMillis() - lastSuccess : -1L;
        if (LOG.isErrorEnabled()) {
            LOG.error("whaleAudit 例外台账加载失败（fail-closed，绝不放行）path={} exceptionType={} reusedLastGood={} firstLoad={} "
                            + "loadFailureCount={} lastSuccessAgeMillis={} reusedEntryCount={}",
                    path, e.getClass().getName(), !firstLoad, firstLoad,
                    failures, ageMillis, result.size(), e);
        }
        return result;
    }

    /**
     * reload 周期过期扫描（REQ-002 / AC-002-06 / DD-008）：对当前台账按 UTC 当日统计已过期条目，
     * 更新 gauge 并 WARN（过期但无流量的条目也暴露，避免台账腐化不可见）。
     */
    private void scanExpiredExemptions(ExemptionSet set) {
        int expired = countExpired(set, LocalDate.now(ZoneOffset.UTC));
        this.lastExpiredExemptionCount = expired;
        if (expired > 0 && LOG.isWarnEnabled()) {
            LOG.warn("whaleAudit 例外台账过期扫描：{} 条 reviewBy 已过期（失效回阻断），请复核并更新或删除条目", expired);
        }
    }

    /** 统计台账中相对 {@code today} 已过期（reviewBy 非空且 today 晚于 reviewBy）的条目数（纯函数，供测试固定 today）。 */
    static int countExpired(ExemptionSet set, LocalDate today) {
        int n = 0;
        for (ExemptionEntry e : set.entries()) {
            if (!e.isEffectiveOn(today)) {
                n++;
            }
        }
        return n;
    }

    /** 最近一次 reload 过期扫描的过期条目数（gauge）：供指标/运维暴露台账腐化（REQ-002 / AC-002-06）。 */
    public int getLastExpiredExemptionCount() {
        return lastExpiredExemptionCount;
    }

    /** 台账加载累计失败次数（FC-M06 gauge）：暴露台账腐化频率，配合最后成功时间判断陈旧度。 */
    public long getExemptionLoadFailureCount() {
        return exemptionLoadFailureCount.get();
    }

    /**
     * 当前生效台账路径最后一次成功解析的 epoch millis（FC-M06 gauge）：0 = 当前路径从未成功。
     *
     * <p>路径切换或取消配置时清零，故与 {@link #getExemptionEntryCount()} 同源——
     * 不会出现「当前无生效条目、最后成功时间却停在很久以前」的矛盾组合（issue #69）。</p>
     */
    public long getLastExemptionSuccessEpochMillis() {
        LastGood snapshot = lastGood;
        return snapshot == null ? 0L : snapshot.successEpochMillis;
    }

    /** 当前生效台账条目数（FC-M06 gauge）：失败复用/空台账时反映实际生效规模。 */
    public int getExemptionEntryCount() {
        LoadedConfig c = this.current;
        return c == null ? 0 : c.getExemptionSet().size();
    }

    /** appName 解析（REQ-003）：trim 后非空才生效；null/空白→null（未配置，fail-closed）。 */
    private static String parseAppName(Properties props) {
        String raw = props.getProperty(KEY_APP_NAME);
        if (raw == null || raw.trim().isEmpty()) {
            return null;
        }
        return raw.trim();
    }

    /**
     * 构建归因与染色配置。
     *
     * <p>非法值一律 fail-fast（由 {@code parsePositiveInt} 与 {@link AttributionConfig} 构造器保证），
     * 不静默纠正 —— 用户配错了应该在启动时就知道，而不是在线上发现行为与预期不符。
     */
    private AttributionConfig buildAttributionConfig(Properties props) {
        boolean attrEnabled = ConfigValueParser.parseBoolean(
                KEY_ATTRIBUTION_ENABLED, props, AttributionConfig.DEFAULT_ENABLED);
        int attrCacheMax = ConfigValueParser.parsePositiveInt(
                KEY_ATTRIBUTION_CACHE_MAX_ENTRIES, props, AttributionConfig.DEFAULT_CACHE_MAX_ENTRIES);
        int maxStackDepth = ConfigValueParser.parsePositiveInt(
                KEY_ATTRIBUTION_MAX_STACK_DEPTH, props, AttributionConfig.DEFAULT_MAX_STACK_DEPTH);
        List<String> skipPackages = parseCsv(props.getProperty(KEY_ATTRIBUTION_SKIP_PACKAGES));

        boolean markingEnabled = ConfigValueParser.parseBoolean(
                KEY_MARKING_ENABLED, props, AttributionConfig.DEFAULT_MARKING_ENABLED);
        List<DbType> dialects = parseDialects(props.getProperty(KEY_MARKING_DIALECTS));
        // issue #15：未配置时保持既有行为（只有 PG 走锚点），MySQL 需显式选择。
        String anchorRaw = props.getProperty(KEY_MARKING_ANCHOR_DIALECTS);
        List<DbType> anchorDialects = anchorRaw == null || anchorRaw.trim().isEmpty()
                ? AttributionConfig.DEFAULT_ANCHOR_DIALECTS
                : parseDialects(anchorRaw);
        int maxLength = ConfigValueParser.parsePositiveInt(
                KEY_MARKING_MAX_LENGTH, props, AttributionConfig.DEFAULT_MAX_LENGTH);
        boolean allowNonSelect = ConfigValueParser.parseBoolean(
                KEY_MARKING_DML, props, AttributionConfig.DEFAULT_MARKING_ALLOW_NON_SELECT);

        return new AttributionConfig(attrEnabled, attrCacheMax, maxStackDepth, skipPackages,
                markingEnabled, dialects, maxLength, allowNonSelect, anchorDialects);
    }

    /** 逗号分隔值 → 列表（去空白、丢空项）；空或缺失返回空列表 */
    private static List<String> parseCsv(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return Collections.emptyList();
        }
        List<String> out = new ArrayList<String>();
        for (String part : raw.split(",")) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                out.add(trimmed);
            }
        }
        return out;
    }

    /**
     * 方言白名单解析：逗号分隔的 {@link DbType} 名（大小写不敏感）。
     *
     * <p>无法识别的方言名直接 fail-fast，而不是忽略 —— 用户写了 {@code mysq1}（数字 1）
     * 却以为配了 mysql，运行时静默不染色，会让人以为功能坏了。
     *
     * <p>空或缺失返回 {@code null}，交由 {@link AttributionConfig} 使用默认值（仅 mysql）。
     */
    private static List<DbType> parseDialects(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return null; // NOPMD ReturnEmptyCollectionRatherThanNull null=未配置，空列表=显式配置为空，两者语义不同
        }
        List<DbType> out = new ArrayList<DbType>();
        for (String part : raw.split(",")) {
            String name = part.trim();
            if (name.isEmpty()) {
                continue;
            }
            out.add(parseDbTypeName(name));
        }
        return out;
    }

    /** 单个方言名 → DbType，无法识别则抛异常 */
    private static DbType parseDbTypeName(String name) {
        for (DbType t : DbType.values()) {
            if (t.name().equalsIgnoreCase(name)) {
                return t;
            }
        }
        throw new IllegalArgumentException(
                "无法识别的方言名: " + name + "（" + KEY_MARKING_DIALECTS + " 需填 Druid DbType 名，如 mysql,oracle）");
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
        boolean shadow = explicit ? ConfigValueParser.parseStrictBoolean(KEY_SHADOW, raw) : true;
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
        boolean enabled = ConfigValueParser.parseRuleBoolean(ruleId, PROP_ENABLED, m.get(PROP_ENABLED), true);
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
            return ConfigValueParser.parseLevel(ruleId, levelStr);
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
        boolean ruleShadow = ConfigValueParser.parseRuleBoolean(ruleId, PROP_SHADOW, m.get(PROP_SHADOW), false);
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
            return ConfigValueParser.parseRuleGovernance(ruleId, govStr);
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

    /** 一次成功加载的不可变结果：全局配置 + 规则配置表 + 例外台账（REQ-002） */
    public static final class LoadedConfig {

        private final AuditConfig auditConfig;
        private final Map<String, RuleConfig> rules;
        private final ExemptionSet exemptionSet;

        private LoadedConfig(AuditConfig auditConfig, Map<String, RuleConfig> rules, ExemptionSet exemptionSet) {
            this.auditConfig = auditConfig;
            this.rules = Collections.unmodifiableMap(rules);
            this.exemptionSet = exemptionSet;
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

        /** 例外台账（不可变，原子引用发布，沿 current volatile 模式）；恒非 null（未配置/失败→空台账）。 */
        public ExemptionSet getExemptionSet() {
            return exemptionSet;
        }
    }
}
