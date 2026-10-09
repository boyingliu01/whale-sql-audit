package io.github.boyingliu01.whaleaudit.gate;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ExemptionsParser 边界单测（AC-2.1 fail-closed）。
 *
 * <p>覆盖：合法路径（转义/BOM/注释/CRLF/多条目）、词法违规（tab/裸值/未闭合/行内注释）、
 * schema 违规（未知键/键序错乱/缺键/坏 reviewBy）、以及 parse(Path) 的 BOM 剥离。</p>
 */
class ExemptionsParserTest {

    // 合法样例不落地 "com" + "." + "hj" 之类的敏感字面量（本测试不涉及，此处仅示意注释）

    private static final String VALID_ENTRY = ""
            + "# 头部注释\n"
            + "\n"
            + "- file: \"whaleaudit-core/src/main/java/i/g/b/w/Foo.java\"\n"
            + "  rule: \"NOPMD\"\n"
            + "  reason: \"理由含冒号: 与井号# 合法，含转义引号\\\" 也合法\"\n"
            + "  reviewBy: \"2027-10-09\"\n";

    @Nested
    class ValidDocuments {

        @Test
        void parsesSingleEntryWithAllFields() {
            List<ExemptionsParser.Exemption> exemptions = ExemptionsParser.parseString(VALID_ENTRY);
            assertThat(exemptions).hasSize(1);
            ExemptionsParser.Exemption e = exemptions.get(0);
            assertThat(e.file()).isEqualTo("whaleaudit-core/src/main/java/i/g/b/w/Foo.java");
            assertThat(e.rule()).isEqualTo("NOPMD");
            assertThat(e.reason()).isEqualTo("理由含冒号: 与井号# 合法，含转义引号\" 也合法");
            assertThat(e.reviewBy()).isEqualTo("2027-10-09");
        }

        @Test
        void parsesMultipleEntriesInOrder() {
            List<ExemptionsParser.Exemption> exemptions = ExemptionsParser.parseString(
                    VALID_ENTRY + VALID_ENTRY.replace("Foo.java", "Bar.java"));
            assertThat(exemptions).hasSize(2);
            assertThat(exemptions.get(0).file()).endsWith("Foo.java");
            assertThat(exemptions.get(1).file()).endsWith("Bar.java");
        }

        @Test
        void blankLinesAndFullLineCommentsAllowedAnywhere() {
            List<ExemptionsParser.Exemption> exemptions = ExemptionsParser.parseString(
                    "- file: \"a.java\"\n"
                    + "  # 条目中段注释\n"
                    + "  rule: \"NOPMD\"\n"
                    + "\n"
                    + "  reason: \"r\"\n"
                    + "  reviewBy: \"2027-10-09\"\n"
                    + "# 尾部注释\n");
            assertThat(exemptions).hasSize(1);
        }

        @Test
        void emptyDocumentParsesToEmptyList() {
            assertThat(ExemptionsParser.parseString("")).isEmpty();
            assertThat(ExemptionsParser.parseString("# 仅注释\n\n")).isEmpty();
        }

        @Test
        void crlfLineEndingsHandled() {
            List<ExemptionsParser.Exemption> exemptions = ExemptionsParser.parseString(VALID_ENTRY.replace("\n", "\r\n"));
            assertThat(exemptions).hasSize(1);
            assertThat(exemptions.get(0).rule()).isEqualTo("NOPMD");
        }

        @Test
        void bomIsStrippedExplicitly() {
            List<ExemptionsParser.Exemption> exemptions = ExemptionsParser.parseString("\uFEFF" + VALID_ENTRY);
            assertThat(exemptions).hasSize(1);
        }

        @Test
        void backslashEscapeInValue() {
            // YAML 实际行：reason: "C:\\path 与 \" 转义"（反斜杠与引号均经转义）
            List<ExemptionsParser.Exemption> exemptions = ExemptionsParser.parseString(
                    "- file: \"a.java\"\n  rule: \"NOPMD\"\n"
                    + "  reason: \"C:\\\\path 与 \\\" 转义\"\n"
                    + "  reviewBy: \"2027-10-09\"\n");
            assertThat(exemptions.get(0).reason()).isEqualTo("C:\\path 与 \" 转义");
        }
    }

    @Nested
    class LexicalViolations {

        @Test
        void tabCharacterFails() {
            assertThatThrownBy(() -> ExemptionsParser.parseString(
                    "- file: \"a.java\"\n\trule: \"NOPMD\"\n"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("tab");
        }

        @Test
        void unquotedValueFails() {
            assertThatThrownBy(() -> ExemptionsParser.parseString(
                    "- file: a.java\n"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("双引号标量");
        }

        @Test
        void unterminatedQuoteFails() {
            assertThatThrownBy(() -> ExemptionsParser.parseString(
                    "- file: \"a.java\n  rule: \"NOPMD\"\n"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("未闭合");
        }

        @Test
        void inlineCommentFails() {
            assertThatThrownBy(() -> ExemptionsParser.parseString(
                    "- file: \"a.java\" # 行内注释\n"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("行内注释");
        }

        @Test
        void unsupportedEscapeFails() {
            assertThatThrownBy(() -> ExemptionsParser.parseString(
                    "- file: \"a\\n.java\"\n"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("转义");
        }

        @Test
        void danglingEscapeFails() {
            assertThatThrownBy(() -> ExemptionsParser.parseString(
                    "- file: \"a.java\\\n"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("悬空转义");
        }

        @Test
        void errorMessagesCarryLineNumber() {
            assertThatThrownBy(() -> ExemptionsParser.parseString(
                    "- file: \"a.java\"\n  rule: \"NOPMD\"\n  reason: \"r\"\n"
                    + "  reviewBy: \"bad\"\n"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("line 4");
        }
    }

    @Nested
    class SchemaViolations {

        @Test
        void unknownKeyFails() {
            assertThatThrownBy(() -> ExemptionsParser.parseString(
                    "- file: \"a.java\"\n  rule: \"NOPMD\"\n  owner: \"x\"\n  reason: \"r\"\n"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("未知键");
        }

        @Test
        void wrongKeyOrderFails() {
            assertThatThrownBy(() -> ExemptionsParser.parseString(
                    "- rule: \"NOPMD\"\n"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("schema");
        }

        @Test
        void missingTrailingKeysFailsAtEof() {
            assertThatThrownBy(() -> ExemptionsParser.parseString(
                    "- file: \"a.java\"\n  rule: \"NOPMD\"\n"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("reason");
        }

        @Test
        void duplicatedKeyFailsAsOrderViolation() {
            assertThatThrownBy(() -> ExemptionsParser.parseString(
                    "- file: \"a.java\"\n  rule: \"NOPMD\"\n  rule: \"NOPMD\"\n"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("reason");
        }

        @Test
        void newEntryBeforePreviousCompletesFails() {
            assertThatThrownBy(() -> ExemptionsParser.parseString(
                    "- file: \"a.java\"\n- file: \"b.java\"\n"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("rule");
        }

        @Test
        void nonSequenceRootFails() {
            assertThatThrownBy(() -> ExemptionsParser.parseString(
                    "exemptions: \"x\"\n"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("schema");
        }

        @Test
        void wrongReviewByFormatFails() {
            assertThatThrownBy(() -> ExemptionsParser.parseString(
                    "- file: \"a.java\"\n  rule: \"NOPMD\"\n  reason: \"r\"\n"
                    + "  reviewBy: \"2027/10/09\"\n"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("reviewBy");
        }

        @Test
        void impossibleDateFails() {
            assertThatThrownBy(() -> ExemptionsParser.parseString(
                    "- file: \"a.java\"\n  rule: \"NOPMD\"\n  reason: \"r\"\n"
                    + "  reviewBy: \"2027-13-40\"\n"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("合法日期");
        }
    }

    @Nested
    class ParseFromPath {

        @TempDir
        Path tempDir;

        @Test
        void parsesFileWithUtf8Bom() throws Exception {
            Path yaml = tempDir.resolve("exemptions.yaml");
            byte[] bom = {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};
            byte[] body = VALID_ENTRY.getBytes(StandardCharsets.UTF_8);
            byte[] both = new byte[bom.length + body.length];
            System.arraycopy(bom, 0, both, 0, bom.length);
            System.arraycopy(body, 0, both, bom.length, body.length);
            Files.write(yaml, both);
            List<ExemptionsParser.Exemption> exemptions = ExemptionsParser.parse(yaml);
            assertThat(exemptions).hasSize(1);
            assertThat(exemptions.get(0).rule()).isEqualTo("NOPMD");
        }

        @Test
        void parsesPlainUtf8File() throws Exception {
            Path yaml = tempDir.resolve("exemptions.yaml");
            Files.write(yaml, VALID_ENTRY.getBytes(StandardCharsets.UTF_8));
            assertThat(ExemptionsParser.parse(yaml)).hasSize(1);
        }
    }
}
