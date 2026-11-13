package io.github.boyingliu01.whaleaudit.explain;

import io.github.boyingliu01.whaleaudit.probe.InternalSqlMarker;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link ExplainSidecar} 的只读视图与指纹表淘汰指标同步（补充覆盖）。
 *
 * <h3>这个类守的是什么</h3>
 * <ul>
 *   <li><b>关闭态 getter 不得 NPE</b>：{@code enabled=false} 时队列为 null，
 *       JMX/运维读 {@code getQueueDepth()} 必须得到 0 而不是空指针 —— 一个关掉的功能
 *       不该让管理端点崩掉。</li>
 *   <li><b>指纹表淘汰按差值上报</b>：{@code syncFingerprintMetrics} 上报的是
 *       「本次比上次多出来的淘汰量」，不是当前累计值。若写成上报累计值，
 *       指标会指数虚高（每次 process 都把总量再加一遍）。</li>
 * </ul>
 */
@DisplayName("ExplainSidecar：只读视图 + 指纹表淘汰差值上报")
class ExplainSidecarMetricsTest { // NOPMD UseUtilityClass JUnit 测试类须可实例化且非 final

    private PlanTestFixtures.FakeProvider provider;
    private PlanTestFixtures.FakeNanoClock clock;
    private PlanTestFixtures.RecordingMetricsSink metrics;
    private ExplainSidecar sidecar;

    @BeforeEach
    void setUp() {
        provider = PlanTestFixtures.provider();
        clock = new PlanTestFixtures.FakeNanoClock();
        metrics = new PlanTestFixtures.RecordingMetricsSink();
        InternalSqlMarker.clear();
    }

    @AfterEach
    void tearDown() {
        if (sidecar != null) {
            sidecar.close();
            sidecar = null;
        }
        InternalSqlMarker.clear();
    }

    private ExplainSidecar newSidecar(ExplainConfig config) {
        PlanCache cache = new PlanCache(config, clock);
        NegativePlanMemory memory = new NegativePlanMemory(config, clock);
        PlanCollectionCircuitBreaker breaker = new PlanCollectionCircuitBreaker(clock, 1_000L, 4_000L);
        PlanCollector collector = new PlanCollector(config, provider, new ExplainPlanParser(), cache,
                memory, breaker, clock, metrics, EffectiveDialect.of(EffectiveDialect.MYSQL));
        return new ExplainSidecar(config, collector, clock, metrics);
    }

    @Test
    @DisplayName("关闭态：getQueueDepth/getQueueCapacity 返回 0 而非 NPE，isEnabled 反映配置")
    void disabledGettersAreSafeAndZero() {
        sidecar = newSidecar(ExplainConfig.builder().enabled(false).build());

        assertThat(sidecar.isEnabled()).as("isEnabled 应为 false").isFalse();
        assertThat(sidecar.getQueueDepth()).as("无队列时深度应为 0，不得 NPE").isZero();
        assertThat(sidecar.getQueueCapacity()).as("无队列时容量应为 0，不得 NPE").isZero();
    }

    @Test
    @DisplayName("启用态：getQueueCapacity 返回配置的队列容量")
    void enabledGetQueueCapacityReflectsConfig() {
        ExplainConfig config = ExplainConfig.builder().enabled(true).queueSize(64).build();
        sidecar = newSidecar(config);
        sidecar.startWithoutSamplingLoopForTest();

        assertThat(sidecar.isEnabled()).isTrue();
        assertThat(sidecar.getQueueCapacity()).as("容量应等于配置值").isEqualTo(64);
        assertThat(sidecar.getQueueDepth()).as("刚启动空队列").isZero();
    }

    @Test
    @DisplayName("指纹表超容触发换表后，淘汰指标按差值上报（不是累计值重复上报）")
    void fingerprintEvictionReportedAsDelta() {
        // 容量压到 1，阈值 1：每提交一个新指纹都会触发一次换表
        ExplainConfig config = ExplainConfig.builder()
                .enabled(true)
                .queueSize(256)
                .sampleThreshold(1)
                .maxTrackedFingerprints(1)
                .build();
        sidecar = newSidecar(config);
        sidecar.startWithoutSamplingLoopForTest();

        // 连续提交不同指纹：每次 process 都会先 syncFingerprintMetrics 再判定阈值
        for (int i = 0; i < 5; i++) {
            sidecar.submit(PlanTestFixtures.selectRequest(
                    "SELECT * FROM t_order WHERE id = " + i));
        }
        sidecar.drainForTest();

        long evictions = sidecar.getFingerprintTable().getEvictions();
        assertThat(evictions).as("持续超容应发生换表").isGreaterThan(0L);

        // 关键断言：上报的淘汰总量不得「每次 process 都把累计值再加一遍」。
        // 若按累计值重复上报，5 次提交会得到远大于 evictions 的数字。
        long reported = metrics.deltaOf("planFingerprintTableEvicted");
        assertThat(reported)
                .as("按差值上报：总量应恰好等于指纹表的实际淘汰次数 %d，而不是重复累加", evictions)
                .isEqualTo(evictions);
    }

    @Test
    @DisplayName("isDowngradeSuppressed 对 null 指纹返回 false（无从判断 → 不抑制）")
    void downgradeSuppressedNullIsFalse() {
        sidecar = newSidecar(ExplainConfig.builder().enabled(true).build());
        sidecar.startWithoutSamplingLoopForTest();

        assertThat(sidecar.isDowngradeSuppressed(null))
                .as("null 指纹无法判定，必须返回 false（不抑制）")
                .isFalse();
        assertThat(sidecar.isDowngradeSuppressed("sha256:nonexistent"))
                .as("未记忆过的指纹返回 false")
                .isFalse();
    }

    @Test
    @DisplayName("getFingerprintTable 暴露内部指纹表（供指标与测试读取）")
    void fingerprintTableIsExposed() {
        sidecar = newSidecar(ExplainConfig.builder().enabled(true).build());

        assertThat(sidecar.getFingerprintTable()).as("应返回非 null 的指纹表").isNotNull();
        assertThat(sidecar.getFingerprintTable().getMaxTracked())
                .isEqualTo(ExplainConfig.builder().enabled(true).build().getMaxTrackedFingerprints());
    }
}
