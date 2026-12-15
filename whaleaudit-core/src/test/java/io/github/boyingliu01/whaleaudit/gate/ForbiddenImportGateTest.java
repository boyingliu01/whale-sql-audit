package io.github.boyingliu01.whaleaudit.gate;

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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * 第三方 import 禁止门禁（issue #79 子问题 1 / #80 第 1 块）。
 *
 * <h3>为什么这条门禁现在才做</h3>
 * <p>#79 原话是「等多连接池方案定了再做，否则可能设计错」。现在前提变了：</p>
 * <ul>
 *   <li>用户已明确范围：<b>只支持 Druid 与 HikariCP 两个</b>，无明确需求不再扩充；</li>
 *   <li>{@code AuditEngine} 已拆出（{@code 5357a8c}），「哪个文件必须保持池中性」
 *       从抽象的设计问题变成了<b>一个具体的文件</b>。</li>
 * </ul>
 * <p>更重要的是：在拆 engine 之前，「禁止某层引三方库」这条规则<b>没有真实对象</b>——
 * 禁止空集只是形式。现在它守的是随时代码。</p>
 *
 * <h3>与 {@link ArchitectureConstraintTest} 的分工</h3>
 * <p>后者只看<b>本项目</b>的层间依赖（{@code allowed_imports}）。第三方依赖落在它的
 * 视野之外：只要三方库能被解析到，任何层都能 import 它，而<b>没有任何门禁会说一句话</b>。
 * 本门禁补的正是这一块。</p>
 *
 * <h3>覆盖的 7 类（对应 #80 的验收清单）</h3>
 * <ol>
 *   <li>结构化禁止依赖声明的严格解析；</li>
 *   <li>空集 / 未知键 / 重复规则 / glob 前缀一律 fail-closed；</li>
 *   <li>普通、static、包通配、成员通配 import 与<b>内联 FQCN</b> 均判红；</li>
 *   <li>注释、Javadoc、字符串、字符与文本块中的同形文本<b>不误报</b>；</li>
 *   <li>Unicode 转义形态 fail-closed（不得伪装成「无依赖」）；</li>
 *   <li>前缀按<b>完整点分段边界</b>匹配；</li>
 *   <li>未闭合词法构造 fail-closed。</li>
 * </ol>
 */
class ForbiddenImportGateTest {

    /**
     * 反斜杠字符。
     *
     * <p>为什么需要它：测 Unicode 转义的用例必须在**运行期**拼出反斜杠，
     * 不能在 .java 源码里写字面量——{@code javac} 在词法分析前就处理转义，
     * 源码里的那个序列会被当成转义本身，让测试文件编译失败。
     * 实现本门禁的过程中先踩了这个坑，它正好是「转义先于词法」这条规则的旁证。</p>
     */
    private static final String BACKSLASH = String.valueOf((char) 0x5C);

    /** 配置的权威位置（相对 whaleaudit-core 模块目录）。 */
    private static final Path CONFIG = Paths.get("src", "test", "resources", "forbidden-imports.yaml");

    /** 主源码根。 */
    private static final Path CORE_MAIN = Paths.get("src", "main", "java");

    /** 一份最小合法配置，供合成用例复用。 */
    private static final String BASE_CONFIG = ""
            + "rules:\n"
            + "  - name: no-pool-api\n"
            + "    prefixes: [\"com.alibaba.druid.proxy\", \"com.alibaba.druid.filter\"]\n"
            + "    scope: [\"src/main/java\"]\n"
            + "    reason: \"引擎必须池中性（测试用配置）\"\n";

    // ------------------------------------------------------------------
    // 1. 结构化声明严格解析
    // ------------------------------------------------------------------

    @Test
    @DisplayName("1. 结构化禁止依赖声明被严格解析")
    void declarationParses() {
        ForbiddenImportRules rules = ForbiddenImportRules.parse(BASE_CONFIG);
        assertEquals(1, rules.rules().size());
        ForbiddenImportRules.Rule rule = rules.rules().get(0);
        assertEquals("no-pool-api", rule.name());
        assertEquals(2, rule.prefixes().size());
        assertTrue(rule.prefixes().contains("com.alibaba.druid.proxy"));
        assertTrue(rule.scopes().contains("src/main/java"));
        assertTrue(rule.reason().length() >= ForbiddenImportRules.MIN_REASON_LENGTH);
    }

    @Test
    @DisplayName("1b. 仓库真实配置可解析，且禁止面不含整个 com.alibaba.druid 前缀")
    void repositoryConfigIsNarrowEnough() throws IOException {
        ForbiddenImportRules rules = ForbiddenImportRules.load(CONFIG);
        assertFalse(rules.rules().isEmpty(), "仓库配置不能是空的");

        // 这是本门禁最重要的一条自我约束：Druid 的 AST 解析器（DbType/SQLUtils）
        // 是引擎的一部分，禁掉整个 groupId 等于要求重写引擎。
        for (ForbiddenImportRules.Rule rule : rules.rules()) {
            for (String prefix : rule.prefixes()) {
                assertFalse(prefix.equals("com.alibaba.druid"),
                        "禁止面过宽：禁整个 com.alibaba.druid 会把 AST 解析器一起禁掉。"
                                + "Druid 在本项目有两个角色，只应禁连接池接入面子包（.filter/.proxy/.pool/.stat）");
            }
        }
    }

    // ------------------------------------------------------------------
    // 2. 声明本身 fail-closed
    // ------------------------------------------------------------------

    @Test
    @DisplayName("2. 空 prefixes 集合必须报错（不禁止任何东西的规则会让门禁显示已配置却什么都没查）")
    void emptyPrefixesFailsClosed() {
        String cfg = BASE_CONFIG.replace(
                "prefixes: [\"com.alibaba.druid.proxy\", \"com.alibaba.druid.filter\"]", "prefixes: []");
        assertThrows(IllegalArgumentException.class, () -> ForbiddenImportRules.parse(cfg));
    }

    @Test
    @DisplayName("2b. 未知键必须报错")
    void unknownKeyFailsClosed() {
        String cfg = BASE_CONFIG + "  - name: x\n    prefixes: [\"a.b\"]\n    scope: [\"src\"]\n"
                + "    reason: \"足够长的理由文本\"\n    typo_key: \"oops\"\n";
        assertThrows(IllegalArgumentException.class, () -> ForbiddenImportRules.parse(cfg));
    }

    @Test
    @DisplayName("2c. 重复规则 name 必须报错")
    void duplicateRuleFailsClosed() {
        String cfg = BASE_CONFIG + "  - name: no-pool-api\n    prefixes: [\"a.b\"]\n"
                + "    scope: [\"src/main/java\"]\n    reason: \"足够长的理由文本\"\n";
        assertThrows(IllegalArgumentException.class, () -> ForbiddenImportRules.parse(cfg));
    }

    @Test
    @DisplayName("2d. glob 前缀必须报错（通配符无法做点分段边界匹配）")
    void globPrefixFailsClosed() {
        String cfg = BASE_CONFIG.replace("\"com.alibaba.druid.proxy\"", "\"com.alibaba.druid.*\"");
        assertThrows(IllegalArgumentException.class, () -> ForbiddenImportRules.parse(cfg));
    }

    @Test
    @DisplayName("2e. reason 过短必须报错（空理由等于没写）")
    void shortReasonFailsClosed() {
        String cfg = BASE_CONFIG.replace("\"引擎必须池中性（测试用配置）\"", "\"短\"");
        assertThrows(IllegalArgumentException.class, () -> ForbiddenImportRules.parse(cfg));
    }

    // ------------------------------------------------------------------
    // 3. 五种写法都要判红
    // ------------------------------------------------------------------

    @Test
    @DisplayName("3a. 普通 import 判红")
    void plainImportIsCaught() {
        assertCaught("import com.alibaba.druid.proxy.jdbc.ConnectionProxy;\n");
    }

    @Test
    @DisplayName("3b. static import 判红")
    void staticImportIsCaught() {
        assertCaught("import static com.alibaba.druid.proxy.jdbc.Utils.helper;\n");
    }

    @Test
    @DisplayName("3c. 包通配 import 判红")
    void packageWildcardImportIsCaught() {
        assertCaught("import com.alibaba.druid.proxy.jdbc.*;\n");
    }

    @Test
    @DisplayName("3c2. 成员通配 static import 判红")
    void memberWildcardImportIsCaught() {
        assertCaught("import static com.alibaba.druid.proxy.jdbc.Utils.*;\n");
    }

    @Test
    @DisplayName("3d. 内联 FQCN（不 import 直接写全名）判红——这是最容易被漏掉的形态")
    void inlineFqcnIsCaught() {
        assertCaught("class A {\n    com.alibaba.druid.proxy.jdbc.ConnectionProxy c;\n}\n");
    }

    @Test
    @DisplayName("3e. 真实仓库：适配器之外没有任何文件引用连接池接入面")
    void repositoryHasNoViolations() throws IOException {
        ForbiddenImportRules rules = ForbiddenImportRules.load(CONFIG);
        List<String> violations = new ArrayList<String>();
        List<Path> files = javaFiles(CORE_MAIN);
        assertFalse(files.isEmpty(), "fail-closed：主源码下没有找到任何 .java");

        // 路径必须是**相对模块根**（= scope 的坐标系），不能相对 CORE_MAIN：
        // 否则 scope: ["src/main/java"] 永远匹配不上，每条规则都在静默跳过，
        // 门禁会「扫了全部文件、一条都没命中」——正是本门禁要防的形态。
        // 本用例第一版就是这么错的，被下面的「至少命中一个文件」断言抓出来。
        int scanned = 0;
        for (Path file : files) {
            String rel = file.toString().replace('\\', '/');
            for (ForbiddenImportRules.Rule rule : rules.rules()) {
                if (ForbiddenImportScanner.inScope(rule, rel)) {
                    scanned++;
                    break;
                }
            }
            String source = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
            for (ForbiddenImportScanner.Violation v : ForbiddenImportScanner.scanFile(rel, source, rules,
                    rules.exemptions())) {
                violations.add(rel + " " + v);
            }
        }
        // 空跑守卫：若没有任何文件落在 scope 内，说明配置与代码目录已经脱节，
        // 「没有违规」只是「没有检查」。与 jscpd 扫 0 个文件仍打印 Found 0 clones 同类。
        assertTrue(scanned > 0, "fail-closed：没有任何文件落在规则的 scope 内，门禁实际没有检查任何东西");

        if (!violations.isEmpty()) {
            fail("以下文件引用了被禁止的三方包：\n  " + String.join("\n  ", violations));
        }
    }

    // ------------------------------------------------------------------
    // 4. 注释与字面量不误报
    // ------------------------------------------------------------------

    @Test
    @DisplayName("4. 行注释 / 块注释 / Javadoc 中的同形文本不误报")
    void commentsDoNotTrigger() {
        assertNotCaught("// import com.alibaba.druid.proxy.jdbc.ConnectionProxy;\n"
                + "/* com.alibaba.druid.proxy.ConnectionProxy */\n"
                + "/**\n * 本类不 import {@code com.alibaba.druid.proxy.jdbc.ConnectionProxy}\n */\n"
                + "class A { }\n");
    }

    @Test
    @DisplayName("4b. 字符串 / 字符 / 文本块中的同形文本不误报")
    void literalsDoNotTrigger() {
        assertNotCaught("class A {\n"
                + "    String s = \"com.alibaba.druid.proxy.jdbc.ConnectionProxy\";\n"
                + "    String t = \"\"\"\n        com.alibaba.druid.proxy.jdbc.ConnectionProxy\n        \"\"\";\n"
                + "    char c = 'c';\n"
                + "}\n");
    }

    // ------------------------------------------------------------------
    // 5. Unicode 转义 fail-closed
    // ------------------------------------------------------------------

    @Test
    @DisplayName("5. Unicode 转义形态必须判红（不能在纯文本上伪装成「无依赖」）")
    void unicodeEscapedImportIsCaught() {
        // 反斜杠 + u0043 = 'C'：那个引用编译后就是 ConnectionProxy。
        // 注意这里用 BACKSLASH 拼接而不是写字面量——源码里的「反斜杠 + u」序列 javac 会先解码，
        // 写进 .java 文件会让本文件自己编译失败（本门禁的第一个真实教训）。
        assertCaught("import com.alibaba.druid.proxy.jdbc." + BACKSLASH + "u0043onnectionProxy;\n");
    }

    @Test
    @DisplayName("5b. 多 u 形式（\\uuuuXXXX）同样判红")
    void multiUUnicodeEscapeIsCaught() {
        assertCaught("import com.alibaba.druid.proxy.jdbc." + BACKSLASH + "uuuu0043onnectionProxy;\n");
    }

    @Test
    @DisplayName("5c. 转义出换行符的注释绕过判红（// [U+000A] 之后的代码不在注释内）")
    void unicodeNewlineBreaksOutOfComment() {
        assertCaught("// " + BACKSLASH + "u000A import com.alibaba.druid.proxy.jdbc.ConnectionProxy;\n");
    }

    // ------------------------------------------------------------------
    // 6. 点分段边界
    // ------------------------------------------------------------------

    @Test
    @DisplayName("6. 前缀按完整点分段边界匹配：proxyfoo 不该命中 proxy")
    void prefixRespectsSegmentBoundary() {
        assertNotCaught("import com.alibaba.druid.proxyfoo.Bar;\n");
        assertNotCaught("import com.alibaba.druid.proxyx.Bar;\n");
    }

    @Test
    @DisplayName("6b. 未分段隔离的相似前缀同样不命中（mycom.alibaba.druid.proxy 不该命中）")
    void prefixRespectsLeadingBoundary() {
        assertNotCaught("import mycom.alibaba.druid.proxy.Bar;\n");
    }

    // ------------------------------------------------------------------
    // 7. 未闭合词法构造 fail-closed
    // ------------------------------------------------------------------

    @Test
    @DisplayName("7. 未闭合的块注释 fail-closed（否则后续全部代码会被当成注释，违规被静默吞掉）")
    void unterminatedBlockCommentFailsClosed() {
        assertThrows(IllegalStateException.class,
                () -> ForbiddenImportScanner.stripCommentsAndLiterals("class A { /* open forever "));
    }

    @Test
    @DisplayName("7b. 未闭合的字符串 fail-closed")
    void unterminatedStringFailsClosed() {
        assertThrows(IllegalStateException.class,
                () -> ForbiddenImportScanner.stripCommentsAndLiterals("class A { String s = \"open; }"));
    }

    @Test
    @DisplayName("7c. 未闭合的文本块 fail-closed")
    void unterminatedTextBlockFailsClosed() {
        assertThrows(IllegalStateException.class,
                () -> ForbiddenImportScanner.stripCommentsAndLiterals("class A { String s = \"\"\"\nopen\n"));
    }

    // ------------------------------------------------------------------
    // 辅助
    // ------------------------------------------------------------------

    /** 断言该片段会命中禁止前缀。 */
    private static void assertCaught(String snippet) {
        ForbiddenImportRules rules = ForbiddenImportRules.parse(BASE_CONFIG);
        List<ForbiddenImportScanner.Violation> found = ForbiddenImportScanner.scan(snippet, rules);
        assertFalse(found.isEmpty(), "应当判红但未命中：" + snippet);
    }

    /** 断言该片段不会命中禁止前缀。 */
    private static void assertNotCaught(String snippet) {
        ForbiddenImportRules rules = ForbiddenImportRules.parse(BASE_CONFIG);
        List<ForbiddenImportScanner.Violation> found = ForbiddenImportScanner.scan(snippet, rules);
        assertTrue(found.isEmpty(), "不应命中但被判红：" + snippet + " -> " + found);
    }

    /** 递归列出目录下的 .java。 */
    private static List<Path> javaFiles(Path root) throws IOException {
        if (!Files.isDirectory(root)) {
            return Collections.emptyList();
        }
        List<Path> out = new ArrayList<Path>();
        try (java.util.stream.Stream<Path> stream = Files.walk(root)) {
            stream.filter(p -> p.toString().endsWith(".java")).forEach(out::add);
        }
        Collections.sort(out);
        return out;
    }

    /** 供扩展用例复用的前缀集合（避免硬编码散落）。 */
    static Set<String> knownPoolPrefixes() {
        return new LinkedHashSet<String>(Arrays.asList(
                "com.alibaba.druid.filter", "com.alibaba.druid.proxy",
                "com.alibaba.druid.pool", "com.alibaba.druid.stat", "com.zaxxer.hikari"));
    }
}
