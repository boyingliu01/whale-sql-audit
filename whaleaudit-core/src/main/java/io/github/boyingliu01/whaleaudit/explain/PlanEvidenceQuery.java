package io.github.boyingliu01.whaleaudit.explain;

/**
 * 计划证据<b>只读查询</b>入口（{@code explain} 层窄接口）：回答「按内容摘要取一份已缓存的计划」。
 *
 * <h3>为什么要抽这个接口</h3>
 * <p>{@code filter} 层既要 WH006 佐证（{@link PlanCorroborator}）又要 WH009 判定
 * （{@link PlanRuleEvaluator}）拿计划证据，但它<b>不应</b>依赖 {@link ExplainSidecar} 的具体实现
 * （否则单测无法脱离缓存/线程，也让「只读查询」与「采集生命周期」耦合）。本接口只暴露
 * 一个 {@code find}，由 {@code ExplainSidecar.findPlanByDigest} 适配，便于单测注入桩。</p>
 *
 * <p><b>契约</b>：只读、不触发采集、不改变任何计数、<b>绝不抛异常</b>；无证据返回 null。</p>
 */
public interface PlanEvidenceQuery {

    /**
     * 按内容摘要查询计划证据。
     *
     * @param contentDigest {@link PlanCache#sqlDigest(String)} 的输出；null 时返回 null
     * @return 计划证据；未缓存/已过期返回 null
     */
    PlanEvidence find(String contentDigest);

    /** 空实现：永远没有证据（未启用采集时使用）。 */
    static PlanEvidenceQuery none() {
        return NoPlanEvidenceQuery.INSTANCE;
    }
}
