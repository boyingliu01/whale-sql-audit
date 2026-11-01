package io.github.boyingliu01.whaleaudit.explain;

/**
 * {@link PlanMetricsSink#noop()} 的实现：所有计数方法都是<b>空方法体</b>。
 *
 * <h3>为什么单独成文件</h3>
 * <p>两条门禁原因，与 {@link SystemNanoClock} 的处置一致：</p>
 * <ol>
 *   <li>Checkstyle {@code InterfaceIsType} 不允许在接口里堆实现类（接口只应定义类型）；</li>
 *   <li>接口里的嵌套类对「零开销」这件事不够显式 —— 独立成 {@code final} 类并暴露
 *       一个 {@code INSTANCE} 常量后，JIT 能把它当常量单例做内联与死代码消除，
 *       主路径上「没有指标实现」这件事是真正的零成本，而不是十几次空虚调用。</li>
 * </ol>
 *
 * <p><b>为什么每个方法体里要写一句注释</b>：Checkstyle {@code EmptyBlock} 与 PMD
 * {@code UncommentedEmptyMethodBody} 都要求空方法体有说明。这里统一说明同一件事：
 * 本类的方法在 S4 语境下**有意**不做事，S5 会注入真实实现。</p>
 *
 * <p>无状态、线程安全，可全进程共享。</p>
 */
final class NoopPlanMetricsSink implements PlanMetricsSink {

    /** 进程内唯一实例（无状态，无需多例）。 */
    static final NoopPlanMetricsSink INSTANCE = new NoopPlanMetricsSink();

    private NoopPlanMetricsSink() {
        // 单例：只允许通过 INSTANCE 取得，避免每次 noop() 调用都分配一个新对象
    }

    @Override
    public void planSubmitted(long delta) {
        // 有意为空：S4 只保证语义正确，指标落地是 S5 的交付物（见 PlanMetricsSink 类注释「三」）
    }

    @Override
    public void planDropped(long delta) {
        // 有意为空：同上
    }

    @Override
    public void planEligible(long delta) {
        // 有意为空：同上
    }

    @Override
    public void planCacheHit(long delta) {
        // 有意为空：同上
    }

    @Override
    public void planCacheMiss(long delta) {
        // 有意为空：同上
    }

    @Override
    public void planSampled(long delta) {
        // 有意为空：同上
    }

    @Override
    public void planSucceeded(long delta) {
        // 有意为空：同上
    }

    @Override
    public void planFailed(long delta) {
        // 有意为空：同上
    }

    @Override
    public void planFailed(PlanCollector.FailureKind kind, long delta) {
        // 有意为空：同上
    }

    @Override
    public void planCircuitOpen(long delta) {
        // 有意为空：同上
    }

    @Override
    public void planRateLimited(long delta) {
        // 有意为空：同上
    }

    @Override
    public void planUnsupportedDialect(long delta) {
        // 有意为空：同上
    }

    @Override
    public void planNonSelectSkipped(long delta) {
        // 有意为空：同上
    }

    @Override
    public void planMultiStatementSkipped(long delta) {
        // 有意为空：同上
    }

    @Override
    public void planSqlUnavailable(long delta) {
        // 有意为空：同上
    }

    @Override
    public void planDialectMismatch(long delta) {
        // 有意为空：同上
    }

    @Override
    public void planQueryTimeoutInvalid(long delta) {
        // 有意为空：同上
    }

    @Override
    public void planQueryTimeoutGuardrailDisabled(long delta) {
        // 有意为空：同上
    }

    @Override
    public void planFingerprintTableEvicted(long delta) {
        // 有意为空：同上
    }

    @Override
    public void planFingerprintCountsDiscarded(long delta) {
        // 有意为空：同上
    }

    @Override
    public void planCollectLatency(long millis) {
        // 有意为空：同上
    }

    @Override
    public void planDowngraded(long delta) {
        // 有意为空：同上
    }

    @Override
    public void planRuleViolations(long delta) {
        // 有意为空：同上
    }
}
