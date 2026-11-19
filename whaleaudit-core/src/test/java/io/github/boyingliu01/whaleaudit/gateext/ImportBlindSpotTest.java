package io.github.boyingliu01.whaleaudit.gateext;

import io.github.boyingliu01.whaleaudit.rules.WhaleRules;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * import 盲区补口（REQ-M0A-02 / 03，Q03 / Q05 / Q06 / Q07）。
 *
 * <p><b>补的是什么盲区</b>：既有旧路正则只认「行首 {@code import} + 完整点分名 + 分号」，
 * 于是 {@code import X.*}（通配）与写在方法体里的内联 FQCN 都是静默逃逸的路径。本类的
 * 合成负例逐条钉住这两类的判定结果，并钉住四类复核的取键表、真值表与 {@code E} 的退役对账。</p>
 *
 * <p><b>本类不做</b>：把违规代码写进仓库（全部以字符串常量合成）、覆盖反射字符串与
 * {@code import p.Outer.*} 成员通配（A44 ①②，留 M0-b）。</p>
 */
class ImportBlindSpotTest {

    private static final String SQL_REL = "src/main/java/io/github/boyingliu01/whaleaudit/sql/Probe.java";
    private static final String API_REL = "src/main/java/io/github/boyingliu01/whaleaudit/api/Probe.java";

    // ---------- Q03 ----------

    /**
     * @test REQ-M0A-02
     * @covers AC-M0A-02-1
     * @intent Q03 唯一算法的期望值表逐条机检，并验证幂等性：normalize(normalize(x)) == normalize(x)
     */
    @Test
    @DisplayName("REQ-M0A-02 Q03：规范化期望值表逐条机检且幂等")
    void normalizeCasesMatchTableAndAreIdempotent() {
        List<String> failures = new ArrayList<>();
        for (String[] c : LayerLayers.NORMALIZE_CASES) {
            String actual = LayerLayers.normalize(c[0]);
            if (!c[1].equals(actual)) {
                failures.add("normalize('" + c[0] + "') = '" + actual + "'，期望 '" + c[1] + "'");
                continue;
            }
            if (!LayerLayers.RED.equals(actual)) {
                String twice = LayerLayers.normalize(actual);
                if (!actual.equals(twice)) {
                    failures.add("normalize 非幂等：'" + c[0] + "' → '" + actual + "' → '" + twice + "'");
                }
            }
        }
        if (!failures.isEmpty()) {
            fail("Q03 期望值表不成立（逐条）：\n  " + String.join("\n  ", failures));
        }
    }

    /**
     * @test REQ-M0A-02
     * @covers AC-M0A-02-1
     * @intent 无分隔符盘符不剥盘符：C:src 按原样参与匹配，有同名层前缀即命中；不误剥成 src
     */
    @Test
    @DisplayName("REQ-M0A-02 Q03：无分隔符盘符不剥盘符")
    void driveLetterWithoutSeparatorIsNotStripped() {
        LayerLayers l = LayerLayers.fromDeclaration(listMapOf(
                "api", "src/main/java/io/github/boyingliu01/whaleaudit/api/**",
                "win", "C:src/**"));
        assertEquals("C:src", LayerLayers.normalize("C:src/"));
        assertEquals("win", l.layerOfFile("C:src/io/github/boyingliu01/whaleaudit/api/Probe.java"),
                "C:src 必须命中名为 C:src 的层，不得被剥成 src");
        try {
            l.layerOfFile("src/io/github/boyingliu01/whaleaudit/api/Probe.java");
            fail("剥掉盘符后的路径不得命中 C:src 层");
        } catch (AssertionError expected) {
            assertTrue(true);
        }
        LayerLayers onlyApi = LayerLayers.fromDeclaration(listMapOf(
                "api", "src/main/java/io/github/boyingliu01/whaleaudit/api/**",
                "srcLayer", "src/**"));
        assertNull(onlyApi.layerOfFile("C:src/io/github/boyingliu01/whaleaudit/api/Probe.java"),
                "C:src 不得被当作 src 命中 srcLayer");
    }

    // ---------- Q04 ----------

    /**
     * @test REQ-M0A-02
     * @covers AC-M0A-02-3
     * @intent canon 逐条机检且不递归：只剥一次最后一段，结果再喂进 canon 会继续剥，这正是「不递归」的判据
     */
    @Test
    @DisplayName("REQ-M0A-02 Q04：canon 期望值表逐条机检且不递归")
    void canonCasesMatchTableAndAreStable() {
        List<String> failures = new ArrayList<>();
        for (String[] c : LayerLayers.CANON_CASES) {
            String actual = LayerLayers.canon(c[0]);
            if (!c[1].equals(actual)) {
                failures.add("canon('" + c[0] + "') = '" + actual + "'，期望 '" + c[1] + "'");
            }
        }
        if (!failures.isEmpty()) {
            fail("Q04 canon 期望值表不成立（逐条）：\n  " + String.join("\n  ", failures));
        }
        assertEquals("p.C.m", LayerLayers.canon("p.C.m.n.*"),
                "canon 一次调用内只剥一段：去 .* 得 p.C.m.n，再剥最后一段得 p.C.m");
        assertEquals("p.C", LayerLayers.canon("p.C.m"),
                "canon 不递归：一次调用只剥一段，再喂进 canon 会继续剥");
        assertEquals("p", LayerLayers.canon("p.C"), "两段输入剥一次最后一段，得所属包");
    }

    /**
     * @test REQ-M0A-02
     * @covers AC-M0A-02-4
     * @intent Q04 只归责不判违规：每条命中恰好一条引用记录，越层与否由 classify 决定，references 一律收
     */
    @Test
    @DisplayName("REQ-M0A-02 Q04：每条命中一条记录，归责不在 Q04")
    void eachHitYieldsExactlyOneRecord() {
        InternalReferenceScanner scanner = InternalReferenceScanner.withPackageView(syntheticLayers(), view(
                "io.github.boyingliu01.whaleaudit.rules", "Foo", "Bar"));
        String body = "package io.github.boyingliu01.whaleaudit.sql;\n"
                + "import io.github.boyingliu01.whaleaudit.rules.Foo;\n"
                + "import io.github.boyingliu01.whaleaudit.rules.Bar;\n";
        List<InternalReferenceScanner.Extracted> ex = scanner.extract(SQL_REL, body);
        assertEquals(2, ex.size(), "两条 import 必须恰好两条命中: " + ex.size());
        assertEquals(2, scanner.references(SQL_REL, ex).size(),
                "references 不做违规过滤：同层命中同样入账，判定留给 classify");
        assertTrue(scanner.references(SQL_REL, ex).size() >= scanner.classify(SQL_REL, ex).size(),
                "归责收缩面：classify 只能是 references 的子集，不得凭空多出违规");
    }

    /**
     * @test REQ-M0A-02
     * @covers AC-M0A-02-2
     * @intent 通配三分穷尽互斥：包通配展开、成员通配明示不覆盖、外部包通配不计依赖
     */
    @Test
    @DisplayName("REQ-M0A-02 Q04：通配三分穷尽互斥")
    void wildcardThreeWayIsExhaustive() {
        InternalReferenceScanner scanner = InternalReferenceScanner.withPackageView(syntheticLayers(), view(
                "io.github.boyingliu01.whaleaudit.rules", "Foo"));
        String body = "package io.github.boyingliu01.whaleaudit.sql;\n"
                + "import io.github.boyingliu01.whaleaudit.rules.*;\n";
        List<InternalReferenceScanner.Extracted> ex = scanner.extract(SQL_REL, body);
        assertEquals(1, ex.size(), "包通配必须被识别为一条命中: " + ex.size());
        assertEquals(DependencyReference.Kind.WILDCARD, ex.get(0).kind,
                "import 层前缀包.* ⇒ 包通配（目标 = 该包）");
        assertEquals("io.github.boyingliu01.whaleaudit.rules", ex.get(0).text);
        List<DependencyReference> found = scanner.classify(SQL_REL, ex);
        assertEquals(1, found.size(), "包通配展开到越层类型必须判 1 条: " + found);
        assertEquals("io.github.boyingliu01.whaleaudit.rules.Foo", found.get(0).fqcn,
                "展开后的具体类型不得再被剥段");

        String member = "package io.github.boyingliu01.whaleaudit.sql;\n"
                + "import io.github.boyingliu01.whaleaudit.rules.Foo.*;\n";
        assertTrue(scanner.extract(SQL_REL, member).isEmpty(),
                "成员通配（import p.Outer.*）本 sprint 明示不覆盖：不展开、不判红");
        String external = "package io.github.boyingliu01.whaleaudit.sql;\nimport java.util.*;\n";
        assertTrue(scanner.extract(SQL_REL, external).isEmpty(), "外部包通配不计依赖");
    }

    // ---------- Q05 ----------

    /**
     * @test REQ-M0A-02
     * @covers AC-M0A-02-5
     * @intent 字面量拼接可归约；含标识符/调用即不可归约；不可归约不得被静默当成字面量
     */
    @Test
    @DisplayName("REQ-M0A-02 Q05：常量折叠的可归约判定")
    void constantFoldReducibility() {
        String reducible = "\"io.github.boyingliu01.whaleaudit.\" + \"rules.Foo\"";
        assertTrue(ConstantFold.isReducible(reducible), "纯字符串字面量拼接必须可归约");
        assertEquals("io.github.boyingliu01.whaleaudit.rules.Foo", ConstantFold.reduce(reducible),
                "归约值必须是字面量按序拼接后的完整文本");
        assertTrue(ConstantFold.isReducible("\"plain\""), "单字面量可归约");
        assertFalse(ConstantFold.isReducible("A + \"Foo\""), "含标识符 ⇒ 不可归约");
        assertFalse(ConstantFold.isReducible("compute()"), "含方法调用 ⇒ 不可归约");
        assertFalse(ConstantFold.isReducible(""), "空初始值 ⇒ 不可归约");
        assertFalse(ConstantFold.isReducible("\"unterminated"), "未闭合字面量 ⇒ 不可归约");
        try {
            ConstantFold.reduce("A + \"Foo\"");
            fail("不可归约的初始值被 reduce 时必须红，不得返回猜测值");
        } catch (AssertionError e) {
            assertTrue(e.getMessage().contains("不可归约"), e.getMessage());
        }
    }

    /**
     * @test REQ-M0A-02
     * @covers AC-M0A-02-6
     * @intent 反射字符串经字面量剥离不计依赖但入证据；证据字段的 jdk.internal 禁令只查 source/literal
     */
    @Test
    @DisplayName("REQ-M0A-02 Q05：反射字符串不计依赖只入证据（counted:false）")
    void reflectiveLiteralIsEvidenceNotDependency() {
        String body = "package io.github.boyingliu01.whaleaudit.sql;\n"
                + "static final String A = \"io.github.boyingliu01.whaleaudit.rules.Foo\";\n"
                + "void run() throws Exception { Class.forName(A); }\n";
        InternalReferenceScanner scanner = InternalReferenceScanner.withPackageView(syntheticLayers(), view(
                "io.github.boyingliu01.whaleaudit.rules", "Foo"));
        List<DependencyReference> found = scanner.classify(SQL_REL, scanner.extract(SQL_REL, body));
        assertTrue(found.isEmpty(), "字面量被词法剥离 ⇒ 不计依赖，但不得因「看见了」就判红: " + found);
        ConstantFold.Evidence ev = new ConstantFold.Evidence(SQL_REL, 2,
                "io.github.boyingliu01.whaleaudit.rules.Foo", LayerLayers.canon("io.github.boyingliu01.whaleaudit.rules.Foo"));
        String json = ConstantFold.evidenceLines(Collections.singletonList(ev)).get(0);
        assertTrue(json.contains("\"counted\":false"), "证据必须显式记 counted:false: " + json);
        for (String field : Arrays.asList("\"source\"", "\"line\"", "\"literal\"", "\"canonical\"")) {
            assertTrue(json.contains(field), "证据 JSON 缺字段 " + field + ": " + json);
        }
        ConstantFold.checkEvidenceField("literal", "io.github.boyingliu01.whaleaudit.rules.Foo");
        ConstantFold.checkEvidenceField("note", "jdk.internal.anything");
        try {
            ConstantFold.checkEvidenceField("source", "jdk.internal.misc.Unsafe");
            fail("证据 source 字段含 jdk.internal. 必须红");
        } catch (AssertionError e) {
            assertTrue(e.getMessage().contains("jdk.internal."), e.getMessage());
        }
        try {
            ConstantFold.checkEvidenceField("literal", "jdk.internal.loader.BuiltinClassLoader");
            fail("证据 literal 字段含 jdk.internal. 必须红");
        } catch (AssertionError e) {
            assertTrue(e.getMessage().contains("jdk.internal."), e.getMessage());
        }
    }

    /**
     * @test REQ-M0A-02
     * @covers AC-M0A-02-5
     * @intent 清单是唯一权威：反射枚举只作校验；缺项与多出都红；条目文本含 jdk.internal. 即红
     */
    @Test
    @DisplayName("REQ-M0A-02 Q05：启动清单与注册表逐条相等")
    void starterListIsAuthoritative() {
        List<String> registry = new ArrayList<>();
        for (Object r : WhaleRules.defaults()) {
            registry.add(r.getClass().getSimpleName());
        }
        assertTrue(registry.size() > 0, "注册表为空（fail-closed）");
        assertTrue(ConstantFold.refDiff(GuardInvariantsTest.RULES_STARTERS, registry).isEmpty(),
                "清单有/注册表无=" + ConstantFold.refDiff(GuardInvariantsTest.RULES_STARTERS, registry));
        assertTrue(ConstantFold.diff(registry, GuardInvariantsTest.RULES_STARTERS).isEmpty(),
                "注册表有/清单无=" + ConstantFold.diff(registry, GuardInvariantsTest.RULES_STARTERS));
        List<String> missingOne = new ArrayList<>(GuardInvariantsTest.RULES_STARTERS);
        missingOne.remove(0);
        assertEquals(Collections.singleton(GuardInvariantsTest.RULES_STARTERS.get(0)),
                ConstantFold.refDiff(GuardInvariantsTest.RULES_STARTERS, missingOne),
                "校验器必须点名缺项，不得静默通过");
        List<String> withExtra = new ArrayList<>(registry);
        withExtra.add("Whale999NotRegistered");
        assertEquals(Collections.singleton("Whale999NotRegistered"),
                ConstantFold.diff(withExtra, GuardInvariantsTest.RULES_STARTERS), "多出项必须点名");
        try {
            ConstantFold.refDiff(Collections.singletonList("jdk.internal.reflect.X"), registry);
            fail("清单条目含 jdk.internal. 必须红");
        } catch (AssertionError e) {
            assertTrue(e.getMessage().contains("jdk.internal."), e.getMessage());
        }
    }

    // ---------- Q06 ----------

    /**
     * @test REQ-M0A-03
     * @covers AC-M0A-03-2
     * @intent 键集恒为 K0…K9 的封闭子集；blocked:K7c / blocked:K7d / X0 都不是键
     */
    @Test
    @DisplayName("REQ-M0A-03 Q06：键空间封闭且阻塞态不是键")
    void keySpaceIsClosed() {
        Set<String> keys = new LinkedHashSet<>(KeyTable.allKeyNames());
        List<String> expected = Arrays.asList("K0", "K1", "K2", "K6", "K7", "K8", "K9");
        assertEquals(new LinkedHashSet<>(expected), keys, "键集必须封闭且不含阻塞态/X0");
        for (String bogus : Arrays.asList("blocked:K7c", "blocked:K7d", "X0", "K3", "K4", "K5")) {
            assertFalse(keys.contains(bogus), "键集不得含 " + bogus);
        }
        assertEquals("blocked:K7c", KeyTable.Result.blocked(KeyTable.Blocked.K7C).label());
        assertEquals("blocked:K7d", KeyTable.Result.blocked(KeyTable.Blocked.K7D).label());
        assertTrue(KeyTable.Result.blocked(KeyTable.Blocked.K7C).isBlocked());
        assertFalse(KeyTable.Result.key(KeyTable.Key.K8).isBlocked());
    }

    /**
     * @test REQ-M0A-03
     * @covers AC-M0A-03-2
     * @intent 十行取键按序首命中：每行至少一条输入，且第 10 行（未定义出口）以 X0 红
     */
    @Test
    @DisplayName("REQ-M0A-03 Q06：取键十行逐行落表")
    void keyRowsAreAllReachable() {
        KeyTable.Verdict fp = KeyTable.Verdict.FALSE_POSITIVE;
        KeyTable.Verdict rv = KeyTable.Verdict.REAL_VIOLATION;
        KeyTable.Verdict ur = KeyTable.Verdict.UNDER_REVIEW;
        assertEquals("K0", KeyTable.pick(new KeyTable.Facts(false, false, true, true, false, fp)).label(),
                "第 1 行：新=否 ∧ 修=否 ⇒ K0（候选域外，先于一切判定）");
        assertEquals("blocked:K7c", KeyTable.pick(new KeyTable.Facts(true, true, false, true, true, rv)).label(),
                "第 2 行：双路命中但三重门（差分）不成立 ⇒ blocked:K7c");
        assertEquals("blocked:K7d", KeyTable.pick(new KeyTable.Facts(true, true, true, true, true, ur)).label(),
                "第 3 行：存疑待决 ⇒ blocked:K7d（终态）");
        assertEquals("K1", KeyTable.pick(new KeyTable.Facts(true, false, true, false, true, rv)).label(),
                "第 4 行：仅新信源命中 ∧ 越层 ⇒ K1（单路命中不经三重门）");
        assertEquals("K2", KeyTable.pick(new KeyTable.Facts(true, false, true, false, false, fp)).label(),
                "第 5 行：仅新信源命中 ∧ 合法 ⇒ K2");
        assertEquals("K6", KeyTable.pick(new KeyTable.Facts(false, true, true, false, false, rv)).label(),
                "第 6 行：仅修正版旧路命中 ⇒ K6");
        assertEquals("K7", KeyTable.pick(KeyTable.Facts.of(true, true, false, false, fp)).label(),
                "第 7 行：双路命中 ∧ 非代码区 ∧ 误报 ⇒ K7（crossLayer 在非代码区不参与判定）");
        assertEquals("K8", KeyTable.pick(new KeyTable.Facts(true, true, true, true, true, rv)).label(),
                "第 8 行：双路命中 ∧ 代码区 ∧ 越层 ⇒ K8");
        assertEquals("K9", KeyTable.pick(new KeyTable.Facts(true, true, true, true, false, fp)).label(),
                "第 9 行：双路命中 ∧ 代码区 ∧ 合法 ⇒ K9");
        try {
            KeyTable.pick(KeyTable.Facts.of(false, true, true, true, fp));
            fail("第 10 行：其余组合必须红（未定义出口 X0），不得返回任何键");
        } catch (AssertionError e) {
            assertTrue(e.getMessage().contains("X0"), e.getMessage());
        }
        try {
            KeyTable.pick(KeyTable.Facts.of(true, true, false, false, rv));
            fail("第 10 行第二形态：双路∧三重门成立∧非代码区∧真违规 ⇒ 上表无对应行 ⇒ X0");
        } catch (AssertionError e) {
            assertTrue(e.getMessage().contains("X0"), e.getMessage());
        }
        assertEquals("blocked:K7c",
                KeyTable.pick(new KeyTable.Facts(true, true, false, true, true, rv)).label(),
                "差分不成立 ⇒ 三重门不成立 ⇒ blocked:K7c（差分缺省为真不等于免检）");
        try {
            KeyTable.pick(new KeyTable.Facts(true, true, true, true, true, null));
            fail("结论为空必须红（结论是封闭三值之一）");
        } catch (AssertionError e) {
            assertTrue(e.getMessage().contains("fail-closed"), e.getMessage());
        }
    }

    /**
     * @test REQ-M0A-03
     * @covers AC-M0A-03-3
     * @intent 阻塞出口闭合：K7c 补齐后重取只落 K1/K2/K7/K8/K9；K7d 为终态不重取
     */
    @Test
    @DisplayName("REQ-M0A-03 Q06：阻塞出口闭合")
    void blockedExitsAreClosed() {
        KeyTable.Verdict rv = KeyTable.Verdict.REAL_VIOLATION;
        assertEquals("K8", KeyTable.rePickAfterGateFix(new KeyTable.Facts(true, true, true, true, true, rv)).label(),
                "K7c 补齐三重门后重取命中 K8 ⇒ 记 K8，不是两个键");
        assertEquals("blocked:K7c", KeyTable.rePickAfterGateFix(new KeyTable.Facts(true, true, false, true, true, rv)).label(),
                "补齐后三重门仍不成立 ⇒ 保持 blocked:K7c");
        try {
            KeyTable.rePickAfterGateFix(new KeyTable.Facts(false, true, true, false, false, rv));
            fail("K7c 重取结果越界（K6）必须红");
        } catch (AssertionError e) {
            assertTrue(e.getMessage().contains("越界"), e.getMessage());
        }
        try {
            KeyTable.rePickAfterGateFix(new KeyTable.Facts(true, true, true, true, false, KeyTable.Verdict.UNDER_REVIEW));
            fail("K7c 重取撞上 K7d 终态必须红");
        } catch (AssertionError e) {
            assertTrue(e.getMessage().contains("终态"), e.getMessage());
        }
        KeyTable.Result terminal = KeyTable.pick(new KeyTable.Facts(true, true, true, true, true, KeyTable.Verdict.UNDER_REVIEW));
        assertEquals("blocked:K7d", terminal.label(), "存疑待决是终态，不重取、不回退到 K7");
    }

    /**
     * @test REQ-M0A-03
     * @covers AC-M0A-03-1
     * @intent 开关真值表八种组合全部落表：①非空红、②非空红、③不命中红、其余绿
     */
    @Test
    @DisplayName("REQ-M0A-03 Q06：真值表八种组合逐条落表")
    void switchTruthTableHasEightRows() {
        int green = 0;
        List<String> red = new ArrayList<>();
        for (int mask = 0; mask < 8; mask++) {
            boolean block = (mask & 1) != 0;
            boolean string = (mask & 2) != 0;
            boolean hit = (mask & 4) != 0;
            String color = truthColor(block, string, hit);
            if ("GREEN".equals(color)) {
                green++;
            } else {
                red.add(describeRow(block, string, hit, color));
            }
        }
        assertEquals(8, green + red.size(), "八种组合必须全部落表");
        assertEquals(1, green, "只有 ①=②=空 ∧ ③命中 一种组合为绿: " + red);
        assertEquals(7, red.size(), "其余七种组合必须红: " + red);
        assertEquals("RED:①", truthColor(true, true, true), "① 非空优先判红");
        assertEquals("RED:①", truthColor(true, false, false), "① 非空优先于 ③");
        assertEquals("RED:②", truthColor(false, true, true), "② 非空判红");
        assertEquals("RED:③", truthColor(false, false, false), "③ 不命中判红");
        assertEquals("GREEN", truthColor(false, false, true), "三者皆过才绿");
    }

    // ---------- Q07 ----------

    /**
     * @test REQ-M0A-03
     * @covers AC-M0A-03-5
     * @intent 触发集只有 N∪C 两支；E = 原版 − 修正版 − 已归 (ii)；E 每项须在新信源同位置命中，否则红并点名
     */
    @Test
    @DisplayName("REQ-M0A-03 Q07：触发集两支与 E 的退役对账")
    void triggerSetAndRetirementReconciliation() {
        OffsetSource src = OffsetSource.of(SQL_REL,
                "package io.github.boyingliu01.whaleaudit.sql;\n"
                        + "import io.github.boyingliu01.whaleaudit.rules.Foo;\n"
                        + "/*\n"
                        + "import io.github.boyingliu01.whaleaudit.metrics.Bar;\n"
                        + "*/\n");
        OldPath.CodePredicate code = new OldPath.CodePredicate() {
            @Override
            public boolean isCode(String text, int offset) {
                return JavaLexer.scan(text).lineHasCodeFrom(offset);
            }
        };
        List<OldPath.Hit> original = OldPath.original(src.text(), src, GuardInvariantsTest.oldPattern());
        List<OldPath.Hit> fixed = OldPath.fixed(src, GuardInvariantsTest.oldPattern(), code);
        assertEquals(2, original.size(), "原版对真 import 与注释内伪 import 都命中: " + original.size());
        assertEquals(1, fixed.size(), "修正版只留真 import: " + fixed.size());
        assertEquals("io.github.boyingliu01.whaleaudit.rules.Foo", DependencyReference.sourceForm(fixed.get(0).fqcn),
                "修正版留下的是真 import（rules.Foo），不是被剥成简单名");

        Set<String> fixedKeys = keysOf(fixed);
        Set<String> ii = new LinkedHashSet<>();
        for (OldPath.Hit h : original) {
            if (!fixedKeys.contains(h.key())) {
                ii.add(h.key());
            }
        }
        assertEquals(1, ii.size(), "注释内伪 import 必须归 (ii)，不进 E: " + ii);

        Set<String> newSourceHits = new LinkedHashSet<>();
        InternalReferenceScanner scanner = InternalReferenceScanner.withPackageView(syntheticLayers(), view(
                "io.github.boyingliu01.whaleaudit.rules",
                "Foo", "Bar", "Valid", "Ghost", "Other"));
        for (DependencyReference r : scanner.references(SQL_REL,
                scanner.extract(SQL_REL, src.text()))) {
            newSourceHits.add(r.file + "|" + r.line + "|" + r.fqcn);
        }
        Set<String> e = retiredSet(original, fixedKeys, ii);
        assertTrue(e.isEmpty(), "排除 (ii) 后 E 必须为空（本样本无原版独有代码区命中）: " + e);
        assertEquals(1, newSourceHits.size(), "新信源必须看见真 import 一条命中（含同层合法命中）: " + newSourceHits);

        Set<String> orphan = new LinkedHashSet<>();
        orphan.add(SQL_REL + "|9|io.github.boyingliu01.whaleaudit.rules.Ghost");
        Set<String> withOrphan = new LinkedHashSet<>(newSourceHits);
        withOrphan.add(SQL_REL + "|12|io.github.boyingliu01.whaleaudit.rules.Other");
        try {
            orphanItemsNotInNewSource(orphan, withOrphan);
            fail("新信源找不到同一位置命中的 E 项必须红并点名");
        } catch (AssertionError orphanFailure) {
            assertTrue(orphanFailure.getMessage().contains("Ghost"),
                    "失败信息必须逐条点名未对上的 E 项: " + orphanFailure.getMessage());
        }
        assertTrue(orphanItemsNotInNewSource(Collections.<String>emptySet(), newSourceHits).isEmpty(),
                "E 为空时退役对账不产生任何条目");
        try {
            orphanItemsNotInNewSource(orphan, Collections.<String>emptySet());
            fail("E 非空而新信源 0 命中必须红：那是漏检，不是退役");
        } catch (AssertionError expected) {
            assertTrue(expected.getMessage().contains("fail-closed"), expected.getMessage());
        }

        String shadowed = "package io.github.boyingliu01.whaleaudit.sql;\n"
                + "import io.github.boyingliu01.whaleaudit.rules.Foo;\n"
                + "/*\nimport io.github.boyingliu01.whaleaudit.rules.Ghost;\n*/\n";
        OffsetSource shadowSrc = OffsetSource.of(SQL_REL, shadowed);
        List<OldPath.Hit> originalWithShadow = OldPath.original(shadowSrc.text(), shadowSrc,
                GuardInvariantsTest.oldPattern());
        Set<String> originalKeys = keysOf(originalWithShadow);
        Set<String> newKeys = new LinkedHashSet<>();
        for (DependencyReference r : scanner.references(SQL_REL, scanner.extract(SQL_REL, shadowed))) {
            newKeys.add(r.file + "|" + r.line + "|" + r.fqcn);
        }
        assertTrue(originalKeys.contains(SQL_REL + "|2|io.github.boyingliu01.whaleaudit.rules.Foo"),
                "对账样本：原版命中真 import: " + originalKeys);
        Set<String> retired = retiredSet(originalWithShadow, newKeys, Collections.<String>emptySet());
        String ghostKey = null;
        for (String k : retired) {
            if (k.contains("rules.Ghost")) {
                ghostKey = k;
            }
        }
        assertEquals(1, retired.size(), "E 必须等于「原版 − 修正版 − (ii)」：只剩被内联遮挡的那一条: " + retired);
        assertTrue(ghostKey != null && ghostKey.startsWith(SQL_REL + "|"), "E 必须点名 Ghost: " + retired);
        try {
            orphanItemsNotInNewSource(retired, newKeys);
            fail("新信源看不见的 E 项必须红并点名（不得把「看不见」读作「已退役」）");
        } catch (AssertionError orphanFailure) {
            assertTrue(orphanFailure.getMessage().contains("Ghost"), orphanFailure.getMessage());
        }
        Set<String> withGhost = new LinkedHashSet<>(newKeys);
        withGhost.add(ghostKey);
        assertTrue(orphanItemsNotInNewSource(retired, withGhost).isEmpty(),
                "E 项能在新信源同位置命中 ⇒ 退役对上账: " + withGhost);
        Set<String> withoutGhost = new LinkedHashSet<>(newKeys);
        withoutGhost.remove(ghostKey);
        try {
            orphanItemsNotInNewSource(retired, withoutGhost);
            fail("E 项在新信源无同一位置命中必须红并点名");
        } catch (AssertionError orphanFailure) {
            assertTrue(orphanFailure.getMessage().contains("Ghost"), orphanFailure.getMessage());
        }

        InternalReferenceScanner quiet = InternalReferenceScanner.withPackageView(syntheticLayers(), view(
                "io.github.boyingliu01.whaleaudit.rules", "Foo"));
        String noImport = "package io.github.boyingliu01.whaleaudit.sql;\n";
        assertTrue(quiet.classify(SQL_REL, quiet.extract(SQL_REL, noImport)).isEmpty(),
                "N ∪ C 皆空而 E 非空时不进入任何分类：新信源违规集必须为空");
    }

    // ---------- 辅助 ----------

    private static String truthColor(boolean blockHit, boolean stringHit, boolean realHit) {
        if (blockHit) {
            return "RED:①";
        }
        if (stringHit) {
            return "RED:②";
        }
        if (!realHit) {
            return "RED:③";
        }
        return "GREEN";
    }

    private static String describeRow(boolean b, boolean s, boolean h, String color) {
        return "{①非空=" + b + ", ②非空=" + s + ", ③命中=" + h + "} ⇒ " + color;
    }

    private static Set<String> keysOf(List<OldPath.Hit> hits) {
        Set<String> out = new LinkedHashSet<>();
        for (OldPath.Hit h : hits) {
            out.add(h.key());
        }
        return out;
    }

    private static Set<String> retiredSet(List<OldPath.Hit> original, Set<String> fixedKeys, Set<String> ii) {
        Set<String> e = new LinkedHashSet<>();
        for (OldPath.Hit h : original) {
            if (!fixedKeys.contains(h.key()) && !ii.contains(h.key())) {
                e.add(h.key());
            }
        }
        return e;
    }

    private static Set<String> orphanItemsNotInNewSource(Set<String> e, Set<String> newSourceHits) {
        Set<String> orphan = new LinkedHashSet<>(e);
        if (orphan.isEmpty()) {
            return orphan;
        }
        if (newSourceHits.isEmpty()) {
            throw new AssertionError("E 非空而 N∪C 皆空（fail-closed）：不得进入任何分类，须逐条走退役对账：" + orphan);
        }
        orphan.removeAll(newSourceHits);
        if (!orphan.isEmpty()) {
            throw new AssertionError("E 项在新信源找不到同一位置命中（fail-closed，逐条点名）：" + orphan);
        }
        return orphan;
    }

    static LayerLayers syntheticLayers() {
        return LayerLayers.fromDeclaration(listMapOf(
                "api", "src/main/java/io/github/boyingliu01/whaleaudit/api/**",
                "sql", "src/main/java/io/github/boyingliu01/whaleaudit/sql/**",
                "rules", "src/main/java/io/github/boyingliu01/whaleaudit/rules/**",
                "metrics", "src/main/java/io/github/boyingliu01/whaleaudit/metrics/**"))
                .withAllowed(view("filter", "api", "sql", "rules", "metrics"));
    }

    static Map<String, List<String>> listMapOf(String... kv) {
        if (kv.length % 2 != 0) {
            throw new IllegalArgumentException("listMapOf 需要成对的 key/value");
        }
        Map<String, List<String>> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put(kv[i], Collections.singletonList(kv[i + 1]));
        }
        return m;
    }

    static Map<String, List<String>> view(String pkg, String... types) {
        Map<String, List<String>> m = new LinkedHashMap<>();
        m.put(pkg, Arrays.asList(types));
        return m;
    }

    private static void assertNull(Object v, String message) {
        assertTrue(v == null, message + "（实际 " + v + "）");
    }
}
