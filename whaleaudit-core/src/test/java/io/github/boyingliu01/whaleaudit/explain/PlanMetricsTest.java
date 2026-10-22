package io.github.boyingliu01.whaleaudit.explain;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * {@link PlanMetrics} 的行为测试：计数、失败分类守恒、延迟统计、JMX 降级、汇总日志。
 *
 * <h3>为什么专门测「total == sum(byKind)」</h3>
 * <p>失败分类与总数是两条独立的累加路径，很容易出现「分类加了、总数忘了加」。
 * 这种偏差在运维眼里最贵：总数说 100 次失败，分类加起来只有 80，人就会怀疑
 * 是不是有未分类的失败被吞了。因此把它写成显式断言，而不是靠人工阅读代码保证。</p>
 *
 * <h3>为什么 JMX 用例不依赖「真的注册成功」</h3>
 * <p>{@code register()} 的行为取决于运行环境的 MBeanServer 是否允许注册同名对象 ——
 * 断言「必须成功」会让测试在 CI 并发场景下随机失败。这里改为断言<b>契约</b>：
 * 要么 true 且确实可查，要么 false 且不抛异常（降级为仅周期日志）。</p>
 */
@DisplayName("采集指标（计数 / 失败分类守恒 / 延迟 / JMX 降级 / 汇总日志）")
class PlanMetricsTest { // NOPMD UseUtilityClass JUnit 测试类须可实例化且非 final

    private static final String DS = "metrics-test-ds";

    private PlanMetrics metrics;

    @BeforeEach
    void setUp() {
        metrics = new PlanMetrics(DS);
    }

    @AfterEach
    void tearDown() {
        metrics.unregister();
        metrics.stopSummaryLog();
    }

    // ==================================================================
    // 计数入口
    // ==================================================================

    @Test
    @DisplayName("各计数入口按 delta 累加")
    void countersAccumulateByDelta() {
        metrics.planSubmitted(3L);
        metrics.planSubmitted(2L);
        metrics.planDropped(1L);
        metrics.planEligible(4L);
        metrics.planSampled(4L);
        metrics.planSucceeded(3L);
        metrics.planCacheHit(7L);
        metrics.planCacheMiss(2L);
        metrics.planCircuitOpen(1L);
        metrics.planRateLimited(2L);
        metrics.planUnsupportedDialect(5L);
        metrics.planNonSelectSkipped(6L);
        metrics.planSqlUnavailable(1L);
        metrics.planFingerprintTableEvicted(1L);
        metrics.planFingerprintCountsDiscarded(9L);

        assertThat(metrics.getSubmitted()).isEqualTo(5L);
        assertThat(metrics.getDropped()).isEqualTo(1L);
        assertThat(metrics.getEligible()).isEqualTo(4L);
        assertThat(metrics.getSampled()).isEqualTo(4L);
        assertThat(metrics.getSucceeded()).isEqualTo(3L);
        assertThat(metrics.getCacheHits()).isEqualTo(7L);
        assertThat(metrics.getCacheMisses()).isEqualTo(2L);
        assertThat(metrics.getCircuitOpen()).isEqualTo(1L);
        assertThat(metrics.getRateLimited()).isEqualTo(2L);
        assertThat(metrics.getUnsupportedDialect()).isEqualTo(5L);
        assertThat(metrics.getNonSelectSkipped()).isEqualTo(6L);
        assertThat(metrics.getSqlUnavailable()).isEqualTo(1L);
        assertThat(metrics.getFingerprintTableEvicted()).isEqualTo(1L);
        assertThat(metrics.getFingerprintCountsDiscarded()).isEqualTo(9L);
    }

    @Test
    @DisplayName("enable 开关如实反映到 JMX 属性")
    void enabledFlagIsExposed() {
        assertThat(metrics.isEnabled()).isTrue();
        assertThat(new PlanMetrics(DS, false).isEnabled()).isFalse();
    }

    @Test
    @DisplayName("dataSourceId 为空时回落 default（避免 ObjectName 出现空值）")
    void blankDataSourceIdFallsBackToDefault() {
        assertThat(new PlanMetrics(null).getDataSourceId()).isEqualTo("default");
        assertThat(new PlanMetrics("").getDataSourceId()).isEqualTo("default");
    }

    // ==================================================================
    // 失败分类
    // ==================================================================

    @Test
    @DisplayName("失败总数等于各分类之和（防止两条累加路径漂移）")
    void failedTotalEqualsSumOfKinds() {
        metrics.planFailed(PlanCollector.FailureKind.PERMISSION_DENIED, 2L);
        metrics.planFailed(PlanCollector.FailureKind.CONNECT_ERROR, 3L);
        metrics.planFailed(PlanCollector.FailureKind.COLLECT_ERROR, 1L);

        long sum = 0L;
        for (Map.Entry<String, Long> e : metrics.getFailedByKind().entrySet()) {
            sum += e.getValue();
        }
        assertThat(metrics.getFailed()).as("总数应为 2+3+1").isEqualTo(6L);
        assertThat(sum).as("分类之和必须等于总数").isEqualTo(metrics.getFailed());
    }

    @Test
    @DisplayName("null 分类归为 UNKNOWN 而不是丢弃（否则分类之和会小于总数）")
    void nullKindIsCountedAsUnknown() {
        metrics.planFailed((PlanCollector.FailureKind) null, 1L);

        assertThat(metrics.getFailed()).isEqualTo(1L);
        assertThat(metrics.getFailedByKind()).containsEntry("UNKNOWN", 1L);
    }

    @Test
    @DisplayName("planFailed(delta) 只加总数，不进分类（与分类入口不重复计数）")
    void plainFailedDoesNotTouchKinds() {
        metrics.planFailed(5L);

        assertThat(metrics.getFailed()).isEqualTo(5L);
        assertThat(metrics.getFailedByKind()).isEmpty();
    }

    @Test
    @DisplayName("失败分类快照是副本：改它不影响内部状态")
    void failedByKindIsSnapshot() {
        metrics.planFailed(PlanCollector.FailureKind.UNEXPECTED, 1L);
        Map<String, Long> snapshot = metrics.getFailedByKind();
        snapshot.put("UNEXPECTED", 999L);

        assertThat(metrics.getFailedByKind()).containsEntry("UNEXPECTED", 1L);
    }

    // ==================================================================
    // 延迟
    // ==================================================================

    @Test
    @DisplayName("无样本时延迟统计为零（不抛除零异常）")
    void emptyLatencyIsZero() {
        assertThat(metrics.getCollectLatencyCount()).isZero();
        assertThat(metrics.getLastCollectLatencyMillis()).isZero();
        assertThat(metrics.getAverageCollectLatencyMillis()).isZero();
        assertThat(metrics.getP95CollectLatencyMillis()).isZero();
    }

    @Test
    @DisplayName("last / avg 反映样本")
    void lastAndAverageReflectSamples() {
        metrics.planCollectLatency(1L);
        metrics.planCollectLatency(3L);
        metrics.planCollectLatency(2L);

        assertThat(metrics.getCollectLatencyCount()).isEqualTo(3L);
        assertThat(metrics.getLastCollectLatencyMillis()).as("最后一条是 2ms").isEqualTo(2L);
        assertThat(metrics.getAverageCollectLatencyMillis()).isEqualTo(2.0d);
    }

    @Test
    @DisplayName("负值按 0 记，不抛异常也不污染统计")
    void negativeLatencyIsClampedToZero() {
        assertThatCode(() -> metrics.planCollectLatency(-5L)).doesNotThrowAnyException();

        assertThat(metrics.getCollectLatencyCount()).isEqualTo(1L);
        assertThat(metrics.getLastCollectLatencyMillis()).isZero();
        assertThat(metrics.getAverageCollectLatencyMillis()).isZero();
    }

    @Test
    @DisplayName("P95 落在样本所在量级：19 个 1ms + 1 个 50ms，P95 仍是 1ms 档")
    void p95IsNotDraggedBySingleOutlier() {
        for (int i = 0; i < 19; i++) {
            metrics.planCollectLatency(1L);
        }
        metrics.planCollectLatency(50L);

        // 95% 分位点是第 19 个样本（升序）=> 1ms 档
        assertThat(metrics.getP95CollectLatencyMillis()).isEqualTo(1L);
    }

    @Test
    @DisplayName("P95 在长尾占多数时抬升到高桶")
    void p95RisesWhenMostSamplesAreSlow() {
        for (int i = 0; i < 5; i++) {
            metrics.planCollectLatency(1L);
        }
        for (int i = 0; i < 15; i++) {
            metrics.planCollectLatency(40L);
        }

        // 95% 分位点落在第 19 个样本 = 40ms 档 -> 上界 55
        assertThat(metrics.getP95CollectLatencyMillis()).isGreaterThanOrEqualTo(40L);
    }

    @Test
    @DisplayName("超大耗时归入溢出桶但仍可读出（不越界）")
    void hugeLatencyDoesNotOverflow() {
        metrics.planCollectLatency(Long.MAX_VALUE / 2L);

        assertThat(metrics.getCollectLatencyCount()).isEqualTo(1L);
        assertThat(metrics.getP95CollectLatencyMillis()).isPositive();
    }

    // ==================================================================
    // JMX
    // ==================================================================

    @Test
    @DisplayName("ObjectName 使用 PlanMetrics 类型段，与审计指标不冲突")
    void objectNameUsesOwnTypeSegment() {
        assertThat(metrics.getObjectName()).isNotNull();
        assertThat(metrics.getObjectName().getDomain()).isEqualTo("whale.audit");
        assertThat(metrics.getObjectName().getKeyProperty("type")).isEqualTo("PlanMetrics");
        // getKeyProperty 返回 ObjectName 规范化后的原样文本：ObjectName.quote("x") => "\"x\""
        assertThat(metrics.getObjectName().getKeyProperty("ds")).isEqualTo("\"" + DS + "\"");
    }

    @Test
    @DisplayName("register() 契约：成功则已注册，失败则降级为 false 且不抛")
    void registerContractHolds() {
        boolean registered = metrics.register();

        if (registered) {
            assertThat(metrics.isRegistered()).isTrue();
        } else {
            assertThat(metrics.isRegistered()).isFalse();
        }
        // 无论如何都不得抛异常：指标注册失败不能成为采集初始化的失败点
        assertThatCode(metrics::register).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("unregister() 未注册时也安全，重复调用安全")
    void unregisterIsSafeWhenNotRegistered() {
        assertThatCode(() -> {
            metrics.unregister();
            metrics.unregister();
        }).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("register 后 unregister 能清理干净")
    void registerThenUnregisterCleansUp() {
        metrics.register();
        metrics.unregister();

        assertThat(metrics.isRegistered()).isFalse();
    }

    // ==================================================================
    // 周期日志
    // ==================================================================

    @Test
    @DisplayName("logSummary 输出一行汇总且不含 SQL 文本")
    void logSummaryWritesOneLineWithoutSql() {
        ListAppender<ILoggingEvent> appender = attach(PlanMetrics.class);
        try {
            metrics.planSubmitted(10L);
            metrics.planSampled(4L);
            metrics.planSucceeded(4L);
            metrics.logSummary();

            List<ILoggingEvent> infos = filterLevel(appender, Level.INFO);
            assertThat(infos).as("应输出一行汇总").hasSize(1);
            String line = infos.get(0).getFormattedMessage();
            assertThat(line).contains("submitted=10");
            assertThat(line).contains("sampled=4");
            assertThat(line).doesNotContain("SELECT");
        } finally {
            detach(PlanMetrics.class, appender);
        }
    }

    @Test
    @DisplayName("丢弃率超过 10% 时给出告警")
    void highDropRateWarns() {
        ListAppender<ILoggingEvent> appender = attach(PlanMetrics.class);
        try {
            metrics.planSubmitted(10L);
            metrics.planDropped(3L);
            metrics.logSummary();

            assertThat(filterLevel(appender, Level.WARN)).as("30% 丢弃率应告警").isNotEmpty();
        } finally {
            detach(PlanMetrics.class, appender);
        }
    }

    @Test
    @DisplayName("丢弃率正常时不告警（避免噪声淹没真问题）")
    void lowDropRateDoesNotWarn() {
        ListAppender<ILoggingEvent> appender = attach(PlanMetrics.class);
        try {
            metrics.planSubmitted(100L);
            metrics.planDropped(1L);
            metrics.logSummary();

            assertThat(filterLevel(appender, Level.WARN)).isEmpty();
        } finally {
            detach(PlanMetrics.class, appender);
        }
    }

    @Test
    @DisplayName("无提交时不告警也不除零")
    void noSubmissionsDoesNotWarn() {
        ListAppender<ILoggingEvent> appender = attach(PlanMetrics.class);
        try {
            metrics.logSummary();

            assertThat(filterLevel(appender, Level.WARN)).isEmpty();
        } finally {
            detach(PlanMetrics.class, appender);
        }
    }

    @Test
    @DisplayName("周期日志启动/停止幂等")
    void summaryLogLifecycleIsIdempotent() {
        assertThatCode(() -> {
            metrics.startSummaryLog();
            metrics.startSummaryLog();
            metrics.stopSummaryLog();
            metrics.stopSummaryLog();
        }).doesNotThrowAnyException();
    }

    // ==================================================================
    // 辅助
    // ==================================================================

    private static ListAppender<ILoggingEvent> attach(Class<?> type) {
        Logger logger = (Logger) LoggerFactory.getLogger(type);
        ListAppender<ILoggingEvent> appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        return appender;
    }

    private static void detach(Class<?> type, ListAppender<ILoggingEvent> appender) {
        ((Logger) LoggerFactory.getLogger(type)).detachAppender(appender);
    }

    private static List<ILoggingEvent> filterLevel(ListAppender<ILoggingEvent> appender, Level level) {
        return appender.list.stream().filter(e -> e.getLevel() == level).collect(java.util.stream.Collectors.toList());
    }
}
