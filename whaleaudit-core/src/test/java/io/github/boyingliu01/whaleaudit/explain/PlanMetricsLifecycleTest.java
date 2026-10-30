package io.github.boyingliu01.whaleaudit.explain;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.management.ManagementFactory;

import javax.management.MBeanServer;
import javax.management.ObjectName;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 采集指标的空实现与 JMX 生命周期降级路径（REQ-005 / AC-009）。
 *
 * <h3>这个类守的是什么</h3>
 * <ul>
 *   <li><b>noop 指标必须真的零副作用</b>：{@link PlanMetricsSink#noop()} 是全链路的默认实现，
 *       关闭态下每条 SQL 都会调到它。它若抛异常，整条审计链路就断了。</li>
 *   <li><b>JMX 注册失败必须降级而非传播</b>：指标是观测手段，不能成为采集初始化的失败点。
 *       同 ds 重复注册、ObjectName 被占用、注销未注册的 MBean —— 这些都必须安全返回。</li>
 *   <li><b>注销幂等</b>：destroy 路径可能被调用多次，重复 unregister 不得抛异常。</li>
 * </ul>
 */
@DisplayName("采集指标：noop 零副作用 + JMX 注册/注销降级路径")
class PlanMetricsLifecycleTest { // NOPMD UseUtilityClass JUnit 测试类须可实例化且非 final

    // ------------------------------------------------------------------
    // NoopPlanMetricsSink
    // ------------------------------------------------------------------

    @Test
    @DisplayName("noop sink 是单例，且所有计数方法均为安全空操作")
    void noopSinkIsSingletonAndInert() {
        PlanMetricsSink sink = PlanMetricsSink.noop();

        assertThat(sink).as("noop() 应返回同一实例，避免每次调用都分配对象").isSameAs(PlanMetricsSink.noop());
        assertThat(sink).isInstanceOf(NoopPlanMetricsSink.class);

        // 全部入口都要覆盖：任何一个抛异常都会打断主链路
        sink.planSubmitted(1L);
        sink.planDropped(1L);
        sink.planEligible(1L);
        sink.planCacheHit(1L);
        sink.planCacheMiss(1L);
        sink.planSampled(1L);
        sink.planSucceeded(1L);
        sink.planFailed(1L);
        sink.planFailed(PlanCollector.FailureKind.COLLECT_ERROR, 1L);
        sink.planCircuitOpen(1L);
        sink.planRateLimited(1L);
        sink.planUnsupportedDialect(1L);
        sink.planNonSelectSkipped(1L);
        sink.planSqlUnavailable(1L);
        sink.planFingerprintTableEvicted(1L);
        sink.planFingerprintCountsDiscarded(1L);
        sink.planCollectLatency(5L);
        sink.planDowngraded(1L);
        sink.planRuleViolations(1L);

        assertThat(PlanMetricsSink.noop()).isNotNull();
    }

    @Test
    @DisplayName("noop sink 接受任意 delta（含 0 与负数）且不抛异常")
    void noopSinkToleratesAnyDelta() {
        PlanMetricsSink sink = PlanMetricsSink.noop();

        sink.planSubmitted(0L);
        sink.planSubmitted(-1L);
        sink.planCollectLatency(0L);
        sink.planRuleViolations(Long.MAX_VALUE);
    }

    // ------------------------------------------------------------------
    // PlanMetrics JMX 生命周期
    // ------------------------------------------------------------------

    @Test
    @DisplayName("register/unregister 成对调用后 isRegistered 回到 false，且可重复注销")
    void registerUnregisterIsIdempotent() {
        PlanMetrics metrics = new PlanMetrics("lifecycle-" + System.nanoTime(), true);
        try {
            boolean registered = metrics.register();
            assertThat(registered).as("首次注册应成功").isTrue();
            assertThat(metrics.isRegistered()).isTrue();

            metrics.unregister();
            assertThat(metrics.isRegistered()).as("注销后应回到未注册").isFalse();

            // destroy 路径可能重复调用：不得抛异常
            metrics.unregister();
            assertThat(metrics.isRegistered()).isFalse();
        } finally {
            metrics.unregister();
        }
    }

    @Test
    @DisplayName("同 ds 重复注册：后者降级返回 false，不抢已注册的视图")
    void duplicateRegistrationDegradesGracefully() {
        String ds = "dup-" + System.nanoTime();
        PlanMetrics first = new PlanMetrics(ds, true);
        PlanMetrics second = new PlanMetrics(ds, true);
        try {
            assertThat(first.register()).as("第一个应注册成功").isTrue();
            assertThat(second.register())
                    .as("ObjectName 已被占用，第二个必须降级而非抛异常或抢占")
                    .isFalse();
            // 注意：isRegistered() 查的是「该 ObjectName 在平台 MBeanServer 上是否已注册」，
            // 而不是「本实例是否注册成功」。同 ds 下名字被 first 占用，故 second 也看到 true。
            // 判断 second 是否真的降级，看的是上面 register() 的返回值。
            assertThat(first.isRegistered()).as("原注册者不受影响").isTrue();
        } finally {
            second.unregister();
            first.unregister();
        }
    }

    @Test
    @DisplayName("enabled 只反映配置意图（isEnabled），不拦截 sink 计数")
    void enabledFlagReflectsConfigOnly() {
        PlanMetrics off = new PlanMetrics("disabled-" + System.nanoTime(), false);
        PlanMetrics on = new PlanMetrics("enabled-" + System.nanoTime(), true);

        assertThat(off.isEnabled()).as("isEnabled 应如实反映构造参数").isFalse();
        assertThat(on.isEnabled()).isTrue();

        // enabled=false 不拦截计数入口：关闭态下 ExplainSidecar 根本不产生采集，
        // 计数自然为 0；这里若再加一道 if(enabled) 只是给热路径多一个分支。
        off.planSubmitted(1L);
        assertThat(off.getSubmitted())
                .as("sink 不做 enabled 判定（判定在采集链路侧），故计数照常累加")
                .isEqualTo(1L);

        off.unregister();
        on.unregister();
    }

    @Test
    @DisplayName("注销一个从未注册过的实例是安全的")
    void unregisterWithoutRegisterIsSafe() {
        PlanMetrics metrics = new PlanMetrics("never-" + System.nanoTime(), true);

        metrics.unregister();
        metrics.unregister();

        assertThat(metrics.isRegistered()).isFalse();
    }

    @Test
    @DisplayName("注册后 MBean 属性可被 JMX 读到（指标真的暴露出去）")
    void registeredMBeanExposesAttributes() throws Exception {
        String ds = "jmxread-" + System.nanoTime();
        PlanMetrics metrics = new PlanMetrics(ds, true);
        ObjectName name = new ObjectName("whale.audit:type=PlanMetrics,ds=" + ObjectName.quote(ds));
        try {
            assertThat(metrics.register()).isTrue();
            metrics.planSubmitted(3L);
            metrics.planRuleViolations(2L);

            MBeanServer server = ManagementFactory.getPlatformMBeanServer();
            assertThat(server.isRegistered(name)).as("MBean 应已注册到平台服务器").isTrue();
            assertThat(server.getAttribute(name, "Submitted")).isEqualTo(3L);
            assertThat(server.getAttribute(name, "RuleViolations"))
                    .as("AC-009：RuleViolations 必须可通过 MBean 读取")
                    .isEqualTo(2L);
        } finally {
            metrics.unregister();
        }
    }

    @Test
    @DisplayName("PlanMetricsSinkAdapter 把 sink 调用转发到底层计数器")
    void sinkAdapterForwardsCalls() {
        PlanFunnelCounters funnel = new PlanFunnelCounters();
        PlanCacheCounters cache = new PlanCacheCounters();
        PlanDiagnosticsCounters diagnostics = new PlanDiagnosticsCounters();
        PlanLatencyHistogram latency = new PlanLatencyHistogram();

        PlanMetricsSink adapter =
                new PlanMetricsSinkAdapter(funnel, cache, diagnostics, latency);
        adapter.planSubmitted(3L);
        adapter.planRuleViolations(2L);

        assertThat(funnel.submitted()).isEqualTo(3L);
        assertThat(diagnostics.ruleViolations()).isEqualTo(2L);
    }
}
