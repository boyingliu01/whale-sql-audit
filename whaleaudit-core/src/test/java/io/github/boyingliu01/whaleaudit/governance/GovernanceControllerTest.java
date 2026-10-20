package io.github.boyingliu01.whaleaudit.governance;

import io.github.boyingliu01.whaleaudit.api.RuleConfig;
import io.github.boyingliu01.whaleaudit.api.ViolationLevel;
import io.github.boyingliu01.whaleaudit.config.AuditConfig;
import io.github.boyingliu01.whaleaudit.config.RuleConfigLoader;
import io.github.boyingliu01.whaleaudit.metrics.AuditMetrics;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;

/**
 * GovernanceController 单元测试（specification REQ-G3~G7，
 * AC-102, AC-301, AC-401, AC-501, AC-601, AC-701）：
 * 有效级别解析矩阵、运行期 override、rollup 归并、基线快照+增量、
 * 重启自动重拍、状态文件持久化（{ds} 模板/原子写/损坏降级）、JMX 注册注销。
 */
class GovernanceControllerTest {

    private static final String SYS_PROP_STATE = "whale.audit.governance.state.path";

    @TempDir
    Path tmpDir;

    @BeforeEach
    void clearStateSysProp() {
        System.clearProperty(SYS_PROP_STATE);
    }

    @AfterEach
    void cleanAfter() {
        System.clearProperty(SYS_PROP_STATE);
    }

    // ---------- 工厂 ----------

    private static Properties baselineProps() {
        Properties p = new Properties();
        p.setProperty("whale.audit.governance.mode", "baseline");
        return p;
    }

    private static Properties offProps() {
        return new Properties();
    }

    private static RuleConfigLoader loaderOf(Properties p) {
        RuleConfigLoader loader = new RuleConfigLoader(p);
        loader.load();
        return loader;
    }

    private static GovernanceController controller(AuditMetrics metrics, RuleConfigLoader loader) {
        return new GovernanceController("ds-test", metrics, loader);
    }

    // ---------- resolveEffectiveLevel 矩阵（AC-301） ----------

    @Test
    void modeOffKeepsConfiguredLevel() {
        RuleConfigLoader loader = loaderOf(offProps());
        GovernanceController gc = controller(new AuditMetrics("d1"), loader);
        AuditConfig ac = loader.current().getAuditConfig();
        RuleConfig wh001 = loader.current().getRuleConfig("WH001"); // level=ERROR, governance=ENFORCED(off 默认)

        assertThat(gc.resolveEffectiveLevel(wh001, ac)).isEqualTo(ViolationLevel.ERROR);
    }

    /**
     * mode=off 时运行期 override 被拒绝（AC-102 / G-01）。
     *
     * <p>修复前是"写进去但被 off 屏蔽"——写入侧照单全收，overrides 无限累积且永不生效
     * （只有显式 auto 才能清，运维通常不知道）。修复后改为写入时直接拒绝，
     * 让调用方立刻知道"当前治理被 off 屏蔽"，而不是误以为设置生效。</p>
     */
    @Test
    @SuppressFBWarnings(value = "SIC_INNER_SHOULD_BE_STATIC_ANON", justification = "匿名类捕获外部实例状态，改静态会破坏封装")
    void modeOffRejectsOverrideWrite() {
        RuleConfigLoader loader = loaderOf(offProps());
        GovernanceController gc = controller(new AuditMetrics("d1"), loader);
        AuditConfig ac = loader.current().getAuditConfig();
        RuleConfig wh001 = loader.current().getRuleConfig("WH001");

        assertThatThrownBy(new org.assertj.core.api.ThrowableAssert.ThrowingCallable() {
            @Override
            public void call() {
                gc.setRuleGovernance("WH001", "baseline");
            }
        }).isInstanceOf(IllegalStateException.class).hasMessageContaining("governance.mode=off");
        // 拒绝后配置级别仍不变
        assertThat(gc.resolveEffectiveLevel(wh001, ac)).isEqualTo(ViolationLevel.ERROR);
        // 且确实没有污染 overrides
        assertThat(gc.getRuleGovernance("WH001")).isEqualTo("enforced");
    }

    /** off 模式下 auto（清除动作）必须始终可用，否则历史 override 无法清理 */
    @Test
    void modeOffStillAllowsAutoToClearOverride() {
        RuleConfigLoader loader = loaderOf(offProps());
        GovernanceController gc = controller(new AuditMetrics("d1"), loader);

        // 不抛异常即为通过
        gc.setRuleGovernance("WH001", "auto");
        assertThat(gc.getRuleGovernance("WH001")).isEqualTo("enforced");
    }

    @Test
    void baselineCapsErrorToWarn() {
        RuleConfigLoader loader = loaderOf(baselineProps());
        GovernanceController gc = controller(new AuditMetrics("d1"), loader);
        AuditConfig ac = loader.current().getAuditConfig();
        RuleConfig wh001 = loader.current().getRuleConfig("WH001"); // ERROR, 默认推导 BASELINE

        assertThat(gc.resolveEffectiveLevel(wh001, ac)).isEqualTo(ViolationLevel.WARN);
    }

    @Test
    void baselineLeavesWarnAndOffUnchanged() {
        RuleConfigLoader loader = loaderOf(baselineProps());
        GovernanceController gc = controller(new AuditMetrics("d1"), loader);
        AuditConfig ac = loader.current().getAuditConfig();
        RuleConfig wh002 = loader.current().getRuleConfig("WH002"); // WARN
        RuleConfig wh008 = loader.current().getRuleConfig("WH008"); // OFF

        assertThat(gc.resolveEffectiveLevel(wh002, ac)).isEqualTo(ViolationLevel.WARN);
        assertThat(gc.resolveEffectiveLevel(wh008, ac)).isEqualTo(ViolationLevel.OFF);
    }

    @Test
    void overrideEnforcedReleasesCap() {
        RuleConfigLoader loader = loaderOf(baselineProps());
        GovernanceController gc = controller(new AuditMetrics("d1"), loader);
        AuditConfig ac = loader.current().getAuditConfig();
        RuleConfig wh001 = loader.current().getRuleConfig("WH001");

        gc.setRuleGovernance("WH001", "enforced");
        assertThat(gc.resolveEffectiveLevel(wh001, ac)).isEqualTo(ViolationLevel.ERROR);
        assertThat(gc.getRuleGovernance("WH001")).isEqualTo("enforced");
    }

    @Test
    void overrideBaselineCapsFileEnforcedRule() {
        Properties p = baselineProps();
        p.setProperty("whale.audit.rule.WH003.governance", "enforced");
        RuleConfigLoader loader = loaderOf(p);
        GovernanceController gc = controller(new AuditMetrics("d1"), loader);
        AuditConfig ac = loader.current().getAuditConfig();
        RuleConfig wh003 = loader.current().getRuleConfig("WH003"); // ERROR + 文件 enforced

        assertThat(gc.resolveEffectiveLevel(wh003, ac)).isEqualTo(ViolationLevel.ERROR);
        gc.setRuleGovernance("WH003", "baseline"); // 运行期回退（S3）
        assertThat(gc.resolveEffectiveLevel(wh003, ac)).isEqualTo(ViolationLevel.WARN);
    }

    @Test
    void autoClearsOverrideBackToFileConfig() {
        RuleConfigLoader loader = loaderOf(baselineProps());
        GovernanceController gc = controller(new AuditMetrics("d1"), loader);
        AuditConfig ac = loader.current().getAuditConfig();
        RuleConfig wh001 = loader.current().getRuleConfig("WH001");

        gc.setRuleGovernance("WH001", "enforced");
        assertThat(gc.resolveEffectiveLevel(wh001, ac)).isEqualTo(ViolationLevel.ERROR);
        gc.setRuleGovernance("WH001", "auto");
        assertThat(gc.resolveEffectiveLevel(wh001, ac)).isEqualTo(ViolationLevel.WARN);
        assertThat(gc.getRuleGovernance("WH001")).isEqualTo("baseline"); // 回落文件默认推导
    }

    @Test
    void setRuleGovernanceIllegalValueFailsFast() {
        RuleConfigLoader loader = loaderOf(baselineProps());
        GovernanceController gc = controller(new AuditMetrics("d1"), loader);
        assertThatThrownBy(() -> gc.setRuleGovernance("WH001", "observe"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void nullGuardsFailOpen() {
        RuleConfigLoader loader = loaderOf(baselineProps());
        GovernanceController gc = controller(new AuditMetrics("d1"), loader);
        AuditConfig ac = loader.current().getAuditConfig();
        RuleConfig wh001 = loader.current().getRuleConfig("WH001");

        assertThat(gc.resolveEffectiveLevel(null, ac)).isNull();
        assertThat(gc.resolveEffectiveLevel(wh001, null)).isEqualTo(ViolationLevel.ERROR);
    }

    // ---------- rollup 归并 + 基线增量（AC-401） ----------

    @Test
    void rollupAggregationAndIncrement() {
        AuditMetrics metrics = new AuditMetrics("d1");
        RuleConfigLoader loader = loaderOf(baselineProps());
        GovernanceController gc = controller(metrics, loader);

        metrics.incViolation("WH001", ViolationLevel.WARN);
        metrics.incViolation("WH001", ViolationLevel.WARN);
        metrics.incViolation("WH001", ViolationLevel.WARN);

        // 基线未拍：increment=全部当前值，不判 cleared
        GovernanceRollup before = gc.getRollup();
        assertThat(before.getTotalWarn()).isEqualTo(3);
        assertThat(before.isBaselineCaptured()).isFalse();
        assertThat(gc.isBaselineCaptured()).isFalse();

        gc.captureBaseline();
        GovernanceRollup captured = gc.getRollup();
        RuleGovernanceStatus s1 = captured.getStatus("WH001");
        assertThat(s1.getCurrentWarn()).isEqualTo(3);
        assertThat(s1.getBaselineWarn()).isEqualTo(3);
        assertThat(s1.getIncrementSinceBaseline()).isEqualTo(0);
        assertThat(s1.getCleared()).isTrue();
        assertThat(s1.getGovernancePhase()).isEqualTo("BASELINE");
        assertThat(s1.getEffectiveLevel()).isEqualTo(ViolationLevel.WARN);
        assertThat(captured.getClearedCount()).isEqualTo(8); // 8 条规则全部无新增

        metrics.incViolation("WH001", ViolationLevel.WARN);
        metrics.incViolation("WH001", ViolationLevel.WARN);
        GovernanceRollup after = gc.getRollup();
        RuleGovernanceStatus s2 = after.getStatus("WH001");
        assertThat(s2.getCurrentWarn()).isEqualTo(5);
        assertThat(s2.getBaselineWarn()).isEqualTo(3);
        assertThat(s2.getIncrementSinceBaseline()).isEqualTo(2); // max(0, 5-3)
        assertThat(s2.getCleared()).isFalse();
    }

    @Test
    void enforcedRuleClearedIsNaAndNotCounted() {
        AuditMetrics metrics = new AuditMetrics("d1");
        RuleConfigLoader loader = loaderOf(baselineProps());
        GovernanceController gc = controller(metrics, loader);

        metrics.incViolation("WH004", ViolationLevel.WARN); // WH004 默认 WARN
        gc.captureBaseline();
        gc.setRuleGovernance("WH004", "enforced");

        GovernanceRollup rollup = gc.getRollup();
        RuleGovernanceStatus s = rollup.getStatus("WH004");
        assertThat(s.getGovernancePhase()).isEqualTo("ENFORCED");
        assertThat(s.getCleared()).isNull(); // N/A
        assertThat(rollup.getEnforcedCount()).isEqualTo(1);
        // clearedCount 不含 enforced 规则（WH004 increment=0 但为 N/A）
        assertThat(rollup.getClearedCount()).isEqualTo(7);
    }

    @Test
    void resetBaselineClearsSnapshot() {
        AuditMetrics metrics = new AuditMetrics("d1");
        RuleConfigLoader loader = loaderOf(baselineProps());
        GovernanceController gc = controller(metrics, loader);

        metrics.incViolation("WH001", ViolationLevel.WARN);
        gc.captureBaseline();
        assertThat(gc.isBaselineCaptured()).isTrue();
        gc.resetBaseline();
        assertThat(gc.isBaselineCaptured()).isFalse();
        GovernanceRollup r = gc.getRollup();
        assertThat(r.getStatus("WH001").getBaselineWarn()).isEqualTo(0);
        assertThat(r.getStatus("WH001").getIncrementSinceBaseline()).isEqualTo(1);
    }

    // ---------- 持久化：重启自动重拍 + override 保留（AC-501/REQ-G5/G6） ----------

    @Test
    void restartAutoRecapturesBaselineAndKeepsOverrides() throws Exception {
        Path stateFile = tmpDir.resolve("governance-{ds}.state");
        System.setProperty(SYS_PROP_STATE, stateFile.toString().replace("\\", "/"));

        AuditMetrics metrics1 = new AuditMetrics("ds-test");
        RuleConfigLoader loader1 = loaderOf(baselineProps());
        GovernanceController gc1 = controller(metrics1, loader1);
        metrics1.incViolation("WH001", ViolationLevel.WARN);
        metrics1.incViolation("WH001", ViolationLevel.WARN);
        gc1.captureBaseline(); // baseline=2
        gc1.setRuleGovernance("WH001", "enforced");
        // {ds} 模板按 dataSourceId 展开写盘
        assertThat(tmpDir.resolve("governance-ds-test.state").toFile().exists()).isTrue();

        // “重启”：全新 metrics（计数=0）+ 全新 controller，读同一状态文件
        AuditMetrics metrics2 = new AuditMetrics("ds-test");
        RuleConfigLoader loader2 = loaderOf(baselineProps());
        GovernanceController gc2 = controller(metrics2, loader2);

        assertThat(gc2.isBaselineCaptured()).isTrue(); // 自动重拍
        GovernanceRollup rollup = gc2.getRollup();
        RuleGovernanceStatus s = rollup.getStatus("WH001");
        assertThat(s.getBaselineWarn()).isEqualTo(0L); // 重拍为 0，旧值 2 仅审计留痕
        assertThat(s.getCurrentWarn()).isEqualTo(0L);
        assertThat(s.getIncrementSinceBaseline()).isEqualTo(0L);
        // override 跨重启保留（enforced 来自状态文件，而非默认推导）
        assertThat(gc2.getRuleGovernance("WH001")).isEqualTo("enforced");
        // 重启后新告警如实计入增量（不假 cleared）：用仍处 baseline 阶段的 WH002 验证
        // （WH001 因 override=enforced 跨重启保留，cleared=N/A 不参与该判定）
        metrics2.incViolation("WH002", ViolationLevel.WARN);
        RuleGovernanceStatus s2 = gc2.getRollup().getStatus("WH002");
        assertThat(s2.getIncrementSinceBaseline()).isEqualTo(1L);
        assertThat(s2.getCleared()).isFalse();
    }

    @Test
    void corruptStateFileDegradesToMemoryOnly() throws Exception {
        Path stateFile = tmpDir.resolve("governance-ds-test.state");
        // 用 (char) 强转构造控制字符，内容与原先 \u0001\u0002 转义完全一致
        Files.write(stateFile, ("garbage====\nbaseline.WH001=not-a-number\noverride.WH001=" + (char) 0x01 + (char) 0x02).getBytes("UTF-8"));
        System.setProperty(SYS_PROP_STATE, stateFile.toString().replace("\\", "/"));

        AuditMetrics metrics = new AuditMetrics("ds-test");
        RuleConfigLoader loader = loaderOf(baselineProps());
        GovernanceController gc = controller(metrics, loader); // 不抛异常

        metrics.incViolation("WH001", ViolationLevel.WARN);
        GovernanceRollup r = gc.getRollup();
        assertThat(r.getStatus("WH001").getCurrentWarn()).isEqualTo(1L);
        // 损坏文件内容被忽略：无 override（回落默认推导 BASELINE），基线未拍
        assertThat(gc.getRuleGovernance("WH001")).isEqualTo("baseline");
        assertThat(gc.isBaselineCaptured()).isFalse();
    }

    @Test
    void resetBaselinePersistsAndSurvivesRestart() throws Exception {
        Path stateFile = tmpDir.resolve("governance-ds-test.state");
        System.setProperty(SYS_PROP_STATE, stateFile.toString().replace("\\", "/"));

        AuditMetrics metrics1 = new AuditMetrics("ds-test");
        RuleConfigLoader loader1 = loaderOf(baselineProps());
        GovernanceController gc1 = controller(metrics1, loader1);
        metrics1.incViolation("WH001", ViolationLevel.WARN);
        gc1.captureBaseline();
        assertThat(gc1.isBaselineCaptured()).isTrue();
        gc1.resetBaseline(); // 落盘 captured=false + 无基线行

        // “重启”：空状态（captured=false）不得触发自动重拍复活基线（盲评 m1 回归）
        AuditMetrics metrics2 = new AuditMetrics("ds-test");
        RuleConfigLoader loader2 = loaderOf(baselineProps());
        GovernanceController gc2 = controller(metrics2, loader2);
        assertThat(gc2.isBaselineCaptured()).isFalse();
        metrics2.incViolation("WH001", ViolationLevel.WARN);
        RuleGovernanceStatus s = gc2.getRollup().getStatus("WH001");
        assertThat(s.getIncrementSinceBaseline()).isEqualTo(1L); // 未拍基线 → increment=全部当前值
        assertThat(s.getCleared()).isNull(); // 基线未拍 → N/A
    }

    @Test
    void restartAutoRecaptureDoesNotOverwriteStateFileBaseline() throws Exception {
        // 盲评 M1 回归：重启自动重拍仅内存生效，状态文件旧基线值保留（审计留痕）
        Path stateFile = tmpDir.resolve("governance-ds-test.state");
        System.setProperty(SYS_PROP_STATE, stateFile.toString().replace("\\", "/"));

        AuditMetrics metrics1 = new AuditMetrics("ds-test");
        RuleConfigLoader loader1 = loaderOf(baselineProps());
        GovernanceController gc1 = controller(metrics1, loader1);
        metrics1.incViolation("WH001", ViolationLevel.WARN);
        metrics1.incViolation("WH001", ViolationLevel.WARN);
        gc1.captureBaseline(); // 文件落盘 baseline.WH001=2
        String before = new String(Files.readAllBytes(stateFile), "UTF-8");
        assertThat(before).contains("baseline.WH001=2");

        // “重启”：构造器读文件自动重拍（内存=0），文件内容不得被改写
        AuditMetrics metrics2 = new AuditMetrics("ds-test");
        RuleConfigLoader loader2 = loaderOf(baselineProps());
        GovernanceController gc2 = controller(metrics2, loader2);
        assertThat(gc2.isBaselineCaptured()).isTrue();
        String after = new String(Files.readAllBytes(stateFile), "UTF-8");
        assertThat(after).as("旧基线值仅审计留痕，不被重拍覆盖").isEqualTo(before);
        // 内存层面确实重拍为 0
        assertThat(gc2.getRollup().getStatus("WH001").getBaselineWarn()).isEqualTo(0L);
    }

    // ---------- JMX（REQ-G7 / AC-701） ----------

    @Test
    void jmxRegisterUnregisterLifecycle() throws Exception {
        AuditMetrics metrics = new AuditMetrics("ds-test");
        RuleConfigLoader loader = loaderOf(baselineProps());
        GovernanceController gc = controller(metrics, loader);

        assertThat(gc.register()).isTrue();
        javax.management.MBeanServer server = java.lang.management.ManagementFactory.getPlatformMBeanServer();
        javax.management.ObjectName on = gc.getObjectName(); // 与 controller 注册名严格一致（quote 语义）
        assertThat(server.isRegistered(on)).isTrue();

        // 经 MBeanServer 走 MXBean 接口调用（验证 MXBean 类型兼容）
        assertThat(server.getAttribute(on, "BaselineCaptured")).isEqualTo(Boolean.FALSE);
        server.invoke(on, "captureBaseline", new Object[0], new String[0]);
        assertThat(server.getAttribute(on, "BaselineCaptured")).isEqualTo(Boolean.TRUE);
        assertThat(server.getAttribute(on, "GovernanceRollupReport")).isInstanceOf(String.class);

        gc.unregister();
        assertThat(server.isRegistered(on)).isFalse();
    }

    @Test
    void jmxRegisterFailureDegradesGracefully() throws Exception {
        AuditMetrics metrics = new AuditMetrics("ds-test");
        RuleConfigLoader loader = loaderOf(baselineProps());
        GovernanceController gc = controller(metrics, loader);

        assertThat(gc.register()).isTrue();
        // 同名 ObjectName 二次注册失败 → 降级返回 false，不抛异常
        assertThat(gc.register()).isFalse();
        gc.unregister(); // 清理，不影响其他测试
    }
}
