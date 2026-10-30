package io.github.boyingliu01.whaleaudit.explain;

/**
 * {@link PlanEvidenceQuery#none()} 的单例实现：永远返回 null（没有证据）。
 *
 * <p>与 {@code NoopPlanMetricsSink} 同理独立成类（Checkstyle {@code InterfaceIsType}），
 * 并作为「未启用采集」时的默认注入值。无状态、线程安全。</p>
 */
final class NoPlanEvidenceQuery implements PlanEvidenceQuery {

    /** 进程内唯一实例（无状态，无需多例）。 */
    static final NoPlanEvidenceQuery INSTANCE = new NoPlanEvidenceQuery();

    private NoPlanEvidenceQuery() {
        // 单例：只允许通过 INSTANCE 取得
    }

    @Override
    public PlanEvidence find(String contentDigest) {
        // 有意为空：未启用采集时永远没有证据
        return null;
    }
}
