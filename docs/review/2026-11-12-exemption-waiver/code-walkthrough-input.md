# Code Walkthrough — 违规例外（豁免/waiver）机制

> code-walkthrough ｜ whale-sql-audit（Java 8 / Maven 多模块 Druid JDBC Filter）
> 分支 sprint/2026-11-12-01 ｜ 范围 `main...HEAD`（merge-base `0cd7a27`=origin/main tip；15 提交，47 文件，+5279/−308，截至 R1 整改提交 `85472d6`，版本 0.8.5.0）
> 已合并 origin/main(0.8.4.0) 并调和（注释入键/版本中立，仅验证侧）；`main...HEAD` 为**纯特性 diff**，不含合并带入的 PG/NFR 主干代码——本走查只审例外/豁免机制。
> **R1 走查整改（提交 `85472d6`，见 §3A）**：§3.6 台账失败复用改按路径绑定 + 健康度 gauge；§3.7 过期去重改有界并发集 + WARN 关闭不登记去重。核心 fail-closed 判定语义（解析器/匹配/dispose 单点收口/指标互斥/指纹闭环）自 2936895 起逐字未变——本轮仅改两处验证侧无关的加载/去重稳健性。本 docs-refresh 提交仅改走查输入文档，不含代码 hunk。
> 因单席位 prompt 预算硬约束（technical 席 ~30KB 实测上限），按重要性呈现**安全关键核心代码原文**，
> §2 显式列出因体积省略/摘录的文件。代码摘录保留判定逻辑原文，冗长 javadoc 从略（完整源码见仓库）。

## 0. 意图与安全不变量（逐条审）

违规 SQL 一刀切阻断不现实（夜间 job 合法全表扫描）。本特性允许**经人工审批确认安全**的违规按四元组精确放行：
`appName + SQL 参数化指纹 + ruleId(WH001–WH009) + dbType(mysql/postgresql/oracle)`。

- **fail-closed**：例外解析/匹配任何缺失或失败绝不放行。解析失败保留上一份有效台账+ERROR；appName 未配置→所有例外不生效+一次性 WARN；指纹不可得(parameterize null)→不匹配维持阻断。
- **fail-open 边界不变**：审计自身故障绝不阻断业务 SQL；例外是审计内部判定，不引入新业务阻断面。
- **单点收口(REQ-G8)**：例外匹配只在 dispose 循环、治理封顶→计划佐证**之后**、计数/上报/阻断**之前**。
- **指标互斥**：命中例外**不计** incViolation，只计 exemptionHits(按 ruleId)；过期计 exemptionExpired 且失效回阻断。
- **留痕分流**：WAIVED 走独立 `whale.audit.waived`(INFO,不限流)，绝不混入 violation(保 e2e 取证不回归)；过期走独立 `whale.audit.exemption`(WARN,entry 去重)，违规本身仍走 violation 流。
- **规则层零改动**：WH001–WH009 注册表/判定未改；例外是处置层叠加。
- **指纹字节级闭环**：fingerprint=parameterize 输出**文本**(非哈希,多行)，严格逐字符相等；工具 escape↔解析 decode 精确互逆(`\n\r\t` 承载多行)。
- **到期**：reviewBy 可选；null=长期有效；非空=当日 inclusive、次日 UTC 失效回阻断。dispose 整批用同一注入 Clock 的「今天」。

REQ：001 数据模型+fail-closed 解析器+不可变匹配集｜002 热加载透传+解析失败隔离+不可变发布｜003 Builder+appName+一次性 WARN｜004 dispose 单点匹配+WAIVED+指标+Clock｜005 指纹工具+受限 YAML 转义｜006 文档同源+版本 0.8.5.0。

## 1. 提交序列

```
00f5542 docs Phase2 设计产物  fa15791 REQ-001  8a08a1b REQ-003  41aafca REQ-002
08bcbd0 REQ-005  df87fce REQ-004  28db9ad REQ-006  50970b6 fix(接线 appName 守卫+指纹跨 overload 闭环,盲评周期1)
9145fd8 docs(评审输入)  2936895 test(REQ-006 文档同源守卫 ExemptionDocConsistencyTest + AC 追溯标注,对齐分 66.4→95.4；仅验证侧,§3 实现不变)
996efb3 docs(刷新输入至2936895)  27c7044 Merge origin/main(0.8.4.0)+调和(注释入键/版本中立,仅验证侧)  77b1ae2 release: bump 0.8.5.0(VERSION/poms/spec/docs/CHANGELOG)
6096af4 docs(刷新输入至77b1ae2)  85472d6 fix(exemption): R1 整改(§3.6 路径绑定+gauge / §3.7 有界并发去重 / MN-01)  <docs 刷新输入至 85472d6>
```

## 2. 文件清单与呈现状态（47 文件）

**核心实现 — §3 呈现安全关键代码原文：**
ExemptionsParser(新348行,摘录核心)｜ExemptionSet(新95,关键方法)｜ExemptionEntry(新111,关键方法)｜
ExemptionAppNameGuard(新82,关键方法)｜ViolationDisposer(改+155,dispose/tryWaive)｜ViolationReporter(改+94,waived/expired)｜
RuleConfigLoader(改+139,例外隔离)｜AuditMetrics(改+47,豁免计数)｜SqlFingerprintTool(新88,关键方法)｜AuditConfig(改+152,摘要)。

**因体积省略 — 装配/getter（无判定逻辑）：** AuditVerdictMXBean(+17,JMX getter)｜WhaleAuditFilter(+3,装配接线)。

**因体积省略 — 测试 16 文件（核心逻辑验证侧，§4 边界清单+全套件绿独立保证）：** AuditConfigTest / ExemptionAppNameGuardTest /
ExemptionEntryTest / ExemptionSetTest / ExemptionsParserTest / RuleConfigLoaderExemptionTest / RuleConfigLoaderTest /
SqlFingerprintToolRoundTripTest / ViolationDisposerExemptionTest / ViolationReporterTest / WhaleAuditFilterIntegrationTest /
SqlFingerprintToolTest / AuditMetricsTest / ArchitectureConstraintTest / DocNumericConsistencyTest / ExemptionDocConsistencyTest(新,REQ-006 文档同源守卫)；test/resources/exemptions.yaml。

**因体积省略 — e2e/文档/构建胶水：** e2e VerifyMain(改+173)/WaivedCapture(新72)/README/pom；设计文档(Phase2 已三席 APPROVED)/
使用手册/审批模板；CHANGELOG/README/VERSION(0.8.5.0)/specification.yaml/各 pom(0.8.5)。

> 安全判定面**全部**在 §3，无核心 hunk 隐形截断。省略项为验证侧(测试/e2e)、机械同源胶水(文档/版本/pom)、装配/getter。

## 3. 安全关键核心代码（原文摘录）

### 3.1 ExemptionsParser — fail-closed 解析（REQ-001）
任何词法/结构/schema 违规抛 IllegalArgumentException(带 1-based 行号)，绝不静默吸收成放行。受限子集：值一律双引号标量；仅整行 # 注释；禁 tab；剥 BOM；CRLF 兼容；固定键序 8 字段(前 7 必填,reviewBy 可选)。
```java
private static final String[] KEYS = {"id","appName","dbType","rule","fingerprint","reason","owner","reviewBy"};
private static final int REQUIRED_COUNT = 7;
private static final String ESCAPE_CHARS = "\"\\nrt";        // 转义源↔解码目标按下标一一对应
private static final String DECODED_CHARS = "\"\\\n\r\t";    // \n\r\t 承载 parameterize 多行指纹
private static final Pattern ENTRY_START = Pattern.compile("^- id: (.*)$");
private static final Pattern CONTINUATION = Pattern.compile("^  ([A-Za-z]+): (.*)$");
private static final Pattern REVIEW_BY = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}$");
// SUPPORTED_DB_TYPES = {mysql, postgresql, oracle}（unmodifiable）

static List<ExemptionEntry> parseString(String text) {
    String[] lines = splitLines(text);                       // 剥 BOM + 去末尾空行
    Grouping grouping = new Grouping();
    for (int i = 0; i < lines.length; i++) grouping.accept(normalizeLine(lines[i], i + 1), i + 1);
    return grouping.finish();
}
private static String normalizeLine(String raw, int lineNo) {
    String line = raw;
    if (line.endsWith("\r")) line = line.substring(0, line.length() - 1);
    if (line.indexOf('\t') >= 0) throw fail(lineNo, "tab 字符是非法缩进/分隔（规范禁用 tab）");
    return line;
}
private static String quoted(String rest, int lineNo, String key) {   // 双引号标量逐字符解码
    requireOpeningQuote(rest, lineNo, key);                  // 首字符必须 "
    StringBuilder sb = new StringBuilder(rest.length());
    int i = 1;
    while (i < rest.length()) {
        char c = rest.charAt(i);
        if (c == '\\') { i = appendEscape(rest, i, sb, lineNo); continue; }
        if (c == '"') return closeQuote(rest, i, sb, lineNo); // 闭合引号必须是末字符(禁行内注释)
        sb.append(c); i++;
    }
    throw fail(lineNo, "键 \"" + key + "\" 的双引号标量未闭合");
}
private static int appendEscape(String rest, int backslash, StringBuilder sb, int lineNo) {
    if (backslash + 1 >= rest.length()) throw fail(lineNo, "悬空转义符 \\（转义必须出现在闭合引号前）");
    char e = rest.charAt(backslash + 1);
    int idx = ESCAPE_CHARS.indexOf(e);
    if (idx < 0) throw fail(lineNo, "不支持的转义 \\" + e + "（仅支持 \\\" \\\\ \\n \\r \\t）");
    sb.append(DECODED_CHARS.charAt(idx));
    return backslash + 2;
}
private static String parseContinuation(String line, int lineNo, int stage) {
    Matcher m = CONTINUATION.matcher(line);
    if (!m.matches()) throw fail(lineNo, "期待键行（两个空格缩进，双引号标量），实际不符合 schema");
    String key = m.group(1);
    if (!isKnownKey(key)) throw fail(lineNo, "schema 外的未知键 \"" + key + "\"");
    if (stage >= KEYS.length) throw fail(lineNo, "reviewBy 之后不应再出现键 \"" + key + "\"");
    if (!KEYS[stage].equals(key)) throw fail(lineNo, "条目键顺序错乱：此处应为 \"" + KEYS[stage] + "\"，却是 \"" + key + "\"");
    return quoted(m.group(2), lineNo, key);
}
private static ExemptionEntry buildEntry(String[] v, int[] lines) {
    requireNonEmpty(v, lines);                               // 前 7 必填非空
    String rule = v[3].trim().toUpperCase(Locale.ROOT);
    if (!RuleConfigLoader.knownRuleIds().contains(rule)) throw fail(lines[3], "未知 ruleId: \"" + v[3] + "\"（支持 WH001-WH009）");
    String dbType = v[2].trim().toLowerCase(Locale.ROOT);
    if (!SUPPORTED_DB_TYPES.contains(dbType)) throw fail(lines[2], "非法 dbType: \"" + v[2] + "\"（支持 mysql/postgresql/oracle）");
    LocalDate reviewBy = parseReviewBy(v[7], lines[7]);
    return new ExemptionEntry(v[0], v[1], dbType, rule, v[4], v[5], v[6], reviewBy);
}
private static LocalDate parseReviewBy(String raw, int lineNo) {   // null(键缺省)→长期有效
    if (raw == null) return null;
    if (!REVIEW_BY.matcher(raw).matches()) throw fail(lineNo, "reviewBy 必须是 ISO 日期（yyyy-MM-dd）：\"" + raw + "\"");
    try { return LocalDate.parse(raw); }
    catch (DateTimeParseException e) { throw fail(lineNo, "reviewBy 不是合法日期：" + raw, e); }
}
// id 重复=硬错误；四元组归一后重复=first-wins 保留首条+WARN(带两 id+行号)，不阻断加载
private static final class Dedup {
    void accept(ExemptionEntry e, int lineNo, List<ExemptionEntry> out) {
        Integer prev = seenIds.get(e.id());
        if (prev != null) throw fail(lineNo, "id 重复: \"" + e.id() + "\"（首次出现于 line " + prev + "）");
        seenIds.put(e.id(), lineNo);
        String key = e.comparisonKey();
        ExemptionEntry first = firstByTuple.get(key);
        if (first != null) { warnDuplicate(first, firstLine.get(key), e, lineNo); return; }
        firstByTuple.put(key, e); firstLine.put(key, lineNo); out.add(e);
    }
}
private static IllegalArgumentException fail(int lineNo, String message) {
    return new IllegalArgumentException("exemptions.yaml line " + lineNo + ": " + message);
}
```

### 3.2 ExemptionEntry — 归一键 + 到期纯函数（REQ-001）
```java
private static final String SEP = String.valueOf((char) 0);   // NUL 分隔避免拼接歧义
static String keyOf(String appName, String dbType, String rule, String fingerprint) {
    return norm(appName) + SEP + norm(dbType) + SEP + norm(rule) + SEP + fingerprint;  // fingerprint 严格原样
}
private static String norm(String s) { return s.trim().toLowerCase(Locale.ROOT); }
public String comparisonKey() { return keyOf(appName, dbType, rule, fingerprint); }
public boolean isEffectiveOn(LocalDate today) { return reviewBy == null || !today.isAfter(reviewBy); }  // 当日 inclusive
```
> fingerprint **不**归一(严格等于 parameterize 输出)；appName/dbType/rule trim+lower。解析器去重与 Set 索引/查询共用 keyOf，口径无分叉。

### 3.3 ExemptionSet — 不可变 O(1) 匹配（REQ-001/002）
```java
private static final ExemptionSet EMPTY = new ExemptionSet(Collections.<ExemptionEntry>emptyList());
private ExemptionSet(List<ExemptionEntry> entries) {
    this.entries = Collections.unmodifiableList(new ArrayList<ExemptionEntry>(entries));   // 防御性拷贝
    Map<String, ExemptionEntry> m = new HashMap<String, ExemptionEntry>();
    for (ExemptionEntry e : this.entries) m.put(e.comparisonKey(), e);
    this.index = Collections.unmodifiableMap(m);
}
public static ExemptionSet empty() { return EMPTY; }
public static ExemptionSet of(List<ExemptionEntry> entries) {
    if (entries == null || entries.isEmpty()) return EMPTY;
    return new ExemptionSet(entries);
}
public Optional<ExemptionEntry> match(String appName, String fingerprint, String ruleId, String dbType, LocalDate today) {
    return find(appName, fingerprint, ruleId, dbType).filter(e -> e.isEffectiveOn(today));   // 命中且未到期
}
// 不判到期：供处置点区分「台账无此条」(维持原处置)与「有但已到期」(失效回阻断+WARN+指标)
public Optional<ExemptionEntry> find(String appName, String fingerprint, String ruleId, String dbType) {
    if (appName == null || fingerprint == null || ruleId == null || dbType == null) return Optional.empty();  // fail-closed
    return Optional.ofNullable(index.get(ExemptionEntry.keyOf(appName, dbType, ruleId, fingerprint)));
}
```
> 不可变(final+unmodifiable+防御拷贝)随 volatile 原子发布无 torn read。任一键 null(含指纹 null)一律不命中。

### 3.4 ExemptionAppNameGuard — appName fail-closed + 一次性 WARN（REQ-003）
```java
private static final ExemptionAppNameGuard SHARED = new ExemptionAppNameGuard();   // per-JVM 急切单例
private final AtomicBoolean missingAppNameWarned = new AtomicBoolean(false);
public static ExemptionAppNameGuard shared() { return SHARED; }
public boolean exemptionsEnabled(String appName) {
    if (appName != null && !appName.trim().isEmpty()) return true;
    warnMissingAppNameOnce();
    return false;                                            // null/空白→所有例外不生效
}
public boolean warnMissingAppNameOnce() {
    if (!LOG.isWarnEnabled()) return false;                  // 先判日志级再 CAS(盲评 Minor-2)
    if (!missingAppNameWarned.compareAndSet(false, true)) return false;   // 置位后永久静默
    LOG.warn("whaleAudit 未配置 whale.audit.appName，所有违规例外（豁免）不生效（fail-closed）；"
            + "请为每个程序注册有含义的应用名，例外方可按四元组匹配（仅首次提示）");
    return true;
}
```
> 生产恒用 shared()(进程内至多一次 WARN)；测试 new 独立实例验证去重(避免闩锁跨用例污染)。静默的是日志不是判定(每次缺失仍 false)。CAS 保证并发只一条打印。

### 3.5 ViolationDisposer — 单点收口 + 指标互斥（REQ-004/REQ-G8）
```java
SQLException dispose(List<Violation> violations, RuleConfigLoader.LoadedConfig loadedConfig, AuditConfig auditConfig, SqlContext ctx) {
    SQLException block = null;
    String attribution = resolveAttribution(auditConfig, ctx.parameterizedFingerprint());   // 整批一次
    LocalDate today = LocalDate.now(clock);                  // 整批同一「今天」(注入 Clock,默认 UTC)
    List<Violation> work = new ArrayList<Violation>(violations);
    addPlanRuleViolation(work, loadedConfig, auditConfig, ctx);                              // WH009 汇入
    for (Violation violation : work) {
        RuleConfig ruleConfig = loadedConfig.getRuleConfig(violation.getRuleId());
        Corroboration corroboration = corroborateDown(violation, effectiveLevel(violation, ruleConfig, auditConfig), ctx.contentDigest());
        ViolationLevel effective = corroboration.level;
        if (tryWaive(violation, effective, loadedConfig, auditConfig, ctx, today, attribution)) continue;  // 命中即放行
        if (metrics != null) metrics.incViolation(violation.getRuleId(), effective);
        countPlanRuleHit(violation, effective);
        Violation enriched = withFingerprint(violation, ctx.parameterizedFingerprint(), effective, corroboration.evidence, attribution);
        block = reportOrBlock(block, violation, enriched, ruleConfig, auditConfig, effective, ctx);
    }
    return block;
}
private boolean tryWaive(Violation violation, ViolationLevel effective, RuleConfigLoader.LoadedConfig loadedConfig,
                         AuditConfig auditConfig, SqlContext ctx, LocalDate today, String attribution) {
    if (effective == ViolationLevel.OFF) return false;             // 规则已关闭,不评估例外(AC-004-02)
    String appName = auditConfig.getAppName();
    if (!appNameGuard.exemptionsEnabled(appName)) return false;    // appName 缺失→不生效+一次性 WARN
    String fingerprint = ctx.parameterizedFingerprint();           // = parameterize 输出
    ExemptionSet exemptions = loadedConfig.getExemptionSet();
    Optional<ExemptionEntry> found = exemptions.find(appName, fingerprint, violation.getRuleId(), violation.getDbType());  // dbType 与违规日志同源
    if (!found.isPresent()) return false;                          // 无匹配(含指纹 null)→维持原处置
    ExemptionEntry entry = found.get();
    if (!entry.isEffectiveOn(today)) { waiveExpired(entry, violation, fingerprint); return false; }   // 过期→失效回阻断
    waiveHit(entry, violation, fingerprint, attribution);
    return true;
}
private void waiveHit(ExemptionEntry entry, Violation violation, String fingerprint, String attribution) {
    if (metrics != null) metrics.incExemptionHit(violation.getRuleId());   // 只计豁免,不计 incViolation
    reporter.reportWaived(entry, violation, fingerprint, attribution);
}
private void waiveExpired(ExemptionEntry entry, Violation violation, String fingerprint) {
    if (metrics != null) metrics.incExemptionExpired(violation.getRuleId());   // 逐次累加
    reporter.reportExemptionExpired(entry, violation, fingerprint);            // WARN(reporter 侧 entry 去重)
}
```
> 构造器链 6→8(+WH009/证据)→9(+Clock 默认 systemUTC)→10(+appNameGuard 默认 shared())。guard null 回退 shared();clock 不可 null。第 10 参在 ParameterNumberCheck max=10 边界(已登记)。盲评 Major-1：守卫经构造器注入(与 Clock 同模式)，tryWaive 确实 consult(有接线测试)。

### 3.6 RuleConfigLoader — 热加载 fail-closed 隔离 + 路径绑定 + 健康度 gauge（REQ-002 / R1 整改 MC-01+FC-M06）
```java
private volatile ExemptionSet lastGoodExemptionSet;   // 上次成功;与 path 成对,首次/切换→null
private volatile String lastGoodExemptionPath;         // MC-01:lastGood 对应路径,仅同路径失败才复用
private volatile int lastExpiredExemptionCount;
private final AtomicLong exemptionLoadFailureCount = new AtomicLong();   // FC-M06 gauge(累计失败数)
private volatile long lastExemptionSuccessEpochMillis;                   // FC-M06 gauge(0=从未成功)
// 每 reload 无条件重读重解析(不做 mtime/签名短路);不外抛 doLoad,rules 仍正常更新不冻结
private ExemptionSet resolveExemptionSet(Properties props) {
    String path = parseExemptionsPath(props);          // trim 后非空才生效;null/空白→null
    if (path == null) {                                 // 取消配置=应急旁路:清空 lastGood,全部例外失效(MC-01)
        this.lastGoodExemptionSet = null; this.lastGoodExemptionPath = null;
        return ExemptionSet.empty();
    }
    try {
        ExemptionSet parsed = ExemptionSet.of(ExemptionsParser.parse(Paths.get(path)));
        this.lastGoodExemptionSet = parsed; this.lastGoodExemptionPath = path;
        this.lastExemptionSuccessEpochMillis = System.currentTimeMillis();
        return parsed;
    } catch (IOException | RuntimeException e) { return handleExemptionLoadFailure(path, e); }
}
private ExemptionSet handleExemptionLoadFailure(String path, Exception e) {   // 爆炸半径仅限例外
    long failures = this.exemptionLoadFailureCount.incrementAndGet();
    boolean samePath = path.equals(this.lastGoodExemptionPath);   // MC-01:仅同路径失败才复用旧台账
    ExemptionSet lastGood = samePath ? this.lastGoodExemptionSet : null;
    boolean firstLoad = lastGood == null;
    ExemptionSet result = firstLoad ? ExemptionSet.empty() : lastGood;
    if (!samePath) { this.lastGoodExemptionSet = null; this.lastGoodExemptionPath = null; }  // 丢弃退役路径台账
    long lastSuccess = this.lastExemptionSuccessEpochMillis;
    long ageMillis = (!firstLoad && lastSuccess != 0L) ? System.currentTimeMillis() - lastSuccess : -1L;
    if (LOG.isErrorEnabled())   // FC-M06:累计失败数+复用陈旧度+生效条目数,暴露台账腐化
        LOG.error("whaleAudit 例外台账加载失败（fail-closed，绝不放行）path={} exceptionType={} reusedLastGood={} firstLoad={} "
                + "loadFailureCount={} lastSuccessAgeMillis={} reusedEntryCount={}",
                path, e.getClass().getName(), !firstLoad, firstLoad, failures, ageMillis, result.size(), e);
    return result;
}
// gauge API 级(对齐既有 getLastExpiredExemptionCount 先例,未新造 MXBean):reload()/load() synchronized 单写者,自增+volatile 赋值安全
public long getExemptionLoadFailureCount() { return exemptionLoadFailureCount.get(); }
public long getLastExemptionSuccessEpochMillis() { return lastExemptionSuccessEpochMillis; }
public int getExemptionEntryCount() { LoadedConfig c = this.current; return c == null ? 0 : c.getExemptionSet().size(); }
private void scanExpiredExemptions(ExemptionSet set) {   // 无流量也暴露台账腐化(gauge+WARN)
    int expired = countExpired(set, LocalDate.now(ZoneOffset.UTC));
    this.lastExpiredExemptionCount = expired;
    if (expired > 0 && LOG.isWarnEnabled())
        LOG.warn("whaleAudit 例外台账过期扫描：{} 条 reviewBy 已过期（失效回阻断），请复核并更新或删除条目", expired);
}
static int countExpired(ExemptionSet set, LocalDate today) {
    int n = 0; for (ExemptionEntry e : set.entries()) if (!e.isEffectiveOn(today)) n++; return n;
}
public ExemptionSet getExemptionSet() { return exemptionSet; }   // LoadedConfig 透传,恒非 null,volatile 原子发布
```
> build() 内 resolveExemptionSet→new LoadedConfig(auditConfig,rules,exemptions)；reload() 末尾 scanExpiredExemptions。增删例外无需清模板缓存(匹配在 dispose)。**MC-01**：路径切换/取消配置清空 lastGood→已退役豁免绝不因新坏文件复活(fail-closed 对当前配置意图)；同路径失败仍复用旧值。**FC-M06**：3 gauge + 结构化 ERROR 暴露腐化频率/陈旧度/生效规模。

### 3.7 ViolationReporter — 独立留痕流 + 有界并发去重（REQ-004 / R1 整改 FC-M05+MN-01+tech-MC-01）
```java
private static final Logger WAIVED_LOG = LoggerFactory.getLogger("whale.audit.waived");      // INFO 独立流
private static final Logger EXEMPTION_LOG = LoggerFactory.getLogger("whale.audit.exemption"); // WARN 独立流
// ruleId={} 形态与 violation 一致→e2e 正则 ruleId=(WH\d{3}) 原样提取(AC-004-06)
private static final String WAIVED_PATTERN = "whaleAudit waived | ruleId={} | fingerprint=\"{}\" "
        + "| dbType={} | exemptionId={} | reason=\"{}\" | owner={} | reviewBy={} | attribution=\"{}\"";
private static final String EXPIRED_PATTERN = "whaleAudit exemption-expired | ruleId={} | fingerprint=\"{}\" "
        + "| dbType={} | exemptionId={} | reviewBy={} | owner={} | reason=\"{}\" | action=失效回阻断";
public static final int MAX_EXPIRED_WARNED = 4096;   // FC-M05/MN-02:有界上限,超限整体清空(best-effort 去重,非安全闸)
private final Set<String> expiredWarned = ConcurrentHashMap.newKeySet();   // tech-MC-01:并发集,非 HashSet+实例锁
public void reportWaived(ExemptionEntry entry, Violation violation, String fingerprint, String attribution) {
    if (!WAIVED_LOG.isInfoEnabled()) return;     // INFO 关闭只是不留痕,豁免决策不受影响(SQL 照常放行);不限流
    WAIVED_LOG.info(WAIVED_PATTERN, violation.getRuleId(), fingerprint, violation.getDbType(),
            entry.id(), entry.reason(), entry.owner(), entry.reviewBy(), attribution);
}
public boolean reportExemptionExpired(ExemptionEntry entry, Violation violation, String fingerprint) {   // 去 synchronized
    if (!EXEMPTION_LOG.isWarnEnabled()) return false;   // MN-01:WARN 关闭不登记去重→后续启用仍能补发首次过期告警
    String dedupKey = entry.id() + "|" + entry.reviewBy();   // 含 reviewBy:续期后再过期是新事件,允许再告警
    if (expiredWarned.size() >= MAX_EXPIRED_WARNED) expiredWarned.clear();   // FC-M05/MN-02:有界(best-effort)
    if (!expiredWarned.add(dedupKey)) return false;
    EXEMPTION_LOG.warn(EXPIRED_PATTERN, violation.getRuleId(), fingerprint, violation.getDbType(),
            entry.id(), entry.reviewBy(), entry.owner(), entry.reason());
    return true;
}
public int expiredWarnedCount() { return expiredWarned.size(); }   // 观测/测试:验证有界(并发集最终一致快照)
```
> 独立流:豁免是预期正常路径,混入 violation 会污染 e2e ViolationCapture 取证。过期绝不放 waived 流(过期违规未被豁免,它重新被阻断;混入会被 WaivedCapture 误提取)。去重态落长生命周期 reporter(Filter 持 volatile),非每条 SQL 新建的 disposer。指标逐次累加不受去重影响。**tech-MC-01/FC-M05/MN-02**:reportExemptionExpired 仅触碰并发集 + 线程安全 logger(不碰限流窗口表 windows),故去实例锁;去重集有界并发,超限整体清空至多让已告警条目再告警一次,ExemptionExpired 指标在 disposer 侧逐次累加不受影响。**MN-01**:先判 isWarnEnabled 再登记,关闭 WARN 不占去重槽。

### 3.8 AuditMetrics — 豁免计数与 violation 互斥（REQ-004）
```java
private final ConcurrentMap<String, AtomicLong> exemptionHits = new ConcurrentHashMap<String, AtomicLong>();    // 键=ruleId
private final ConcurrentMap<String, AtomicLong> exemptionExpired = new ConcurrentHashMap<String, AtomicLong>();
public void incExemptionHit(String ruleId) { bump(exemptionHits, ruleId); }       // 命中不计 incViolation
public void incExemptionExpired(String ruleId) { bump(exemptionExpired, ruleId); }
// bump:computeIfAbsent 原子建槽,避免「先 get 再 put」竞态
public Map<String, Long> getExemptionHits() { return snapshotOf(exemptionHits); }
public Map<String, Long> getExemptionExpired() { return snapshotOf(exemptionExpired); }
```
> 互斥由 dispose 的 continue 保证(§3.5)。周期日志含 exemptionHits/exemptionExpired;JMX 经 AuditVerdictMXBean 暴露。

### 3.9 SqlFingerprintTool — 指纹→台账标量字节级闭环（REQ-005）
```java
public static String toLedgerScalar(String sql, DbType dbType) {   // 运维工具入口,复用同包 SqlFingerprints.parameterize
    String fingerprint = SqlFingerprints.parameterize(sql, dbType);
    if (fingerprint == null) throw new IllegalArgumentException(
            "无法生成指纹：SQL 解析失败（parameterize 返回 null），指纹不可得的 SQL 不可豁免");
    return escape(fingerprint);
}
static String escape(String fingerprint) {   // ExemptionsParser 双引号标量契约的精确逆
    String escaped = fingerprint.replace("\\", "\\\\").replace("\"", "\\\"")
            .replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t");
    for (int i = 0; i < escaped.length(); i++)
        if (Character.isISOControl(escaped.charAt(i))) throw new IllegalArgumentException(
                "指纹含受限 YAML 子集无法表示的控制字符，无法生成可粘贴标量");   // 其余控制字符 fail-loud
    return "\"" + escaped + "\"";
}
```
> 字节级闭环(工具→台账→解析→match)由 SqlFingerprintToolRoundTripTest 守卫。盲评 Minor-1:跨 overload 断言经 SqlParser 验证三方言一致。生产 dispose 用 parameterize(SQLStatement,DbType)(StatementEvaluator:163);工具/applyMarking 用 parameterize(String,DbType)。

### 3.10 AuditConfig — appName 经 Builder 接入（REQ-003，摘要）
`private final String appName`(未配置=null→所有例外不生效)。规范构造 `AuditConfig(Builder b)` 唯一入口,`this.appName=b.appName`;既有 4 个 telescoping 公共构造器逐级 delegate,appName 留 null 兼容存量。`Builder.appName(String)`/`getAppName()`。**不扩第 13 参**(遵守 :110 builder 契约)。Loader.build() 经 `KEY_APP_NAME="whale.audit.appName"`(trim 非空才生效,null/空白→null)显式设置。

## 3A. R1 走查整改映射（提交 `85472d6`，供 R2 复核）

| R1 编号 | 席位/级别 | 问题 | 整改 | 证据(测试/文档) |
|---|---|---|---|---|
| MC-01 | arch major | `lastGoodExemptionSet` 不按路径绑定：切换/取消配置后新坏文件可复活**已退役**台账 | §3.6 加 `lastGoodExemptionPath` 配对，仅同路径失败才复用；取消/切换清空 lastGood | RuleConfigLoaderExemptionTest：`pathSwitchToBrokenFileDoesNotResurrectOldLedger` / `unsettingPathClearsLastGoodSoLaterBrokenReloadStaysEmpty` / `samePathBrokenStillReusesLastGood`（RED 2 红→GREEN） |
| FC-M05 + arch MN-02 + tech-MC-01 | feas/arch/tech | `expiredWarned` HashSet 无界 + `reportExemptionExpired` 实例锁瓶颈（高频过期） | §3.7 改 `ConcurrentHashMap.newKeySet()` 有界（上限 4096 整体清空）+ 去实例锁 | ViolationReporterTest：`expiredWarnedSetIsBounded` |
| MN-01 | arch minor | WARN 关闭时仍登记去重→后续启用永久静默 | §3.7 先判 `isWarnEnabled` 再登记去重 | ViolationReporterTest：`expiredWarnNotRegisteredWhenWarnDisabled`（RED 1 红→GREEN） |
| FC-M06 | feas major | 台账腐化不可观测：命中/过期有 JMX，但加载失败频率/陈旧度/生效规模无 gauge | §3.6 加 `exemptionLoadFailureCount`(AtomicLong) / `lastExemptionSuccessMillis` / `entryCount` gauge + 结构化 ERROR | RuleConfigLoaderExemptionTest：`loadFailureCountAndLastSuccessGauges` / `entryCountGaugeReflectsEffectiveLedger` / `failureLogCarriesCumulativeCountAndStaleness` |

TDD：RED 58 定向测试 3 红（2 路径复活 + 1 WARN 关闭登记去重）→ GREEN 62 定向测试 0 红；全量 `mvn verify` **1804 测试 0 失败 0 错误 3 跳过**，core/demo 覆盖率检查满足（line≥0.91/branch≥0.81 棘轮未破），ArchitectureConstraintTest 9/9，pre-commit 静态门（Gate 1 Code Quality / Gate 3 Complexity / Gate 4 Principles / Gate 5 Coverage 93.95%）PASS。

## 4. 测试覆盖与锁定边界（16 测试文件，全套件绿，TDD 同提交）

- **归一后同键**：IN 列表元素个数/注释/大小写/空白归一后四元组同键命中。
- **WH005 值敏感**(深分页大 OFFSET=warn)：模板级例外=豁免所有绑定值(手册+审批模板显式声明)。
- **到期**：当日 inclusive、次日 UTC 失效回阻断；注入固定 Clock 锁边界(AC-004-04/07)；reviewBy 缺省长期有效；续期后再过期允许再告警。
- **fail-closed 各分支**：语法错/未知 ruleId/非法 dbType/未知键/键序错乱/缺必填/空值/悬空转义/不支持转义/未闭合引号/行内注释/tab→抛异常带行号；解析失败保留上一份有效台账+ERROR；首次失败→空台账。
- **appName 缺失/不匹配**：null/空白→不生效+一次性 WARN(闩锁永久静默,判定仍每次 false)；守卫接线测试(注入独立实例验证 tryWaive consult)；appName 不匹配→不命中。
- **指纹不可得**：parameterize null→find 不命中维持阻断(REQ-EX-03)。
- **指标互斥**：命中只计 exemptionHits 不计 incViolation；过期计 exemptionExpired 且仍走 violation 计数/阻断。
- **留痕分流**：WAIVED 独立 INFO(e2e ViolationCapture 看不见)；过期独立 WARN entry 去重；ruleId=(WH\d{3}) 可提取。
- **字节级往返**：escape→台账→decode→match，三方言一致；多行指纹 \n\r\t 承载。
- **热加载隔离**：坏台账不冻结 rules；不可变原子发布无 torn read；过期扫描 gauge 无流量也暴露腐化。
- **架构合规**：ArchitectureConstraintTest 9/9(新类归层+分层不变量)；CCN 清零；覆盖率棘轮 line≥0.91/branch≥0.81。
- **文档同源**(新 ExemptionDocConsistencyTest,REQ-006/AC-006-01/03/04)：手册/审批模板安全声明(威胁模型/0640/PR/UTC/回滚/漂移/WH005 模板级)改文档即红；指标文档⇄MXBean 双向一致。

## 5. 各席位走查问题

**architecture**：单点收口顺序(治理封顶→佐证→例外→计数)是否稳固？fail-closed 与既有 fail-open 边界是否清晰不冲突？不可变 Set+volatile 原子发布是否无 torn read？归层与规则层零改动是否守住？Builder 接入是否避免构造器爆炸？独立留痕流是否保 e2e 取证不回归？

**technical**：fail-closed 解析器各拒绝分支是否完备(有无静默吸收成放行的路径)？escape↔decode 是否精确互逆(字节级)？tryWaive 五分支(OFF/appName 缺失/无匹配/过期/命中)与指标互斥是否正确？到期 inclusive 与整批同一 Clock 是否一致？一次性 WARN 闩锁 isWarnEnabled-before-CAS 与并发语义？过期去重键 id|reviewBy 与长生命周期 reporter 持有？四元组归一两侧口径是否一致无分叉？

**feasibility**：每 reload 无条件重读重解析(不做 mtime 短路)成本与 30s/JMX 周期是否可接受？O(1) 匹配在数百万次/日热路径开销？运维录入闭环(违规日志带 ruleId+指纹+dbType 可直接复制+指纹工具)是否降歧义？到期回阻断+过期 gauge+审批模板(reason/owner 必填,WH005 模板级豁免显式声明)是否可运维？受限 YAML 子集(零新依赖手写解析器)相对 SnakeYAML 取舍是否合理？

## 5A. 锁定决策澄清与省略取证（不改代码，供 R2 复核）

以下 R1 意见指向**用户已锁定设计**，本轮不改代码，逐条说明为何成立 + 取证位置：

- **FC-M01（keep-last-good 语义）**：坏台账复用上一份有效台账是锁定 fail-closed 设计（绝不因解析失败放行）。R1 担忧「复活已退役豁免」已由 **MC-01 路径绑定**消除（见 §3.6/§3A）；应急止血旁路 = 移除/置空 `whale.audit.exemptions.path` → 空台账 → 全部例外即时失效（手册 §11.9 回滚路径，**无需 redeploy**）。
- **FC-M02（每 reload 无条件重读，不做 mtime 短路）**：`reload()`/`load()` synchronized 单写者 + O(1) 不可变 Set 匹配；台账规模在数百~数千条级，重解析在 30s/JMX 周期内开销可忽略（feasibility 席实测）；不做短路是为即时感知运维手改，符合热加载意图。
- **FC-M03（WAIVED INFO 不限流）**：豁免是**预期正常路径 + 审批问责留痕**（reason/owner 必填），INFO 独立流混入 violation 会污染 e2e ViolationCapture 取证；每条 WAIVED 必留痕是设计意图，非刷屏缺陷。
- **FC-M04（WH005 模板级豁免 = 放行所有绑定值）**：值敏感规则（深分页大 OFFSET）parameterize 指纹模板归一后**不含具体绑定值**，豁免该指纹即豁免该模板下所有值——手册 §11.10 与审批模板第四节**显式声明并经 ExemptionDocConsistencyTest 同源锁定**（改文档即红）。这是用户明确锁定的安全口径，非漏洞。
- **FC-M06 取证补强**：命中/过期指标经 `AuditMetrics.getExemptionHits/getExemptionExpired`（289/294）+ `AuditVerdictMXBean` 接口声明（34/43）走 **JMX** 暴露；§3.6 新增 3 gauge 为 **API 级**（对齐既有 `getLastExpiredExemptionCount` 先例，**未新造 MXBean**——避免过度设计与内聚破坏）。
- **FC-M07 取证**：appName 未配置 fail-closed 由 `ExemptionAppNameGuardTest`（闩锁永久静默、判定仍每次 false）+ `unconfiguredPathYieldsEmptySetWithoutError` + 手册 §11.9 回滚路径覆盖。
- **FC-N03/N06/N07**：威胁模型（appName 非安全边界）、补偿控制（版本控制 + PR 审批 + 0640）、UTC 当日 inclusive 到期口径、parameterize 漂移 fail-safe —— 均由 **ExemptionDocConsistencyTest**（REQ-006 / AC-006-01/03/04）文档同源强制。

## 6. 裁决请求

基于以上安全关键核心代码原文，按 code-walkthrough 格式给出 APPROVED/REQUEST_CHANGES/REJECTED + confidence + critical_issues/major_concerns/minor_concerns。Critical/Major 零容忍。省略文件(§2)已显式列出，验证侧由 §4+全套件绿保证；若认为某省略文件含必须直审的安全判定面，请点名，我将补充原文重审(不隐形截断核心 hunk)。**R2 请重点复核**：§3A（R1 四个真实整改 MC-01/FC-M05+MN-01+tech-MC-01/FC-M06 的整改原文 + TDD 证据）是否闭合，§5A（FC-M01/M02/M03/M04 锁定设计澄清 + FC-M06/M07/N03/N06/N07 取证）是否接受为设计意图而非缺陷。
