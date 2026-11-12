package io.github.boyingliu01.whaleaudit.config;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * config 层 ExemptionsParser 边界单测（REQ-001 / AC-001-03 / AC-001-05）。
 *
 * <p>覆盖：合法 8 字段 / 可选 reviewBy 缺省 / 转义 / BOM / CRLF / 注释、词法违规、schema 违规
 * （未知键/键序/缺必填/未知 ruleId/非法 dbType/坏 reviewBy）、rule trim+转大写、
 * id 唯一硬错误、四元组归一后重复 first-wins + WARN（带两 id + 行号）。</p>
 */
class ExemptionsParserTest {

    private static final String VALID_ENTRY = ""
            + "- id: \"EX-1\"\n"
            + "  appName: \"nightly-job\"\n"
            + "  dbType: \"mysql\"\n"
            + "  rule: \"WH001\"\n"
            + "  fingerprint: \"SELECT * FROM t WHERE id = ?\"\n"
            + "  reason: \"夜间 job 合法全表扫描\"\n"
            + "  owner: \"alice\"\n"
            + "  reviewBy: \"2027-10-20\"\n";

    private static final String PARSER_LOGGER = "io.github.boyingliu01.whaleaudit.config.ExemptionsParser";

    private ListAppender<ILoggingEvent> appender;

    @BeforeEach
    void setUp() {
        appender = attach(PARSER_LOGGER);
    }

    @AfterEach
    void tearDown() {
        ((Logger) LoggerFactory.getLogger(PARSER_LOGGER)).detachAppender(appender);
    }

    private ListAppender<ILoggingEvent> attach(String loggerName) {
        Logger logger = (Logger) LoggerFactory.getLogger(loggerName);
        ListAppender<ILoggingEvent> a = new ListAppender<ILoggingEvent>();
        a.start();
        logger.addAppender(a);
        return a;
    }

    @Nested
    class ValidDocuments {

        @Test
        void parsesAllEightFields() {
            List<ExemptionEntry> entries = ExemptionsParser.parseString(VALID_ENTRY);
            assertThat(entries).hasSize(1);
            ExemptionEntry e = entries.get(0);
            assertThat(e.id()).isEqualTo("EX-1");
            assertThat(e.appName()).isEqualTo("nightly-job");
            assertThat(e.dbType()).isEqualTo("mysql");
            assertThat(e.rule()).isEqualTo("WH001");
            assertThat(e.fingerprint()).isEqualTo("SELECT * FROM t WHERE id = ?");
            assertThat(e.reason()).isEqualTo("夜间 job 合法全表扫描");
            assertThat(e.owner()).isEqualTo("alice");
            assertThat(e.reviewBy()).isEqualTo(LocalDate.of(2027, 10, 20));
        }

        @Test
        void reviewByOptionalDefaultsToLongValid() {
            String withoutReviewBy = VALID_ENTRY.replace("  reviewBy: \"2027-10-20\"\n", "");
            List<ExemptionEntry> entries = ExemptionsParser.parseString(withoutReviewBy);
            assertThat(entries).hasSize(1);
            assertThat(entries.get(0).reviewBy()).isNull();
        }

        @Test
        void ruleIsTrimmedAndUppercased() {
            List<ExemptionEntry> entries = ExemptionsParser.parseString(VALID_ENTRY.replace("\"WH001\"", "\"  wh001  \""));
            assertThat(entries.get(0).rule()).isEqualTo("WH001");
        }

        @Test
        void dbTypeIsLowercased() {
            List<ExemptionEntry> entries = ExemptionsParser.parseString(VALID_ENTRY.replace("\"mysql\"", "\"MySQL\""));
            assertThat(entries.get(0).dbType()).isEqualTo("mysql");
        }

        @Test
        void parsesMultipleEntriesInOrder() {
            List<ExemptionEntry> entries = ExemptionsParser.parseString(
                    VALID_ENTRY + VALID_ENTRY.replace("EX-1", "EX-2").replace("WH001", "WH002"));
            assertThat(entries).hasSize(2);
            assertThat(entries.get(0).id()).isEqualTo("EX-1");
            assertThat(entries.get(1).id()).isEqualTo("EX-2");
        }

        @Test
        void blankLinesAndFullLineCommentsAllowedAnywhere() {
            List<ExemptionEntry> entries = ExemptionsParser.parseString(
                    "# 头部注释\n\n" + VALID_ENTRY.replace("  owner: \"alice\"\n",
                            "  # 条目中段注释\n\n  owner: \"alice\"\n") + "# 尾部注释\n");
            assertThat(entries).hasSize(1);
        }

        @Test
        void emptyDocumentParsesToEmptyList() {
            assertThat(ExemptionsParser.parseString("")).isEmpty();
            assertThat(ExemptionsParser.parseString("# 仅注释\n\n")).isEmpty();
        }

        @Test
        void crlfAndBomHandled() {
            assertThat(ExemptionsParser.parseString(VALID_ENTRY.replace("\n", "\r\n"))).hasSize(1);
            assertThat(ExemptionsParser.parseString(String.valueOf((char) 0xFEFF) + VALID_ENTRY)).hasSize(1);
        }

        @Test
        void escapedQuoteAndBackslashInValue() {
            List<ExemptionEntry> entries = ExemptionsParser.parseString(
                    VALID_ENTRY.replace("夜间 job 合法全表扫描", "含转义引号\\\" 与反斜杠\\\\ 路径 C:\\\\x"));
            assertThat(entries.get(0).reason()).isEqualTo("含转义引号\" 与反斜杠\\ 路径 C:\\x");
        }

        @Test
        void newlineCarriageReturnTabEscapesDecodeInFingerprint() {
            // 台账标量内的 \n \r \t 解码为真实 LF/CR/TAB（承载 parameterize 多行指纹，REQ-005 解析侧）；
            // 标量仍是单物理行（\t 是反斜杠+t 而非裸 tab，不触发禁 tab 词法）
            List<ExemptionEntry> entries = ExemptionsParser.parseString(
                    VALID_ENTRY.replace("\"SELECT * FROM t WHERE id = ?\"",
                            "\"SELECT *\\nFROM t\\rWHERE id = ?\\tTAIL\""));
            assertThat(entries.get(0).fingerprint()).isEqualTo("SELECT *\nFROM t\rWHERE id = ?\tTAIL");
        }
    }

    @Nested
    class LexicalViolations {

        @Test
        void tabCharacterFails() {
            assertThatThrownBy(() -> ExemptionsParser.parseString("- id: \"EX-1\"\n\tappName: \"a\"\n"))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("tab");
        }

        @Test
        void unquotedValueFails() {
            assertThatThrownBy(() -> ExemptionsParser.parseString("- id: EX-1\n"))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("双引号标量");
        }

        @Test
        void unterminatedQuoteFails() {
            assertThatThrownBy(() -> ExemptionsParser.parseString("- id: \"EX-1\n"))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("未闭合");
        }

        @Test
        void inlineCommentFails() {
            assertThatThrownBy(() -> ExemptionsParser.parseString("- id: \"EX-1\" # 行内注释\n"))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("行内注释");
        }

        @Test
        void unsupportedEscapeFails() {
            assertThatThrownBy(() -> ExemptionsParser.parseString("- id: \"EX\\q1\"\n"))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("转义");
        }

        @Test
        void danglingEscapeFails() {
            assertThatThrownBy(() -> ExemptionsParser.parseString("- id: \"EX-1\\\n"))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("悬空转义");
        }
    }

    @Nested
    class SchemaViolations {

        @Test
        void unknownKeyFails() {
            assertThatThrownBy(() -> ExemptionsParser.parseString(VALID_ENTRY.replace("  owner: \"alice\"\n",
                    "  owner: \"alice\"\n  extra: \"x\"\n")))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("未知键");
        }

        @Test
        void wrongKeyOrderFails() {
            assertThatThrownBy(() -> ExemptionsParser.parseString("- appName: \"a\"\n"))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("schema");
        }

        @Test
        void missingRequiredKeyFails() {
            assertThatThrownBy(() -> ExemptionsParser.parseString("- id: \"EX-1\"\n  appName: \"a\"\n"))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("缺必填键");
        }

        @Test
        void emptyRequiredValueFails() {
            assertThatThrownBy(() -> ExemptionsParser.parseString(VALID_ENTRY.replace("\"nightly-job\"", "\"\"")))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("appName");
        }

        @Test
        void unknownRuleIdFails() {
            assertThatThrownBy(() -> ExemptionsParser.parseString(VALID_ENTRY.replace("\"WH001\"", "\"WH999\"")))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("未知 ruleId");
        }

        @Test
        void illegalDbTypeFails() {
            assertThatThrownBy(() -> ExemptionsParser.parseString(VALID_ENTRY.replace("\"mysql\"", "\"db2\"")))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("非法 dbType");
        }

        @Test
        void wrongReviewByFormatFails() {
            assertThatThrownBy(() -> ExemptionsParser.parseString(VALID_ENTRY.replace("2027-10-20", "2027/10/20")))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("ISO 日期");
        }

        @Test
        void impossibleReviewByDateFails() {
            assertThatThrownBy(() -> ExemptionsParser.parseString(VALID_ENTRY.replace("2027-10-20", "2026-13-45")))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("合法日期");
        }

        @Test
        void emptyReviewByWhenPresentFails() {
            assertThatThrownBy(() -> ExemptionsParser.parseString(VALID_ENTRY.replace("2027-10-20", "")))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("ISO 日期");
        }

        @Test
        void errorMessagesCarryLineNumber() {
            assertThatThrownBy(() -> ExemptionsParser.parseString(VALID_ENTRY.replace("2027-10-20", "bad")))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("line 8");
        }

        @Test
        void nonSequenceRootFails() {
            assertThatThrownBy(() -> ExemptionsParser.parseString("exemptions: \"x\"\n"))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("schema");
        }
    }

    @Nested
    class DuplicateResolution {

        @Test
        void duplicateIdIsHardError() {
            String twoSameId = VALID_ENTRY + VALID_ENTRY.replace("WH001", "WH002");
            assertThatThrownBy(() -> ExemptionsParser.parseString(twoSameId))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("id 重复");
        }

        @Test
        void duplicateFourTupleFirstWinsWithWarn() {
            String dup = VALID_ENTRY + VALID_ENTRY.replace("EX-1", "EX-2");
            List<ExemptionEntry> entries = ExemptionsParser.parseString(dup);
            assertThat(entries).hasSize(1);
            assertThat(entries.get(0).id()).isEqualTo("EX-1");
            assertThat(appender.list).anyMatch(e -> e.getLevel() == Level.WARN
                    && e.getFormattedMessage().contains("EX-1")
                    && e.getFormattedMessage().contains("EX-2"));
        }

        @Test
        void duplicateFourTupleDetectedAfterNormalization() {
            String dup = VALID_ENTRY + VALID_ENTRY.replace("EX-1", "EX-2")
                    .replace("nightly-job", "NIGHTLY-JOB").replace("WH001", "wh001");
            List<ExemptionEntry> entries = ExemptionsParser.parseString(dup);
            assertThat(entries).hasSize(1);
            assertThat(appender.list).anyMatch(e -> e.getLevel() == Level.WARN);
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
            assertThat(ExemptionsParser.parse(yaml)).hasSize(1);
        }

        @Test
        void parsesPlainUtf8File() throws Exception {
            Path yaml = tempDir.resolve("exemptions.yaml");
            Files.write(yaml, VALID_ENTRY.getBytes(StandardCharsets.UTF_8));
            assertThat(ExemptionsParser.parse(yaml)).hasSize(1);
        }
    }
}
