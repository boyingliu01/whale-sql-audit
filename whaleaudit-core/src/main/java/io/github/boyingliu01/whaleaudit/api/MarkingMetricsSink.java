package io.github.boyingliu01.whaleaudit.api;

/**
 * 染色指标汇点：染色器把运行事件上报给指标实现，但<b>不依赖</b>指标实现。
 *
 * <p>存在理由与 {@link AttributionMetricsSink} 完全对称：接口下沉到 {@code api} 叶子层，
 * 让 {@code attribution → api ← metrics} 这条依赖方向成立，
 * 避免 {@code metrics} 与 {@code attribution} 之间产生越层依赖。
 *
 * <p>染色事件的分类粒度值得说明：这里<b>不是</b>简单地记「染了/没染」，
 * 而是为每一种「没染」单独计数。原因是这几种情况指向完全不同的运维动作：
 * <ul>
 *   <li>{@link #onSkippedDisabled()} 高 → 功能没开，属于预期；</li>
 *   <li>{@link #onSkippedDialect()} 高 → 目标库不在白名单，需要评估是否放开；</li>
 *   <li>{@link #onHighEntropyRejected()} 高 → <b>有人往归因里塞了每请求变化的值</b>，
 *       这是设计明令禁止的，需要纠正；</li>
 *   <li>{@link #onInvalidText()} 高 → 归因文本不可用，可能是框架前缀配置需要调整。</li>
 * </ul>
 */
public interface MarkingMetricsSink {

    /** 实际完成染色 */
    void onMarked();

    /** 因染色总开关关闭而跳过 */
    void onSkippedDisabled();

    /** 因方言不在白名单而跳过 */
    void onSkippedDialect();

    /** 因语句类型非 SELECT（且未开放 DML 染色）而跳过 */
    void onSkippedNonSelect();

    /** 因 SQL 末尾已有本工具注释（幂等）而跳过 */
    void onAlreadyMarked();

    /** 因归因文本含高熵值（UUID/长数字串/长十六进制串）而拒绝 */
    void onHighEntropyRejected();

    /** 因归因缺失或含非法字符而跳过 */
    void onInvalidText();

    /**
     * 因 SQL 无法被当前方言解析而跳过染色（issue #28）。
     *
     * <p>单独成一条而不是并进 {@link #onSkippedNonSelect()}：后者表示「这是 DML/DDL，
     * 本来就不该染」（一切正常），而本事件表示「我们根本不知道这是什么语句」——
     * 后者往往才是需要运维看的信号（方言不支持、语法新特性、SQL 本身有问题）。</p>
     */
    default void onUnparsable() {
        // 默认实现留空：既有实现类不实现本方法也能编译，行为与「未新增该指标」一致。
        // 生产实现（AttributionMetrics）覆写它，把计数暴露到 JMX。
    }

    /**
     * 记录一次内部异常（已 fail-open 处理，SQL 原样执行）。
     *
     * @param t 被吞掉的异常
     */
    void onError(Throwable t);

    /** 空实现：不记录任何事件 */
    MarkingMetricsSink NOOP = new MarkingMetricsSink() {
        @Override
        public void onMarked() {
            // 无操作
        }

        @Override
        public void onSkippedDisabled() {
            // 无操作
        }

        @Override
        public void onSkippedDialect() {
            // 无操作
        }

        @Override
        public void onSkippedNonSelect() {
            // 无操作
        }

        @Override
        public void onAlreadyMarked() {
            // 无操作
        }

        @Override
        public void onHighEntropyRejected() {
            // 无操作
        }

        @Override
        public void onInvalidText() {
            // 无操作
        }

        @Override
        public void onError(Throwable t) {
            // 无操作
        }
    };
}
