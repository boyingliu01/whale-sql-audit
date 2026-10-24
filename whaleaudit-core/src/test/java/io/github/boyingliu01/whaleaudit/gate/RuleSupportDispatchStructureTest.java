package io.github.boyingliu01.whaleaudit.gate;

/*
 * ═══════════════════════════════════════════════════════════════════════════
 * 【结构守卫：RuleSupport 注册表分发形态（sprint-20261010-08 / issue #8 AC-2a）】
 *
 * 目的：锁定「instanceof 链 → 注册表 + 统一分发循环」的结构属性，防止
 * 重构回退或新增 dispatch 时绕过注册表再散布 instanceof 分支链。
 *
 * 本测试为纯源文本扫描（gate 包，不触碰 rules 包私有成员）；运行时不变量
 * （条目两两无关 / 条目↔白名单交叉无关 / 反 catch-all）由 rules 包的
 * DispatchRegistryInvariantTest 承载（DispatchRegistry.anchors() 包私有可达）。
 *
 * 提取契约（与需求 C7 钉死一致）：
 *   - 四注册表锚点：STATEMENT_DISPATCH / QUERY_DISPATCH / TABLE_SOURCE_DISPATCH /
 *     EXPR_DISPATCH，声明形态 `Xxx_DISPATCH = DispatchRegistry.of(` 起、配平 `)` 闭合；
 *   - 一条目一行：块内每个 `entry(` 的配对右括号必须与其同一物理行（行内括号
 *     配平归零），且任一行至多一个 `entry(`（单条目跨物理行即 fail）；
 *   - dispatch 方法体零 instanceof：walkStatement / walkQueryNode / walkTableSource /
 *     walkExprChildren 四方法体内 `instanceof` 计数为 0；已删除的
 *     walkSubQueryBearingExpr / walkTailExpr 不得重现；
 *   - expr 兜底 else 守卫：walkExprChildren 体内含 isKnownLeaf 调用。
 * ═══════════════════════════════════════════════════════════════════════════
 */

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class RuleSupportDispatchStructureTest {

    private static final String RULE_SUPPORT_RELATIVE =
            "whaleaudit-core/src/main/java/io/github/boyingliu01/whaleaudit/rules/RuleSupport.java";

    /**
     * 注册表与处置动作所在的文件。
     *
     * <p><b>为什么要分成两个文件</b>：遍历骨架（注册表 + 每个锚点的 {@code handleXxx}）
     * 与「规则公共 API（构建 Violation、DML 类型集合、叶子白名单）」是两个独立的
     * 变化方向，已拆分到 {@code AstWalker} 与 {@code RuleSupport}。本守卫的契约
     * 因此横跨两个文件：声明块与 dispatch 循环在 {@code RuleSupport}，
     * 条目声明与处置动作在 {@code AstWalker}。守卫按文件分别读，
     * 任一文件的契约破坏都会 fail —— 不因拆分而放宽。</p>
     */
    private static final String AST_WALKER_RELATIVE =
            "whaleaudit-core/src/main/java/io/github/boyingliu01/whaleaudit/rules/AstWalker.java";

    private static final String[] REGISTRY_ANCHORS = {
            "STATEMENT_DISPATCH", "QUERY_DISPATCH", "TABLE_SOURCE_DISPATCH", "EXPR_DISPATCH"
    };

    /** dispatch 方法（四方法体零 instanceof；walkExpr 入口仅做 ctx 保存/恢复，不参与断言）。 */
    private static final String[] DISPATCH_METHODS = {
            "walkStatement", "walkQueryNode", "walkTableSource", "walkExprChildren"
    };

    /** 已删除的三段式方法名：源码重现即 fail（防回退）。 */
    private static final String[] FORBIDDEN_METHOD_NAMES = {
            "walkSubQueryBearingExpr", "walkTailExpr"
    };

    @Test
    void registryDeclarationBlocksExistWithSingleLineEntries() throws Exception {
        // 声明块在 AstWalker（遍历骨架）；dispatch 循环在 RuleSupport。
        String src = strippedSource(AST_WALKER_RELATIVE);
        for (String anchor : REGISTRY_ANCHORS) {
            List<String> blockLines = extractDeclarationBlockLines(src, anchor);
            assertThat(blockLines)
                    .as("注册表 %s 声明块缺失（C7 锚点契约破坏）", anchor)
                    .isNotEmpty();

            int entryCount = 0;
            for (String line : blockLines) {
                int entriesInLine = countOccurrences(line, "entry(");
                assertThat(entriesInLine)
                        .as("注册表 %s 声明块内一行出现多个 entry(：%s", anchor, line)
                        .isLessThanOrEqualTo(1);
                if (entriesInLine == 1) {
                    entryCount++;
                    assertThat(parenDepthDelta(line) == 0)
                            .as("注册表 %s 的条目必须单行落行（entry( 的配对右括号须与 entry( 同一物理行）：%s", anchor, line)
                            .isTrue();
                }
            }
            assertThat(entryCount)
                    .as("注册表 %s 声明块内未提取到任何条目（entry( 计数为 0）", anchor)
                    .isGreaterThan(0);
        }
    }

    @Test
    void dispatchMethodBodiesContainNoInstanceof() throws Exception {
        String src = strippedSource(RULE_SUPPORT_RELATIVE);
        for (String method : DISPATCH_METHODS) {
            String body = extractMethodBody(src, method);
            assertThat(body)
                    .as("方法 %s 存在（方法签名形态漂移?）", method)
                    .isNotNull();
            assertThat(countOccurrences(body, "instanceof"))
                    .as("dispatch 方法 %s 方法体不得保留逐类型 instanceof 分发链（issue #8 结构契约）", method)
                    .isZero();
        }
        // 禁回退的两段式方法名可能在任一文件重现，因此两个文件一起查。
        String bothSources = src + strippedSource(AST_WALKER_RELATIVE);
        for (String forbidden : FORBIDDEN_METHOD_NAMES) {
            assertThat(bothSources.contains(forbidden))
                    .as("已删除的三段式方法 %s 不得重现（expr 三段已合并为 EXPR_DISPATCH 单表）", forbidden)
                    .isFalse();
        }
    }

    @Test
    void exprDispatchHasKnownLeafElseGuard() throws Exception {
        String src = strippedSource(RULE_SUPPORT_RELATIVE);
        String body = extractMethodBody(src, "walkExprChildren");
        assertThat(body)
                .as("walkExprChildren 须保留 expr 已知叶子的循环尾 else 守卫（isKnownLeaf 调用，C7 不对称论证）")
                .contains("isKnownLeaf");
    }

    // ---------- 提取工具（注释剔除 + 括号配平；RuleSupport 无字符串字面量，无字面量歧义） ----------

    /**
     * 读指定源文件并剔除 // 行注释与块注释（含 javadoc），保留换行结构。
     *
     * <p>参数化而不是固定读 {@code RuleSupport.java}：遍历骨架拆分到
     * {@code AstWalker} 之后，不同契约条款落在不同文件，需分别提取。</p>
     */
    private static String strippedSource(String relativePath) throws IOException {
        Path repoRoot = resolveRepoRoot();
        String raw = new String(Files.readAllBytes(repoRoot.resolve(Paths.get(relativePath))),
                StandardCharsets.UTF_8);
        StringBuilder out = new StringBuilder(raw.length());
        int i = 0;
        while (i < raw.length()) {
            if (isLineCommentStart(raw, i)) {
                i = skipLineComment(raw, i);
            } else if (isBlockCommentStart(raw, i)) {
                i = appendBlockCommentNewlines(raw, i, out);
            } else {
                out.append(raw.charAt(i));
                i++;
            }
        }
        return out.toString();
    }

    /** 该位置是否为 {@code //} 行注释起点 */
    private static boolean isLineCommentStart(String raw, int i) {
        return i + 1 < raw.length() && raw.charAt(i) == '/' && raw.charAt(i + 1) == '/';
    }

    /** 该位置是否为 {@code /*} 块注释起点 */
    private static boolean isBlockCommentStart(String raw, int i) {
        return i + 1 < raw.length() && raw.charAt(i) == '/' && raw.charAt(i + 1) == '*';
    }

    /** 跳过一个行注释，返回其后第一个字符下标（换行符由主循环原样输出） */
    private static int skipLineComment(String raw, int start) {
        int i = start;
        while (i < raw.length() && raw.charAt(i) != '\n') {
            i++;
        }
        return i;
    }

    /** 跳过一个块注释，仅把其中的换行符补进输出以保持行结构，返回注释结束后的下标 */
    private static int appendBlockCommentNewlines(String raw, int start, StringBuilder out) {
        int i = start + 2;
        while (i + 1 < raw.length() && !(raw.charAt(i) == '*' && raw.charAt(i + 1) == '/')) {
            if (raw.charAt(i) == '\n') {
                out.append('\n');
            }
            i++;
        }
        return i + 2;
    }

    /** 从锚点声明行起做括号配平提取声明块，返回块内各物理行（不含声明首行）。 */
    private static List<String> extractDeclarationBlockLines(String src, String anchor) {
        int start = src.indexOf(anchor + " =");
        if (start < 0) {
            return new ArrayList<String>();
        }
        int ofCall = src.indexOf("DispatchRegistry.of(", start);
        if (ofCall < 0) {
            return new ArrayList<String>();
        }
        int depth = 0;
        int i = ofCall + "DispatchRegistry.of(".length() - 1;
        int openIdx = i;
        for (; i < src.length(); i++) {
            char c = src.charAt(i);
            if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
                if (depth == 0) {
                    break;
                }
            }
        }
        if (i >= src.length()) {
            return new ArrayList<String>();
        }
        String block = src.substring(openIdx + 1, i);
        String[] lines = block.split("\n", -1);
        List<String> result = new ArrayList<String>();
        for (String line : lines) {
            result.add(line.trim());
        }
        return result;
    }

    /** 按方法签名定位 + 大括号配平提取方法体；调用点（")" 后接 ";" 等非 "{"）自动跳过。 */
    private static String extractMethodBody(String src, String methodName) {
        int sig = src.indexOf(methodName + "(");
        while (sig >= 0) {
            int afterParams = skipBalancedParens(src, sig + methodName.length());
            if (afterParams >= 0) {
                int braceStart = skipWhitespace(src, afterParams + 1);
                if (braceStart < src.length() && src.charAt(braceStart) == '{') {
                    return extractBalancedBraceBlock(src, braceStart);
                }
            }
            sig = src.indexOf(methodName + "(", sig + 1);
        }
        return null;
    }

    /**
     * 从 {@code start}（指向首个 '('）起做圆括号配平，返回闭合 ')' 的下标；未闭合返回 -1。
     */
    private static int skipBalancedParens(String src, int start) {
        int depth = 0;
        for (int i = start; i < src.length(); i++) {
            char c = src.charAt(i);
            if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
                if (depth == 0) {
                    return i;
                }
            }
        }
        return -1;
    }

    /** 跳过空白，返回首个非空白字符下标（越界时返回 src.length()） */
    private static int skipWhitespace(String src, int start) {
        int j = start;
        while (j < src.length() && Character.isWhitespace(src.charAt(j))) {
            j++;
        }
        return j;
    }

    /** 从 {@code open}（指向 '{'）起做大括号配平，返回含首尾花括号的整块文本；未闭合返回 null。 */
    private static String extractBalancedBraceBlock(String src, int open) {
        int braceDepth = 0;
        for (int k = open; k < src.length(); k++) {
            char c = src.charAt(k);
            if (c == '{') {
                braceDepth++;
            } else if (c == '}') {
                braceDepth--;
                if (braceDepth == 0) {
                    return src.substring(open, k + 1);
                }
            }
        }
        return null;
    }

    private static int parenDepthDelta(String line) {
        int depth = 0;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
            }
        }
        return depth;
    }

    private static int countOccurrences(String text, String token) {
        int count = 0;
        int idx = 0;
        while ((idx = text.indexOf(token, idx)) >= 0) {
            count++;
            idx += token.length();
        }
        return count;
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
