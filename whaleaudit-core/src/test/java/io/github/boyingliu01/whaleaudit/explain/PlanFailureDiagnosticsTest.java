package io.github.boyingliu01.whaleaudit.explain;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * {@link PlanFailureDiagnostics} 的日志脱敏与「一次性告警」语义。
 *
 * <h3>这个类守的是什么</h3>
 * <ul>
 *   <li><b>日志脱敏</b>：SQL 异常消息里可能带换行（驱动常拼多行消息）。若原样进日志，
 *       一条日志会被拆成多行，既破坏日志解析，也给日志注入留了口子。
 *       {@code sanitizeForLog} 必须把 CR/LF 换成空格。</li>
 *   <li><b>一次性告警</b>：非 MySQL 方言、权限不足这类「环境级」问题，每条 SQL 都告警
 *       会淹没日志。{@code warnUnsupportedDialectOnce} 只在首次返回 true。</li>
 *   <li><b>fail-open 安全网</b>：{@code logUnexpected} 接收任意 Throwable 但绝不外抛 ——
 *       它的存在价值是让采样线程活着。</li>
 * </ul>
 */
@DisplayName("PlanFailureDiagnostics：日志脱敏 + 一次性告警 + fail-open")
class PlanFailureDiagnosticsTest { // NOPMD UseUtilityClass JUnit 测试类须可实例化且非 final

    @Test
    @DisplayName("sanitizeForLog 把 CR/LF 换成空格（防日志注入与多行拆解）")
    void sanitizeReplacesLineBreaks() {
        assertThat(PlanFailureDiagnostics.sanitizeForLog("a\nb")).isEqualTo("a b");
        assertThat(PlanFailureDiagnostics.sanitizeForLog("a\r\nb")).isEqualTo("a  b");
        assertThat(PlanFailureDiagnostics.sanitizeForLog("a\rb")).isEqualTo("a b");
        assertThat(PlanFailureDiagnostics.sanitizeForLog("line1\nline2\rline3"))
                .as("多行消息必须被压成单行")
                .doesNotContain("\n")
                .doesNotContain("\r");
    }

    @Test
    @DisplayName("sanitizeForLog 对 null 返回字面量 \"null\"，对正常文本原样返回")
    void sanitizeHandlesNullAndPlainText() {
        assertThat(PlanFailureDiagnostics.sanitizeForLog(null))
                .as("null 应渲染为字面量，避免日志出现 \"null\" 歧义或 NPE")
                .isEqualTo("null");
        assertThat(PlanFailureDiagnostics.sanitizeForLog("plain message"))
                .isEqualTo("plain message");
        assertThat(PlanFailureDiagnostics.sanitizeForLog("")).isEmpty();
    }

    @Test
    @DisplayName("非 MySQL 方言只告警一次（后续调用返回 false，不再刷日志）")
    void unsupportedDialectWarnsOnlyOnce() {
        PlanFailureDiagnostics diag = new PlanFailureDiagnostics();

        assertThat(diag.isUnsupportedDialectWarned()).as("初始未告警").isFalse();
        assertThat(diag.warnUnsupportedDialectOnce("oracle"))
                .as("首次应告警并返回 true")
                .isTrue();
        assertThat(diag.isUnsupportedDialectWarned()).as("已标记为告警过").isTrue();
        assertThat(diag.warnUnsupportedDialectOnce("oracle"))
                .as("同一方言第二次不得重复告警")
                .isFalse();
        assertThat(diag.warnUnsupportedDialectOnce("postgresql"))
                .as("换方言也不重复告警（进程内只告警一次，避免日志淹没）")
                .isFalse();
    }

    @Test
    @DisplayName("logSqlFailure / logBorrowFailure / logUnexpected 都不抛异常")
    void logMethodsNeverThrow() {
        PlanFailureDiagnostics diag = new PlanFailureDiagnostics();
        SQLException withNewline = new SQLException("Syntax error\nnear 'SELECT'");
        SQLException nullMessage = new SQLException((String) null);
        EffectiveDialect mysql = EffectiveDialect.of(EffectiveDialect.MYSQL);
        EffectiveDialect postgres = EffectiveDialect.of(EffectiveDialect.POSTGRESQL);

        assertThatCode(() -> diag.logSqlFailure(withNewline, mysql)).doesNotThrowAnyException();
        assertThatCode(() -> diag.logSqlFailure(nullMessage, mysql)).doesNotThrowAnyException();
        assertThatCode(() -> diag.logSqlFailure(withNewline, postgres)).doesNotThrowAnyException();
        assertThatCode(() -> diag.logSqlFailure(nullMessage, postgres)).doesNotThrowAnyException();
        assertThatCode(() -> diag.logBorrowFailure(withNewline)).doesNotThrowAnyException();
        assertThatCode(() -> diag.logBorrowFailure(nullMessage)).doesNotThrowAnyException();
        assertThatCode(() -> diag.logUnexpected(new IllegalStateException("boom")))
                .doesNotThrowAnyException();
        assertThatCode(() -> diag.logUnexpected(new RuntimeException()))
                .as("无消息的异常也不得抛")
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("权限告警状态可查询且初始为 false")
    void permissionWarnedStateIsQueryable() {
        PlanFailureDiagnostics diag = new PlanFailureDiagnostics();

        assertThat(diag.isPermissionWarned())
                .as("初始不应处于已告警状态")
                .isFalse();
    }

    @Test
    @DisplayName("查询超时设置失败只告警一次（护栏静默失效必须可见，但不刷屏）")
    void queryTimeoutUnsupportedWarnsOnlyOnce() {
        PlanFailureDiagnostics diag = new PlanFailureDiagnostics();
        SQLException notSupported = new SQLException("setQueryTimeout is not supported");

        assertThat(diag.isQueryTimeoutWarned()).as("初始未告警").isFalse();
        assertThat(diag.warnQueryTimeoutUnsupportedOnce(30, notSupported))
                .as("首次应告警并返回 true")
                .isTrue();
        assertThat(diag.isQueryTimeoutWarned()).as("已标记为告警过").isTrue();
        assertThat(diag.warnQueryTimeoutUnsupportedOnce(30, notSupported))
                .as("第二次不得重复告警")
                .isFalse();
    }

    @Test
    @DisplayName("查询超时告警在异常消息为 null 时也不抛")
    void queryTimeoutWarningSurvivesNullMessage() {
        PlanFailureDiagnostics diag = new PlanFailureDiagnostics();

        assertThatCode(() -> diag.warnQueryTimeoutUnsupportedOnce(30, new SQLException((String) null)))
                .doesNotThrowAnyException();
    }
}
