package io.github.boyingliu01.whaleaudit.metrics;

import io.github.boyingliu01.whaleaudit.api.ViolationLevel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import javax.management.MBeanServer;
import javax.management.ObjectInstance;
import javax.management.ObjectName;
import java.lang.management.ManagementFactory;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * AuditMetrics 单测：计数器累积、JMX 注册/注销/冲突降级、周期汇总日志。
 */
class AuditMetricsTest {

    private final MBeanServer mbs = ManagementFactory.getPlatformMBeanServer();

    @AfterEach
    void cleanup() throws Exception {
        Set<ObjectInstance> beans = mbs.queryMBeans(new ObjectName("whale.audit:*"), null);
        for (ObjectInstance b : beans) {
            mbs.unregisterMBean(b.getObjectName());
        }
    }

    @Test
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
    void registerAndUnregisterJmx() throws Exception {
        AuditMetrics m = new AuditMetrics("ds-alpha");
        assertThat(m.register()).isTrue();
        ObjectName expected = new ObjectName("whale.audit:type=Metrics,ds=" + ObjectName.quote("ds-alpha"));
        assertThat(mbs.isRegistered(expected)).isTrue();

        // MBean 属性可读（MXBean 映射）
        assertThat(mbs.getAttribute(expected, "TotalEvaluations")).isEqualTo(0L);

        m.unregister();
        assertThat(mbs.isRegistered(expected)).isFalse();
        // 重复注销不抛异常
        m.unregister();
    }

    @Test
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
    void summaryLogEmitsSingleLine() {
        AuditMetrics m = new AuditMetrics("default");
        m.incTotalEvaluations();
        m.incParseFail();
        m.logSummary();
        // 不抛异常即通过；日志文本由集成层（logback appender）按需断言
    }
}
