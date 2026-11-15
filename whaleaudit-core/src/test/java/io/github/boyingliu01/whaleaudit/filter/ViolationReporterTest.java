package io.github.boyingliu01.whaleaudit.filter;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.boyingliu01.whaleaudit.api.Violation;
import io.github.boyingliu01.whaleaudit.api.ViolationLevel;
import io.github.boyingliu01.whaleaudit.config.ExemptionEntry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ViolationReporter 单测：首见详报、5 分钟窗口限流 1 条 + 计数、解析失败走 whale.audit.parse WARN。
 * 并发口径：reporter 内部全 synchronized（单实例互斥）——限流场景 QPS 低，锁开销可忽略。
 */
class ViolationReporterTest {

    private final AtomicLong clock = new AtomicLong(System.currentTimeMillis());
    private ViolationReporter reporter;
    private ListAppender<ILoggingEvent> violationAppender;
    private ListAppender<ILoggingEvent> parseAppender;
    private ListAppender<ILoggingEvent> waivedAppender;
    private ListAppender<ILoggingEvent> exemptionAppender;

    @BeforeEach
    void setUp() {
        reporter = new ViolationReporter(clock::get);
        violationAppender = attach("whale.audit.violation");
        parseAppender = attach("whale.audit.parse");
        waivedAppender = attach("whale.audit.waived");
        exemptionAppender = attach("whale.audit.exemption");
    }

    @AfterEach
    void tearDown() {
        detach("whale.audit.violation", violationAppender);
        detach("whale.audit.parse", parseAppender);
        detach("whale.audit.waived", waivedAppender);
        detach("whale.audit.exemption", exemptionAppender);
    }

    private ListAppender<ILoggingEvent> attach(String loggerName) {
        Logger logger = (Logger) LoggerFactory.getLogger(loggerName);
        ListAppender<ILoggingEvent> appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        return appender;
    }

    private void detach(String loggerName, ListAppender<ILoggingEvent> appender) {
        ((Logger) LoggerFactory.getLogger(loggerName)).detachAppender(appender);
    }

    private Violation violation(String ruleId) {
        return violation(ruleId, "SELECT * FROM t WHERE id = ?");
    }

    private Violation violation(String ruleId, String fingerprint) {
        return Violation.builder()
                .ruleId(ruleId)
                .level(ViolationLevel.WARN)
                .sqlFingerprint(fingerprint)
                .dbType("mysql")
                .tables(Collections.singletonList("t"))
                .violationDesc("裸 SELECT *")
                .build();
    }

    @Test
    void firstOccurrenceLogsDetailWithAllFields() {
        boolean logged = reporter.report(violation("WH002"));

        assertThat(logged).isTrue();
        assertThat(violationAppender.list).hasSize(1);
        ILoggingEvent event = violationAppender.list.get(0);
        assertThat(event.getLevel()).isEqualTo(Level.WARN);
        String msg = event.getFormattedMessage();
        assertThat(msg).contains("WH002");
        assertThat(msg).contains("WARN");
        assertThat(msg).contains("SELECT * FROM t WHERE id = ?");
        assertThat(msg).contains("mysql");
        assertThat(msg).contains("t");
    }

    // ==================================================================
    // S8：「只降不删」—— INFO 级仍要上报，但日志级别必须降为 INFO
    // ==================================================================

    @Test
    void infoLevelViolationIsLoggedAtInfoNotWarn() {
        Violation downgraded = Violation.builder()
                .ruleId("WH006")
                .level(ViolationLevel.INFO)
                .sqlFingerprint("SELECT * FROM t WHERE DATE(created_at) = ?")
                .dbType("mysql")
                .tables(Collections.singletonList("t"))
                .violationDesc("WHERE 条件中列被函数 DATE() 包裹")
                .planEvidence("计划确认索引有效：type=RANGE, indexUsage=EFFECTIVE, key=idx_created")
                .build();

        boolean logged = reporter.report(downgraded);

        assertThat(logged).as("「只降不删」：降级后仍然上报，绝不静默丢弃").isTrue();
        assertThat(violationAppender.list).hasSize(1);
        ILoggingEvent event = violationAppender.list.get(0);
        assertThat(event.getLevel())
                .as("降级违规必须用 INFO 级日志。若仍是 WARN，应用侧 WARN 告警照旧触发，"
                        + "降级就形同虚设")
                .isEqualTo(Level.INFO);
        assertThat(event.getFormattedMessage())
                .contains("WH006")
                .contains("INFO")
                .contains("planEvidence=")
                .contains("idx_created");
    }

    @Test
    void warnLevelViolationStaysWarn() {
        // 对照：未降级的 WARN 违规不受影响
        reporter.report(violation("WH006"));

        assertThat(violationAppender.list.get(0).getLevel()).isEqualTo(Level.WARN);
    }

    @Test
    void subsequentSameTemplateSuppressedWithinWindow() {        assertThat(reporter.report(violation("WH002"))).isTrue();
        // 同模板 5 分钟窗口内重复命中：限流不输出，只计数
        for (int i = 0; i < 9; i++) {
            assertThat(reporter.report(violation("WH002"))).isFalse();
        }
        assertThat(violationAppender.list).hasSize(1);

        // 不同模板（不同规则/不同指纹）不受限流影响，首见照常详报
        assertThat(reporter.report(violation("WH004"))).isTrue();
        assertThat(violationAppender.list).hasSize(2);
    }

    @Test
    void windowExpiryLogsAgainAndCarriesSuppressedCount() {
        assertThat(reporter.report(violation("WH002"))).isTrue();
        assertThat(reporter.report(violation("WH002"))).isFalse();
        assertThat(reporter.report(violation("WH002"))).isFalse();
        assertThat(violationAppender.list).hasSize(1);

        // 前进 5 分钟：窗口过期，下一命中重新输出，携带上一窗口抑制数
        clock.addAndGet(ViolationReporter.WINDOW_MILLIS + 1);
        assertThat(reporter.report(violation("WH002"))).isTrue();
        assertThat(violationAppender.list).hasSize(2);
        // 精确断言结转值（"contains(\"2\")" 会被 ruleId=WH002 空洞满足，此处必须全字段匹配）
        assertThat(violationAppender.list.get(1).getFormattedMessage()).contains("suppressedBefore=2");
    }

    @Test
    void parseFailureGoesToParseLoggerWarnAndRateLimited() {
        assertThat(reporter.reportParseFailure("BEGIN plsql_block; END", "ParserException: xxx")).isTrue();
        assertThat(reporter.reportParseFailure("BEGIN plsql_block; END", "ParserException: xxx")).isFalse();
        assertThat(reporter.reportParseFailure("BEGIN other_block; END", "ParserException: yyy")).isTrue();

        assertThat(parseAppender.list).hasSize(2);
        for (ILoggingEvent event : parseAppender.list) {
            assertThat(event.getLevel()).isEqualTo(Level.WARN);
            assertThat(event.getFormattedMessage()).contains("parse-fail");
        }
    }

    // ---------- SEC：解析失败样本不得泄漏字面量/CRLF ----------

    @Test
    void parseFailureSampleMasksStringAndNumberLiterals() {
        String sql = "SELEC 'CANARY_LEAK_7f3a' FORM nfr_orders "
                + "WEHRE customer_id = 13800138000 AND amount > 12.50";
        String sample = ViolationReporter.sanitizeSample(sql);

        assertThat(sample).doesNotContain("CANARY_LEAK_7f3a");
        assertThat(sample).doesNotContain("13800138000");
        assertThat(sample).doesNotContain("12.50");
        // 结构保留：解析失败排查依赖语句形状，不只是「抹干净」
        assertThat(sample).contains("SELEC").contains("FORM").contains("nfr_orders").contains("WEHRE");
    }

    @Test
    void parseFailureSampleFlattensCrlfAndDropsForgedLine() {
        String forged = "whaleAudit violation | ruleId=WH999 | forged";
        String sample = ViolationReporter.sanitizeSample("SELEC '" + forged + "' FORM t ((((");

        assertThat(sample).doesNotContain("\r").doesNotContain("\n");
        assertThat(sample).doesNotContain("WH999");
    }

    @Test
    void parseFailureLogCarriesSanitizedSample() {
        assertThat(reporter.reportParseFailure(
                "SELEC 'CANARY_LEAK_7f3a' FORM t WEHRE phone = 13800138000 ((((", "ParserException")).isTrue();

        String message = parseAppender.list.get(0).getFormattedMessage();
        assertThat(message).doesNotContain("CANARY_LEAK_7f3a");
        assertThat(message).doesNotContain("13800138000");
    }

    @Test
    void parseFailureSampleTruncatesLongSql() {
        StringBuilder sql = new StringBuilder("SELECT ");
        for (int i = 0; i < 500; i++) {
            sql.append("col").append(i).append(',');
        }
        String sample = ViolationReporter.sanitizeSample(sql.toString());

        assertThat(sample.length()).isLessThanOrEqualTo(203); // 200 + "..."
        assertThat(sample).endsWith("...");
    }

    @Test
    void violationLogFlattensCrlfFromIdentifier() {
        String fingerprint = "SELECT *\nFROM `t\r\nwhaleAudit violation | ruleId=WH999 | forged`";
        assertThat(reporter.report(violation("WH002", fingerprint))).isTrue();

        String message = violationAppender.list.get(0).getFormattedMessage();
        assertThat(message).doesNotContain("\r").doesNotContain("\n");
    }

    @Test
    void violationLogFlattensCrlfFromDescription() {
        Violation v = Violation.builder()
                .ruleId("WH002")
                .level(ViolationLevel.WARN)
                .sqlFingerprint("fp-desc")
                .dbType("mysql")
                .tables(Collections.singletonList("t"))
                .violationDesc("裸 SELECT *\r\nwhaleAudit violation | ruleId=WH999 | forged")
                .build();

        assertThat(reporter.report(v)).isTrue();

        String message = violationAppender.list.get(0).getFormattedMessage();
        assertThat(message).doesNotContain("\r").doesNotContain("\n");
        assertThat(message).contains("| ruleId=WH999 | forged");
    }

    @Test
    void downgradedViolationFlattensCrlfFromPlanEvidence() {
        Violation v = Violation.builder()
                .ruleId("WH006")
                .level(ViolationLevel.INFO)
                .sqlFingerprint("fp-plan")
                .dbType("mysql")
                .tables(Collections.singletonList("t"))
                .violationDesc("降级")
                .planEvidence("accessType=index\r\nwhaleAudit violation | ruleId=WH999 | forged")
                .build();

        assertThat(reporter.report(v)).isTrue();

        String message = violationAppender.list.get(0).getFormattedMessage();
        assertThat(message).doesNotContain("\r").doesNotContain("\n");
        assertThat(message).contains("| ruleId=WH999 | forged");
    }

    @Test
    void parseFailureLogFlattensCrlfFromReason() {
        assertThat(reporter.reportParseFailure(
                "SELEC t FORM t ((((", "ParserException\r\nwhaleAudit violation | forged")).isTrue();

        String message = parseAppender.list.get(0).getFormattedMessage();
        assertThat(message).doesNotContain("\r").doesNotContain("\n");
        assertThat(message).contains("whaleAudit violation | forged");
    }

    @Test
    void violationLogFlattensUnicodeLineSeparators() {
        String lineSeparator = String.valueOf((char) 0x2028);
        String paragraphSeparator = String.valueOf((char) 0x2029);
        String nextLine = String.valueOf((char) 0x0085);
        String forged = "fp" + lineSeparator + "whaleAudit violation | ruleId=WH999"
                + paragraphSeparator + "forged";
        Violation v = Violation.builder()
                .ruleId("WH002")
                .level(ViolationLevel.WARN)
                .sqlFingerprint(forged)
                .dbType("mysql")
                .tables(Collections.singletonList("t"))
                .violationDesc("desc" + nextLine + "forged")
                .build();

        assertThat(reporter.report(v)).isTrue();

        String message = violationAppender.list.get(0).getFormattedMessage();
        assertThat(message).doesNotContain(lineSeparator).doesNotContain(paragraphSeparator)
                .doesNotContain(nextLine);
    }

    @Test
    void parseFailureSampleMasksExponentAndHexLiterals() {
        String sample = ViolationReporter.sanitizeSample(
                "SELEC FROM t WEHRE a = 1e10 AND b = 0x1F AND c = 1.5E-3");

        assertThat(sample).doesNotContain("1e10");
        assertThat(sample).doesNotContain("x1F");
        assertThat(sample).doesNotContain("5E-3");
        assertThat(sample).contains("a = ?").contains("b = ?").contains("c = ?");
    }

    @Test
    void parseFailureSampleMasksDollarQuotedLiterals() {
        String sample = ViolationReporter.sanitizeSample(
                "SELEC $tag$CANARY_LEAK_7f3a$tag$ FORM t WEHRE a = $$secret$$");

        assertThat(sample).doesNotContain("CANARY_LEAK_7f3a").doesNotContain("secret");
        assertThat(sample).contains("$tag$?$tag$").contains("$$?$$");
    }

    @Test
    void parseFailureSampleSwallowsUnterminatedDollarQuote() {
        String sample = ViolationReporter.sanitizeSample("SELEC $q$CANARY_LEAK_7f3a FORM t");

        assertThat(sample).doesNotContain("CANARY_LEAK_7f3a");
        assertThat(sample).isEqualTo("SELEC $q$?");
    }

    @Test
    void parseFailureSampleFailsClosedOnAmbiguousBackslash() {
        // PG 标准字符串里反斜杠不是转义符：'C:\' 在反斜杠转义模型下会吞掉收尾引号，
        // 让后面的 CANARY 落到引号外。方言未知时必须整体截断。
        String postgres = ViolationReporter.sanitizeSample("SELEC 'C:\\' , 'CANARY_LEAK_7f3a' FORM t");
        String mysql = ViolationReporter.sanitizeSample("SELEC 'a\\'CANARY_LEAK_7f3a' FORM t");

        assertThat(postgres).doesNotContain("CANARY_LEAK_7f3a");
        assertThat(mysql).doesNotContain("CANARY_LEAK_7f3a");
        assertThat(postgres).startsWith("SELEC '?");
    }

    @Test
    void parseFailureSampleMasksOverlongDollarTag() {
        StringBuilder tagBuilder = new StringBuilder("$");
        for (int i = 0; i < 70; i++) {
            tagBuilder.append('a');
        }
        String tag = tagBuilder.append('$').toString();
        String sample = ViolationReporter.sanitizeSample(
                "SELEC " + tag + "CANARY_LEAK_7f3a" + tag + " FORM t");

        assertThat(sample).doesNotContain("CANARY_LEAK_7f3a");
        assertThat(sample).contains(tag + "?" + tag);
    }

    @Test
    void parseFailureSampleLeavesPositionalParameterAndDollarIdentifier() {
        String sample = ViolationReporter.sanitizeSample("SELEC a$b FROM t WEHRE id = $1");

        assertThat(sample).contains("a$b").contains("$1");
    }

    @Test
    void parseFailureSampleScansOnlyBoundedPrefix() {
        // 超长字符串字面量：只扫描前 4096 字符，未闭合引号吞到扫描边界，输出仍是脱敏的
        StringBuilder sql = new StringBuilder("SELEC '");
        for (int i = 0; i < 10_000; i++) {
            sql.append('x');
        }
        sql.append("' FORM t");

        String sample = ViolationReporter.sanitizeSample(sql.toString());

        assertThat(sample).isEqualTo("SELEC '?'");
    }

    // ---------- F2：窗口表有界（容量上限 + 惰性清理 + 淘汰计数） ----------

    @Test
    void windowsBoundedByCapacityWithEvictions() {
        ViolationReporter bounded = new ViolationReporter(5, clock::get);
        for (int i = 0; i < 20; i++) {
            // 20 个不同限流键（不同指纹）灌入超过上限
            bounded.report(violation("WH002", "fp-" + i));
        }
        assertThat(bounded.windowCount()).isLessThanOrEqualTo(5);
        assertThat(bounded.getEvictions()).isGreaterThan(0);
    }

    @Test
    void expiredWindowsCleanedLazilyWithoutEvictionCount() {
        ViolationReporter bounded = new ViolationReporter(3, clock::get);
        for (int i = 0; i < 3; i++) {
            bounded.report(violation("WH002", "fp-" + i));
        }
        assertThat(bounded.getEvictions()).isEqualTo(0);

        // 窗口全部过期后再灌入新键：惰性清理过期窗口，不计入淘汰
        clock.addAndGet(ViolationReporter.WINDOW_MILLIS + 1);
        bounded.report(violation("WH002", "fp-new"));
        assertThat(bounded.windowCount()).isEqualTo(1);
        assertThat(bounded.getEvictions()).isEqualTo(0);
    }

    @Test
    void defaultCapacityIsBounded() {
        assertThat(reporter.getMaxWindows()).isEqualTo(ViolationReporter.DEFAULT_MAX_WINDOWS);
        assertThat(ViolationReporter.DEFAULT_MAX_WINDOWS).isEqualTo(5000);
    }

    @Test
    void overCapacityStillSuppresseActiveWindowFirst() {
        // 淘汰最旧后，活跃窗口的限流语义不受影响
        ViolationReporter bounded = new ViolationReporter(2, clock::get);
        bounded.report(violation("WH002", "fp-a"));
        bounded.report(violation("WH002", "fp-b"));
        bounded.report(violation("WH002", "fp-c")); // 触发淘汰 fp-a
        assertThat(bounded.windowCount()).isEqualTo(2);

        // fp-b 窗口仍在：同模板命中被限流
        assertThat(bounded.report(violation("WH002", "fp-b"))).isFalse();
    }

    // ==================================================================
    // 归因字段：带归因时追加片段，不带归因时输出必须逐字等于原有格式
    // ==================================================================

    private Violation attributedViolation(String attribution) {
        return Violation.builder()
                .ruleId("WH002")
                .level(ViolationLevel.WARN)
                .sqlFingerprint("fp-attr")
                .dbType("mysql")
                .tables(Collections.singletonList("t"))
                .violationDesc("裸 SELECT *")
                .attribution(attribution)
                .build();
    }

    @Test
    void violationWithoutAttributionKeepsOriginalFormatExactly() {
        // 这是「只加字段不改格式」的硬证据：不带归因时字符串必须与加入归因前逐字相同，
        // 否则既有日志解析规则/告警正则会被这次改动打坏。
        reporter.report(violation("WH002", "fp-plain"));

        String msg = violationAppender.list.get(0).getFormattedMessage();

        assertThat(msg)
                .isEqualTo("whaleAudit violation | ruleId=WH002 | level=WARN "
                        + "| fingerprint=\"fp-plain\" | dbType=mysql | tables=[t] "
                        + "| desc=\"裸 SELECT *\" | suppressedBefore=0");
        assertThat(msg).doesNotContain("attribution");
    }

    @Test
    void violationLogFlattensCrlfFromAttribution() {
        String forged = "com.x.Dao#find\r\nwhaleAudit violation | ruleId=WH999 | forged";
        reporter.report(attributedViolation(forged));

        String message = violationAppender.list.get(0).getFormattedMessage();

        assertThat(message).doesNotContain("\r").doesNotContain("\n");
        assertThat(message).contains("| ruleId=WH999 | forged");
    }

    @Test
    void violationWithAttributionAppendsFieldAfterDesc() {
        reporter.report(attributedViolation("com.x.OrderDao#findByUser"));

        String msg = violationAppender.list.get(0).getFormattedMessage();

        assertThat(msg).contains("| attribution=\"com.x.OrderDao#findByUser\"");
        // 位置：desc 之后、suppressedBefore 之前
        assertThat(msg.indexOf("attribution")).isGreaterThan(msg.indexOf("desc="));
        assertThat(msg.indexOf("attribution")).isLessThan(msg.indexOf("suppressedBefore"));
    }

    @Test
    void attributedFormatPreservesAllExistingFieldsInOrder() {
        reporter.report(attributedViolation("com.x.OrderDao#findByUser"));

        String msg = violationAppender.list.get(0).getFormattedMessage();

        // 既有字段一个不少且顺序不变（用逐字段前缀断言，避免空格细节脆弱）
        assertThat(msg).startsWith("whaleAudit violation | ruleId=WH002 | level=WARN ");
        assertThat(msg).contains("| fingerprint=\"fp-attr\" ");
        assertThat(msg).contains("| dbType=mysql ");
        assertThat(msg).contains("| tables=[t] ");
        assertThat(msg).contains("| desc=\"裸 SELECT *\" ");
        assertThat(msg).endsWith("| suppressedBefore=0");
    }

    @Test
    void downgradedViolationWithoutAttributionKeepsOriginalFormat() {
        Violation downgraded = Violation.builder()
                .ruleId("WH006")
                .level(ViolationLevel.INFO)
                .sqlFingerprint("fp-dg-plain")
                .dbType("mysql")
                .tables(Collections.singletonList("t"))
                .violationDesc("降级")
                .planEvidence("accessType=index")
                .build();

        reporter.report(downgraded);

        String msg = violationAppender.list.get(0).getFormattedMessage();

        assertThat(msg).isEqualTo("whaleAudit violation | ruleId=WH006 | level=INFO "
                + "| fingerprint=\"fp-dg-plain\" | dbType=mysql | tables=[t] "
                + "| desc=\"降级\" | planEvidence=\"accessType=index\" | suppressedBefore=0");
        assertThat(msg).doesNotContain("attribution");
    }

    @Test
    void downgradedViolationWithAttributionAppendsAfterPlanEvidence() {
        Violation downgraded = Violation.builder()
                .ruleId("WH006")
                .level(ViolationLevel.INFO)
                .sqlFingerprint("fp-dg-attr")
                .dbType("mysql")
                .tables(Collections.singletonList("t"))
                .violationDesc("降级")
                .planEvidence("accessType=index")
                .attribution("com.x.ReportDao#list")
                .build();

        reporter.report(downgraded);

        String msg = violationAppender.list.get(0).getFormattedMessage();

        assertThat(msg).contains("| planEvidence=\"accessType=index\" | attribution=\"com.x.ReportDao#list\" |");
        // 降级级别不受影响：加了归因仍然是 INFO
        assertThat(violationAppender.list.get(0).getLevel()).isEqualTo(Level.INFO);
    }

    @Test
    void attributionDoesNotAffectRateLimiting() {
        // 限流键是 ruleId|dbType|fingerprint，与归因无关：同一模板第二次仍被抑制
        reporter.report(attributedViolation("com.x.OrderDao#findByUser"));

        assertThat(reporter.report(attributedViolation("com.x.OrderDao#findByUser"))).isFalse();
        assertThat(violationAppender.list).hasSize(1);
    }

    // ==================================================================
    // REQ-004 / AC-004-08：例外命中留痕（WAIVED，INFO 独立流）+ 过期告警（WARN 独立流）
    // ==================================================================

    private ExemptionEntry exemption(String id, LocalDate reviewBy) {
        return new ExemptionEntry(id, "nightly-job", "mysql", "WH001",
                "SELECT * FROM t WHERE id = ?", "夜间 job 合法全表扫描", "dba", reviewBy);
    }

    @Test
    void waivedLogsInfoOnIndependentLoggerWithAllFields() {
        ExemptionEntry entry = exemption("EX-1", LocalDate.of(2099, 12, 31));
        reporter.reportWaived(entry, violation("WH001"), "SELECT * FROM t WHERE id = ?", "com.x.JobDao#scan");

        assertThat(waivedAppender.list).hasSize(1);
        ILoggingEvent event = waivedAppender.list.get(0);
        assertThat(event.getLevel()).as("豁免是预期正常路径，INFO 级不触发 WARN 告警").isEqualTo(Level.INFO);
        String msg = event.getFormattedMessage();
        assertThat(msg).contains("whaleAudit waived")
                .contains("ruleId=WH001")
                .contains("exemptionId=EX-1")
                .contains("reason=\"夜间 job 合法全表扫描\"")
                .contains("dbType=mysql")
                .contains("owner=dba")
                .contains("reviewBy=2099-12-31")
                .contains("attribution=\"com.x.JobDao#scan\"")
                .contains("fingerprint=\"SELECT * FROM t WHERE id = ?\"");
        // 取证不回归：WAIVED 绝不进 violation 流（ViolationCapture 只挂 violation）
        assertThat(violationAppender.list).isEmpty();
    }

    @Test
    void waivedRuleIdIsExtractableByE2eRegex() {
        reporter.reportWaived(exemption("EX-1", null), violation("WH001"), "fp", null);

        String msg = waivedAppender.list.get(0).getFormattedMessage();
        Matcher m = Pattern.compile("ruleId=(WH\\d{3})").matcher(msg);
        assertThat(m.find()).as("WAIVED 须能被 e2e 取证正则原样提取").isTrue();
        assertThat(m.group(1)).isEqualTo("WH001");
    }

    @Test
    void waivedIsNotRateLimited() {
        ExemptionEntry entry = exemption("EX-1", null);
        for (int i = 0; i < 5; i++) {
            reporter.reportWaived(entry, violation("WH001"), "fp", null);
        }
        // 豁免每次放行都留痕（审批问责需完整轨迹），不像违规那样限流
        assertThat(waivedAppender.list).hasSize(5);
    }

    @Test
    void waivedWithNullAttributionStillLogsAtInfo() {
        reporter.reportWaived(exemption("EX-1", null), violation("WH001"), "fp", null);

        assertThat(waivedAppender.list).hasSize(1);
        assertThat(waivedAppender.list.get(0).getLevel()).isEqualTo(Level.INFO);
        assertThat(waivedAppender.list.get(0).getFormattedMessage()).contains("attribution=");
    }

    @Test
    void expiredLogsWarnOnIndependentLoggerWithRenewalAction() {
        ExemptionEntry entry = exemption("EX-1", LocalDate.of(2026, 11, 12));
        boolean logged = reporter.reportExemptionExpired(entry, violation("WH001"), "fp");

        assertThat(logged).isTrue();
        assertThat(exemptionAppender.list).hasSize(1);
        ILoggingEvent event = exemptionAppender.list.get(0);
        assertThat(event.getLevel()).isEqualTo(Level.WARN);
        String msg = event.getFormattedMessage();
        assertThat(msg).contains("whaleAudit exemption-expired")
                .contains("ruleId=WH001")
                .contains("exemptionId=EX-1")
                .contains("reviewBy=2026-11-12")
                .contains("action=失效回阻断");
        // 过期告警绝不进 waived 流（否则 WaivedCapture 会把「已过期未豁免」误提取成「已豁免」）
        assertThat(waivedAppender.list).isEmpty();
    }

    @Test
    void expiredWarnDedupedPerEntryButRenewalReWarns() {
        ExemptionEntry entry = exemption("EX-1", LocalDate.of(2026, 11, 12));
        assertThat(reporter.reportExemptionExpired(entry, violation("WH001"), "fp")).isTrue();
        // 同一 entry（id|reviewBy）高频命中：进程内至多 WARN 一次
        assertThat(reporter.reportExemptionExpired(entry, violation("WH001"), "fp")).isFalse();
        assertThat(reporter.reportExemptionExpired(entry, violation("WH001"), "fp")).isFalse();
        assertThat(exemptionAppender.list).hasSize(1);

        // 续期后再次过期（reviewBy 变化）= 新事件，允许再告警一次
        ExemptionEntry renewed = exemption("EX-1", LocalDate.of(2027, 1, 1));
        assertThat(reporter.reportExemptionExpired(renewed, violation("WH001"), "fp")).isTrue();
        assertThat(exemptionAppender.list).hasSize(2);
    }

    @Test
    void expiredDedupIsPerEntryIdNotGlobal() {
        assertThat(reporter.reportExemptionExpired(
                exemption("EX-1", LocalDate.of(2026, 11, 12)), violation("WH001"), "fp")).isTrue();
        assertThat(reporter.reportExemptionExpired(
                exemption("EX-2", LocalDate.of(2026, 11, 12)), violation("WH001"), "fp")).isTrue();
        assertThat(exemptionAppender.list).hasSize(2);
    }

    @Test
    void expiredWarnNotRegisteredWhenWarnDisabled() {
        // MN-01（走查 R1 架构 minor）：WARN 关闭时不登记去重，后续启用仍能补发首次过期告警
        Logger exemptionLogger = (Logger) LoggerFactory.getLogger("whale.audit.exemption");
        Level original = exemptionLogger.getLevel();
        try {
            exemptionLogger.setLevel(Level.OFF);
            ExemptionEntry entry = exemption("EX-1", LocalDate.of(2026, 11, 12));
            assertThat(reporter.reportExemptionExpired(entry, violation("WH001"), "fp")).isFalse();
            assertThat(exemptionAppender.list).isEmpty();

            exemptionLogger.setLevel(Level.WARN);
            assertThat(reporter.reportExemptionExpired(entry, violation("WH001"), "fp"))
                    .as("WARN 关闭期间未登记去重，启用后应补发首次告警").isTrue();
            assertThat(exemptionAppender.list).hasSize(1);
        } finally {
            exemptionLogger.setLevel(original);
        }
    }

    @Test
    void expiredWarnedSetIsBounded() {
        // FC-M05 / MN-02（走查 R1）：去重集有界，台账频繁续期/增删不致长生命周期无界增长
        int cap = ViolationReporter.MAX_EXPIRED_WARNED;
        for (int i = 0; i < cap + 100; i++) {
            reporter.reportExemptionExpired(
                    exemption("EX-" + i, LocalDate.of(2026, 11, 12)), violation("WH001"), "fp");
        }
        assertThat(reporter.expiredWarnedCount())
                .as("过期去重集必须有界（<= 上限）").isLessThanOrEqualTo(cap);
    }
}
