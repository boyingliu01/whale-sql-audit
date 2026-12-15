package io.github.boyingliu01.whaleaudit.filter;

import io.github.boyingliu01.whaleaudit.attribution.AttributionResolver;
import io.github.boyingliu01.whaleaudit.config.ExemptionAppNameGuard;
import io.github.boyingliu01.whaleaudit.explain.PlanCorroborator;
import io.github.boyingliu01.whaleaudit.explain.PlanEvidenceQuery;
import io.github.boyingliu01.whaleaudit.explain.PlanMetrics;
import io.github.boyingliu01.whaleaudit.explain.PlanRuleEvaluator;
import io.github.boyingliu01.whaleaudit.governance.GovernanceController;
import io.github.boyingliu01.whaleaudit.metrics.AuditMetrics;

import java.time.Clock;

/**
 * 处置器的<b>装配期协作者</b>集合（包内，不对外暴露）。
 *
 * <h3>为什么需要它</h3>
 * <p>issue #68：{@code ViolationDisposer} 的构造器参数由 6 → 8 → 9 → 10 一路递增，
 * 已触达 PMD {@code ParameterNumberCheck} 的 {@code max=10} 上界。
 * 再增加一个处置参数就会直接破门，而这只是时间问题——处置链路每加一个可选能力
 * （归因、计划指标、到期时钟、appName 守卫……）都会多一个参数。</p>
 *
 * <h3>它承载什么、不承载什么</h3>
 * <ul>
 *   <li><b>承载</b>：装配期固定、与单条 SQL 无关的<b>协作者</b>（reporter / metrics /
 *       governanceController / corroborator / planMetrics / planRuleEvaluator /
 *       planEvidenceQuery / attributionResolver）+ 两个<b>策略注入点</b>（clock / appNameGuard）。</li>
 *   <li><b>不承载</b>：每条 SQL 的派生值（参数化指纹、内容摘要）。那些属于
 *       {@link SqlContext}——它是<b>调用期</b>数据，每次都不同；本类是<b>装配期</b>数据，
 *       一次构造、多次处置复用。两者刻意分开：混在一起会让「哪个字段该随 SQL 变化」
 *       在类型上无法区分。</li>
 * </ul>
 *
 * <h3>为什么用构建器而不是多参数工厂</h3>
 * <p>参数对象的目的就是<b>让装配点不再数参数位置</b>。若工厂自己收 8～10 个参数，
 * 只是把同一个问题往上挪了一层——lint 会在新位置上原样再报一次（本次实现时实测如此）。</p>
 * <p>构建器还顺带消掉了一种真实的静默空转组合：手写构造器时，调用方可以跳过
 * {@code planRuleEvaluator} 却传了 {@code planEvidenceQuery}，得到一个「有证据查询、
 * 但永远不会被判定」的处置器。{@link Builder#planEvaluation} 把两者绑在一起设置。</p>
 *
 * <p><b>不可变</b>：构造后只读，可安全跨线程共享。</p>
 */
final class DisposalContext {

    private final ViolationReporter reporter;
    private final AuditMetrics metrics;
    private final GovernanceController governanceController;
    private final PlanCorroborator corroborator;
    private final PlanMetrics planMetrics;
    private final PlanRuleEvaluator planRuleEvaluator;
    private final PlanEvidenceQuery planEvidenceQuery;
    private final AttributionResolver attributionResolver;
    private final Clock clock;
    private final ExemptionAppNameGuard appNameGuard;

    /**
     * 以生产默认值起步：时钟 {@link Clock#systemUTC()}，appName 守卫取 per-JVM 单例。
     *
     * <p>构建器而不是 8 参工厂：参数对象的目的就是<b>让装配点不再数参数位置</b>，
     * 若工厂自己收 8～10 个参数，只是把同一个问题挪了一层
     * （clean-code.too-many-params 会在新位置上重新报出来）。</p>
     *
     * @param reporter 违规上报器，不可为 null
     */
    static Builder builder(ViolationReporter reporter) {
        return new Builder(reporter);
    }

    /**
     * 装配构建器：链式设置可选协作者，未设置的项取生产默认值。
     *
     * <p>所有 setter 都接受 null，语义与「不设置」一致（等价于该能力未装配），
     * 因此调用方不需要为「这个测试只关心归因」写一堆 {@code null}。</p>
     */
    static final class Builder {

        private final ViolationReporter reporter;
        private AuditMetrics metrics;
        private GovernanceController governanceController;
        private PlanCorroborator corroborator;
        private PlanMetrics planMetrics;
        private PlanRuleEvaluator planRuleEvaluator;
        private PlanEvidenceQuery planEvidenceQuery;
        private AttributionResolver attributionResolver;
        private Clock clock = Clock.systemUTC();
        private ExemptionAppNameGuard appNameGuard = ExemptionAppNameGuard.shared();

        private Builder(ViolationReporter reporter) {
            this.reporter = reporter;
        }

        Builder metrics(AuditMetrics metrics) {
            this.metrics = metrics;
            return this;
        }

        Builder governance(GovernanceController governanceController) {
            this.governanceController = governanceController;
            return this;
        }

        Builder corroborator(PlanCorroborator corroborator) {
            this.corroborator = corroborator;
            return this;
        }

        Builder planMetrics(PlanMetrics planMetrics) {
            this.planMetrics = planMetrics;
            return this;
        }

        /** 计划判定三件套：判定器 + 证据查询一起设置（二者分离会让证据查询空转）。 */
        Builder planEvaluation(PlanRuleEvaluator evaluator, PlanEvidenceQuery query) {
            this.planRuleEvaluator = evaluator;
            this.planEvidenceQuery = query;
            return this;
        }

        Builder attribution(AttributionResolver attributionResolver) {
            this.attributionResolver = attributionResolver;
            return this;
        }

        /** 测试用固定时钟（锁定到期边界，设计 §3.7）。null → 回退系统时钟。 */
        Builder clock(Clock clock) {
            this.clock = clock == null ? Clock.systemUTC() : clock;
            return this;
        }

        /** 测试用独立守卫（确定性验证缺失分支，设计 §3.8）。null → 回退共享单例。 */
        Builder appNameGuard(ExemptionAppNameGuard appNameGuard) {
            this.appNameGuard = appNameGuard == null ? ExemptionAppNameGuard.shared() : appNameGuard;
            return this;
        }

        DisposalContext build() {
            return new DisposalContext(reporter, metrics, governanceController, corroborator, planMetrics,
                    planRuleEvaluator, planEvidenceQuery, attributionResolver, clock, appNameGuard);
        }
    }

    private DisposalContext(ViolationReporter reporter, AuditMetrics metrics,
                            GovernanceController governanceController,
                            PlanCorroborator corroborator, PlanMetrics planMetrics,
                            PlanRuleEvaluator planRuleEvaluator,
                            PlanEvidenceQuery planEvidenceQuery,
                            AttributionResolver attributionResolver,
                            Clock clock, ExemptionAppNameGuard appNameGuard) {
        this.reporter = reporter;
        this.metrics = metrics;
        this.governanceController = governanceController;
        this.corroborator = corroborator;
        this.planMetrics = planMetrics;
        this.planRuleEvaluator = planRuleEvaluator;
        // null 归一化在此收口：调用方传 null 与传 none() 等价，下游不必重复判空。
        this.planEvidenceQuery = planEvidenceQuery == null ? PlanEvidenceQuery.none() : planEvidenceQuery;
        this.attributionResolver = attributionResolver;
        this.clock = clock;
        this.appNameGuard = appNameGuard;
    }

    ViolationReporter reporter() {
        return reporter;
    }

    /** 可为 null（未装配则跳过全部计数）。 */
    AuditMetrics metrics() {
        return metrics;
    }

    /** 可为 null（回退违规自带级别）。 */
    GovernanceController governanceController() {
        return governanceController;
    }

    /** 可为 null（不降级）。 */
    PlanCorroborator corroborator() {
        return corroborator;
    }

    /** 可为 null（跳过降级计数）。 */
    PlanMetrics planMetrics() {
        return planMetrics;
    }

    /** 可为 null（不产出 WH009）。 */
    PlanRuleEvaluator planRuleEvaluator() {
        return planRuleEvaluator;
    }

    /** 恒不为 null（构造期已把 null 归一为 {@link PlanEvidenceQuery#none()}）。 */
    PlanEvidenceQuery planEvidenceQuery() {
        return planEvidenceQuery;
    }

    /** 可为 null（不归因）。 */
    AttributionResolver attributionResolver() {
        return attributionResolver;
    }

    /** 恒不为 null。 */
    Clock clock() {
        return clock;
    }

    /** 恒不为 null。 */
    ExemptionAppNameGuard appNameGuard() {
        return appNameGuard;
    }
}
