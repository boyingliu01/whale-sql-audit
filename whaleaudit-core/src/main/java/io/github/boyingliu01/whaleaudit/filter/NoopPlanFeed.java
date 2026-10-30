package io.github.boyingliu01.whaleaudit.filter;

import com.alibaba.druid.DbType;

/**
 * {@link PlanFeed#noop()} 的单例实现：未启用采集时的空操作供给。
 *
 * <h3>为什么单独成文件而不是接口里的嵌套类</h3>
 * <p>与 {@code NoopPlanMetricsSink} 同理：Checkstyle {@code InterfaceIsType} 不允许在接口里堆实现；
 * 独立成 {@code final} 类并暴露 {@code INSTANCE} 常量，JIT 才能把「关闭态没有采集」优化成真正的零成本。</p>
 *
 * <p>无状态、线程安全，可全进程共享。</p>
 */
final class NoopPlanFeed implements PlanFeed {

    /** 进程内唯一实例（无状态，无需多例）。 */
    static final NoopPlanFeed INSTANCE = new NoopPlanFeed();

    private NoopPlanFeed() {
        // 单例：只允许通过 INSTANCE 取得
    }

    @Override
    public boolean isEnabled() {
        return false;
    }

    @Override
    public void submit(String rawSql, String contentDigest, DbType dbType, String configVersion) {
        // 有意为空：关闭态不采集，连 SQL 摘要都不算（零状态变化）
    }
}
