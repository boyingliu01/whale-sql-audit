package io.github.boyingliu01.whaleaudit.sql;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * {@link ReturningStripper} 的特性基准测试（characterization / golden-master）。
 *
 * <p><b>为什么需要它</b>：{@code stripTopLevelReturning} 是一个手写 SQL 词法状态机
 * （注释、三类引号、dollar-quote、括号深度、分号守卫交织），任何重构都存在微妙的行为漂移风险。
 * 逐个手写断言只能覆盖到「想得到的」场景，无法证明重构前后<b>等价</b>。</p>
 *
 * <p><b>做法</b>：穷举构造大量输入（关键字碎片 × 嵌套结构 × 引号/注释/美元引用 × 分号位置 的组合），
 * 把当前实现的输出落成黄金快照 {@code returning-stripper-golden.txt}。
 * 任何重构后，输出必须与快照<b>逐字节一致</b>，否则测试失败并逐条列出差异。</p>
 *
 * <p><b>快照更新</b>：仅在「有意改变行为」时更新，且必须在提交信息中说明原因。
 * 正常重构<b>不允许</b>更新快照——快照变了就说明行为变了。</p>
 */
class ReturningStripperCharacterizationTest {

    /** 黄金快照相对仓库根的路径。 */
    private static final String GOLDEN_RELATIVE =
            "whaleaudit-core/src/test/resources/returning-stripper-golden.txt";

    @Test
    @DisplayName("穷举语料下剥离结果与黄金快照逐字节一致")
    void matchesGoldenSnapshot() throws IOException {
        List<String> corpus = buildCorpus();
        StringBuilder actual = new StringBuilder();
        for (String sql : corpus) {
            actual.append("IN  : ").append(sql == null ? "<null>" : escape(sql)).append('\n');
            String out = ReturningStripper.stripTopLevelReturning(sql);
            actual.append("OUT : ").append(out == null ? "<null>" : escape(out)).append('\n');
            actual.append('\n');
        }

        Path golden = repoRoot().resolve(GOLDEN_RELATIVE);
        assertThat(golden)
                .as("黄金快照缺失：%s（首次生成请用 -DupdateGolden=true 运行）", GOLDEN_RELATIVE)
                .exists();

        String expected = new String(Files.readAllBytes(golden), StandardCharsets.UTF_8)
                .replace("\r\n", "\n");
        String actualText = actual.toString();

        if (Boolean.getBoolean("updateGolden")) {
            Files.write(golden, actualText.getBytes(StandardCharsets.UTF_8));
            return;
        }

        assertThat(actualText)
                .as("行为发生漂移！重构必须保持输出逐字节一致；差异见下方 firstDivergence")
                .isEqualTo(expected);
    }

    /**
     * 构造穷举语料：把「结构碎片」做笛卡尔积式拼接，覆盖状态机的各条转移路径。
     *
     * <p>刻意包含畸形/未闭合输入——真实的解析失败语句本就可能是任意的。</p>
     */
    private static List<String> buildCorpus() {
        List<String> out = new ArrayList<>();
        addBaseForms(out);
        addSemicolonVariants(out);
        addQuotedRegions(out);
        addBackslashEscapes(out);
        addComments(out);
        addDollarQuotes(out);
        addSubqueriesAndWordBoundaries(out);
        addInterleavedCombos(out);
        addEdgeCases(out);
        return out;
    }

    // 语料按「考察哪一类词法边界」分组：每一组各自成方法，而不是一个 109 行的巨型方法。
    // 分组边界与 ReturningStripper 的实现结构一一对应（引号 / 注释 / dollar-quote / 括号 / 词边界），
    // 这样当剥离器新增一种词法形态时，需要补的语料位置是显然的。

    /** 1) 基础形态与大小写。 */
    private static void addBaseForms(List<String> out) {
        String[] bases = {
            "DELETE FROM t RETURNING id",
            "DELETE FROM t RETURNING *",
            "delete from t returning id",
            "DeLeTe FrOm t ReTuRnInG id",
            "DELETE FROM t RETURNING id, name, created_at",
            "DELETE FROM t WHERE id = 1 RETURNING id",
            "DELETE FROM t WHERE id = $1 RETURNING id",
        };
        for (String b : bases) {
            out.add(b);
        }
    }

    /** 2) 终止分号的各种位置。 */
    private static void addSemicolonVariants(List<String> out) {
        out.add("DELETE FROM t RETURNING id;");
        out.add("DELETE FROM t RETURNING id ;   ");
        out.add("DELETE FROM t RETURNING id;\t\n ");
        out.add("DELETE FROM t;");
        out.add("DELETE FROM t; ");
        out.add("DELETE FROM t; SELECT 1");
        out.add("DELETE FROM t RETURNING id; SELECT 1");
    }

    /** 3) 引号包裹内的 RETURNING（不应被剥离）。 */
    private static void addQuotedRegions(List<String> out) {
        String[] quotes = {"'", "\"", "`"};
        for (String q : quotes) {
            out.add("DELETE FROM t WHERE c = " + q + "RETURNING x" + q);
            out.add("DELETE FROM t WHERE c = " + q + q + q + q + " RETURNING x");
            out.add("DELETE FROM t WHERE c = " + q + "a" + q + q + "RETURNING" + q);
            out.add("UPDATE t SET c = " + q + "unclosed RETURNING x");
        }
    }

    /** 4) 反斜杠转义。 */
    private static void addBackslashEscapes(List<String> out) {
        out.add("UPDATE t SET note = E'a\\' RETURNING x' WHERE id = 1");
        out.add("UPDATE t SET note = \"a\\\" RETURNING x\" WHERE id = 1");
        out.add("UPDATE t SET note = 'a\\");
        out.add("UPDATE t SET note = '\\\\' RETURNING id");
    }

    /** 5) 注释（行注释 / 块注释 / 嵌套 / 未闭合）。 */
    private static void addComments(List<String> out) {
        out.add("DELETE FROM t -- RETURNING x\nRETURNING id");
        out.add("DELETE FROM t -- RETURNING x");
        out.add("DELETE FROM t /* RETURNING x */ RETURNING id");
        out.add("DELETE FROM t /* outer /* inner */ RETURNING x */ WHERE id = 1");
        out.add("DELETE FROM t /* unclosed RETURNING x");
        out.add("DELETE FROM t /*/ RETURNING id");
        out.add("DELETE FROM t /**/ RETURNING id");
    }

    /** 6) dollar-quote。 */
    private static void addDollarQuotes(List<String> out) {
        out.add("DELETE FROM t WHERE c = $$RETURNING x$$");
        out.add("DELETE FROM t WHERE c = $tag$RETURNING x$tag$");
        out.add("DELETE FROM t WHERE c = $$unclosed RETURNING x");
        out.add("DELETE FROM t WHERE c = $1 RETURNING id");
        out.add("DELETE FROM t RETURNING $$x$$");
        out.add("DELETE FROM t WHERE c = $__t$a b$__t$ RETURNING id");
        out.add("DELETE FROM t WHERE c = $t1$x$t1$");
    }

    /** 7) 子查询括号内外 + 8) 词边界（两者都是「RETURNING 是否位于顶层」的判定）。 */
    private static void addSubqueriesAndWordBoundaries(List<String> out) {
        // 子查询：括号内的 RETURNING 不剥，括号外的剥
        out.add("DELETE FROM t WHERE id IN (SELECT id FROM u RETURNING id)");
        out.add("DELETE FROM t WHERE id IN (SELECT id FROM u RETURNING id) RETURNING id");
        out.add("DELETE FROM t WHERE (RETURNING) RETURNING id");
        out.add("DELETE FROM t WHERE a = (1 RETURNING id");
        out.add("DELETE FROM t WHERE a = 1) RETURNING id");
        // 词边界
        out.add("DELETE FROM t WHERE returning_col = 1");
        out.add("DELETE FROM t WHERE xreturning = 1");
        out.add("DELETE FROM t WHERE a = 1 RETURNING_ID");
        out.add("DELETE FROM t RETURNING(id)");
        out.add("DELETE FROM t WHERE note = 'x' RETURNING");
    }

    /** 9) 组合：引号 + 注释 + 括号 + 分号交织。 */
    private static void addInterleavedCombos(List<String> out) {
        out.add("DELETE FROM t /* c */ WHERE a = 'x;y' RETURNING id");
        out.add("DELETE FROM t /* c */ WHERE a = 'x;y' RETURNING id; SELECT 1");
        out.add("DELETE FROM t WHERE a = $$;$$ RETURNING id");
        out.add("DELETE FROM t -- ;\nRETURNING id");
        out.add("DELETE FROM t WHERE f(a, 'b', \"c\") RETURNING id");
        out.add("DELETE FROM t WHERE f((a)) RETURNING id");
        out.add("DELETE FROM t /* a */ -- b\n WHERE c = 1 RETURNING id");
    }

    /** 10) 边界：null / 空 / 纯空白 / 只有关键字 / 畸形。 */
    private static void addEdgeCases(List<String> out) {
        out.add(null);
        out.add("");
        out.add(" ");
        out.add("\n\t ");
        out.add("RETURNING");
        out.add("RETURNING id");
        out.add("returning");
        out.add(";");
        out.add(";;");
        out.add(";; ");
        out.add("'");
        out.add("\"");
        out.add("`");
        out.add("/*");
        out.add("--");
        out.add("$$");
        out.add("$");
        out.add("(");
        out.add(")");
        out.add("()");
        out.add("RETURNING RETURNING id");
        out.add("DELETE RETURNING");
        out.add("DELETE FROM t RETURNING;");
    }

    /** 把不可见字符转成可读转义，保证快照文件是纯 ASCII、diff 可读。 */
    private static String escape(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '\n':
                    sb.append("\\n");
                    break;
                case '\r':
                    sb.append("\\r");
                    break;
                case '\t':
                    sb.append("\\t");
                    break;
                default:
                    sb.append(c);
            }
        }
        return sb.toString();
    }

    /** 从运行目录上溯定位仓库根（与同包其他测试保持一致的定位策略）。 */
    private static Path repoRoot() {
        Path p = Paths.get("").toAbsolutePath();
        while (p != null) {
            if (Files.exists(p.resolve(".git"))) {
                return p;
            }
            p = p.getParent();
        }
        throw new IllegalStateException("无法定位仓库根（未找到 .git）");
    }
}
