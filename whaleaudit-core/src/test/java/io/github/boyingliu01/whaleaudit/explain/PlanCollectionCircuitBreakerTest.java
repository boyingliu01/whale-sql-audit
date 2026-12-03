package io.github.boyingliu01.whaleaudit.explain;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link PlanCollectionCircuitBreaker} 的单元测试（设计 §3.3.1 / REQ-E4）。
 *
 * <h3>一、为什么全程用假时钟</h3>
 * <p>退避量级是 30s 起、5min 封顶。若用真实时钟，验证「30s 后进入 HALF_OPEN」
 * 就要 {@code Thread.sleep(30_000)} × 若干个用例 —— 既慢又会在高负载 CI 上抖动。
 * 本类注入 {@link PlanTestFixtures.FakeNanoClock}，用
 * {@code clock.advanceMillis(...)} 代替等待，<b>测试里没有任何 sleep</b>。</p>
 *
 * <h3>二、断言的三个层次（缺一不可）</h3>
 * <ol>
 *   <li><b>状态迁移</b>：{@code state()} 是否是 OPEN / HALF_OPEN / CLOSED；</li>
 *   <li><b>放行语义</b>：{@link PlanCollectionCircuitBreaker#allowRequest()} 的返回值
 *       —— 尤其是「OPEN 期间恒 false」与「HALF_OPEN 只放行一个探测」；</li>
 *   <li><b>计数</b>：{@code getRejectedCount()} 是否随每次拒绝累加（这是 S5 指标
 *       {@code planCircuitOpen} 的唯一来源）。</li>
 * </ol>
 * <p>只断言第 1 条是很常见的漏洞：状态是 OPEN 但 {@code allowRequest()} 仍返回 true，
 * 测试照样绿，而熔断器的全部价值（「不再尝试连接」）已经消失。
 * 「Provider 不再被调用」的端到端验证在 {@code PlanCollectorTest} 里做
 * （用假 Provider 的借用次数计数），本类只管状态机本身。</p>
 */
@DisplayName("计划采集熔断器（§3.3.1：CLOSED → OPEN → HALF_OPEN）")
class PlanCollectionCircuitBreakerTest { // NOPMD UseUtilityClass JUnit 测试类须可实例化且非 final

    /** 小退避参数：1s 起、4s 封顶，让「翻倍 / 封顶」两件事的断言直接可读。 */
    private static final long INITIAL_MS = 1_000L;
    private static final long MAX_MS = 4_000L;

    // ------------------------------------------------------------------
    // 辅助
    // ------------------------------------------------------------------

    private static PlanCollectionCircuitBreaker newBreaker(PlanTestFixtures.FakeNanoClock clock) {
        return new PlanCollectionCircuitBreaker(clock, INITIAL_MS, MAX_MS);
    }

    /** 连续失败 n 次（每次都「先申请放行再报失败」，与真实调用序列一致）。 */
    private static void failTimes(PlanCollectionCircuitBreaker breaker, int times) {
        for (int i = 0; i < times; i++) {
            assertThat(breaker.allowRequest()).isTrue();
            breaker.recordFailure(new SQLException("boom-" + i));
        }
    }

    // ------------------------------------------------------------------
    // issue #65：阈值可配置
    // ------------------------------------------------------------------

    @Test
    @DisplayName("issue #65：阈值可由构造器注入（2 次失败即 OPEN，而非默认 5 次）")
    void thresholdIsConfigurable() {
        PlanCollectionCircuitBreaker breaker =
                new PlanCollectionCircuitBreaker(new PlanTestFixtures.FakeNanoClock(), INITIAL_MS, MAX_MS, 2);
        failTimes(breaker, 1);
        assertThat(breaker.state()).as("1 次失败不该熔断").isEqualTo(PlanCollectionCircuitBreaker.State.CLOSED);
        failTimes(breaker, 1);
        assertThat(breaker.state()).as("达到注入阈值即 OPEN").isEqualTo(PlanCollectionCircuitBreaker.State.OPEN);
    }

    @Test
    @DisplayName("issue #65：非正阈值回落默认值（配置笔误不得把采集全关掉）")
    void nonPositiveThresholdFallsBackToDefault() {
        PlanCollectionCircuitBreaker breaker =
                new PlanCollectionCircuitBreaker(new PlanTestFixtures.FakeNanoClock(), INITIAL_MS, MAX_MS, 0);
        failTimes(breaker, PlanCollectionCircuitBreaker.FAILURE_THRESHOLD - 1);
        assertThat(breaker.state()).isEqualTo(PlanCollectionCircuitBreaker.State.CLOSED);
        failTimes(breaker, 1);
        assertThat(breaker.state()).isEqualTo(PlanCollectionCircuitBreaker.State.OPEN);
    }

    // ------------------------------------------------------------------
    // 基本状态与阈值
    // ------------------------------------------------------------------

    @Test
    @DisplayName("初始为 CLOSED 且放行；成功不改变状态")
    void startsClosedAndAllows() {
        PlanCollectionCircuitBreaker breaker = newBreaker(new PlanTestFixtures.FakeNanoClock());

        assertThat(breaker.state()).isEqualTo(PlanCollectionCircuitBreaker.State.CLOSED);
        assertThat(breaker.allowRequest()).isTrue();
        breaker.recordSuccess();
        assertThat(breaker.state()).isEqualTo(PlanCollectionCircuitBreaker.State.CLOSED);
        assertThat(breaker.getOpenCount()).isZero();
    }

    @Test
    @DisplayName("连续失败 4 次（<N=5）仍是 CLOSED，第 5 次才进入 OPEN")
    void opensAtThresholdOnly() {
        PlanTestFixtures.FakeNanoClock clock = new PlanTestFixtures.FakeNanoClock();
        PlanCollectionCircuitBreaker breaker = newBreaker(clock);

        failTimes(breaker, PlanCollectionCircuitBreaker.FAILURE_THRESHOLD - 1);
        assertThat(breaker.state()).isEqualTo(PlanCollectionCircuitBreaker.State.CLOSED);
        assertThat(breaker.getConsecutiveFailures()).isEqualTo(4);

        assertThat(breaker.allowRequest()).isTrue();
        breaker.recordFailure(new SQLException("5th"));
        assertThat(breaker.state()).isEqualTo(PlanCollectionCircuitBreaker.State.OPEN);
        assertThat(breaker.getOpenCount()).isEqualTo(1L);
    }

    @Test
    @DisplayName("失败计数是「连续」语义：中途一次成功即清零，不累积到阈值")
    void successResetsConsecutiveFailures() {
        PlanCollectionCircuitBreaker breaker = newBreaker(new PlanTestFixtures.FakeNanoClock());

        failTimes(breaker, 4);
        assertThat(breaker.allowRequest()).isTrue();
        breaker.recordSuccess();
        assertThat(breaker.getConsecutiveFailures()).isZero();

        failTimes(breaker, 4);
        assertThat(breaker.state()).isEqualTo(PlanCollectionCircuitBreaker.State.CLOSED);
    }

    // ------------------------------------------------------------------
    // OPEN 期间
    // ------------------------------------------------------------------

    @Test
    @DisplayName("OPEN 期间 allowRequest() 恒 false，且拒绝次数逐次累加")
    void openRejectsEveryRequest() {
        PlanTestFixtures.FakeNanoClock clock = new PlanTestFixtures.FakeNanoClock();
        PlanCollectionCircuitBreaker breaker = newBreaker(clock);
        failTimes(breaker, PlanCollectionCircuitBreaker.FAILURE_THRESHOLD);
        long rejectedBefore = breaker.getRejectedCount();

        // 退避期内（1s）反复申请：必须全部拒绝，这是「不再尝试连接」的核心语义
        for (int i = 0; i < 10; i++) {
            assertThat(breaker.allowRequest()).isFalse();
            clock.advanceMillis(50L);
        }
        assertThat(breaker.getRejectedCount()).isEqualTo(rejectedBefore + 10L);
        assertThat(breaker.state()).isEqualTo(PlanCollectionCircuitBreaker.State.OPEN);
    }

    // ------------------------------------------------------------------
    // HALF_OPEN
    // ------------------------------------------------------------------

    @Test
    @DisplayName("退避到期转 HALF_OPEN 并只放行一次探测；成功回 CLOSED 且退避重置")
    void halfOpenProbeSuccessCloses() {
        PlanTestFixtures.FakeNanoClock clock = new PlanTestFixtures.FakeNanoClock();
        PlanCollectionCircuitBreaker breaker = newBreaker(clock);
        failTimes(breaker, PlanCollectionCircuitBreaker.FAILURE_THRESHOLD);

        clock.advanceMillis(INITIAL_MS - 1L);
        assertThat(breaker.state()).isEqualTo(PlanCollectionCircuitBreaker.State.OPEN);

        clock.advanceMillis(1L);
        assertThat(breaker.allowRequest()).isTrue();
        assertThat(breaker.state()).isEqualTo(PlanCollectionCircuitBreaker.State.HALF_OPEN);

        breaker.recordSuccess();
        assertThat(breaker.state()).isEqualTo(PlanCollectionCircuitBreaker.State.CLOSED);
        assertThat(breaker.getConsecutiveFailures()).isZero();
        assertThat(breaker.getCurrentBackoffSeconds()).isEqualTo(1L);
    }

    @Test
    @DisplayName("HALF_OPEN 放行的探测失败 → 回 OPEN 且退避翻倍（1s → 2s → 4s 封顶）")
    void halfOpenProbeFailureDoublesBackoff() {
        PlanTestFixtures.FakeNanoClock clock = new PlanTestFixtures.FakeNanoClock();
        PlanCollectionCircuitBreaker breaker = newBreaker(clock);
        failTimes(breaker, PlanCollectionCircuitBreaker.FAILURE_THRESHOLD);
        assertThat(breaker.getCurrentBackoffSeconds()).isEqualTo(1L);

        // 第一次探测失败：退避 1s → 2s
        clock.advanceMillis(INITIAL_MS);
        assertThat(breaker.allowRequest()).isTrue();
        breaker.recordFailure(new SQLException("probe-1"));
        assertThat(breaker.state()).isEqualTo(PlanCollectionCircuitBreaker.State.OPEN);
        assertThat(breaker.getCurrentBackoffSeconds()).isEqualTo(2L);

        // 第二次探测失败：退避 2s → 4s（= 上限，不再增长）
        clock.advanceMillis(2_000L);
        assertThat(breaker.allowRequest()).isTrue();
        breaker.recordFailure(new SQLException("probe-2"));
        assertThat(breaker.getCurrentBackoffSeconds()).isEqualTo(4L);

        // 第三次探测失败：已封顶，仍为 4s
        clock.advanceMillis(4_000L);
        assertThat(breaker.allowRequest()).isTrue();
        breaker.recordFailure(new SQLException("probe-3"));
        assertThat(breaker.getCurrentBackoffSeconds()).isEqualTo(4L);
    }

    @Test
    @DisplayName("翻倍后的退避真的生效：2s 未到不放行，2s 到了才放行")
    void doubledBackoffIsHonored() {
        PlanTestFixtures.FakeNanoClock clock = new PlanTestFixtures.FakeNanoClock();
        PlanCollectionCircuitBreaker breaker = newBreaker(clock);
        failTimes(breaker, PlanCollectionCircuitBreaker.FAILURE_THRESHOLD);

        clock.advanceMillis(INITIAL_MS);
        assertThat(breaker.allowRequest()).isTrue();
        breaker.recordFailure(new SQLException("probe"));

        // 已翻倍为 2s：1s 时仍不放行
        clock.advanceMillis(1_000L);
        assertThat(breaker.allowRequest()).isFalse();
        assertThat(breaker.state()).isEqualTo(PlanCollectionCircuitBreaker.State.OPEN);

        // 再 1s（合计 2s）才放行
        clock.advanceMillis(1_000L);
        assertThat(breaker.allowRequest()).isTrue();
        assertThat(breaker.state()).isEqualTo(PlanCollectionCircuitBreaker.State.HALF_OPEN);
    }

    @Test
    @DisplayName("HALF_OPEN 期间第二次申请被拒（一次熔断只放行一个探测）")
    void halfOpenAllowsOnlyOneProbe() {
        PlanTestFixtures.FakeNanoClock clock = new PlanTestFixtures.FakeNanoClock();
        PlanCollectionCircuitBreaker breaker = newBreaker(clock);
        failTimes(breaker, PlanCollectionCircuitBreaker.FAILURE_THRESHOLD);
        clock.advanceMillis(INITIAL_MS);

        assertThat(breaker.allowRequest()).isTrue();
        assertThat(breaker.allowRequest()).isFalse();
        assertThat(breaker.allowRequest()).isFalse();
        assertThat(breaker.state()).isEqualTo(PlanCollectionCircuitBreaker.State.HALF_OPEN);
    }

    @Test
    @DisplayName("OPEN 期间的进入次数与拒绝次数可观测（S5 指标 planCircuitOpen 的来源）")
    void observabilityCountersTrack() {
        PlanTestFixtures.FakeNanoClock clock = new PlanTestFixtures.FakeNanoClock();
        PlanCollectionCircuitBreaker breaker = newBreaker(clock);

        failTimes(breaker, PlanCollectionCircuitBreaker.FAILURE_THRESHOLD);
        assertThat(breaker.getOpenCount()).isEqualTo(1L);
        assertThat(breaker.allowRequest()).isFalse();
        assertThat(breaker.getRejectedCount()).isEqualTo(1L);
        assertThat(breaker.getAllowedCount()).isEqualTo(5L);
    }

    @Test
    @DisplayName("默认参数符合设计：首个退避 30s、上限 300s")
    void defaultBackoffMatchesDesign() {
        PlanCollectionCircuitBreaker breaker = new PlanCollectionCircuitBreaker(
                new PlanTestFixtures.FakeNanoClock(),
                PlanCollectionCircuitBreaker.DEFAULT_INITIAL_BACKOFF_MILLIS,
                PlanCollectionCircuitBreaker.DEFAULT_MAX_BACKOFF_MILLIS);

        assertThat(PlanCollectionCircuitBreaker.FAILURE_THRESHOLD).isEqualTo(5);
        assertThat(breaker.getCurrentBackoffSeconds()).isEqualTo(30L);
        failTimes(breaker, PlanCollectionCircuitBreaker.FAILURE_THRESHOLD);
        assertThat(breaker.state()).isEqualTo(PlanCollectionCircuitBreaker.State.OPEN);
        assertThat(breaker.getCurrentBackoffSeconds()).isEqualTo(30L);
    }

    @Test
    @DisplayName("退避上界被钳制：翻倍不会超过 maxBackoff")
    void backoffIsCapped() {
        PlanTestFixtures.FakeNanoClock clock = new PlanTestFixtures.FakeNanoClock();
        PlanCollectionCircuitBreaker breaker = new PlanCollectionCircuitBreaker(clock, 1_000L, 3_000L);
        failTimes(breaker, PlanCollectionCircuitBreaker.FAILURE_THRESHOLD);

        // 1s → 2s → 3s（被 3000ms 上限钳制，不是 4s）
        clock.advanceMillis(1_000L);
        breaker.allowRequest();
        breaker.recordFailure(new SQLException("p1"));
        assertThat(breaker.getCurrentBackoffSeconds()).isEqualTo(2L);

        clock.advanceMillis(2_000L);
        breaker.allowRequest();
        breaker.recordFailure(new SQLException("p2"));
        assertThat(breaker.getCurrentBackoffSeconds()).isEqualTo(3L);

        clock.advanceMillis(3_000L);
        breaker.allowRequest();
        breaker.recordFailure(new SQLException("p3"));
        assertThat(breaker.getCurrentBackoffSeconds()).isEqualTo(3L);
    }

    @Test
    @DisplayName("参数非法时构造失败（退避参数配错等于护栏失效）")
    void illegalArgumentsRejected() {
        PlanTestFixtures.FakeNanoClock clock = new PlanTestFixtures.FakeNanoClock();

        assertThatThrownBy(() -> new PlanCollectionCircuitBreaker(null, 1_000L, 4_000L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PlanCollectionCircuitBreaker(clock, 0L, 4_000L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PlanCollectionCircuitBreaker(clock, 1_000L, 0L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PlanCollectionCircuitBreaker(clock, 5_000L, 1_000L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maxBackoffMillis");
    }

    @Test
    @DisplayName("recordFailure(null) 不抛异常（原因缺失不等于失败缺失）")
    void nullCauseIsTolerated() {
        PlanCollectionCircuitBreaker breaker = newBreaker(new PlanTestFixtures.FakeNanoClock());

        failTimes(breaker, PlanCollectionCircuitBreaker.FAILURE_THRESHOLD - 1);
        assertThat(breaker.allowRequest()).isTrue();
        breaker.recordFailure(null);

        assertThat(breaker.state()).isEqualTo(PlanCollectionCircuitBreaker.State.OPEN);
    }
}
