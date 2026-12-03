package io.github.boyingliu01.whaleaudit.gate;

/*
 * ═══════════════════════════════════════════════════════════════════════════
 * 【文档⇄代码同源守卫（sprint-20261010-19 / issue #4 的 AC-1.4）】
 *
 * 目的：使用手册的 unknownNodes「已知叶子分类表」必须与
 * RuleSupport.KNOWN_LEAF_TYPES 白名单保持同源——防止文档腐化后
 * 使用方据过时分类表误判 unknownNodes 信号（issue #4 根诉求：
 * "使用方无法判断是否影响判定结论"）。
 *
 * 提取契约（双方钉死）：
 *   - 代码侧：RuleSupport.java 中 KNOWN_LEAF_TYPES 初始化块内一类型一行的
 *     "XxxExpr.class," 字面量（扫描正则提取简单名）；表源侧已知叶子
 *     （SQLIdentifierExpr/SQLPropertyExpr）已包含在 KNOWN_LEAF_TYPES 内，
 *     由 isKnownLeafTableSource 谓词复用，无需单独登记。
 *   - 文档侧：使用手册 <!-- known-leaf:start --> .. <!-- known-leaf:end -->
 *     哨兵区间内反引号包裹的类型简单名。
 *
 * 断言双向（fail-closed）：
 *   ① 代码出现的类型必须出现在手册分类表（未登记 fail）；
 *   ② 手册分类表登记的类型必须能在代码 KNOWN_LEAF_TYPES 找到（孤儿 fail）。
 * ═══════════════════════════════════════════════════════════════════════════
 */

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

class MetricsDocConsistencyTest {

    private static final String RULE_SUPPORT_RELATIVE =
            "whaleaudit-core/src/main/java/io/github/boyingliu01/whaleaudit/rules/RuleSupport.java";
    private static final String MANUAL_RELATIVE = "docs/whaleaudit-使用手册.md";
    private static final String SENTINEL_START = "<!-- known-leaf:start -->";
    private static final String SENTINEL_END = "<!-- known-leaf:end -->";

    /** 代码侧：KNOWN_LEAF_TYPES 初始化块内一类型一行的 "XxxExpr.class," 契约。 */
    private static final Pattern CLASS_LITERAL = Pattern.compile("([A-Za-z0-9_.]+)\\.class");

    /** 文档侧：哨兵区间内反引号包裹的类型名（收紧为 *Expr 形态，白名单 8 类型均以此结尾）。 */
    private static final Pattern TICKED_NAME = Pattern.compile("`([A-Za-z][A-Za-z0-9]*Expr)`");

    @Test
    void manualLeafTableMatchesKnownLeafTypesBidirectionally() throws Exception {
        Path repoRoot = resolveRepoRoot();
        Set<String> codeTypes = extractKnownLeafTypes(
                repoRoot.resolve(Paths.get(RULE_SUPPORT_RELATIVE)));
        Set<String> docTypes = extractManualLeafSection(
                repoRoot.resolve(Paths.get(MANUAL_RELATIVE)));

        assertThat(codeTypes).as("代码侧白名单提取不得为空（扫描契约破坏?）").isNotEmpty();
        assertThat(docTypes).as("手册分类表提取不得为空（哨兵区间缺失?）").isNotEmpty();

        Set<String> missingInDoc = new TreeSet<String>(codeTypes);
        missingInDoc.removeAll(docTypes);
        Set<String> orphansInDoc = new TreeSet<String>(docTypes);
        orphansInDoc.removeAll(codeTypes);

        if (!missingInDoc.isEmpty() || !orphansInDoc.isEmpty()) {
            throw new AssertionError("unknownNodes 分类表与 KNOWN_LEAF_TYPES 不同源（双向 fail-closed）。\n"
                    + "代码有而手册缺（补进 known-leaf 哨兵区间）: " + missingInDoc + "\n"
                    + "手册登记而代码无（从分类表移除或补代码）: " + orphansInDoc + "\n"
                    + "维护口径：修改 RuleSupport.KNOWN_LEAF_TYPES 时必须同步"
                    + " docs/whaleaudit-使用手册.md 的分类表（本测试强制）。");
        }
    }

    /** 从 RuleSupport 源文本的 KNOWN_LEAF_TYPES 初始化块提取类型简单名。 */
    static Set<String> extractKnownLeafTypes(Path ruleSupportJava) throws IOException {
        String src = new String(Files.readAllBytes(ruleSupportJava), StandardCharsets.UTF_8);
        // 锚定声明式（含 " ="），避免 javadoc 的 {@link #KNOWN_LEAF_TYPES} 提前命中
        int blockStart = src.indexOf("KNOWN_LEAF_TYPES =");
        if (blockStart < 0) {
            throw new AssertionError("RuleSupport.java 中找不到 KNOWN_LEAF_TYPES 声明（重构后请同步本守卫的提取契约）");
        }
        int blockEnd = src.indexOf(");", blockStart);
        if (blockEnd < 0) {
            throw new AssertionError("KNOWN_LEAF_TYPES 初始化块未闭合（契约形态破坏）");
        }
        String block = src.substring(blockStart, blockEnd);
        Set<String> names = new LinkedHashSet<String>();
        Matcher m = CLASS_LITERAL.matcher(block);
        while (m.find()) {
            String fqn = m.group(1);
            names.add(fqn.substring(fqn.lastIndexOf('.') + 1));
        }
        return names;
    }

    /** 从使用手册的 known-leaf 哨兵区间提取反引号类型名；哨兵缺失/未闭合 fail-closed。 */
    static Set<String> extractManualLeafSection(Path manual) throws IOException {
        String doc = new String(Files.readAllBytes(manual), StandardCharsets.UTF_8);
        int start = doc.indexOf(SENTINEL_START);
        int end = doc.indexOf(SENTINEL_END);
        if (start < 0 || end < 0 || end < start) {
            throw new AssertionError("使用手册缺少成对的 " + SENTINEL_START + " / " + SENTINEL_END
                    + " 哨兵区间（分类表登记缺失，fail-closed）");
        }
        String section = doc.substring(start + SENTINEL_START.length(), end);
        Set<String> names = new LinkedHashSet<String>();
        Matcher m = TICKED_NAME.matcher(section);
        while (m.find()) {
            names.add(m.group(1));
        }
        return names;
    }

    private static Path resolveRepoRoot() {
        Path start = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        Path dir = start;
        while (dir != null) {
            if (Files.isDirectory(dir.resolve("whaleaudit-core"))
                    && Files.isDirectory(dir.resolve("whaleaudit-demo"))) {
                return dir;
            }
            dir = dir.getParent();
        }
        throw new AssertionError("repo-root 解析失败：自 " + start
                + " 向上未找到同时含 whaleaudit-core 与 whaleaudit-demo 的祖先目录");
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // 【AC-019 M2：PostgreSQL 计划侧新增计数器 / 配置键的文档⇄代码同源守卫】
    //
    // 守三件「改错了也不会有运行时报错」的事：
    //   ① M2 新增的三个计数器必须在使用手册里有名字、有出处；
    //   ② M2 新增的配置键必须在手册里出现，且键名与 ExplainConfig 的常量绑定；
    //   ③ M2 之前的既有 JMX 属性一个都不许改名或删除——运维的看板、告警规则
    //      与采集脚本都是按属性名写的，改名等于静默断链（真机表现是「指标还在，
    //      但看板不响了」）。
    //
    // ④ 补一条 README 的属性总数守卫：README 写着「N 个只读属性」，这个 N
    //    之前就已经过期过（写着 20、实际 22）。属性表是运维的抄写对象，
    //    数字错一次就会被抄进告警规则。
    // ═══════════════════════════════════════════════════════════════════════════

    private static final String EXPLAIN_DIR_RELATIVE =
            "whaleaudit-core/src/main/java/io/github/boyingliu01/whaleaudit/explain";
    private static final String README_RELATIVE = "README.md";

    /**
     * M2 新增的 JMX 只读属性名。
     *
     * <p>{@code DialectMismatch} 已于 issue #31 移除：它判定的是
     * {@code whale.audit.explain.dialect} 与 {@code whale.audit.dbtype} 是否冲突，
     * 而方言后来收敛为单键（{@code dbtype}），冲突状态不再可达。
     * 「配置的 dbType 与真实库不一致」由 {@code ProbeMismatchCount} 覆盖。
     * 这是<b>有意删除</b>，不是改名或遗漏。</p>
     */
    private static final String[] M2_NEW_ATTRIBUTES = {
            "MultiStatementSkipped", "QueryTimeoutInvalid"};

    /** M2 之前（0.6.1.0 基线）已有的 22 个 JMX 属性：只许保留，不许改名/删除。 */
    private static final String[] PRE_EXISTING_ATTRIBUTES = {
            "Submitted", "Dropped", "Eligible", "Sampled",
            "Succeeded", "Failed", "FailedByKind",
            "CacheHits", "CacheMisses",
            "CircuitOpen", "RateLimited", "UnsupportedDialect", "NonSelectSkipped", "SqlUnavailable",
            "FingerprintTableEvicted", "FingerprintCountsDiscarded",
            "CollectLatencyCount", "LastCollectLatencyMillis", "AverageCollectLatencyMillis",
            "P95CollectLatencyMillis", "Downgraded", "RuleViolations"};

    /** M2 新增的 sink 入口（指标写入侧的方法名）；{@code planDialectMismatch} 随 #31 一并移除。 */
    private static final String[] M2_SINK_METHODS = {
            "planMultiStatementSkipped", "planQueryTimeoutInvalid"};

    /**
     * MXBean 只读属性：同一行内 {@code getXxx();} 形式的声明。
     *
     * <p>用「整行不跨行 + 以 {@code ;} 收尾」而不是「返回类型白名单」，是因为返回类型
     * 形态会变（{@code long} / {@code Map<String, Long>}），而「无参 getter 且以分号结尾」
     * 这个契约在接口里是稳定的。</p>
     */
    private static final Pattern MXBEAN_GETTER = Pattern.compile(
            "(?m)^[^\\n]*?\\b(get[A-Z]\\w*)\\s*\\(\\s*\\)\\s*;");

    /** 配置键常量与其字面量后缀：`KEY_X = PREFIX + "xxx"`。 */
    private static final Pattern KEY_CONSTANT = Pattern.compile(
            "(\\w+)\\s*=\\s*PREFIX\\s*\\+\\s*\"([^\"]+)\"");

    /** README 里「PlanMetricsMXBean（N 个只读属性）」。 */
    private static final Pattern README_ATTRIBUTE_COUNT = Pattern.compile(
            "PlanMetricsMXBean`[^\\n]{0,40}?（(\\d+) 个只读属性）");

    @Test
    @DisplayName("AC-019 M2：新增的三个计划计数器在手册里有名字")
    void m2PlanCountersAreDocumentedInManual() throws IOException {
        Path repoRoot = resolveRepoRoot();
        String manual = readText(repoRoot.resolve(MANUAL_RELATIVE));

        for (String attribute : M2_NEW_ATTRIBUTES) {
            assertThat(manual)
                    .as("使用手册必须记录 M2 新增的 JMX 属性 `%s`（运维按名字建看板）。"
                            + "补录位置：§8.5「全部属性」表与 §8.8 排障表。", attribute)
                    .contains(attribute);
        }
    }

    @Test
    @DisplayName("AC-019 M2：超时配置键在手册里出现，且与 ExplainConfig 的常量绑定")
    void m2QueryTimeoutKeyIsDocumentedAndBoundToCode() throws IOException {
        Path repoRoot = resolveRepoRoot();
        Path explainDir = repoRoot.resolve(Paths.get(EXPLAIN_DIR_RELATIVE));
        String manual = readText(repoRoot.resolve(MANUAL_RELATIVE));

        String prefix = extractPrefix(explainDir.resolve("ExplainConfig.java"));
        String keySuffix = extractKeySuffix(explainDir.resolve("ExplainConfig.java"),
                "KEY_QUERY_TIMEOUT_SECONDS");
        String fullKey = prefix + keySuffix;

        assertThat(manual)
                .as("使用手册必须给出超时配置键的完整名称 `%s`（照抄的人拼错就是静默失效）。", fullKey)
                .contains(fullKey);
    }

    @Test
    @DisplayName("AC-019 M2：三个 sink 入口在代码里存在，且与 JMX 属性名一一对应")
    void m2SinkMethodsExistAndMapToAttributes() throws IOException {
        Path repoRoot = resolveRepoRoot();
        Path explainDir = repoRoot.resolve(Paths.get(EXPLAIN_DIR_RELATIVE));

        String sinkInterface = readText(explainDir.resolve("PlanDiagnosticsMetricsSink.java"));
        String planMetrics = readText(explainDir.resolve("PlanMetrics.java"));
        String noop = readText(explainDir.resolve("NoopPlanMetricsSink.java"));
        String adapter = readText(explainDir.resolve("PlanMetricsSinkAdapter.java"));

        for (String method : M2_SINK_METHODS) {
            assertThat(sinkInterface)
                    .as("指标 sink 接口必须声明 `%s`", method)
                    .contains(method + "(long delta)");
            assertThat(planMetrics)
                    .as("PlanMetrics 必须实现 `%s`", method)
                    .contains(method + "(long delta)");
            assertThat(noop)
                    .as("NoopPlanMetricsSink 必须实现 `%s`（否则关闭态会 NPE）", method)
                    .contains(method + "(long delta)");
            assertThat(adapter)
                    .as("PlanMetricsSinkAdapter 必须实现 `%s`", method)
                    .contains(method + "(long delta)");
        }

        // sink 入口名 → JMX 属性名：去 plan 前缀 + 首字母大写。改了映射，属性名就变了。
        Set<String> attributes = collectMxBeanAttributes(explainDir);
        for (String method : M2_SINK_METHODS) {
            String attribute = method.substring("plan".length());
            attribute = Character.toUpperCase(attribute.charAt(0)) + attribute.substring(1);
            assertThat(attributes)
                    .as("sink 入口 `%s` 对应的 JMX 属性 `%s` 必须仍在 PlanMetricsMXBean 上", method, attribute)
                    .contains(attribute);
        }
    }

    @Test
    @DisplayName("AC-019 M2：M2 之前的既有 JMX 属性既没改名也没被删，且手册仍在")
    void preExistingJmxAttributesAreNotRenamedNorDeleted() throws IOException {
        Path repoRoot = resolveRepoRoot();
        Path explainDir = repoRoot.resolve(Paths.get(EXPLAIN_DIR_RELATIVE));
        Set<String> attributes = collectMxBeanAttributes(explainDir);
        String manual = readText(repoRoot.resolve(MANUAL_RELATIVE));

        Set<String> missingInCode = new TreeSet<String>();
        for (String attribute : PRE_EXISTING_ATTRIBUTES) {
            if (!attributes.contains(attribute)) {
                missingInCode.add(attribute);
            }
        }
        assertThat(missingInCode)
                .as("M2 之前的既有 JMX 属性从 PlanMetricsMXBean 上消失了。"
                        + "改名或删除会让运维看板/告警规则静默失效——要改名必须走 breaking change 流程。")
                .isEmpty();

        Set<String> missingInDoc = new TreeSet<String>();
        for (String attribute : PRE_EXISTING_ATTRIBUTES) {
            if (!manual.contains(attribute)) {
                missingInDoc.add(attribute);
            }
        }
        assertThat(missingInDoc)
                .as("使用手册丢失了对既有 JMX 属性的说明")
                .isEmpty();
    }

    @Test
    @DisplayName("AC-019 M2：README 声明的只读属性数量与代码一致")
    void readmeAttributeCountMatchesCode() throws IOException {
        Path repoRoot = resolveRepoRoot();
        Path explainDir = repoRoot.resolve(Paths.get(EXPLAIN_DIR_RELATIVE));
        Set<String> attributes = collectMxBeanAttributes(explainDir);

        String readme = readText(repoRoot.resolve(README_RELATIVE));
        Matcher m = README_ATTRIBUTE_COUNT.matcher(readme);
        if (!m.find()) {
            throw new AssertionError("README.md 里找不到「PlanMetricsMXBean（N 个只读属性）」的表述"
                    + "（改写该段后请同步本守卫，否则属性总数守卫会静默失去对象）");
        }
        int documented = Integer.parseInt(m.group(1));
        assertThat(documented)
                .as("README 写 %d 个只读属性，代码里实际是 %d 个（%s）。"
                        + "属性表是运维的抄写对象，数字错一次就会被抄进告警规则。",
                        documented, attributes.size(), attributes)
                .isEqualTo(attributes.size());
    }

    // ------------------------------------------------------------------
    // 提取辅助
    // ------------------------------------------------------------------

    /** 沿 extends 链解析出某个 MXBean 接口暴露的全部只读属性名（去 get 前缀）。 */
    private static Set<String> collectMxBeanAttributes(Path explainDir) throws IOException {
        Set<String> attributes = new LinkedHashSet<String>();
        collectMxBeanAttributes(explainDir, "PlanMetricsMXBean", attributes,
                new LinkedHashSet<String>());
        return attributes;
    }

    private static void collectMxBeanAttributes(Path explainDir, String interfaceName,
            Set<String> attributes, Set<String> visited) throws IOException {
        if (!visited.add(interfaceName)) {
            return;
        }
        String src = readText(explainDir.resolve(interfaceName + ".java"));
        Matcher getter = MXBEAN_GETTER.matcher(src);
        while (getter.find()) {
            String name = getter.group(1);
            attributes.add(name.substring("get".length()));
        }
        String parents = parseParentInterfaces(src, interfaceName);
        if (parents == null) {
            return;
        }
        for (String parent : parents.split(",")) {
            String trimmed = parent.trim();
            if (!trimmed.isEmpty()) {
                collectMxBeanAttributes(explainDir, trimmed, attributes, visited);
            }
        }
    }

    /**
     * 取出接口声明里的父接口列表（{@code extends A, B, C}）。
     *
     * <p>用字符串定位而不是一条正则：{@code extends} 与 {@code &#123;} 之间的片段里
     * {@code \w} 与 {@code \s} 都可能出现，写成 {@code [\w,\s]+?} 就构成重叠量词
     * （SpotBugs 报 REDOS）。这里只做两次 indexOf，语义更直白。</p>
     */
    private static String parseParentInterfaces(String src, String interfaceName) {
        int decl = src.indexOf("interface " + interfaceName);
        if (decl < 0) {
            throw new AssertionError("找不到接口声明 " + interfaceName
                    + "（重构后请同步本守卫的解析契约）");
        }
        int brace = src.indexOf('{', decl);
        if (brace < 0) {
            throw new AssertionError("接口 " + interfaceName + " 的声明未闭合");
        }
        String header = src.substring(decl, brace);
        int ext = header.indexOf("extends");
        if (ext < 0) {
            return null;
        }
        return header.substring(ext + "extends".length()).trim();
    }

    /** 取出 {@code PREFIX = "..."} 的字面量前缀。 */
    private static String extractPrefix(Path explainConfigJava) throws IOException {
        String src = readText(explainConfigJava);
        Matcher m = Pattern.compile("String\\s+PREFIX\\s*=\\s*\"([^\"]+)\"").matcher(src);
        if (!m.find()) {
            throw new AssertionError("ExplainConfig.java 中找不到 PREFIX 字面量"
                    + "（常量改名后请同步本守卫的提取契约）");
        }
        return m.group(1);
    }

    /** 取出 {@code KEY_XXX = PREFIX + "..."} 里 PREFIX 之后的那段字面量。 */
    private static String extractKeySuffix(Path explainConfigJava, String constantName)
            throws IOException {
        String src = readText(explainConfigJava);
        Matcher m = KEY_CONSTANT.matcher(src);
        while (m.find()) {
            if (constantName.equals(m.group(1))) {
                return m.group(2);
            }
        }
        throw new AssertionError("ExplainConfig.java 中找不到 " + constantName
                + " 的 PREFIX + \"...\" 声明（常量改名后请同步本守卫的提取契约）");
    }

    private static String readText(Path file) throws IOException {
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }
}
