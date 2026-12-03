package io.github.boyingliu01.whaleaudit.metrics;

import io.github.boyingliu01.whaleaudit.api.AttributionMetricsSink;
import io.github.boyingliu01.whaleaudit.api.MarkingMetricsSink;

import java.lang.management.ManagementFactory;
import java.util.concurrent.atomic.AtomicLong;

import javax.management.MBeanServer;
import javax.management.ObjectName;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 归因与染色的运行指标（JMX 可读）。
 *
 * <p><b>为什么归因需要指标</b>：归因是「看不见收益」的能力 —— 它不改变任何审计结论，
 * 只是让日志多一个字段。没有指标就无法回答三个关键问题：
 * <ol>
 *   <li>归因到底成功了没有？（{@code unknownCount} 高说明栈里全是框架帧，配置或代码结构有问题）</li>
 *   <li>抓栈开销有多大？（{@code stackCaptureCount} × 单次耗时）</li>
 *   <li>染色被拦了多少？（{@code highEntropyRejectedCount} 非零说明有人注入了每请求变化的值）</li>
 * </ol>
 *
 * <p><b>全部用原子计数器</b>：这些指标在业务线程里更新，必须是无锁的。
 * 计数最终一致即可，不需要跨字段的强一致性。
 *
 * <p><b>JMX 注册 fail-open</b>：注册失败（权限 / ObjectName 冲突 / 实现类不合规）只记 WARN，
 * 不阻断审计主流程——与 {@code AuditMetrics} / {@code GovernanceController} 同一约定。
 * 归因与染色本身不依赖 JMX，指标看不见不等于能力不能用。
 */
public final class AttributionMetrics implements AttributionMetricsSink, MarkingMetricsSink, AttributionMXBean {

    private static final Logger LOG = LoggerFactory.getLogger(AttributionMetrics.class);

    /** JMX 标识前缀；与 Metrics / Governance / PlanMetrics 共享 whale.audit 域。 */
    private static final String OBJECT_NAME_PREFIX = "whale.audit:type=Attribution,ds=";

    private final String dataSourceId;
    private final ObjectName objectName;

    private final AtomicLong stackCaptureCount = new AtomicLong();
    private final AtomicLong stackCaptureNanosTotal = new AtomicLong();
    private final AtomicLong cacheHitCount = new AtomicLong();
    private final AtomicLong unknownCount = new AtomicLong();
    private final AtomicLong errorCount = new AtomicLong();

    private final AtomicLong markedCount = new AtomicLong();
    private final AtomicLong skippedDisabledCount = new AtomicLong();
    private final AtomicLong skippedDialectCount = new AtomicLong();
    private final AtomicLong skippedNonSelectCount = new AtomicLong();

    /** issue #28：解析失败导致跳过染色的次数（与 NON_SELECT 分开）。 */
    private final AtomicLong skippedUnparsableCount = new AtomicLong();
    private final AtomicLong alreadyMarkedCount = new AtomicLong();
    private final AtomicLong highEntropyRejectedCount = new AtomicLong();
    private final AtomicLong invalidTextCount = new AtomicLong();

    /**
     * @param dataSourceId 数据源标识，用于 ObjectName 区分多数据源；空/null 归一为 {@code default}
     *                     （与 {@code AuditMetrics} 一致，避免出现 {@code ds=""} 这种不可读的 ObjectName）
     */
    public AttributionMetrics(String dataSourceId) {
        this.dataSourceId = dataSourceId == null || dataSourceId.isEmpty() ? "default" : dataSourceId;
        ObjectName name = null;
        try {
            name = new ObjectName(OBJECT_NAME_PREFIX + ObjectName.quote(this.dataSourceId));
        } catch (Exception e) {
            // 理论不可达（quote 后必合法）；保底走 null，register 时降级为不暴露 JMX
            name = null;
        }
        this.objectName = name;
    }

    // ---- JMX 生命周期 ----

    /**
     * 注册到平台 MBeanServer。
     *
     * @return true 注册成功；false 已存在/权限不足/实现类不合规——调用方应视为「指标不可见」而非错误
     */
    public boolean register() {
        if (objectName == null) {
            return false;
        }
        try {
            MBeanServer server = ManagementFactory.getPlatformMBeanServer();
            if (server.isRegistered(objectName)) {
                if (LOG.isWarnEnabled()) {
                    LOG.warn("whaleAudit 归因指标 MBean 已注册（ObjectName 冲突），本次不再注册: {}", objectName);
                }
                return false;
            }
            server.registerMBean(this, objectName);
            return true;
        } catch (Exception e) {
            if (LOG.isWarnEnabled()) {
                LOG.warn("whaleAudit 归因指标 JMX 注册失败（不影响归因与染色）: {}", e.toString());
            }
            return false;
        }
    }

    /** 注销（幂等）；destroy / 初始化失败路径调用。 */
    public synchronized void unregister() {
        if (objectName == null) {
            return;
        }
        try {
            MBeanServer server = ManagementFactory.getPlatformMBeanServer();
            if (server.isRegistered(objectName)) {
                server.unregisterMBean(objectName);
            }
        } catch (Exception e) {
            if (LOG.isDebugEnabled()) {
                LOG.debug("whaleAudit 归因指标 JMX 注销失败（已忽略）: {}", e.toString());
            }
        }
    }

    public ObjectName getObjectName() {
        return objectName;
    }

    // ---- AttributionResolver.AttributionMetricsSink ----

    @Override
    public void onStackCaptured(long nanos) {
        stackCaptureCount.incrementAndGet();
        if (nanos > 0) {
            stackCaptureNanosTotal.addAndGet(nanos);
        }
    }

    @Override
    public void onCacheHit() {
        cacheHitCount.incrementAndGet();
    }

    @Override
    public void onUnknown() {
        unknownCount.incrementAndGet();
    }

    @Override
    public void onError(Throwable t) {
        errorCount.incrementAndGet();
    }

    // ---- SqlMarking.MarkingMetricsSink ----

    @Override
    public void onMarked() {
        markedCount.incrementAndGet();
    }

    @Override
    public void onSkippedDisabled() {
        skippedDisabledCount.incrementAndGet();
    }

    @Override
    public void onSkippedDialect() {
        skippedDialectCount.incrementAndGet();
    }

    @Override
    public void onSkippedNonSelect() {
        skippedNonSelectCount.incrementAndGet();
    }

    @Override
    public void onAlreadyMarked() {
        alreadyMarkedCount.incrementAndGet();
    }

    @Override
    public void onHighEntropyRejected() {
        highEntropyRejectedCount.incrementAndGet();
    }

    @Override
    public void onInvalidText() {
        invalidTextCount.incrementAndGet();
    }

    // ---- 只读访问器（JMX 属性）----

    /** 抓栈次数 */
    public long getStackCaptureCount() {
        return stackCaptureCount.get();
    }

    /** 抓栈总耗时（纳秒） */
    public long getStackCaptureNanosTotal() {
        return stackCaptureNanosTotal.get();
    }

    /**
     * 平均单次抓栈耗时（微秒）；未抓过栈时为 0。
     *
     * <p>用整数微秒而非浮点，因为 JMX 属性用 double 在部分监控系统里会被格式化得很丑，
     * 而微秒精度对「判断是否在 4.4us 量级」已经足够。
     */
    public long getStackCaptureAvgMicros() {
        long count = stackCaptureCount.get();
        if (count == 0) {
            return 0L;
        }
        return stackCaptureNanosTotal.get() / count / 1000L;
    }

    /** 归因缓存命中次数 */
    public long getCacheHitCount() {
        return cacheHitCount.get();
    }

    /** 无法归因次数（栈中无业务帧） */
    public long getUnknownCount() {
        return unknownCount.get();
    }

    /** 归因/染色内部异常次数（fail-open 次数） */
    public long getErrorCount() {
        return errorCount.get();
    }

    /** 实际染色次数 */
    public long getMarkedCount() {
        return markedCount.get();
    }

    /** 因染色总开关关闭而跳过次数 */
    public long getSkippedDisabledCount() {
        return skippedDisabledCount.get();
    }

    /** 因方言不在白名单而跳过次数 */
    public long getSkippedDialectCount() {
        return skippedDialectCount.get();
    }

    /** 因非 SELECT 语句而跳过次数 */
    public long getSkippedNonSelectCount() {
        return skippedNonSelectCount.get();
    }

    /** issue #28：解析失败单独计数，不并进 NON_SELECT / invalidText。 */
    @Override
    public void onUnparsable() {
        skippedUnparsableCount.incrementAndGet();
    }

    @Override
    public long getSkippedUnparsableCount() {
        return skippedUnparsableCount.get();
    }

    /** 因已染色（幂等）而跳过次数 */
    public long getAlreadyMarkedCount() {
        return alreadyMarkedCount.get();
    }

    /** 因高熵值拒绝染色次数 */
    public long getHighEntropyRejectedCount() {
        return highEntropyRejectedCount.get();
    }

    /** 因归因文本非法/不可用而跳过次数 */
    public long getInvalidTextCount() {
        return invalidTextCount.get();
    }

    @Override
    public String toString() {
        return "AttributionMetrics{stackCapture=" + stackCaptureCount.get()
                + ", avgMicros=" + getStackCaptureAvgMicros()
                + ", cacheHit=" + cacheHitCount.get()
                + ", unknown=" + unknownCount.get()
                + ", marked=" + markedCount.get()
                + ", skippedDisabled=" + skippedDisabledCount.get()
                + ", skippedDialect=" + skippedDialectCount.get()
                + ", skippedNonSelect=" + skippedNonSelectCount.get()
                + ", skippedUnparsable=" + skippedUnparsableCount.get()
                + ", alreadyMarked=" + alreadyMarkedCount.get()
                + ", highEntropyRejected=" + highEntropyRejectedCount.get()
                + ", invalidText=" + invalidTextCount.get()
                + ", errors=" + errorCount.get() + '}';
    }
}
