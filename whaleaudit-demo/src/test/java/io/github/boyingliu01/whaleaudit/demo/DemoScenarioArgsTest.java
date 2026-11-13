package io.github.boyingliu01.whaleaudit.demo;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 命令行场景参数校验（回归守卫）。
 *
 * <p>背景：此前 {@code shouldRun()} 对未知场景名直接返回 false，导致
 * {@code java -jar ... scenario99} 一个场景都不跑、却打印「全部场景断言通过」
 * 并以退出码 0 结束（假绿）。本测试锁定「未知场景名必须被识别出来」这一行为，
 * 防止退回静默跳过。</p>
 *
 * <p>仅测纯函数 {@link WhaleAuditDemoHarnessRunner#unknownScenarios}：真正的
 * {@code System.exit(2)} 不在此断言（进程退出行为由 demo 冒烟手动验证，
 * 复验记录见 CHANGELOG 与 docs/静态代码告警清零实践指南-2026-10-20.md）。</p>
 */
class DemoScenarioArgsTest {

    @Test
    void emptyArgsReportsNothingUnknown() {
        assertThat(WhaleAuditDemoHarnessRunner.unknownScenarios(Collections.<String>emptyList())).isEmpty();
    }

    @Test
    void allKnownScenariosAccepted() {
        assertThat(WhaleAuditDemoHarnessRunner.unknownScenarios(WhaleAuditDemoHarness.KNOWN_SCENARIOS)).isEmpty();
    }

    @Test
    void singleKnownScenarioAccepted() {
        assertThat(WhaleAuditDemoHarnessRunner.unknownScenarios(Arrays.asList("scenario5"))).isEmpty();
    }

    @Test
    void unknownScenarioIsReported() {
        assertThat(WhaleAuditDemoHarnessRunner.unknownScenarios(Arrays.asList("scenario99")))
                .containsExactly("scenario99");
    }

    @Test
    void mixedArgsReportOnlyUnknownPreservingOrder() {
        assertThat(WhaleAuditDemoHarnessRunner.unknownScenarios(
                Arrays.asList("scenario1", "bogus", "scenario6", "scenarioX")))
                .containsExactly("bogus", "scenarioX");
    }

    @Test
    void scenarioNameMatchingIsCaseSensitive() {
        assertThat(WhaleAuditDemoHarnessRunner.unknownScenarios(Arrays.asList("Scenario1")))
                .containsExactly("Scenario1");
    }

    /** 白名单必须覆盖全部 7 个场景（含 DialogSurveyE2EHarness 承载的场景 6、PostgresDialectDemoHarness 承载的场景 7） */
    @Test
    void knownScenariosCoverAllSeven() {
        assertThat(WhaleAuditDemoHarness.KNOWN_SCENARIOS)
                .containsExactly("scenario1", "scenario2", "scenario3", "scenario4", "scenario5",
                        "scenario6", "scenario7");
    }
}
