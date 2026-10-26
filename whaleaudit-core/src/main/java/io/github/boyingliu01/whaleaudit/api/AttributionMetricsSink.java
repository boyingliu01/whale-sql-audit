package io.github.boyingliu01.whaleaudit.api;

/**
 * 归因指标汇点：归因解析器把运行事件上报给指标实现，但<b>不依赖</b>指标实现。
 *
 * <p><b>为什么这个接口在 {@code api} 层而不是 {@code attribution} 层</b>：
 * 指标实现（{@code metrics.AttributionMetrics}）需要实现它，而归因解析器
 * （{@code attribution.AttributionResolver}）需要调用它。如果接口放在
 * {@code attribution} 层，就会出现 {@code metrics → attribution} 的依赖；
 * 如果放在 {@code metrics} 层，就会出现 {@code attribution → metrics}。
 * 两条路都会让分层图变复杂或成环。
 *
 * <p>{@code api} 层是 {@code allowed_imports: []} 的叶子层，两侧都可以依赖它。
 * 把纯契约放在这里，依赖方向就变成 {@code attribution → api ← metrics}，
 * 既无环也无越层。
 *
 * <p>这是一个纯粹的观测侧接口：归因逻辑的正确性不依赖任何实现，
 * 因此传入空实现（{@link #NOOP}）是完全合法的运行态。
 */
public interface AttributionMetricsSink {

    /**
     * 记录一次抓栈及其耗时。
     *
     * @param nanos 本次抓栈耗时（纳秒）
     */
    void onStackCaptured(long nanos);

    /** 记录一次缓存命中（未抓栈） */
    void onCacheHit();

    /** 记录一次「尝试了归因但栈中没有业务帧」 */
    void onUnknown();

    /**
     * 记录一次内部异常（已 fail-open 处理，未影响业务）。
     *
     * @param t 被吞掉的异常
     */
    void onError(Throwable t);

    /** 空实现：不记录任何事件（未装配指标的合法运行态） */
    AttributionMetricsSink NOOP = new AttributionMetricsSink() {
        @Override
        public void onStackCaptured(long nanos) {
            // 无操作
        }

        @Override
        public void onCacheHit() {
            // 无操作
        }

        @Override
        public void onUnknown() {
            // 无操作
        }

        @Override
        public void onError(Throwable t) {
            // 无操作
        }
    };
}
