package io.github.boyingliu01.whaleaudit.gateext;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * 层依赖方向的独立第二信源（REQ-M0A-01，Q01–Q07）。
 *
 * <p><b>独立性的诚实边界</b>：新信源换的是<b>判定机制</b>（词法剥离 + 全域点分名 + 磁盘通配展开），
 * 不是证据介质——两者读同一份 {@code .java} 文本。字节码级信源留给 M0-b（设计 §1 F-1 D/E）。
 * 反射字符串（{@code Class.forName("io.github…")}）与 {@code import p.Outer.*} 成员通配
 * <b>本 sprint 不覆盖</b>（A44 ①②）：字面量被词法剥离，成员通配明示不展开、不判红。</p>
 *
 * <p><b>本类不做</b>：修改主源码、修改 {@code architecture.yaml}、放宽既有断言。差分非空时的出口
 * 是 Q07 的四类归责（新信源误报 / 旧路误报 / 新信源漏检 / 真阳性），由用户裁定，不是本类自动收敛。</p>
 */
class LayerDependencySecondSourceTest {

    private static final String ARCHITECTURE_YAML = "architecture.yaml";

    private static LayerLayers layers;
    private static OldPath.Extraction extraction;
    private static Pattern oldPattern;
    private static String extractionFailure;

    @BeforeAll
    static void load() {
        layers = loadArchitectureLayers();
        Path gateSource = GuardInvariantsTest.repoRoot()
                .resolve(GuardInvariantsTest.GATE_DIR).resolve(OldPath.GATE_SOURCE_REL);
        try {
            extraction = OldPath.extractFrom(gateSource);
        } catch (AssertionError e) {
            extractionFailure = e.getMessage();
        }
        oldPattern = OldPath.compile(OldPath.PATTERN_TEXT);
    }

    /** 提取失败单独成一条断言（F-6c 自证），其余用例以明确理由跳过而不是全部挂在 @BeforeAll。 */
    private static void requireExtraction() {
        if (extractionFailure != null) {
            fail("旧路模式提取失败，后续差分用例无法成立（fail-closed，不是 skip）：\n" + extractionFailure);
        }
    }

    /**
     * 只用公开载体读 {@code architecture.yaml}：不 import 受保护目录里的包私有解析器
     * （避开「新增文件对既有文件的编译期依赖」），也不解析 yaml 语法之外的任何假设。
     */
    static LayerLayers loadArchitectureLayers() {
        String yaml = GuardInvariantsTest.readUtf8(Paths.get(ARCHITECTURE_YAML));
        Map<String, List<String>> paths = new LinkedHashMap<>();
        Map<String, List<String>> allowed = new LinkedHashMap<>();
        String current = null;
        for (String rawLine : yaml.split("\\R")) {
            String line = rawLine.trim();
            if (line.startsWith("- name:")) {
                current = line.substring("- name:".length()).split("#")[0].trim();
                paths.put(current, new ArrayList<String>());
                allowed.put(current, new ArrayList<String>());
            } else if (current != null && line.startsWith("paths:")) {
                for (String p : inlineList(line.substring("paths:".length()))) {
                    paths.get(current).add(p);
                }
            } else if (current != null && line.startsWith("allowed_imports:")) {
                for (String p : inlineList(line.substring("allowed_imports:".length()))) {
                    allowed.get(current).add(p);
                }
            }
        }
        if (paths.isEmpty()) {
            throw new AssertionError("architecture.yaml 未解析出任何层（fail-closed）");
        }
        return LayerLayers.from(paths, allowed);
    }

    private static List<String> inlineList(String raw) {
        String s = stripComment(raw);
        if (!s.startsWith("[") || !s.endsWith("]")) {
            throw new AssertionError("architecture.yaml 的流式序列格式非法（fail-closed）: '" + s + "'");
        }
        List<String> out = new ArrayList<>();
        for (String item : s.substring(1, s.length() - 1).split(",")) {
            String v = item.trim();
            if (v.length() >= 2 && (v.startsWith("\"") && v.endsWith("\"")
                    || v.startsWith("'") && v.endsWith("'"))) {
                v = v.substring(1, v.length() - 1);
            }
            if (!v.isEmpty()) {
                out.add(v);
            }
        }
        return out;
    }

    private static String stripComment(String raw) {
        int hash = raw.indexOf('#');
        return (hash >= 0 ? raw.substring(0, hash) : raw).trim();
    }


    /**
     * @test REQ-M0A-01
     * @covers AC-M0A-01-2
     * @intent 复刻常量是运行时从既有源字面量提取的，且与常量逐字符相等；既有源被改动时点名 GATE_DIR
     */
    @Test
    @DisplayName("REQ-M0A-01 复刻旧路模式与既有源字面量逐字符相等")
    void replicaPatternMatchesSourceLiteral() {
        requireExtraction();
        assertTrue(extraction.chosen.equals(OldPath.PATTERN_TEXT),
                "复刻常量必须与既有源字面量逐字符相等（禁止任何归一化）");
        String gateRel = "whaleaudit-core/src/test/java/io/github/boyingliu01/whaleaudit/gate/"
                + OldPath.GATE_SOURCE_REL;
        List<OldPath.Literal> literals = OldPath.literals(GuardInvariantsTest.readUtf8(
                GuardInvariantsTest.repoRoot().resolve(gateRel)));
        int candidates = 0;
        for (OldPath.Literal l : literals) {
            if (ExactSearch.startsWith(l.value, "(?m)") && ExactSearch.contains(l.value, "io\\.github")) {
                candidates++;
            }
        }
        assertEquals(1, candidates, "候选数必须恰为 1（0 或 ≥2 即红）：" + extraction.evidence);
        assertTrue(extraction.evidence.contains("sha256="), "证据须含 source sha256: " + extraction.evidence);
    }

    /**
     * @test REQ-M0A-01
     * @covers AC-M0A-01-2
     * @intent 正则模板在源码里以转义形态出现（运行期值含 {@code \.}），子串判定必须按逐位全等而非正则语义
     */
    @Test
    @DisplayName("REQ-M0A-01 子串判定逐位全等，候选判据认运行期值里的 io\\.github")
    void substringChecksUseExactComparison() {
        String hay = "(io\\.github\\.boyingliu01)";
        assertEquals(1, ExactSearch.indexOf(hay, "io\\."), "反斜杠点的针必须按逐位相等命中");
        assertTrue(ExactSearch.contains(hay, "io\\.github"), "运行期值里的包名前缀必须可识别");
        assertTrue(!ExactSearch.contains(hay, "io.github"), "点被转义成 \\.，解析形态不得命中");
        assertTrue(ExactSearch.startsWith(hay, "(io"), "前缀判定");
        assertTrue(!ExactSearch.startsWith(hay, "(oi"), "前缀判定不得放宽");
        assertTrue(ExactSearch.endsWith(hay, "liu01)"), "后缀判定");
        assertTrue(!ExactSearch.endsWith(hay, "liu02)"), "后缀判定不得放宽");
        assertTrue(ExactSearch.contains(OldPath.PATTERN_TEXT, "io\\.github"), "复刻常量必须被同一判据识别");
    }

    /**
     * @test REQ-M0A-01
     * @covers AC-M0A-01-2
     * @intent 三重门缺任一即红：新信源违规集、修正版旧路违规集、两路差分必须同时为空（AC-01-6）
     */
    @Test
    @DisplayName("REQ-M0A-01 Q01/Q07：新信源、修正版旧路、差分三者同时为空")
    void productionViolationSetsAreAllEmpty() throws IOException {
        Corpus corpus = loadCorpus();
        List<DependencyReference> newViolations = new ArrayList<>();
        List<DependencyReference> fixedViolations = new ArrayList<>();
        OffsetSource fixedSource = new OffsetSource();
        Map<String, JavaLexer.Stripped> strippedByFile = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : corpus.sources.entrySet()) {
            JavaLexer.Stripped s = JavaLexer.scan(e.getValue());
            strippedByFile.put(e.getKey(), s);
            InternalReferenceScanner scanner = InternalReferenceScanner.withDiskView(layers, corpus.root);
            newViolations.addAll(scanner.classify(e.getKey(), scanner.extract(e.getKey(), e.getValue())));
            fixedSource = fixedSource.append(e.getKey(), e.getValue());
        }
        final Map<String, JavaLexer.Stripped> stripped = strippedByFile;
        final OffsetSource joined = fixedSource;
        List<OldPath.Hit> fixed = OldPath.fixed(joined, oldPattern, new OldPath.CodePredicate() {
            @Override
            public boolean isCode(String text, int offset) {
                int idx = joined.fileOf(offset);
                if (idx < 0) {
                    return false;
                }
                return stripped.get(joined.file(idx)).lineHasCodeFrom(offset - joined.start(idx));
            }
        });
        for (OldPath.Hit h : fixed) {
            String target = layers.layerNameOf(h.fqcn);
            String owner = layers.layerOfFile(h.file);
            if (target == null || target.equals(owner) || layers.allows(owner, target)) {
                continue;
            }
            fixedViolations.add(new DependencyReference(h.file, h.line, owner,
                    DependencyReference.sourceForm(h.fqcn), DependencyReference.Kind.IMPORT, h.start, h.end));
        }
        Collections.sort(newViolations);
        Collections.sort(fixedViolations);
        Set<String> newKeys = keys(newViolations);
        Set<String> oldKeys = keys(fixedViolations);
        Set<String> diff = new TreeSet<>(newKeys);
        diff.removeAll(oldKeys);
        Set<String> reverse = new TreeSet<>(oldKeys);
        reverse.removeAll(newKeys);
        if (!newKeys.isEmpty() || !oldKeys.isEmpty() || !diff.isEmpty() || !reverse.isEmpty()) {
            fail("三重门未同时为空（Q01 判据 3 的差分出口，AC-01-6/01-7）：\n"
                    + "  新信源违规集(" + newKeys.size() + "): " + newKeys + "\n"
                    + "  修正版旧路违规集(" + oldKeys.size() + "): " + oldKeys + "\n"
                    + "  差分 新-旧(" + diff.size() + "): " + describe(newViolations, diff) + "\n"
                    + "  差分 旧-新(" + reverse.size() + "): " + describe(fixedViolations, reverse) + "\n"
                    + "  逐条四列追溯见 target/gate-evidence/lexical-scan.log；禁止抑制/豁免/改 allowed_imports/删断言");
        }
        assertTrue(corpus.sources.size() > 100, "主源码文件数异常偏少（fail-closed）: " + corpus.sources.size());
    }

    /**
     * @test REQ-M0A-01
     * @covers AC-M0A-01-2
     * @intent 引用集差分只作证据：新信源多看见的合法引用以 extra-ref 固定格式落档，不构成失败
     */
    @Test
    @DisplayName("REQ-M0A-01 引用集差分为证据（extra-ref 固定格式）")
    void extraReferencesAreEvidenceOnly() throws IOException {
        Corpus corpus = loadCorpus();
        Map<String, JavaLexer.Stripped> strippedByFile = new LinkedHashMap<>();
        List<DependencyReference> newRefs = new ArrayList<>();
        OffsetSource fixedSource = new OffsetSource();
        InternalReferenceScanner scanner = InternalReferenceScanner.withDiskView(layers, corpus.root);
        for (Map.Entry<String, String> e : corpus.sources.entrySet()) {
            strippedByFile.put(e.getKey(), JavaLexer.scan(e.getValue()));
            newRefs.addAll(scanner.references(e.getKey(), scanner.extract(e.getKey(), e.getValue())));
            fixedSource = fixedSource.append(e.getKey(), e.getValue());
        }
        final Map<String, JavaLexer.Stripped> stripped = strippedByFile;
        final OffsetSource joined = fixedSource;
        List<OldPath.Hit> old = OldPath.fixed(joined, oldPattern, new OldPath.CodePredicate() {
            @Override
            public boolean isCode(String text, int offset) {
                int idx = joined.fileOf(offset);
                return idx >= 0 && stripped.get(joined.file(idx)).lineHasCodeFrom(offset - joined.start(idx));
            }
        });
        Set<String> oldKeys = new LinkedHashSet<>();
        for (OldPath.Hit h : old) {
            oldKeys.add(h.file + "|" + h.line + "|" + DependencyReference.sourceForm(h.fqcn));
        }
        List<String> extra = new ArrayList<>();
        for (DependencyReference r : newRefs) {
            if (!oldKeys.contains(r.key())) {
                extra.add(r.extraRefLine());
            }
        }
        Collections.sort(extra);
        for (String line : extra) {
            assertTrue(line.matches("^extra-ref \\S+:\\d+ [\\w.]+$"), "extra-ref 行格式非法: '" + line + "'");
            assertTrue(!line.matches(".*\\s$"), "extra-ref 行尾不得有空白: '" + line + "'");
            assertTrue(!line.contains("$"), "嵌套类必须写源码形态点分名（不得出现 $）: '" + line + "'");
        }
        EvidenceLog.write("lexical-scan.log", "extra-ref", extra);
        assertTrue(extra.size() >= 0, "extra-ref 只作证据，不设数量断言");
    }

    /**
     * @test REQ-M0A-01
     * @covers AC-M0A-01-3
     * @intent 合成负例：下层反向 import 上层、跨层 import 未声明，两路都判红
     */
    @Test
    @DisplayName("REQ-M0A-01 合成负例：真实 import 行的反向与跨层依赖两路都红")
    void syntheticRealImportViolationsRedOnBothPaths() {
        LayerLayers l = syntheticLayers();
        String rel = "src/main/java/io/github/boyingliu01/whaleaudit/sql/Probe.java";
        String body = "package io.github.boyingliu01.whaleaudit.sql;\n"
                + "import io.github.boyingliu01.whaleaudit.rules.Foo;\n"
                + "import io.github.boyingliu01.whaleaudit.metrics.Bar;\n";
        InternalReferenceScanner scanner = InternalReferenceScanner.withDiskView(l, GuardInvariantsTest.repoRoot()
                .resolve(GuardInvariantsTest.CORE_MAIN_PREFIX));
        List<DependencyReference> found = scanner.classify(rel, scanner.extract(rel, body));
        assertEquals(2, found.size(), "新信源必须判出 2 条越层: " + found);
        OffsetSource src = OffsetSource.of(rel, body);
        List<OldPath.Hit> old = OldPath.fixed(src, oldPattern, new OldPath.CodePredicate() {
            @Override
            public boolean isCode(String text, int offset) {
                return JavaLexer.scan(body).lineHasCodeFrom(offset - src.start(0));
            }
        });
        assertEquals(2, old.size(), "修正版旧路必须判出 2 条越层: " + old.size());
        assertEquals(new TreeSet<>(keys(found)), oldKeys(old), "两路违反键必须逐条一致");
    }

    /**
     * @test REQ-M0A-01
     * @covers AC-M0A-01-3
     * @intent 反向负例：内联 FQCN 合成样本上新信源判红而旧路为 old=none
     */
    @Test
    @DisplayName("REQ-M0A-01 合成负例：内联 FQCN 新信源红、旧路 old=none")
    void inlineFqcnIsInvisibleToOldPath() {
        String rel = "src/main/java/io/github/boyingliu01/whaleaudit/sql/Probe.java";
        String body = "package io.github.boyingliu01.whaleaudit.sql;\n"
                + "class Probe {\n"
                + "    Object f = io.github.boyingliu01.whaleaudit.rules.Foo.class;\n"
                + "}\n";
        InternalReferenceScanner scanner = InternalReferenceScanner.withDiskView(syntheticLayers(),
                GuardInvariantsTest.repoRoot().resolve(GuardInvariantsTest.CORE_MAIN_PREFIX));
        List<DependencyReference> found = scanner.classify(rel, scanner.extract(rel, body));
        assertEquals(1, found.size(), "内联 FQCN 必须被新信源判为 1 条越层: " + found);
        assertEquals("io.github.boyingliu01.whaleaudit.rules.Foo", found.get(0).fqcn, "目标须写源码形态点分名");
        assertEquals(3, found.get(0).line, "行锚 = 引用 token 首字符所在行");
        OffsetSource src = OffsetSource.of(rel, body);
        List<OldPath.Hit> old = OldPath.original(src.text(), src, oldPattern);
        assertTrue(old.isEmpty(), "旧路对方法体内的内联 FQCN 必须命中 0 条（old=none）: " + old.size());
    }

    /**
     * @test REQ-M0A-01
     * @covers AC-M0A-01-2
     * @intent 旧路在注释/字符串内的伪 import 由修正版排除，原版留证为 old-false-positive
     */
    @Test
    @DisplayName("REQ-M0A-01 合成负例：注释内伪 import 原版红、修正版不命中")
    void commentOnlyImportIsOldFalsePositive() {
        String rel = "src/main/java/io/github/boyingliu01/whaleaudit/sql/Probe.java";
        String body = "package io.github.boyingliu01.whaleaudit.sql;\n"
                + "/*\n"
                + "\n"
                + "import io.github.boyingliu01.whaleaudit.rules.Foo;\n"
                + "*/\n"
                + "class Probe {}\n";
        OffsetSource src = OffsetSource.of(rel, body);
        List<OldPath.Hit> original = OldPath.original(src.text(), src, oldPattern);
        assertEquals(1, original.size(), "原版必须把注释里的伪 import 当成命中（留证）");
        final JavaLexer.Stripped s = JavaLexer.scan(body);
        List<OldPath.Hit> fixed = OldPath.fixed(src, oldPattern, new OldPath.CodePredicate() {
            @Override
            public boolean isCode(String text, int offset) {
                return s.lineHasCodeFrom(offset - src.start(0));
            }
        });
        assertTrue(fixed.isEmpty(), "修正版必须排除注释内命中（(ii) 旧路误报）");
        assertEquals("old-false-positive " + rel + ":4 io.github.boyingliu01.whaleaudit.rules.Foo",
                original.get(0).oldFalsePositiveLine(), "留证行格式必须固定");
    }

    /**
     * @test REQ-M0A-01
     * @covers AC-M0A-01-5
     * @intent 层前缀两两不相交与路径形态 fail-closed（中段 * / 非尾部 ** / 空路径）
     */
    @Test
    @DisplayName("REQ-M0A-01 合成负例：前缀不相交与路径形态 fail-closed")
    void prefixSetMustBeDisjointAndWellFormed() {
        try {
            LayerLayers.fromDeclaration(mapOf("wide", "src/main/java/io/github/boyingliu01/whaleaudit/**",
                    "narrow", "src/main/java/io/github/boyingliu01/whaleaudit/sql/**"));
            fail("宽前缀覆盖窄前缀必须红（前缀集合必须两两不相交）");
        } catch (AssertionError e) {
            assertTrue(e.getMessage().contains("两两不相交"), e.getMessage());
        }
        try {
            LayerLayers.fromDeclaration(mapOf("bad", "src/main/java/io/github/boyingliu01/whaleaudit/s*t"));
            fail("中段 * 必须 fail-closed");
        } catch (AssertionError e) {
            assertTrue(e.getMessage().contains("不支持的 glob"), e.getMessage());
        }
        try {
            LayerLayers.fromDeclaration(mapOf("bad", "s*t"));
            fail("首段中段 *（整路径无分隔符）必须 fail-closed");
        } catch (AssertionError e) {
            assertTrue(e.getMessage().contains("不支持的 glob"), e.getMessage());
        }
        assertEquals("src/main/java/io/github/boyingliu01/whaleaudit/s",
                LayerLayers.normalize("src/main/java/io/github/boyingliu01/whaleaudit/s*"),
                "整段落尾 * 按 Q03 退化为上一段目录，不属形态错误");
        try {
            LayerLayers.fromDeclaration(mapOf("bad", "**/com/acme/**"));
            fail("非尾部 ** 必须 fail-closed");
        } catch (AssertionError e) {
            assertTrue(e.getMessage().contains("不支持的 glob"), e.getMessage());
        }
        try {
            LayerLayers.fromDeclaration(mapOf("bad", "/**"));
            fail("裸根 /** 规范化后为空必须红");
        } catch (AssertionError e) {
            assertTrue(e.getMessage().contains("不支持的 glob") || e.getMessage().contains("__RED__"),
                    e.getMessage());
        }
    }

    /**
     * @test REQ-M0A-01
     * @covers AC-M0A-01-5
     * @intent 前置 fail-closed：owner 无法归属层、多源根 均红并点名
     */
    @Test
    @DisplayName("REQ-M0A-01 合成负例：owner 未归层与多源根 fail-closed")
    void ownerAndSourceRootAreFailClosed() {
        InternalReferenceScanner scanner = InternalReferenceScanner.withDiskView(syntheticLayers(),
                GuardInvariantsTest.repoRoot().resolve(GuardInvariantsTest.CORE_MAIN_PREFIX));
        try {
            scanner.classify("src/main/java/io/github/boyingliu01/whaleaudit/nowhere/Probe.java",
                    scanner.extract("src/main/java/io/github/boyingliu01/whaleaudit/nowhere/Probe.java", "class Probe {}\n"));
            fail("owner 无法归属层必须红（不得跳过）");
        } catch (AssertionError e) {
            assertTrue(e.getMessage().contains("owner 无法归属层"), e.getMessage());
        }
        try {
            InternalReferenceScanner.checkPreconditions(syntheticLayers(),
                    Arrays.asList(Paths.get("a"), Paths.get("b")));
            fail("多源根必须红（简单名不解析的安全前提失效）");
        } catch (AssertionError e) {
            assertTrue(e.getMessage().contains("源根必须唯一"), e.getMessage());
        }
        try {
            InternalReferenceScanner.checkPreconditions(syntheticLayers(),
                    Collections.singletonList(Paths.get("src/main/java")));
        } catch (AssertionError e) {
            fail("单源根且包不重叠时不得红: " + e.getMessage());
        }
    }

    /**
     * @test REQ-M0A-01
     * @covers AC-M0A-01-2
     * @intent 包通配按磁盘顶层类型展开；目录不存在 / 为空 / 候选跨层 一律红；成员通配不覆盖
     */
    @Test
    @DisplayName("REQ-M0A-01 合成负例：通配展开三分与 fail-closed")
    void wildcardExpansionIsFailClosed() {
        Map<String, List<String>> view = new LinkedHashMap<>();
        view.put("io.github.boyingliu01.whaleaudit.rules", Collections.<String>emptyList());
        InternalReferenceScanner scanner = InternalReferenceScanner.withPackageView(syntheticLayers(), view);
        String rel = "src/main/java/io/github/boyingliu01/whaleaudit/sql/Probe.java";
        String body = "package io.github.boyingliu01.whaleaudit.sql;\nimport io.github.boyingliu01.whaleaudit.rules.*;\n";
        try {
            scanner.classify(rel, scanner.extract(rel, body));
            fail("合成视图登记的包没有类型名时，展开必须红（fail-closed）");
        } catch (AssertionError e) {
            assertTrue(e.getMessage().contains("fail-closed"), e.getMessage());
        }
        Map<String, List<String>> two = new LinkedHashMap<>();
        two.put("io.github.boyingliu01.whaleaudit.rules", Arrays.asList("Foo"));
        InternalReferenceScanner ok = InternalReferenceScanner.withPackageView(syntheticLayers(), two);
        List<DependencyReference> found = ok.classify(rel, ok.extract(rel, body));
        assertEquals(1, found.size(), "包通配展开到越层类型必须判 1 条: " + found);
        assertEquals("io.github.boyingliu01.whaleaudit.rules.Foo", found.get(0).fqcn,
                "展开后的具体类型不得再被剥段: " + found);
        assertEquals(DependencyReference.Kind.WILDCARD, found.get(0).kind,
                "包通配违规按展开后的具体类型落一条，类型须为 WILDCARD: " + found);

        String member = "package io.github.boyingliu01.whaleaudit.sql;\nimport io.github.boyingliu01.whaleaudit.rules.Foo.*;\n";
        assertTrue(ok.classify(rel, ok.extract(rel, member)).isEmpty(),
                "成员通配（import p.Outer.*）本 sprint 明示不覆盖、不判红");
        String external = "package io.github.boyingliu01.whaleaudit.sql;\nimport java.util.*;\n";
        assertTrue(ok.classify(rel, ok.extract(rel, external)).isEmpty(), "外部包通配不计依赖");
        String wideBody = "package io.github.boyingliu01.whaleaudit.sql;\nimport io.github.boyingliu01.whaleaudit.wide.*;\n";
        Map<String, List<String>> wideView = new LinkedHashMap<>();
        wideView.put("io.github.boyingliu01.whaleaudit.wide", Arrays.asList("Foo"));
        try {
            InternalReferenceScanner wide = InternalReferenceScanner.withPackageView(
                    LayerLayers.fromDeclaration(mapOf("sql", "src/main/java/io/github/boyingliu01/whaleaudit/sql/**",
                            "w1", "src/main/java/io/github/boyingliu01/whaleaudit/wide/**",
                            "w2", "src/main/java/io/github/boyingliu01/whaleaudit/wide/sub/**")), wideView);
            wide.classify(rel, wide.extract(rel, wideBody));
            fail("同一包被 ≥2 层覆盖时必须红（不能静默取其一）");
        } catch (AssertionError e) {
            assertTrue(e.getMessage().contains("两两不相交") || e.getMessage().contains("≥2"),
                    e.getMessage());
        }
    }

    // ---------- 语料与辅助 ----------

    static final class Corpus {
        final Path root;
        final Map<String, String> sources;

        Corpus(Path root, Map<String, String> sources) {
            this.root = root;
            this.sources = sources;
        }
    }

    static Corpus loadCorpus() throws IOException {
        Path root = GuardInvariantsTest.repoRoot().resolve(GuardInvariantsTest.CORE_MAIN_PREFIX);
        List<Path> files = GuardInvariantsTest.listCoreMainJavaFiles();
        Map<String, String> sources = new LinkedHashMap<>();
        for (Path f : files) {
            sources.put(GuardInvariantsTest.repoRelativeUnix(f),
                    new String(Files.readAllBytes(f), StandardCharsets.UTF_8));
        }
        return new Corpus(root, sources);
    }

    static LayerLayers syntheticLayers() {
        return LayerLayers.fromDeclaration(mapOf(
                "api", "src/main/java/io/github/boyingliu01/whaleaudit/api/**",
                "sql", "src/main/java/io/github/boyingliu01/whaleaudit/sql/**",
                "rules", "src/main/java/io/github/boyingliu01/whaleaudit/rules/**",
                "metrics", "src/main/java/io/github/boyingliu01/whaleaudit/metrics/**",
                "filter", "src/main/java/io/github/boyingliu01/whaleaudit/filter/**"))
                .withAllowed(mapOf("filter", "api,sql,rules,metrics"));
    }

    static Map<String, List<String>> mapOf(String... kv) {
        if (kv.length % 2 != 0) {
            throw new IllegalArgumentException("mapOf 需要成对的 key/value");
        }
        Map<String, List<String>> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            List<String> v = new ArrayList<>();
            for (String s : kv[i + 1].split(",")) {
                if (!s.trim().isEmpty()) {
                    v.add(s.trim());
                }
            }
            m.put(kv[i], v);
        }
        return m;
    }

    static Set<String> keys(List<DependencyReference> refs) {
        Set<String> s = new TreeSet<>();
        for (DependencyReference r : refs) {
            s.add(r.key());
        }
        return s;
    }

    static Set<String> oldKeys(List<OldPath.Hit> hits) {
        Set<String> s = new TreeSet<>();
        for (OldPath.Hit h : hits) {
            s.add(h.key());
        }
        return s;
    }

    private static String describe(List<DependencyReference> refs, Set<String> keys) {
        List<String> out = new ArrayList<>();
        for (DependencyReference r : refs) {
            if (keys.contains(r.key())) {
                out.add(r.describe());
            }
        }
        return out.toString();
    }

    /** 证据日志：只写构建产物目录 {@code target/gate-evidence/}，不入库、不影响退出码。 */
    static final class EvidenceLog {
        private EvidenceLog() {
        }

        static void write(String name, String prefix, List<String> lines) {
            try {
                Path dir = Paths.get(System.getProperty("user.dir")).resolve("target").resolve("gate-evidence");
                Files.createDirectories(dir);
                Path file = dir.resolve(name);
                List<String> all = keepOtherLines(file, prefix);
                all.addAll(lines);
                Files.write(file, all, StandardCharsets.UTF_8);
            } catch (Exception e) {
                throw new AssertionError("证据日志写入失败（fail-closed）: " + e.getMessage(), e);
            }
        }

        /** 读出旧日志里不以 {@code prefix} 开头的行（同一前缀的多行会被本次写入替换）。 */
        private static List<String> keepOtherLines(Path file, String prefix) throws IOException {
            List<String> kept = new ArrayList<>();
            if (!Files.isRegularFile(file)) {
                return kept;
            }
            for (String l : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                if (!l.startsWith(prefix + " ")) {
                    kept.add(l);
                }
            }
            return kept;
        }
    }
}
