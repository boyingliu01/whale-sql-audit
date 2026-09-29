package com.hj.whaleaudit.filter;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.hj.whaleaudit.api.Violation;
import com.hj.whaleaudit.api.ViolationLevel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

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

    @BeforeEach
    void setUp() {
        reporter = new ViolationReporter(clock::get);
        violationAppender = attach("whale.audit.violation");
        parseAppender = attach("whale.audit.parse");
    }

    @AfterEach
    void tearDown() {
        detach("whale.audit.violation", violationAppender);
        detach("whale.audit.parse", parseAppender);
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
        return Violation.builder()
                .ruleId(ruleId)
                .level(ViolationLevel.WARN)
                .sqlFingerprint("SELECT * FROM t WHERE id = ?")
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

    @Test
    void subsequentSameTemplateSuppressedWithinWindow() {
        assertThat(reporter.report(violation("WH002"))).isTrue();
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
        assertThat(violationAppender.list.get(1).getFormattedMessage()).contains("2");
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
}
