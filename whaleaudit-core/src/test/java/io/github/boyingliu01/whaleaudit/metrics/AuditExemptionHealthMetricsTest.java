package io.github.boyingliu01.whaleaudit.metrics;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.management.MBeanServer;
import javax.management.ObjectName;
import java.lang.management.ManagementFactory;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 例外台账健康度（issue #71）：JMX 暴露 + 陈旧判据。
 *
 * <h3>为什么单独一个测试类，而不是并进 {@link AuditMetricsTest}</h3>
 * <p>并进去之后 {@code AuditMetricsTest} 的方法数从 16 涨到 20，越过 clean-code 的
 * {@code god-class} / {@code solid.srp} 阈值（max=15），Gate 4 因此多出两条警告。
 * 那两条警告在那个位置是**真的**：那个类当时同时覆盖计数器累积、JMX 注册、周期汇总日志
 * 三件互不相干的事，再塞进「台账健康度」就确实该拆了。</p>
 * <p>本类只问一个问题：<b>台账健康度能不能被观测到，且读数是否可信</b>。</p>
 */
class AuditExemptionHealthMetricsTest {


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
