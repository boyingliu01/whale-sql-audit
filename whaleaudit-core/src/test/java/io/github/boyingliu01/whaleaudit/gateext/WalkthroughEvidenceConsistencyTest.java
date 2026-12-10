package io.github.boyingliu01.whaleaudit.gateext;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 走查材料「写入前复核」的守卫（issue #39）。
 *
 * <h3>要防的是什么</h3>
 * <p>Delphi 走查的材料（`findings.json` / 处置表）由**人写**，而它描述的是
 * 「本轮对仓库做了什么处置」。如果处置表复述的是**第 1 轮的结论**而不是
 * **仓库当前的状态**，材料就会与仓库相反——issue #39 记录了三处这样的失真，
 * 例如材料说「README 各加一段『已知未完全验证项』标注」，而那段标注第 4 轮已被撤回。
 *
 * <p>后果不是代码缺陷，而是**证据链失真**：后续走查/回归会拿错误的依据做判断。</p>
 *
 * <h3>为什么守卫做成「反向断言」而不是「校验 json」</h3>
 * <p>走查材料本身**不入仓库**（`.code-walkthrough-result.json` 被 gitignore，
 * 历史轮次的目录也不在版本库里）。因此无法在 CI 里校验那些文件。
 *
 * <p>能校验的是**仓库自己这一侧**：issue #39 点名的三处断言，其「仓库现状」是什么。
 * 把这些现状钉进断言后，任何人（包括未来的走查材料作者）都能：
 * <ul>
 *   <li>跑这个测试拿到权威现状，而不是去读上一轮材料；</li>
 *   <li>若仓库后来变了，这个测试会红，从而提示「处置表里的描述需要一并更新」。</li>
 * </ul>
 * 这正是 issue 候选处置 1「处置表的措辞改为从仓库当前文本派生」的最小可执行形态：
 * <b>把「派生源」本身钉住</b>。</p>
 */
@DisplayName("走查材料口径守卫（issue #39：材料描述必须与仓库现状一致）")
class WalkthroughEvidenceConsistencyTest { // NOPMD UseUtilityClass JUnit 测试类须可实例化且非 final

    private static final String PG_CHECKLIST = "docs/验证清单-真实PG-2026-10-31.md";
    private static final String README = "README.md";
    private static final String GOLDEN_TEST =
            "whaleaudit-core/src/test/java/io/github/boyingliu01/whaleaudit/attribution/"
                    + "MySqlMarkingGoldenTest.java";

    @Test
    @DisplayName("F-04：PG 验证清单写的是「已查实」，不是「推断 / 待办」")
    void pgChecklistSaysVerifiedNotInferred() throws IOException {
        String text = read(PG_CHECKLIST);

        assertThat(text)
                .as("走查材料 F-04 曾写「单元格已标为『推断』并指向待办」，"
                        + "而仓库实际已改写为「已查实」。若本条变红，说明仓库退了回去，"
                        + "处置表需要同步更新")
                .contains("已查实");
    }

    @Test
    @DisplayName("F-40：README 不含「已知未完全验证项」标注（第 4 轮已撤回）")
    void readmeNoLongerCarriesTheWithdrawnAnnotation() throws IOException {
        String text = read(README);

        assertThat(text)
                .as("走查材料 F-40 说 README「各加一段『已知未完全验证项』标注」，"
                        + "而该标注在第 4 轮已撤回。若本条变红，说明标注又出现了，"
                        + "需确认是有意恢复还是误加")
                .doesNotContain("已知未完全验证项");
    }

    @Test
    @DisplayName("MC-02：unparsableSqlIsReturnedVerbatim 仍同时保留 dashDel 与 unclosed 两个样例")
    void unparsableTestKeepsBothSamples() throws IOException {
        String text = read(GOLDEN_TEST);
        String method = extractMethod(text, "unparsableSqlIsReturnedVerbatim");

        assertThat(method)
                .as("走查材料 MC-02 说该方法「现只取未闭合块注释作为样例，不再与 DEL 形态共用」，"
                        + "而仓库实际两个样例都在。若本条变红，说明确实只剩一个了")
                .contains("dashDel")
                .contains("unclosed");
    }

    /**
     * 从源码里截出某个方法体（按花括号配平）。
     *
     * @param source    源文件全文
     * @param methodName 方法名
     * @return 方法体文本（含签名）
     */
    static String extractMethod(String source, String methodName) {
        Pattern signature = Pattern.compile("\\b" + Pattern.quote(methodName) + "\\s*\\([^)]*\\)");
        java.util.regex.Matcher matcher = signature.matcher(source);
        List<int[]> hits = new ArrayList<int[]>();
        while (matcher.find()) {
            hits.add(new int[] {matcher.start(), matcher.end()});
        }
        assertThat(hits)
                .as("源码里找不到方法 %s 的签名；若方法被改名，请同步更新本守卫", methodName)
                .hasSize(1);

        int open = source.indexOf('{', hits.get(0)[1]);
        assertThat(open)
                .as("方法 %s 后面找不到方法体起始花括号", methodName)
                .isNotNegative();

        int depth = 0;
        for (int i = open; i < source.length(); i++) {
            char c = source.charAt(i);
            if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0) {
                    return source.substring(hits.get(0)[0], i + 1);
                }
            }
        }
        throw new AssertionError("方法 " + methodName + " 的花括号不配平");
    }

    private static String read(String relative) throws IOException {
        return new String(Files.readAllBytes(repoRoot().resolve(relative)), StandardCharsets.UTF_8);
    }

    /** 仓库根：向上找到同时含两个模块 pom 的目录（与其他 gate 测试一致的口径）。 */
    private static Path repoRoot() {
        Path dir = Paths.get("").toAbsolutePath();
        while (dir != null) {
            if (Files.exists(dir.resolve("README.md"))
                    && Files.exists(dir.resolve("whaleaudit-core/pom.xml"))
                    && Files.exists(dir.resolve("e2e-verify/pom.xml"))) {
                return dir;
            }
            dir = dir.getParent();
        }
        throw new AssertionError("找不到仓库根（需同时含 README.md 与两个模块 pom.xml）");
    }

    /** 供测试自检：确认 extractMethod 在方法不存在时抛错而不是静默返回空串。 */
    @Test
    @DisplayName("extractMethod 在方法名不存在时失败，不静默放行")
    void extractMethodFailsOnMissingMethod() {
        assertThat(Arrays.asList("class X { void a() {} }"))
                .as("前提：样本本身非空")
                .isNotEmpty();
        try {
            extractMethod("class X { void a() {} }", "missing");
            throw new AssertionError("方法不存在时必须失败");
        } catch (AssertionError expected) {
            assertThat(expected.getMessage()).contains("missing");
        }
    }
}
