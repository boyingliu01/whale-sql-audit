package io.github.boyingliu01.whaleaudit.gate;

import io.github.boyingliu01.whaleaudit.gate.ArchitectureDeclarationParser.ArchitectureDeclaration;
import io.github.boyingliu01.whaleaudit.gate.ArchitectureDeclarationParser.LayerSpec;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * architecture.yaml 解析器的 fail-closed 契约测试。
 *
 * <p><b>为什么这个解析器需要单独测</b>：它是架构门禁的输入。解析器一旦宽松
 * （比如把拼错的层名静默当成"没声明"，或把 {@code allowed_imports: [ap1]}
 * 当成空集），{@link ArchitectureConstraintTest} 就会拿一份错误的声明去比对代码，
 * 得出"全部合规"的假结论——<b>比没有门禁更危险</b>，因为它会给出错误的信心。
 *
 * <p>因此这里的每个用例都在验证「坏输入必须抛异常」，而不是「坏输入被容忍」。</p>
 */
class ArchitectureDeclarationParserTest {

    /** 一个最小合法声明，供各用例改造。 */
    private static final String VALID = String.join("\n",
            "layers:",
            "  - name: api          # 纯契约层",
            "    paths: [\"m/api/**\"]",
            "    allowed_imports: []",
            "  - name: config",
            "    paths: [\"m/config/**\"]",
            "    allowed_imports: [api]",
            "forbidden:",
            "  - \"api 层禁止依赖任何层\"");

    @Test
    @DisplayName("合法声明：层名、paths、allowed_imports 都被忠实读出")
    void parsesValidDeclaration() {
        assertValidDeclaration(ArchitectureDeclarationParser.parseString(VALID));
    }

    @Test
    @DisplayName("行内注释与缩进不影响解析")
    void toleratesInlineCommentsAndIndent() {
        ArchitectureDeclaration decl = ArchitectureDeclarationParser.parseString(VALID);
        assertEquals(2, decl.layers().size(), "层起始行的行尾注释不应干扰层名解析");
    }

    @Test
    @DisplayName("CRLF 行尾（Windows 检出）与 LF 解析结果一致")
    void parsesCrlfInput() {
        assertValidDeclaration(ArchitectureDeclarationParser.parseString(VALID.replace("\n", "\r\n")));
    }

    private static void assertValidDeclaration(ArchitectureDeclaration decl) {
        List<String> names = decl.layers().stream().map(LayerSpec::name).collect(Collectors.toList());
        assertEquals(Arrays.asList("api", "config"), names);

        LayerSpec api = decl.layers().get(0);
        assertEquals(Arrays.asList("m/api/**"), api.paths());
        assertTrue(api.allowedImports().isEmpty(), "空集必须读成空集，不能读成 null");

        LayerSpec config = decl.layers().get(1);
        assertEquals(Arrays.asList("api"), config.allowedImports());

        assertEquals(1, decl.forbidden().size());
        assertTrue(decl.forbidden().get(0).contains("api 层禁止依赖任何层"));
    }

    @Test
    @DisplayName("裸标识符与双引号标量两种写法都支持")
    void acceptsBothScalarStyles() {
        String yaml = String.join("\n",
                "layers:",
                "  - name: a",
                "    paths: [\"m/a/**\", \"m/a2/**\"]",
                "    allowed_imports: []",
                "  - name: b",
                "    paths: [\"m/b/**\"]",
                "    allowed_imports: [a]");
        ArchitectureDeclaration decl = ArchitectureDeclarationParser.parseString(yaml);
        assertEquals(Arrays.asList("m/a/**", "m/a2/**"), decl.layers().get(0).paths());
        assertEquals(Arrays.asList("a"), decl.layers().get(1).allowedImports());
    }

    @Test
    @DisplayName("allowed_imports 引用了未声明的层 → 抛异常（拼错一个名字等于悄悄放开一条依赖）")
    void rejectsUnknownAllowedImport() {
        String yaml = VALID.replace("allowed_imports: [api]", "allowed_imports: [apii]");
        assertThrowsContaining(yaml, "未声明的层", "拼错的层名必须当场失败，不能静默忽略");
    }

    @Test
    @DisplayName("allowed_imports 包含自身 → 抛异常")
    void rejectsSelfImport() {
        String yaml = VALID.replace("allowed_imports: [api]", "allowed_imports: [config]")
                .replace("  - name: config", "  - name: config");
        assertThrowsContaining(yaml, "不应包含自身", "层不能依赖自己");
    }

    @Test
    @DisplayName("层名重复 → 抛异常")
    void rejectsDuplicateLayerName() {
        String yaml = VALID.replace("  - name: config", "  - name: api");
        assertThrowsContaining(yaml, "重复声明", "同名层会让 layerOf() 的归属判定变得不确定");
    }

    @Test
    @DisplayName("缺少 paths → 抛异常")
    void rejectsMissingPaths() {
        String yaml = VALID.replace("    paths: [\"m/api/**\"]\n", "");
        assertThrowsContaining(yaml, "缺少 paths", "没有 paths 的层无法匹配任何文件");
    }

    @Test
    @DisplayName("缺少 allowed_imports → 抛异常（空集必须显式写 []）")
    void rejectsMissingAllowedImports() {
        String yaml = VALID.replace("    allowed_imports: []\n", "");
        assertThrowsContaining(yaml, "缺少 allowed_imports",
                "缺省与空集语义不同：缺省应视为声明不完整，而不是「允许一切」（那等于没有约束）");
    }

    @Test
    @DisplayName("未知顶层键 → 抛异常")
    void rejectsUnknownTopKey() {
        String yaml = VALID + "\nlayers2:\n  - name: x\n";
        // layers2 这类拼错的顶层键会被 TOP_KEY 拒绝（消息更贴近实际形态），关键是必须失败
        assertThrowsContaining(yaml, "顶层只允许", "拼错的顶层键会让整段声明被静默忽略");
    }

    @Test
    @DisplayName("序列中的空元素（多余逗号）→ 抛异常")
    void rejectsEmptySequenceElement() {
        String yaml = VALID.replace("allowed_imports: [api]", "allowed_imports: [api, ]");
        assertThrowsContaining(yaml, "空元素", "多余逗号通常意味着漏写了一个值");
    }

    @Test
    @DisplayName("tab 缩进 → 抛异常")
    void rejectsTab() {
        String yaml = VALID.replace("  - name: api", "\t- name: api");
        assertThrowsContaining(yaml, "tab", "tab 与空格混用会让缩进语义不可预期");
    }

    @Test
    @DisplayName("完全没有层 → 抛异常")
    void rejectsNoLayers() {
        assertThrowsContaining("forbidden:\n  - \"无\"", "未声明任何层", "空声明不应被当成「零违规」");
    }

    @Test
    @DisplayName("方法内断言：异常消息带行号，便于定位")
    void errorMessageCarriesLineNumber() {
        try {
            ArchitectureDeclarationParser.parseString(VALID.replace("allowed_imports: [api]",
                    "allowed_imports: [nope]"));
            fail("应当抛异常");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().matches("(?s).*第 \\d+ 行.*"),
                    "异常消息应包含 '第 N 行' 以便定位，实际: " + e.getMessage());
        }
    }

    private static void assertThrowsContaining(String yaml, String expectedFragment, String why) {
        try {
            ArchitectureDeclarationParser.parseString(yaml);
            fail(why + " —— 但解析器接受了这份非法声明");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains(expectedFragment),
                    why + " —— 异常应提到 '" + expectedFragment + "'，实际: " + e.getMessage());
        }
    }
}
