package io.github.boyingliu01.whaleaudit.filter;

import com.alibaba.druid.DbType;
import io.github.boyingliu01.whaleaudit.api.Violation;
import io.github.boyingliu01.whaleaudit.api.ViolationLevel;
import io.github.boyingliu01.whaleaudit.config.AuditConfig;
import io.github.boyingliu01.whaleaudit.api.GovernanceMode;
import io.github.boyingliu01.whaleaudit.config.RuleConfigLoader;
import io.github.boyingliu01.whaleaudit.governance.GovernanceController;
import io.github.boyingliu01.whaleaudit.metrics.AuditMetrics;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link ViolationDisposer} 的单元测试。
 *
 * <p><b>为什么这个类值得单独测</b>：它是「规则结论 → 处置动作」的唯一收口点，
 * 三条最要紧的判定都挤在这一个 {@code dispose()} 循环里：</p>
 *
 * <ul>
 *   <li><b>治理封顶</b>：BASELINE 模式下未提升规则的有效级别要封顶成 WARN，
 *       否则「先观测、再启用」的治理节奏会直接失效——规则一上线就拦业务。</li>
 *   <li><b>PROD 不阻断</b>：{@code isBlockingEffective()} 对 PROD 恒为 false，
 *       这是 G1 fail-closed 安全约束。写错会让生产环境被审计器自己拦停。</li>
 *   <li><b>首个 ERROR 形成阻断但仍继续遍历</b>：只阻断不记录会让运维看到「被拦了」
 *       却不知道是哪条规则触发的。</li>
 * </ul>
 */
class ViolationDisposerTest {

    private static final String FINGERPRINT = "SELECT * FROM T WHERE ID = ?";
    private static final SqlContext CTX = new SqlContext(FINGERPRINT, "sha256:test");

    @Test
    @DisplayName("PROD 环境即使 shadow=false 也不阻断（只计数并上报）")
    void neverBlocksInProd() {
        AuditMetrics metrics = new AuditMetrics("test-ds");
        ViolationDisposer disposer = disposer(metrics, null);
        AuditConfig prod = config(AuditConfig.Env.PROD, false);

        SQLException block = disposer.dispose(
                Collections.singletonList(errorViolation("WH001")),
                loaded(), prod, CTX);

        assertThat(block == null).as("PROD 恒不阻断（G1 fail-closed）").isTrue();
    }

    @Test
    @DisplayName("DEV + shadow=false 时首个 ERROR 形成阻断异常")
    void blocksOnErrorOutsideProd() {
        ViolationDisposer disposer = disposer(null, null);
        AuditConfig dev = config(AuditConfig.Env.DEV, false);

        SQLException block = disposer.dispose(
                Collections.singletonList(errorViolation("WH001")),
                loaded(), dev, CTX);

        assertThat(block != null).as("非 PROD 且非 shadow 时应阻断").isTrue();
    }

    @Test
    @DisplayName("shadow=true 时即使有 ERROR 也不阻断（影子模式只观测）")
    void neverBlocksInShadow() {
        ViolationDisposer disposer = disposer(null, null);
        AuditConfig shadow = config(AuditConfig.Env.DEV, true);

        SQLException block = disposer.dispose(
                Collections.singletonList(errorViolation("WH001")),
                loaded(), shadow, CTX);

        assertThat(block == null).as("shadow 模式只观测不阻断").isTrue();
    }

    @Test
    @DisplayName("BASELINE 模式下处于 baseline 阶段规则的 ERROR 封顶 WARN，因此不阻断")
    void capsErrorToWarnInBaselineMode() {
        AuditMetrics metrics = new AuditMetrics("test-ds");
        GovernanceController governance = new GovernanceController("test-ds", metrics,
                new RuleConfigLoader());
        ViolationDisposer disposer = disposer(metrics, governance);
        AuditConfig baseline = config(AuditConfig.Env.DEV, false, GovernanceMode.BASELINE);

        // 只有「显式声明为 baseline 阶段」的规则才被封顶：
        // 未声明 governance 的规则默认 ENFORCED（见 GovernanceController.effectiveGovernance）
        SQLException block = disposer.dispose(
                Collections.singletonList(errorViolation("WH001")),
                baselineStaged(), baseline, CTX);

        assertThat(block == null)
                .as("BASELINE 下 baseline 阶段规则的 ERROR 封顶 WARN，不应阻断业务")
                .isTrue();
    }

    @Test
    @DisplayName("BASELINE 模式下未声明 governance 的规则默认 ENFORCED，仍会阻断")
    void enforcedByDefaultUnderBaselineMode() {
        AuditMetrics metrics = new AuditMetrics("test-ds");
        GovernanceController governance = new GovernanceController("test-ds", metrics,
                new RuleConfigLoader());
        ViolationDisposer disposer = disposer(metrics, governance);
        AuditConfig baseline = config(AuditConfig.Env.DEV, false, GovernanceMode.BASELINE);

        SQLException block = disposer.dispose(
                Collections.singletonList(errorViolation("WH001")),
                loaded(), baseline, CTX);

        assertThat(block != null)
                .as("缺省 governance 视为已启用（fail-closed），BASELINE 模式不应静默放行")
                .isTrue();
    }

    @Test
    @DisplayName("多条 ERROR 只返回首个阻断异常，但每条都被处理")
    void returnsFirstBlockAndKeepsProcessing() {
        AuditMetrics metrics = new AuditMetrics("test-ds");
        ViolationDisposer disposer = disposer(metrics, null);
        AuditConfig dev = config(AuditConfig.Env.DEV, false);

        List<Violation> violations = Arrays.asList(
                errorViolation("WH001"),
                errorViolation("WH003"));

        SQLException block = disposer.dispose(violations, loaded(), dev, CTX);

        assertThat(block != null).as("应返回阻断异常").isTrue();
        assertThat(metrics.getViolationCounts().values().stream().mapToLong(Long::longValue).sum())
                .as("两条致命违规都应被计数（首个阻断形成后仍继续遍历）")
                .isEqualTo(2L);
    }

    @Test
    @DisplayName("WARN 级别只上报不阻断")
    void warnDoesNotBlock() {
        ViolationDisposer disposer = disposer(null, null);
        AuditConfig dev = config(AuditConfig.Env.DEV, false);

        SQLException block = disposer.dispose(
                Collections.singletonList(warnViolation("WH002")),
                loaded(), dev, CTX);

        assertThat(block == null).as("WARN 不阻断").isTrue();
    }

    @Test
    @DisplayName("空违规列表返回 null")
    void emptyViolationsReturnNull() {
        ViolationDisposer disposer = disposer(null, null);
        SQLException block = disposer.dispose(Collections.<Violation>emptyList(),
                loaded(), config(AuditConfig.Env.DEV, false), CTX);
        assertThat(block == null).as("无违规时不应阻断").isTrue();
    }

    @Test
    @DisplayName("配置里不存在的规则ID不阻断（没有配置就没有阻断依据）")
    void unknownRuleIdDoesNotBlock() {
        ViolationDisposer disposer = disposer(null, null);
        SQLException block = disposer.dispose(
                Collections.singletonList(errorViolation("WH999")),
                loaded(), config(AuditConfig.Env.DEV, false), CTX);
        assertThat(block == null).as("规则无配置时不构成阻断依据").isTrue();
    }

    // ---------- 夹具 ----------

    private static ViolationDisposer disposer(AuditMetrics metrics, GovernanceController governance) {
        return new ViolationDisposer(new ViolationReporter(), metrics, governance, null, null, null);
    }

    private static Violation errorViolation(String ruleId) {
        return Violation.builder()
                .ruleId(ruleId)
                .level(ViolationLevel.ERROR)
                .sqlFingerprint(FINGERPRINT)
                .dbType(DbType.mysql)
                .tables(Collections.singletonList("t"))
                .violationDesc("测试用违规")
                .build();
    }

    private static Violation warnViolation(String ruleId) {
        return Violation.builder()
                .ruleId(ruleId)
                .level(ViolationLevel.WARN)
                .sqlFingerprint(FINGERPRINT)
                .dbType(DbType.mysql)
                .tables(Collections.singletonList("t"))
                .violationDesc("测试用违规")
                .build();
    }

    private static AuditConfig config(AuditConfig.Env env, boolean shadow) {
        return new AuditConfig(true, shadow, env, DbType.mysql,
                16, 8, 60, AuditConfig.ParseFailAction.ALLOW, 1L);
    }

    private static AuditConfig config(AuditConfig.Env env, boolean shadow, GovernanceMode mode) {
        return new AuditConfig(true, shadow, env, DbType.mysql,
                16, 8, 60, AuditConfig.ParseFailAction.ALLOW, true, mode, 1L);
    }

    /** WH001 显式声明为 baseline 阶段（用于验证 BASELINE 模式的封顶）。 */
    private static RuleConfigLoader.LoadedConfig baselineStaged() {
        Properties props = new Properties();
        props.setProperty("whale.audit.enabled", "true");
        props.setProperty("whale.audit.env", "dev");
        props.setProperty("whale.audit.dbtype", "mysql");
        props.setProperty("whale.audit.rule.WH001.governance", "baseline");
        return new RuleConfigLoader(props).load();
    }
    /** 真实 loader 载入默认规则配置（含 WH001/WH002 等）。 */
    private static RuleConfigLoader.LoadedConfig loaded() {
        Properties props = new Properties();
        props.setProperty("whale.audit.enabled", "true");
        props.setProperty("whale.audit.env", "dev");
        props.setProperty("whale.audit.dbtype", "mysql");
        return new RuleConfigLoader(props).load();
    }
}
