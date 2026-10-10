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
}
