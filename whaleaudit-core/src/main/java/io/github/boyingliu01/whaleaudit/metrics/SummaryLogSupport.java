package io.github.boyingliu01.whaleaudit.metrics;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

/**
 * 周期汇总日志的<b>公共装配</b>：daemon 线程工厂 + fail-open 的周期任务。
 *
 * <h3>为什么把这段抽成共享类</h3>
 * <p>{@link AuditMetrics} 与 {@code PlanMetrics} 各自持有一个「每 N 分钟打一条汇总日志」的
 * 调度线程，两者的装配代码除日志文案外完全相同。它们原先各自内联了
 * 匿名 {@link ThreadFactory} 与匿名 {@link Runnable}，导致两个问题：</p>
 * <ol>
 *   <li><b>可读性</b>：{@code scheduleWithFixedDelay} 的调用里嵌了三层匿名类，
 *       {@code startSummaryLog()} 的缩进深度达到 5 层，被 Gate 4 的
 *       {@code clean-code.deep-nesting} 判为过深 —— 而这段代码本该只有
 *       「建线程池 + 排任务」两步；</li>
 *   <li><b>一致性风险</b>：daemon 标志、异常兜底、周期单位这三件事必须在两个实现里
 *       一致。任一实现漏了 {@code setDaemon(true)}，指标线程就会阻止 JVM 退出
 *       —— 这是只在生产停机时才会暴露的故障。</li>
 * </ol>
 *
 * <h3>为什么周期任务必须自己吞掉 Throwable</h3>
 * <p>{@code ScheduledExecutorService.scheduleWithFixedDelay} 的语义是：任务抛出一次异常，
 * <b>后续所有执行都会被取消</b>（且异常被吞进 {@code Future}，不留痕迹）。如果汇总日志
 * 因为某个格式串写错而抛了 {@code NullPointerException}，表现就是「指标日志打了一次就再也不出现」，
 * 运维会以为服务安静下来了。因此这里必须捕获 {@link Throwable} 并降级为 DEBUG ——
 * 那是「日志打不出来」而不是「指标算错了」，不值得用 ERROR 惊动告警。</p>
 */
public final class SummaryLogSupport {

    private static final Logger LOG = LoggerFactory.getLogger(SummaryLogSupport.class);

    /** 周期汇总日志间隔（分钟），两个指标实现共用同一节奏，便于日志并排阅读。 */
    public static final long SUMMARY_PERIOD_MINUTES = 5;

    private SummaryLogSupport() {
    }

    /**
     * daemon 线程工厂：线程名由调用方指定，便于在 jstack 里区分是哪个指标在跑。
     *
     * @param threadName 线程名（如 {@code whale-audit-metrics-summary}）
     * @return 线程工厂
     */
    public static ThreadFactory daemonThreadFactory(final String threadName) {
        return new ThreadFactory() {
            @Override
            public Thread newThread(Runnable runnable) {
                Thread thread = new Thread(runnable, threadName);
                // daemon：指标线程绝不阻止 JVM 退出
                thread.setDaemon(true);
                return thread;
            }
        };
    }

    /**
     * 把「打一次汇总日志」包装成 fail-open 的周期任务。
     *
     * @param task       实际的汇总动作（不可抛异常，但被兜底保护）
     * @param description 日志文案里用于区分来源的描述（如 {@code metrics} / {@code 采集指标}）
     * @return 可交给 {@code scheduleWithFixedDelay} 的任务
     */
    public static Runnable failOpenPeriodicTask(final Runnable task, final String description) {
        return new FailOpenTask(task, description);
    }


    /**
     * 周期与单位（供 {@code scheduleWithFixedDelay} 使用：初始延迟 = 周期）。
     *
     * @return 周期数值
     */
    public static long periodMinutes() {
        return SUMMARY_PERIOD_MINUTES;
    }

    /**
     * 调度时间单位。
     *
     * @return {@link TimeUnit#MINUTES}
     */
    public static TimeUnit periodUnit() {
        return TimeUnit.MINUTES;
    }
    /**
     * fail-open 的周期任务实现。
     *
     * <p>做成命名类而不是匿名 {@link Runnable}：匿名类让 {@link #failOpenPeriodicTask} 的
     * 缩进达到 5 层（方法 → 匿名类 → 方法 → try → if），而这段代码其实只做两件事
     * （跑任务、异常时降级为 DEBUG）。命名之后兜底逻辑一眼可见，
     * 也不会在后续改动中被顺手删掉。</p>
     */
    private static final class FailOpenTask implements Runnable {

        private final Runnable task;
        private final String description;

        FailOpenTask(Runnable task, String description) {
            this.task = task;
            this.description = description;
        }

        @Override
        public void run() {
            try {
                task.run();
            } catch (Throwable t) { // NOPMD AvoidCatchingThrowable 周期任务必须自保，否则一次异常会静默杀死后续所有汇总
                debugIgnore(t);
            }
        }

        private void debugIgnore(Throwable t) {
            if (LOG.isDebugEnabled()) {
                LOG.debug("whaleAudit {} 周期汇总日志异常（已忽略）: {}", description, t.toString());
            }
        }
    }
}
