package io.github.boyingliu01.whaleaudit.filter;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.alibaba.druid.DbType;
import io.github.boyingliu01.whaleaudit.api.Violation;
import io.github.boyingliu01.whaleaudit.api.ViolationLevel;
import io.github.boyingliu01.whaleaudit.config.ExemptionAppNameGuard;
import io.github.boyingliu01.whaleaudit.config.RuleConfigLoader;
import io.github.boyingliu01.whaleaudit.metrics.AuditMetrics;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link ViolationDisposer} 例外匹配处置单测/集成（REQ-004 / AC-004-01..08）。
 *
 * <p>覆盖：命中→不阻断 + 不计 incViolation + ExemptionHits + WAIVED 留痕；effective==OFF→不评估例外；
 * 指纹 null→不匹配维持阻断；reviewBy 过期→失效回阻断 + WARN + ExemptionExpired（当日 inclusive 仍命中，
 * 固定 Clock 锁边界）；过期 WARN 按 entry 去重而指标逐次累加；整批跨 UTC 零点用同一个「今天」；
 * appName 缺失/不匹配→不豁免；WAIVED 可被 e2e 取证正则提取且不回归 violation 流。</p>
 *
 * <p>台账经 {@link RuleConfigLoader} + {@code @TempDir} 真实 YAML 文件载入（LoadedConfig 构造器私有，
 * 不能直接 new）；appName / env=dev / shadow=false 经 jdbcParams 注入，使阻断在 DEV 真实生效，
 * 过期/失配分支的「回阻断」可观测。时钟用固定 {@link Clock} 注入 9 参构造器锁定到期边界。</p>
 */
class ViolationDisposerExemptionTest {

    private static final String FP = "SELECT * FROM T WHERE ID = ?";
    private static final SqlContext CTX = new SqlContext(FP, "sha256:test");
    private static final String APP = "nightly-job";
    private static final LocalDate TODAY = LocalDate.of(2026, 11, 13);
    private static final String GUARD_LOGGER =
            "io.github.boyingliu01.whaleaudit.config.ExemptionAppNameGuard";

    @TempDir
    Path tmpDir;

    private ListAppender<ILoggingEvent> waivedAppender;
    private ListAppender<ILoggingEvent> violationAppender;
    private ListAppender<ILoggingEvent> exemptionAppender;

    @BeforeEach
    void attachAppenders() {
        waivedAppender = attach("whale.audit.waived");
        violationAppender = attach("whale.audit.violation");
        exemptionAppender = attach("whale.audit.exemption");
    }

    @AfterEach
    void detachAppenders() {
        detach("whale.audit.waived", waivedAppender);
        detach("whale.audit.violation", violationAppender);
        detach("whale.audit.exemption", exemptionAppender);
    }

    // ---------- AC-004-01：命中→放行 + 不计违规 + ExemptionHits + WAIVED ----------

    @Test
    @DisplayName("命中例外：不阻断、不计 incViolation、ExemptionHits+1、WAIVED 含全字段，violation 流不回归")
    void hitWaivesWithoutBlockOrViolationCountAndLogsWaived() throws IOException {
        File ledger = ledger("hit.yaml", entry("EX-1", "WH001", FP, "2099-12-31"));
        RuleConfigLoader.LoadedConfig loaded = loadedWithLedger(ledger, APP);
        AuditMetrics metrics = new AuditMetrics("test-ds");
        ViolationDisposer disposer = disposer(new ViolationReporter(), metrics, TODAY);

        SQLException block = disposer.dispose(
                Collections.singletonList(errorViolation("WH001")),
                loaded, loaded.getAuditConfig(), CTX);

        assertThat(block == null).as("命中例外 → 放行不阻断").isTrue();
        assertThat(metrics.getViolationCounts()).as("命中例外不计正常违规指标").isEmpty();
        assertThat(metrics.getExemptionHits()).containsEntry("WH001", 1L);
        assertThat(waivedAppender.list).hasSize(1);
        ILoggingEvent ev = waivedAppender.list.get(0);
        // AC-004-08：WAIVED 日志级别 INFO（豁免是经审批预期正常路径，不触发应用侧 WARN 告警）
        assertThat(ev.getLevel()).as("WAIVED 用 INFO 级，不触发应用侧 WARN 告警").isEqualTo(Level.INFO);
        assertThat(ev.getFormattedMessage())
                .contains("exemptionId=EX-1")
                .contains("reason=\"夜间 job 合法全表扫描\"")
                .contains("ruleId=WH001")
                .contains("dbType=mysql")
                .contains("fingerprint=\"" + FP + "\"");
        assertThat(violationAppender.list).as("取证不回归：豁免不进 violation 流").isEmpty();
    }

    // ---------- AC-004-02：effective==OFF→不评估例外 ----------

    @Test
    @DisplayName("规则有效级别 OFF：不评估例外，ExemptionHits 不增长，不产 WAIVED")
    void offLevelDoesNotEvaluateExemption() throws IOException {
        File ledger = ledger("off.yaml", entry("EX-1", "WH001", FP, "2099-12-31"));
        RuleConfigLoader.LoadedConfig loaded = loadedWithLedger(ledger, APP);
        AuditMetrics metrics = new AuditMetrics("test-ds");
        ViolationDisposer disposer = disposer(new ViolationReporter(), metrics, TODAY);

        SQLException block = disposer.dispose(
                Collections.singletonList(offViolation("WH001")),
                loaded, loaded.getAuditConfig(), CTX);

        assertThat(block == null).isTrue();
        assertThat(metrics.getExemptionHits()).as("OFF 不评估例外").isEmpty();
        assertThat(waivedAppender.list).as("OFF 不产 WAIVED").isEmpty();
    }

    // ---------- AC-004-03：指纹 null→不匹配维持阻断 ----------

    @Test
    @DisplayName("指纹不可得（parameterize 失败）：不匹配，维持阻断（REQ-EX-03 fail-closed）")
    void nullFingerprintNeverWaivesAndStillBlocks() throws IOException {
        File ledger = ledger("nullfp.yaml", entry("EX-1", "WH001", FP, "2099-12-31"));
        RuleConfigLoader.LoadedConfig loaded = loadedWithLedger(ledger, APP);
        AuditMetrics metrics = new AuditMetrics("test-ds");
        ViolationDisposer disposer = disposer(new ViolationReporter(), metrics, TODAY);
        SqlContext nullFpCtx = new SqlContext(null, "sha256:test");

        SQLException block = disposer.dispose(
                Collections.singletonList(errorViolation("WH001")),
                loaded, loaded.getAuditConfig(), nullFpCtx);

        assertThat(block != null).as("指纹不可得 → 不匹配维持阻断").isTrue();
        assertThat(metrics.getExemptionHits()).isEmpty();
        assertThat(waivedAppender.list).isEmpty();
    }

    // ---------- AC-004-04：reviewBy 过期→失效回阻断 + WARN + 指标；当日 inclusive 仍命中 ----------

    @Test
    @DisplayName("reviewBy 次日过期：失效回阻断 + 过期 WARN + ExemptionExpired，违规重新走 violation 流")
    void expiredReviewByFallsBackToBlockWithWarnAndMetric() throws IOException {
        File ledger = ledger("expired.yaml", entry("EX-1", "WH001", FP, "2026-11-12"));
        RuleConfigLoader.LoadedConfig loaded = loadedWithLedger(ledger, APP);
        AuditMetrics metrics = new AuditMetrics("test-ds");
        ViolationDisposer disposer = disposer(new ViolationReporter(), metrics, TODAY);

        SQLException block = disposer.dispose(
                Collections.singletonList(errorViolation("WH001")),
                loaded, loaded.getAuditConfig(), CTX);

        assertThat(block != null).as("过期 → 失效回阻断").isTrue();
        assertThat(metrics.getExemptionExpired()).containsEntry("WH001", 1L);
        assertThat(metrics.getExemptionHits()).isEmpty();
        assertThat(exemptionAppender.list).hasSize(1);
        assertThat(exemptionAppender.list.get(0).getLevel()).isEqualTo(Level.WARN);
        assertThat(exemptionAppender.list.get(0).getFormattedMessage()).contains("action=失效回阻断");
        assertThat(violationAppender.list).as("过期违规重新计入并上报").hasSize(1);
    }

    @Test
    @DisplayName("reviewBy 当日 inclusive：仍有效命中（固定 Clock 锁边界）")
    void reviewByOnTheDayStillWaives() throws IOException {
        File ledger = ledger("today.yaml", entry("EX-1", "WH001", FP, "2026-11-13"));
        RuleConfigLoader.LoadedConfig loaded = loadedWithLedger(ledger, APP);
        AuditMetrics metrics = new AuditMetrics("test-ds");
        ViolationDisposer disposer = disposer(new ViolationReporter(), metrics, TODAY);

        SQLException block = disposer.dispose(
                Collections.singletonList(errorViolation("WH001")),
                loaded, loaded.getAuditConfig(), CTX);

        assertThat(block == null).as("当日 inclusive 仍有效").isTrue();
        assertThat(metrics.getExemptionHits()).containsEntry("WH001", 1L);
        assertThat(metrics.getExemptionExpired()).isEmpty();
    }

    // ---------- AC-004-05：过期 WARN 按 entry 去重，指标逐次累加 ----------

    @Test
    @DisplayName("同一过期 entry 高频命中：WARN 去重只 1 条，ExemptionExpired 逐次累加")
    void expiredWarnDedupedButMetricAccumulatesPerMatch() throws IOException {
        File ledger = ledger("dedup.yaml", entry("EX-1", "WH001", FP, "2026-11-12"));
        RuleConfigLoader.LoadedConfig loaded = loadedWithLedger(ledger, APP);
        AuditMetrics metrics = new AuditMetrics("test-ds");
        ViolationReporter reporter = new ViolationReporter();

        for (int i = 0; i < 3; i++) {
            // disposer 每条 SQL 新建，reporter 长生命周期共享（去重状态落在 reporter）
            ViolationDisposer disposer = disposer(reporter, metrics, TODAY);
            SQLException block = disposer.dispose(
                    Collections.singletonList(errorViolation("WH001")),
                    loaded, loaded.getAuditConfig(), CTX);
            assertThat(block != null).isTrue();
        }

        assertThat(exemptionAppender.list).as("过期 WARN 按 entry 去重，只 1 条").hasSize(1);
        assertThat(metrics.getExemptionExpired())
                .as("指标逐次累加，不受 WARN 去重影响").containsEntry("WH001", 3L);
    }

    // ---------- AC-004-07：整批跨 UTC 零点用同一个「今天」 ----------

    @Test
    @DisplayName("批处理当日边界：整批用同一个今天，两条 reviewBy=当日 的例外都命中")
    void batchUsesSingleTodayAcrossViolations() throws IOException {
        String content = entry("EX-1", "WH001", FP, "2026-11-13")
                + entry("EX-2", "WH003", FP, "2026-11-13");
        File ledger = ledger("batch.yaml", content);
        RuleConfigLoader.LoadedConfig loaded = loadedWithLedger(ledger, APP);
        AuditMetrics metrics = new AuditMetrics("test-ds");
        ViolationDisposer disposer = disposer(new ViolationReporter(), metrics, TODAY);

        List<Violation> batch = Arrays.asList(errorViolation("WH001"), errorViolation("WH003"));
        SQLException block = disposer.dispose(batch, loaded, loaded.getAuditConfig(), CTX);

        assertThat(block == null).as("整批同一个今天，两条当日有效 → 都放行").isTrue();
        assertThat(metrics.getExemptionHits()).containsEntry("WH001", 1L).containsEntry("WH003", 1L);
        assertThat(waivedAppender.list).hasSize(2);
    }

    @Test
    @DisplayName("批处理跨零点后：整批一致过期，都失效回阻断（不会一批里前后不一致）")
    void batchAfterMidnightAllExpireConsistently() throws IOException {
        String content = entry("EX-1", "WH001", FP, "2026-11-12")
                + entry("EX-2", "WH003", FP, "2026-11-12");
        File ledger = ledger("batch-expired.yaml", content);
        RuleConfigLoader.LoadedConfig loaded = loadedWithLedger(ledger, APP);
        AuditMetrics metrics = new AuditMetrics("test-ds");
        ViolationDisposer disposer = disposer(new ViolationReporter(), metrics, TODAY);

        SQLException block = disposer.dispose(
                Arrays.asList(errorViolation("WH001"), errorViolation("WH003")),
                loaded, loaded.getAuditConfig(), CTX);

        assertThat(block != null).as("跨零点后整批一致过期 → 失效回阻断").isTrue();
        assertThat(metrics.getExemptionExpired()).containsEntry("WH001", 1L).containsEntry("WH003", 1L);
        assertThat(metrics.getExemptionHits()).isEmpty();
    }

    // ---------- appName 缺失 / 不匹配→不豁免（fail-closed） ----------

    @Test
    @DisplayName("未配置 appName：所有例外不生效，维持阻断（AC-003-01 fail-closed）")
    void missingAppNameDoesNotWaive() throws IOException {
        File ledger = ledger("noapp.yaml", entry("EX-1", "WH001", FP, "2099-12-31"));
        RuleConfigLoader.LoadedConfig loaded = loadedWithLedger(ledger, null);
        AuditMetrics metrics = new AuditMetrics("test-ds");
        ViolationDisposer disposer = disposer(new ViolationReporter(), metrics, TODAY);

        SQLException block = disposer.dispose(
                Collections.singletonList(errorViolation("WH001")),
                loaded, loaded.getAuditConfig(), CTX);

        assertThat(block != null).as("未注册 appName → 所有例外不生效").isTrue();
        assertThat(metrics.getExemptionHits()).isEmpty();
    }

    @Test
    @DisplayName("appName 不匹配台账：不豁免，维持阻断")
    void mismatchedAppNameDoesNotWaive() throws IOException {
        File ledger = ledger("mismatch.yaml", entry("EX-1", "WH001", FP, "2099-12-31"));
        RuleConfigLoader.LoadedConfig loaded = loadedWithLedger(ledger, "other-app");
        AuditMetrics metrics = new AuditMetrics("test-ds");
        ViolationDisposer disposer = disposer(new ViolationReporter(), metrics, TODAY);

        SQLException block = disposer.dispose(
                Collections.singletonList(errorViolation("WH001")),
                loaded, loaded.getAuditConfig(), CTX);

        assertThat(block != null).as("appName 不匹配 → 不豁免").isTrue();
        assertThat(metrics.getExemptionHits()).isEmpty();
    }

    @Test
    @DisplayName("未配置 appName：tryWaive 经守卫触发一次性 WARN（3 次处置只 1 条）+ 维持阻断（AC-003-01/03 接线）")
    void missingAppNameTriggersGuardWarnOnceAndStillBlocks() throws IOException {
        File ledger = ledger("guard-warn.yaml", entry("EX-1", "WH001", FP, "2099-12-31"));
        RuleConfigLoader.LoadedConfig loaded = loadedWithLedger(ledger, null);
        AuditMetrics metrics = new AuditMetrics("test-ds");
        // 独立守卫实例：闩锁不被共享单例跨用例污染，可确定性断言「恰一次」（与 Clock 注入同模式）
        ExemptionAppNameGuard guard = new ExemptionAppNameGuard();
        ListAppender<ILoggingEvent> guardAppender = attach(GUARD_LOGGER);
        try {
            ViolationReporter reporter = new ViolationReporter();
            for (int i = 0; i < 3; i++) {
                // disposer 每条 SQL 新建，共享同一守卫（闩锁落在守卫，跨 disposer 去重）
                ViolationDisposer disposer = disposer(reporter, metrics, TODAY, guard);
                SQLException block = disposer.dispose(
                        Collections.singletonList(errorViolation("WH001")),
                        loaded, loaded.getAuditConfig(), CTX);
                assertThat(block != null).as("appName 缺失 → 所有例外不生效维持阻断").isTrue();
            }
            assertThat(guard.isMissingAppNameWarned()).as("tryWaive 确实 consult 守卫（接线成立）").isTrue();
            assertThat(warnCount(guardAppender)).as("一次性 WARN：3 次缺失只 1 条").isEqualTo(1);
            assertThat(metrics.getExemptionHits()).as("缺失分支不产生命中指标").isEmpty();
        } finally {
            detach(GUARD_LOGGER, guardAppender);
        }
    }

    // ---------- AC-004-06：WAIVED 可被 e2e 取证正则提取 ----------

    @Test
    @DisplayName("WAIVED 日志的 ruleId 可被 e2e 取证正则 ruleId=(WH\\d{3}) 原样提取")
    void waivedRuleIdExtractableByE2eRegex() throws IOException {
        File ledger = ledger("regex.yaml", entry("EX-1", "WH001", FP, "2099-12-31"));
        RuleConfigLoader.LoadedConfig loaded = loadedWithLedger(ledger, APP);
        ViolationDisposer disposer = disposer(new ViolationReporter(), new AuditMetrics("test-ds"), TODAY);

        disposer.dispose(Collections.singletonList(errorViolation("WH001")),
                loaded, loaded.getAuditConfig(), CTX);

        assertThat(waivedAppender.list).hasSize(1);
        String msg = waivedAppender.list.get(0).getFormattedMessage();
        Matcher m = Pattern.compile("ruleId=(WH\\d{3})").matcher(msg);
        assertThat(m.find()).isTrue();
        assertThat(m.group(1)).isEqualTo("WH001");
    }

    // ---------- 夹具 ----------

    private ViolationDisposer disposer(ViolationReporter reporter, AuditMetrics metrics, LocalDate today) {
        return disposer(reporter, metrics, today, new ExemptionAppNameGuard());
    }

    private ViolationDisposer disposer(ViolationReporter reporter, AuditMetrics metrics, LocalDate today,
                                       ExemptionAppNameGuard guard) {
        Clock clock = Clock.fixed(today.atStartOfDay(ZoneOffset.UTC).toInstant(), ZoneOffset.UTC);
        return new ViolationDisposer(DisposalContext.builder(reporter)
                .metrics(metrics).clock(clock).appNameGuard(guard).build());
    }

    private static long warnCount(ListAppender<ILoggingEvent> appender) {
        return appender.list.stream().filter(e -> e.getLevel() == Level.WARN).count();
    }

    /** 真实 loader 载入：env=dev + shadow=false（阻断真实生效）+ appName + 台账路径。 */
    private RuleConfigLoader.LoadedConfig loadedWithLedger(File ledger, String appName) {
        Properties props = new Properties();
        props.setProperty("whale.audit.enabled", "true");
        props.setProperty("whale.audit.env", "dev");
        props.setProperty("whale.audit.shadow", "false");
        props.setProperty("whale.audit.dbtype", "mysql");
        if (appName != null) {
            props.setProperty(RuleConfigLoader.KEY_APP_NAME, appName);
        }
        if (ledger != null) {
            props.setProperty(RuleConfigLoader.KEY_EXEMPTIONS_PATH, ledger.getAbsolutePath());
        }
        return new RuleConfigLoader(props).load();
    }

    private File ledger(String name, String content) throws IOException {
        File f = tmpDir.resolve(name).toFile();
        try (OutputStream out = new FileOutputStream(f)) {
            out.write(content.getBytes(StandardCharsets.UTF_8));
        }
        return f;
    }

    /** 单条台账 YAML 块（8 字段固定键序，reviewBy 可选；appName 恒为 APP）。 */
    private static String entry(String id, String rule, String fingerprint, String reviewBy) {
        return "- id: \"" + id + "\"\n"
                + "  appName: \"" + APP + "\"\n"
                + "  dbType: \"mysql\"\n"
                + "  rule: \"" + rule + "\"\n"
                + "  fingerprint: \"" + fingerprint + "\"\n"
                + "  reason: \"夜间 job 合法全表扫描\"\n"
                + "  owner: \"dba\"\n"
                + (reviewBy == null ? "" : "  reviewBy: \"" + reviewBy + "\"\n");
    }

    private static Violation errorViolation(String ruleId) {
        return Violation.builder()
                .ruleId(ruleId)
                .level(ViolationLevel.ERROR)
                .sqlFingerprint(FP)
                .dbType(DbType.mysql)
                .tables(Collections.singletonList("t"))
                .violationDesc("测试用违规")
                .build();
    }

    private static Violation offViolation(String ruleId) {
        return Violation.builder()
                .ruleId(ruleId)
                .level(ViolationLevel.OFF)
                .sqlFingerprint(FP)
                .dbType(DbType.mysql)
                .tables(Collections.singletonList("t"))
                .violationDesc("测试用违规")
                .build();
    }

    private ListAppender<ILoggingEvent> attach(String loggerName) {
        Logger logger = (Logger) LoggerFactory.getLogger(loggerName);
        ListAppender<ILoggingEvent> appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        return appender;
    }

    private void detach(String loggerName, ListAppender<ILoggingEvent> appender) {
        if (appender != null) {
            ((Logger) LoggerFactory.getLogger(loggerName)).detachAppender(appender);
        }
    }
}
