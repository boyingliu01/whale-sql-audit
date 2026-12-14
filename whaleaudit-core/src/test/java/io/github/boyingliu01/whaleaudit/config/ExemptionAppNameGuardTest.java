package io.github.boyingliu01.whaleaudit.config;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ExemptionAppNameGuard 单测（REQ-003 / AC-003-01 / AC-003-03）。
 *
 * <p>覆盖：appName 已配置→例外可生效且不告警；null/空白→不生效 + 一次性 WARN；
 * per-JVM 闩锁去重（多次缺失只打一次）；配置后再移除不重新告警；shared() 单例同一性。
 * 每个用例 new 独立实例，避免共享单例闩锁跨用例污染。</p>
 */
class ExemptionAppNameGuardTest {

    private static final String LOGGER = "io.github.boyingliu01.whaleaudit.config.ExemptionAppNameGuard";

    private ListAppender<ILoggingEvent> appender;
    private ExemptionAppNameGuard guard;

    @BeforeEach
    void setUp() {
        guard = new ExemptionAppNameGuard();
        appender = new ListAppender<ILoggingEvent>();
        appender.start();
        ((Logger) LoggerFactory.getLogger(LOGGER)).addAppender(appender);
    }

    @AfterEach
    void tearDown() {
        ((Logger) LoggerFactory.getLogger(LOGGER)).detachAppender(appender);
    }

    private long warnCount() {
        return appender.list.stream().filter(e -> e.getLevel() == Level.WARN).count();
    }

    @Test
    void configuredAppNameEnablesExemptionsWithoutWarn() {
        assertThat(guard.exemptionsEnabled("nightly-job")).isTrue();
        assertThat(warnCount()).isZero();
        assertThat(guard.isMissingAppNameWarned()).isFalse();
    }

    @Test
    void nullAppNameDisablesExemptionsAndWarnsOnce() {
        assertThat(guard.exemptionsEnabled(null)).isFalse();
        assertThat(guard.exemptionsEnabled(null)).isFalse();
        assertThat(guard.exemptionsEnabled(null)).isFalse();
        assertThat(warnCount()).isEqualTo(1);
        assertThat(guard.isMissingAppNameWarned()).isTrue();
    }

    @Test
    void blankAppNameTreatedAsMissing() {
        assertThat(guard.exemptionsEnabled("   ")).isFalse();
        assertThat(guard.exemptionsEnabled("")).isFalse();
        assertThat(warnCount()).isEqualTo(1);
    }

    @Test
    void warnLatchNeverResetsEvenIfAppNameConfiguredThenRemoved() {
        assertThat(guard.exemptionsEnabled(null)).isFalse();          // 首次缺失 → WARN
        assertThat(guard.exemptionsEnabled("nightly-job")).isTrue();  // 配置后 → 生效
        assertThat(guard.exemptionsEnabled(null)).isFalse();          // 再移除 → 不重新告警
        assertThat(warnCount()).isEqualTo(1);
    }

    @Test
    void warnMissingAppNameOnceReturnsTrueOnlyFirstCall() {
        assertThat(guard.warnMissingAppNameOnce()).isTrue();
        assertThat(guard.warnMissingAppNameOnce()).isFalse();
        assertThat(warnCount()).isEqualTo(1);
    }

    @Test
    void sharedReturnsSamePerJvmInstance() {
        assertThat(ExemptionAppNameGuard.shared()).isSameAs(ExemptionAppNameGuard.shared());
    }

    @Test
    void warnMessageMentionsAppNameKeyAndFailClosed() {
        guard.exemptionsEnabled(null);
        assertThat(appender.list).anyMatch(e -> e.getLevel() == Level.WARN
                && e.getFormattedMessage().contains("whale.audit.appName")
                && e.getFormattedMessage().contains("fail-closed"));
    }
}
