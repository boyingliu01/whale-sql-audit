package io.github.boyingliu01.whaleaudit.metrics;

import io.github.boyingliu01.whaleaudit.api.ViolationLevel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.management.MBeanServer;
import javax.management.ObjectInstance;
import javax.management.ObjectName;
import java.lang.management.ManagementFactory;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * AuditMetrics 单测：计数器累积、JMX 注册/注销/冲突降级、周期汇总日志。
 *
 * <h3>本类的取舍：不为覆盖率写测试</h3>
 * <p>{@code objectName == null} 的分支是<b>不可达</b>的——{@code ObjectName.quote()}
 * 保证构造出的名字必然合法，注释也写明「理论不可达」。要覆盖它只能用反射改 final 字段，
 * 那测的是反射而不是行为，所以这里<b>刻意不测</b>。覆盖率数字低一点，
 * 好过用一个假测试把不可达代码画成绿色。</p>
 */
class AuditMetricsTest { // NOPMD UseUtilityClass JUnit 测试类须可实例化且非 final

    private final MBeanServer mbs = ManagementFactory.getPlatformMBeanServer();

    @AfterEach
    void cleanup() throws Exception {
        Set<ObjectInstance> beans = mbs.queryMBeans(new ObjectName("whale.audit:*"), null);
        for (ObjectInstance b : beans) {
            mbs.unregisterMBean(b.getObjectName());
        }
    }

    @Test
    @DisplayName("所有计数器独立累积，违规按 ruleId|level 分组")
    void countersAccumulate() {
        AuditMetrics m = new AuditMetrics("default");
        m.incTotalEvaluations();
        m.incTotalEvaluations();
        m.incTotalEvaluations();
        m.incViolation("WH002", ViolationLevel.WARN);
        m.incViolation("WH002", ViolationLevel.WARN);
        m.incViolation("WH001", ViolationLevel.ERROR);
        m.incShadow();
        m.incBlocked();
        m.incParseFail();
        m.incParseRecovered();
        m.incCallbackCoverageGap();
        m.incNegativeCacheHit();
        m.incCacheHit();
        m.incCacheMiss();
        m.incCacheEviction();
        m.incInternalError();
        m.onUnknownNode("SQLAggregateExpr");
        m.onUnknownNode("SQLAggregateExpr");

        assertThat(m.getTotalEvaluations()).isEqualTo(3);
        assertThat(m.getViolationCounts())
                .containsEntry("WH002|WARN", 2L)
                .containsEntry("WH001|ERROR", 1L);
        assertThat(m.getShadowCount()).isEqualTo(1);
        assertThat(m.getBlockedCount()).isEqualTo(1);
        assertThat(m.getParseFailCount()).isEqualTo(1);
        assertThat(m.getParseRecoveredCount()).isEqualTo(1);
        assertThat(m.getParseFailRate()).isEqualTo(1.0 / 3.0);
        assertThat(m.getCallbackCoverageGapCount()).isEqualTo(1);
        assertThat(m.getNegativeCacheHits()).isEqualTo(1);
        assertThat(m.getCacheHits()).isEqualTo(1);
        assertThat(m.getCacheMisses()).isEqualTo(1);
        assertThat(m.getCacheEvictions()).isEqualTo(1);
        assertThat(m.getInternalErrorCount()).isEqualTo(1);
        assertThat(m.getUnknownNodeCounts()).containsEntry("SQLAggregateExpr", 2L);
    }

    @Test
    @DisplayName("空/ null dataSourceId 归一化为 default，不产生空 ObjectName 段")
    void blankDataSourceIdFallsBackToDefault() {
        assertThat(new AuditMetrics(null).getDataSourceId()).isEqualTo("default");
        assertThat(new AuditMetrics("").getDataSourceId()).isEqualTo("default");
        assertThat(new AuditMetrics("ds-x").getDataSourceId()).isEqualTo("ds-x");
    }

    @Test
    @DisplayName("parseFailRate 在无评估时返回 0，不产生除零")
    void parseFailRateIsZeroWhenNoEvaluations() {
        AuditMetrics m = new AuditMetrics("default");
        // 未调用 incTotalEvaluations：分母为 0，必须返回 0 而不是 NaN/Infinity
        assertThat(m.getParseFailRate()).isEqualTo(0.0);
    }

    @Test
    @DisplayName("JMX 注册后可读属性，注销后消失，重复注销不抛异常")
    void registerAndUnregisterJmx() throws Exception {
        AuditMetrics m = new AuditMetrics("ds-alpha");
        assertThat(m.register()).isTrue();
        ObjectName expected = new ObjectName("whale.audit:type=Metrics,ds=" + ObjectName.quote("ds-alpha"));
        assertThat(mbs.isRegistered(expected)).isTrue();

        // MBean 属性可读（MXBean 映射）
        assertThat(mbs.getAttribute(expected, "TotalEvaluations")).isEqualTo(0L);

        m.unregister();
        assertThat(mbs.isRegistered(expected)).isFalse();
        // 重复注销不抛异常（容器停止路径会调两次）
        m.unregister();
    }

    @Test
    @DisplayName("ObjectName 冲突时降级为仅周期日志，计数器仍可用")
    void registerConflictDegradesGracefully() {
        AuditMetrics first = new AuditMetrics("same-ds");
        AuditMetrics second = new AuditMetrics("same-ds");
        assertThat(first.register()).isTrue();
        // ObjectName 冲突 → 返回 false 降级为仅周期日志，不抛异常
        assertThat(second.register()).isFalse();
        // 降级后计数器仍可用
        second.incTotalEvaluations();
        assertThat(second.getTotalEvaluations()).isEqualTo(1);
        first.unregister();
    }

    @Test
    @DisplayName("注销一个从未注册的实例不抛异常（未注册即跳过）")
    void unregisterWhenNotRegisteredIsNoOp() {
        AuditMetrics m = new AuditMetrics("never-registered");
        // 没调 register() 直接 unregister()：内部 isRegistered 为 false，走「跳过」分支
        assertThatCode(m::unregister).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("注销被别人抢先移除的实例不抛异常（注册后外部 unregister）")
    void unregisterAfterExternalRemovalIsTolerated() throws Exception {
        AuditMetrics m = new AuditMetrics("externally-removed");
        assertThat(m.register()).isTrue();
        ObjectName name = new ObjectName(
                "whale.audit:type=Metrics,ds=" + ObjectName.quote("externally-removed"));
        // 外部先移除，模拟容器/运维侧抢先注销
        mbs.unregisterMBean(name);

        assertThatCode(m::unregister).doesNotThrowAnyException();
        assertThat(mbs.isRegistered(name)).isFalse();
    }

    @Test
    @DisplayName("周期汇总日志：启动可重复调用（幂等），停止未启动的实例不抛异常")
    void summaryLogLifecycleIsIdempotent() {
        AuditMetrics m = new AuditMetrics("default");
        try {
            m.startSummaryLog();
            // 第二次调用走 scheduler != null 的早退分支，不得创建第二个线程
            assertThatCode(m::startSummaryLog).doesNotThrowAnyException();
        } finally {
            m.stopSummaryLog();
        }
        // 再停一次：scheduler 已为 null，走空分支，不得抛异常
        assertThatCode(m::stopSummaryLog).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("停止一个从未启动的实例不抛异常")
    void stopSummaryLogWithoutStartIsNoOp() {
        AuditMetrics m = new AuditMetrics("default");
        assertThatCode(m::stopSummaryLog).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("周期任务抛异常不会杀死后续调度（fail-open）")
    void failOpenTaskSurvivesThrowingTask() {
        // SummaryLogSupport 的 FailOpenTask 把异常吞掉并记 DEBUG：
        // 若这里抛出去，ScheduledExecutor 会静默取消后续所有周期执行，
        // 表现为「跑一阵子后汇总日志不再出现」—— 这种失效最难排查。
        java.util.concurrent.atomic.AtomicInteger runs = new java.util.concurrent.atomic.AtomicInteger();
        Runnable explosive = new Runnable() {
            @Override
            public void run() {
                runs.incrementAndGet();
                throw new IllegalStateException("boom");
            }
        };
        Runnable wrapped = SummaryLogSupport.failOpenPeriodicTask(explosive, "test-summary");

        assertThatCode(wrapped::run).doesNotThrowAnyException();
        assertThat(runs.get()).isEqualTo(1);
        // 再跑一次仍会执行：说明异常没有破坏任务本身
        assertThatCode(wrapped::run).doesNotThrowAnyException();
        assertThat(runs.get()).isEqualTo(2);
    }

    @Test
    @DisplayName("汇总日志可立即输出一次（不抛异常即为通过）")
    void summaryLogEmitsSingleLine() {
        AuditMetrics m = new AuditMetrics("default");
        m.incTotalEvaluations();
        m.incParseFail();
        assertThatCode(m::logSummary).doesNotThrowAnyException();
        // 日志文本由集成层（logback appender）按需断言
    }

    // ---------- REQ-004：例外命中 / 过期计数（按 ruleId，与违规计数互斥） ----------

    @Test
    @DisplayName("例外命中/过期计数按 ruleId 独立累积，不混入违规计数")
    void exemptionCountersAccumulateByRuleId() {
        AuditMetrics m = new AuditMetrics("default");
        m.incExemptionHit("WH001");
        m.incExemptionHit("WH001");
        m.incExemptionHit("WH002");
        m.incExemptionExpired("WH001");
        m.incExemptionExpired("WH001");
        m.incExemptionExpired("WH003");
        // 正常违规计数不受影响（互斥：命中例外的违规不走 incViolation）
        m.incViolation("WH004", ViolationLevel.WARN);

        assertThat(m.getExemptionHits())
                .containsEntry("WH001", 2L)
                .containsEntry("WH002", 1L);
        assertThat(m.getExemptionExpired())
                .containsEntry("WH001", 2L)
                .containsEntry("WH003", 1L);
        assertThat(m.getViolationCounts()).containsEntry("WH004|WARN", 1L);
        // 例外计数绝不混入违规计数（否则「豁免」会被误读成「违规」）
        assertThat(m.getViolationCounts()).doesNotContainKey("WH001");
    }

    @Test
    @DisplayName("例外计数初始为空快照（未命中时不产生空键）")
    void exemptionCountersStartEmpty() {
        AuditMetrics m = new AuditMetrics("default");
        assertThat(m.getExemptionHits()).isEmpty();
        assertThat(m.getExemptionExpired()).isEmpty();
    }

    @Test
    @DisplayName("JMX 注册后 ExemptionHits/ExemptionExpired 属性可读")
    void exemptionCountersReadableViaJmx() throws Exception {
        AuditMetrics m = new AuditMetrics("ds-exemption");
        m.incExemptionHit("WH001");
        m.incExemptionExpired("WH002");
        assertThat(m.register()).isTrue();
        ObjectName name = new ObjectName("whale.audit:type=Metrics,ds=" + ObjectName.quote("ds-exemption"));
        // MXBean 把 Map<String,Long> 映射为 TabularData，属性存在且可读即证明已暴露到运维面
        assertThat(mbs.getAttribute(name, "ExemptionHits")).isNotNull();
        assertThat(mbs.getAttribute(name, "ExemptionExpired")).isNotNull();
        m.unregister();
    }

    // ---------- issue #71：例外台账健康度（JMX 暴露 + 陈旧判据） ----------

    @Test
    @DisplayName("issue #71：未接线时属性返回中性值，不抛异常（MBean 属性读取失败比数值异常更糟）")
    void exemptionHealthUnwiredIsNeutral() {
        AuditMetrics m = new AuditMetrics("unwired");
        assertThat(m.getExemptionLoadFailureCount()).isZero();
        assertThat(m.getLastExemptionSuccessEpochMillis()).isZero();
        assertThat(m.getLastExemptionSuccessAgeMillis())
                .as("从未成功 → -1（无从比较），而不是一个巨大的年龄")
                .isEqualTo(-1L);
        assertThat(m.getExemptionEntryCount()).isZero();
        assertThat(m.getExemptionHealth()).isEqualTo("NEVER_LOADED");
    }

    @Test
    @DisplayName("issue #71：供给函数抛异常时回落中性值（fail-soft，保住其它属性可读）")
    void exemptionHealthSuppliersFailSoft() {
        AuditMetrics m = new AuditMetrics("boom",
                () -> {
                    throw new IllegalStateException("supplier exploded");
                },
                () -> {
                    throw new IllegalStateException("supplier exploded");
                },
                () -> {
                    throw new IllegalStateException("supplier exploded");
                },
                () -> {
                    throw new IllegalStateException("supplier exploded");
                });

        assertThat(m.getExemptionLoadFailureCount()).isZero();
        assertThat(m.getExemptionHealth()).isEqualTo("NEVER_LOADED");
    }

    @Test
    @DisplayName("issue #71：四种健康度状态各自由对应条件触发")
    void exemptionHealthClassification() {
        long now = System.currentTimeMillis();
        long sevenDays = AuditMetrics.DEFAULT_STALE_THRESHOLD_HOURS * 3_600_000L;

        // OK：刚成功 + 有条目
        assertThat(new AuditMetrics("ok", () -> 0L, () -> now, () -> 3L, () -> 0L).getExemptionHealth())
                .isEqualTo("OK");
        // STALE：成功时间早于阈值（长时间停留在 last-good 旧内容）
        assertThat(new AuditMetrics("stale", () -> 5L, () -> now - sevenDays - 60_000L, () -> 3L, () -> 0L)
                .getExemptionHealth())
                .isEqualTo("STALE");
        // ALL_FAILING：成功过但当前无生效条目
        assertThat(new AuditMetrics("empty", () -> 0L, () -> now, () -> 0L, () -> 0L).getExemptionHealth())
                .isEqualTo("ALL_FAILING");
        // NEVER_LOADED：当前路径从未成功
        assertThat(new AuditMetrics("never", () -> 9L, () -> 0L, () -> 0L, () -> 0L).getExemptionHealth())
                .isEqualTo("NEVER_LOADED");
    }

    @Test
    @DisplayName("issue #71：陈旧阈值可配，非法值保留默认（观测口径不因手误改变系统行为）")
    void staleThresholdIsConfigurable() {
        AuditMetrics m = new AuditMetrics("threshold");
        assertThat(m.getStaleThresholdMillis())
                .isEqualTo(AuditMetrics.DEFAULT_STALE_THRESHOLD_HOURS * 3_600_000L);

        m.setStaleThresholdHours(2L);
        assertThat(m.getStaleThresholdMillis()).isEqualTo(2L * 3_600_000L);

        m.setStaleThresholdHours(0L);
        m.setStaleThresholdHours(-5L);
        assertThat(m.getStaleThresholdMillis())
                .as("非正值忽略，保留上一次有效值")
                .isEqualTo(2L * 3_600_000L);
    }

    @Test
    @DisplayName("issue #71：健康度属性真的能经 JMX 读到（不只 getter 存在）")
    void exemptionHealthReadableViaJmx() throws Exception {
        long now = System.currentTimeMillis();
        AuditMetrics m = new AuditMetrics("health-jmx", () -> 2L, () -> now, () -> 1L, () -> 0L);
        assertThat(m.register()).isTrue();
        try {
            MBeanServer mbs = ManagementFactory.getPlatformMBeanServer();
            ObjectName name = m.getObjectName();
            assertThat(mbs.getAttribute(name, "ExemptionHealth"))
                    .as("健康度粗判必须作为 JMX 属性可读，否则看板拿不到")
                    .isEqualTo("OK");
            assertThat(mbs.getAttribute(name, "ExemptionLoadFailureCount")).isEqualTo(2L);
            assertThat(mbs.getAttribute(name, "ExemptionEntryCount")).isEqualTo(1);
            assertThat(mbs.getAttribute(name, "StaleThresholdMillis"))
                    .isEqualTo(AuditMetrics.DEFAULT_STALE_THRESHOLD_HOURS * 3_600_000L);
            assertThat(mbs.getAttribute(name, "LastExemptionSuccessAgeMillis"))
                    .as("刚成功 → 年龄是一个小的非负数")
                    .isInstanceOf(Long.class);
        } finally {
            m.unregister();
        }
    }
}
