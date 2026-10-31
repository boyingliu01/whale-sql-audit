package io.github.boyingliu01.whaleaudit.fingerprint;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.visitor.ParameterizedOutputVisitorUtils;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * PG dollar-quote 指纹与依赖边界测试（AC-008）。
 *
 * <p>指纹必须与解析看到同一文本：{@code LIKE $$%x$$} 与 {@code LIKE $$%y$$}
 * 归同键且输出不含字面量；{@code $1}、E-string 等既有形态不受影响。
 * 同时用源码扫描锁死 ADR-001：{@code PgDollarQuoteRewriter} 只允许被
 * {@code SqlParser} 引用，{@code SqlFingerprints} 不得直接触达 sql 包内部实现。</p>
 */
class PostgresFingerprintTest {

    private static final DbType PG = DbType.postgresql;

    private static final Path MAIN = Paths.get("src", "main", "java");

    private static final Pattern REWRITER_REF = Pattern.compile("\\bPgDollarQuoteRewriter\\b");

    @Test
    void dollarQuoteLiteralsShareFingerprintAndAreMasked() {
        String f1 = SqlFingerprints.parameterize(
                "SELECT * FROM t WHERE c LIKE $$%x$$", PG);
        String f2 = SqlFingerprints.parameterize(
                "SELECT * FROM t WHERE c LIKE $$%y$$", PG);

        assertThat(f1).isNotNull();
        assertThat(f1).isEqualTo(f2);
        assertThat(f1).doesNotContain("%x").doesNotContain("%y");
    }

    @Test
    void taggedDollarQuoteSharesFingerprintWithUntagged() {
        String f1 = SqlFingerprints.parameterize("SELECT $$abc$$", PG);
        String f2 = SqlFingerprints.parameterize("SELECT $tag$abc$tag$", PG);
        assertThat(f1).isNotNull();
        assertThat(f1).isEqualTo(f2);
    }

    @Test
    void positionalParameterIsNotTouchedByNormalization() {
        String sql = "SELECT * FROM t WHERE id = $1";
        assertThat(SqlFingerprints.parameterize(sql, PG))
                .isEqualTo(ParameterizedOutputVisitorUtils.parameterize(sql, PG))
                .contains("$1");
    }

    @Test
    void mysqlFingerprintUnchangedByNormalization() {
        // 非 PG 方言必须原样进入 Druid：归一化是 no-op，指纹形态与改造前一致
        String[] golden = {
            "SELECT * FROM t WHERE id = 1",
            "UPDATE t SET a = 1 WHERE id = 2",
            "DELETE FROM t WHERE id = 3",
        };
        for (String sql : golden) {
            assertThat(SqlFingerprints.parameterize(sql, DbType.mysql))
                    .as("MySQL 指纹不得因 PG 归一化改变: " + sql)
                    .isEqualTo(ParameterizedOutputVisitorUtils.parameterize(sql, DbType.mysql));
        }
    }

    @Test
    void dollarQuoteRewriterIsConfinedToSqlParser() throws IOException {
        List<Path> files = listMainJavaFiles();
        assertThat(files).as("未发现主源码，扫描必须 fail-closed").isNotEmpty();

        Set<String> referencing = new LinkedHashSet<>();
        int totalRefs = 0;
        for (Path file : files) {
            String source = stripComments(read(file));
            Matcher m = REWRITER_REF.matcher(source);
            int count = 0;
            while (m.find()) {
                count++;
            }
            if (count > 0) {
                referencing.add(relativeUnixPath(file));
                totalRefs += count;
            }
        }

        assertThat(referencing)
                .as("PgDollarQuoteRewriter 只允许出现在其定义文件与 SqlParser 中（ADR-001 唯一链路）")
                .containsExactlyInAnyOrder(
                        "io/github/boyingliu01/whaleaudit/sql/PgDollarQuoteRewriter.java",
                        "io/github/boyingliu01/whaleaudit/sql/SqlParser.java");
        assertThat(totalRefs).as("引用点数量异常可能意味着链路被绕过或扫描失效").isGreaterThan(0);
    }

    @Test
    void sqlFingerprintsDoesNotReferenceRewriter() throws IOException {
        Path file = MAIN.resolve("io/github/boyingliu01/whaleaudit/fingerprint/SqlFingerprints.java");
        assertThat(Files.isRegularFile(file))
                .as("找不到 SqlFingerprints.java，扫描必须 fail-closed")
                .isTrue();
        assertThat(REWRITER_REF.matcher(stripComments(read(file))).find())
                .as("SqlFingerprints 必须只经 SqlParser.normalizeForDialect 归一化")
                .isFalse();
    }

    // ---------- 源码扫描工具 ----------

    private static String read(Path file) throws IOException {
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }

    private static List<Path> listMainJavaFiles() throws IOException {
        if (!Files.isDirectory(MAIN)) {
            throw new IOException("找不到主源码目录 '" + MAIN.toAbsolutePath().normalize() + "'（fail-closed）");
        }
        try (Stream<Path> walk = Files.walk(MAIN)) {
            return walk.filter(f -> f.toString().endsWith(".java"))
                    .sorted()
                    .collect(Collectors.toList());
        }
    }

    private static String relativeUnixPath(Path file) {
        Path root = MAIN.toAbsolutePath().normalize();
        return root.relativize(file.toAbsolutePath().normalize()).toString().replace('\\', '/');
    }

    /** 去掉行/块注释（跳过字符串字面量，避免把串内 // 当注释）。 */
    private static String stripComments(String src) {
        StringBuilder out = new StringBuilder(src.length());
        final int n = src.length();
        int i = 0;
        while (i < n) {
            char c = src.charAt(i);
            if (isLineCommentStart(src, i, c)) {
                i = skipLineComment(src, i);
            } else if (isBlockCommentStart(src, i, c)) {
                i = skipBlockComment(src, i);
            } else if (c == '"' || c == '\'') {
                int end = skipStringLiteral(src, i, c);
                out.append(src, i, end);
                i = end;
            } else {
                out.append(c);
                i++;
            }
        }
        return out.toString();
    }

    private static boolean isLineCommentStart(String src, int i, char c) {
        return c == '/' && i + 1 < src.length() && src.charAt(i + 1) == '/';
    }

    private static boolean isBlockCommentStart(String src, int i, char c) {
        return c == '/' && i + 1 < src.length() && src.charAt(i + 1) == '*';
    }

    private static int skipLineComment(String src, int start) {
        int i = start;
        while (i < src.length() && src.charAt(i) != '\n') {
            i++;
        }
        return i;
    }

    private static int skipBlockComment(String src, int start) {
        final int n = src.length();
        int i = start + 2;
        while (i + 1 < n && !(src.charAt(i) == '*' && src.charAt(i + 1) == '/')) {
            i++;
        }
        return Math.min(i + 2, n);
    }

    private static int skipStringLiteral(String src, int start, char quote) {
        final int n = src.length();
        int i = start + 1;
        while (i < n) {
            char d = src.charAt(i);
            if (d == '\\') {
                i = Math.min(i + 2, n);
                continue;
            }
            i++;
            if (d == quote) {
                break;
            }
        }
        return i;
    }
}
