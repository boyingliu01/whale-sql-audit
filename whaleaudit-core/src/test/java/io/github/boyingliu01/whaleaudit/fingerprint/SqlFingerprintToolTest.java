package io.github.boyingliu01.whaleaudit.fingerprint;

import com.alibaba.druid.DbType;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * SqlFingerprintTool 单测（REQ-005 / AC-005-01 / AC-005-03）。
 *
 * <p>AC-005-01：工具输出 ≡ {@link SqlFingerprints#parameterize}（同 SQL+dbType），且为可直接
 * 粘贴台账的双引号转义标量；转义是 config.ExemptionsParser 双引号标量的精确逆（{@code \}→{@code \\}、
 * {@code "}→{@code \"}、换行/回车/制表符→{@code \n}/{@code \r}/{@code \t}）；其余受限子集无法表示的
 * 控制字符显式拒绝（fail-loud，绝不静默失配）；指纹不可得（parameterize 返回 null）显式拒绝。字节级闭环
 * （工具→台账→解析→match）见 config 包 SqlFingerprintToolRoundTripTest（需访问包级私有 ExemptionsParser）。</p>
 *
 * <p>AC-005-03：类 javadoc 声明「工具入口而非公共 API」，本测试读源文本强制该声明存在（文档同源守卫，
 * 沿用 gate.MetricsDocConsistencyTest 的 resolveRepoRoot 模式）。</p>
 */
class SqlFingerprintToolTest {

    private static final String TOOL_RELATIVE =
            "whaleaudit-core/src/main/java/io/github/boyingliu01/whaleaudit/fingerprint/SqlFingerprintTool.java";

    // ---------- AC-005-01 输出 ≡ parameterize + 双引号转义标量 ----------

    @Test
    void scalarEscapesMultilineParameterizeOutput() {
        String sql = "SELECT * FROM t WHERE id = 1";
        String fp = SqlFingerprints.parameterize(sql, DbType.mysql);
        assertThat(fp).isNotNull();
        String scalar = SqlFingerprintTool.toLedgerScalar(sql, DbType.mysql);
        // parameterize 输出多行 → 标量必须压成单行（无裸 LF/CR/TAB），换行经 \n 转义承载，可直接粘贴台账
        assertThat(scalar).startsWith("\"").endsWith("\"");
        assertThat(scalar).doesNotContain("\n").doesNotContain("\r").doesNotContain("\t");
        if (fp.contains("\n")) {
            assertThat(scalar).contains("\\n");
        }
    }

    @Test
    void scalarIsAlwaysDoubleQuoted() {
        String scalar = SqlFingerprintTool.toLedgerScalar("UPDATE t SET a = 1 WHERE id = 2", DbType.mysql);
        assertThat(scalar).startsWith("\"").endsWith("\"");
        assertThat(scalar).hasSizeGreaterThan(2);
    }

    @Test
    void scalarMasksLiteralsSameAsParameterize() {
        // 绑定值归一：不同字面量产出同一标量（与 parameterize 同口径）
        String a = SqlFingerprintTool.toLedgerScalar("SELECT * FROM t WHERE id IN (1, 2, 3)", DbType.mysql);
        String b = SqlFingerprintTool.toLedgerScalar("SELECT * FROM t WHERE id IN (1,2,3,4,5)", DbType.mysql);
        assertThat(a).isEqualTo(b);
    }

    // ---------- escape：转义精确逆 + 控制字符 fail-loud ----------

    @Test
    void escapeWrapsPlainFingerprintInQuotes() {
        assertThat(SqlFingerprintTool.escape("SELECT * FROM t WHERE id = ?"))
                .isEqualTo("\"SELECT * FROM t WHERE id = ?\"");
    }

    @Test
    void escapeDoublesBackslashBeforeQuote() {
        // 输入含单个反斜杠 a\b → 标量内反斜杠翻倍 "a\\b"
        assertThat(SqlFingerprintTool.escape("a\\b")).isEqualTo("\"a\\\\b\"");
    }

    @Test
    void escapeBackslashesInternalDoubleQuote() {
        // 输入含双引号 a"b → 标量内引号转义 "a\"b"
        assertThat(SqlFingerprintTool.escape("a\"b")).isEqualTo("\"a\\\"b\"");
    }

    @Test
    void escapeConvertsNewlineTabAndCarriageReturn() {
        // parameterize 多行指纹：换行/回车/制表符经 \n \r \t 转义为单行标量（解析器可逐字符还原）
        assertThat(SqlFingerprintTool.escape("a\nb")).isEqualTo("\"a\\nb\"");
        assertThat(SqlFingerprintTool.escape("a\rb")).isEqualTo("\"a\\rb\"");
        assertThat(SqlFingerprintTool.escape("a\tb")).isEqualTo("\"a\\tb\"");
    }

    @Test
    void escapeRejectsOtherControlChars() {
        // 受限子集仅表示 \n \r \t；其余 ISO 控制字符（NUL/退格/换页）无法表示 → fail-loud，绝不静默失配
        assertThatThrownBy(() -> SqlFingerprintTool.escape("a" + (char) 0 + "b"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SqlFingerprintTool.escape("a\bb"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SqlFingerprintTool.escape("a\fb"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void toLedgerScalarRejectsUnparseableSqlReturningNull() {
        // parameterize 对 null / 残缺注释返回 null → 指纹不可得，不可豁免（REQ-EX-03）
        assertThatThrownBy(() -> SqlFingerprintTool.toLedgerScalar(null, DbType.mysql))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SqlFingerprintTool.toLedgerScalar("SELECT /*+ */", DbType.mysql))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ---------- AC-005-03 文档声明工具入口非公共 API ----------

    @Test
    void javadocDeclaresToolEntryNotPublicApi() throws Exception {
        Path repoRoot = resolveRepoRoot();
        String src = new String(
                Files.readAllBytes(repoRoot.resolve(Paths.get(TOOL_RELATIVE))), StandardCharsets.UTF_8);
        assertThat(src)
                .as("SqlFingerprintTool 类 javadoc 必须声明为工具入口而非公共 API（AC-005-03 / mC-01）")
                .contains("工具入口")
                .contains("非公共 API");
    }

    private static Path resolveRepoRoot() {
        Path dir = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        while (dir != null) {
            if (Files.isDirectory(dir.resolve("whaleaudit-core"))
                    && Files.isDirectory(dir.resolve("whaleaudit-demo"))) {
                return dir;
            }
            dir = dir.getParent();
        }
        throw new AssertionError("repo-root 解析失败：自 user.dir 向上未找到含 whaleaudit-core 与 whaleaudit-demo 的祖先");
    }
}
