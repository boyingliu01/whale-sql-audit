package io.github.boyingliu01.whaleaudit.filter;

import io.github.boyingliu01.whaleaudit.api.RuleConfig;
import io.github.boyingliu01.whaleaudit.api.Violation;
import io.github.boyingliu01.whaleaudit.api.ViolationLevel;
import io.github.boyingliu01.whaleaudit.attribution.Attribution;
import io.github.boyingliu01.whaleaudit.attribution.AttributionResolver;
import io.github.boyingliu01.whaleaudit.config.AuditConfig;
import io.github.boyingliu01.whaleaudit.config.ExemptionAppNameGuard;
import io.github.boyingliu01.whaleaudit.config.ExemptionEntry;
import io.github.boyingliu01.whaleaudit.config.ExemptionSet;
import io.github.boyingliu01.whaleaudit.config.RuleConfigLoader;
import io.github.boyingliu01.whaleaudit.explain.PlanCorroborator;
import io.github.boyingliu01.whaleaudit.explain.PlanEvidence;
import io.github.boyingliu01.whaleaudit.explain.PlanEvidenceQuery;
import io.github.boyingliu01.whaleaudit.explain.PlanMetrics;
import io.github.boyingliu01.whaleaudit.explain.PlanRuleEvaluator;
import io.github.boyingliu01.whaleaudit.governance.GovernanceController;
import io.github.boyingliu01.whaleaudit.metrics.AuditMetrics;
import io.github.boyingliu01.whaleaudit.rules.Whale006FunctionWrappedColumn;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.SQLException;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 违规成果的<b>处置</b>：有效级别解析 → 计划佐证降级 → 计数 / 上报 / 阻断。
 *
 * <h3>一、为什么从 {@code WhaleAuditFilter} 里拆出来</h3>
 * <p>{@code WhaleAuditFilter} 的职责本来是「把 Druid 回调接住」，而这里做的是
 * 「拿到规则给出的 {@link Violation} 之后怎么定级、记在哪、报不报、阻不阻断」——
 * 这是<b>审计结论的处置口径</b>，与「接哪个回调」毫无关系。混在一个类里有三个实际代价：
 * </p>
 * <ul>
 *   <li>定级口径（REQ-G8 dispose 单点收口、REQ-E7 降级）散落在 1200 行的 Filter 里，
 *       想审「什么情况会阻断」必须同时读完回调矩阵；</li>
 *   <li>处置分支是唯一需要「先看治理封顶、再看计划佐证」的顺序敏感逻辑，
 *       它被回调样板代码包围时极易在改动中被无意调换；</li>
 *   <li>Filter 是 Druid 的扩展点，它的公开签名受第三方 API 约束；
 *       本类不继承任何东西，可以自由演进。</li>
 * </ul>
 *
 * <h3>二、顺序为什么必须固定</h3>
 * <ol>
 *   <li><b>先治理封顶</b>（{@link #effectiveLevel}）：这是全局治理模式的结论，
 *       必须压过规则自身级别；</li>
 *   <li><b>再计划佐证</b>（{@link #corroborateDown}）：只能在「已算出 WARN」时尝试，
 *       且只对 WH006 开放——把它放到封顶之前，一个治理封顶为 OFF 的规则
 *       仍会白跑一次 EXPLAIN 证据查询；</li>
 *   <li><b>最后按有效级别处置</b>：计数、指纹补齐、上报/阻断全部使用同一个
 *       {@code eff}，任一处用原始级别都会造成「日志说 INFO、指标记 WARN」的口径分裂。</li>
 * </ol>
 *
 * <h3>三、依赖是可选的（null 容忍）</h3>
 * <p>{@code governance}/{@code metrics}/{@code corroborator} 都允许为 null：
 * 治理未装配、指标未装、旁路未启用都是合法运行态。但<b>null 不等于放行</b>——
 * 每一处 null 都有明确的替代语义（回退违规自带级别、跳过计数、不降级），
 * 这些语义写在各方法注释里。</p>
 *
 * <p><b>线程安全</b>：本类无可变字段，全部输入经构造器固定；调用方可以在多线程中
 * 共享同一个实例。</p>
 */
final class ViolationDisposer {

    private static final Logger LOG = LoggerFactory.getLogger(ViolationDisposer.class);

    private final ViolationReporter reporter;
    private final AuditMetrics metrics;
    private final GovernanceController governanceController;
    private final PlanCorroborator corroborator;
    private final PlanMetrics planMetrics;
    /** WH009 全表扫描判定器，可为 null（未启用 explain 或 WH009 关闭 → 不产出 WH009）。 */
    private final PlanRuleEvaluator planRuleEvaluator;
    /** 计划证据只读查询（供 WH009 取证据），可为 null（等价无证据）。 */
    private final PlanEvidenceQuery planEvidenceQuery;

    /**
     * 归因解析器，可为 {@code null}（归因未装配或已关闭）。
     *
     * <p>归因在<b>处置</b>阶段附加而非在规则阶段：规则只关心「这条 SQL 违反了哪条规范」，
     * 不关心「它是哪段代码发的」；而处置阶段是全部执行路径（prepare / execute / batch）
     * 的唯一汇合点，在这里附加才能保证覆盖完整，不会漏掉某条路径。
     */
    private final AttributionResolver attributionResolver;

    /**
     * 到期判定时钟（默认 {@link Clock#systemUTC()}，测试注入固定 Clock）。
     *
     * <p>dispose 每批算一次 {@code LocalDate.now(clock)} 传入 {@link ExemptionSet#match}，
     * 保证同一批违规用同一个「今天」判定到期（跨 UTC 零点不会一批里前后不一致）。
     * Clock 不进 AuditConfig（避免再触 Builder 边界，设计 §3.7）。</p>
     */
    private final Clock clock;

    /**
     * appName 缺失守卫（默认 {@link ExemptionAppNameGuard#shared()} 的 per-JVM 单例，测试注入独立实例）。
     *
     * <p>{@link #tryWaive} 经它判定「appName 是否已配置」：null / 空白 → 所有例外不生效
     * （fail-closed），并触发进程内至多一次 WARN（AC-003-01/03）。生产恒用 {@code shared()}
     * 保证一次性语义；测试 {@code new} 独立实例确定性验证「缺失分支确实 consult 守卫」
     * （与 {@link Clock} 注入同模式，避免共享闩锁跨用例污染）。</p>
     */
    private final ExemptionAppNameGuard appNameGuard;

    /**
     * 构造处置器。
     *
     * <p><b>为什么按调用时取值而不是被 Filter 长期持有</b>：这三个协作者
     * （治理控制器 / 佐证器 / 计划指标）都会在 {@code reload()} 与 {@code destroy()}
     * 中被重新赋值或置空。若处置器在 init 时一次捕获，就会持有已被回收的旧对象 ——
     * 典型症状是热加载后降级仍走旧佐证、或 destroy 后仍向已注销的 MBean 计数。
     * 每次处置时新建一个轻量对象（无锁、无分配压力：每条 SQL 一次）反而让
     * 「处置看到的一定是当前装配」成为结构保证。</p>
     *
     * @param reporter             违规上报器，不可为 null
     * @param metrics              审计指标，可为 null（未装配则跳过全部计数）
     * @param governanceController 治理控制器，可为 null（回退违规自带级别）
     * @param corroborator         WH006 计划佐证器，可为 null（不降级）
     * @param planMetrics          计划采集指标，可为 null（跳过降级计数）
     * @param attributionResolver  归因解析器，可为 null（不归因）
     */
    ViolationDisposer(ViolationReporter reporter, AuditMetrics metrics,
                      GovernanceController governanceController,
                      PlanCorroborator corroborator, PlanMetrics planMetrics,
                      AttributionResolver attributionResolver) {
        this(reporter, metrics, governanceController, corroborator, planMetrics,
                null, PlanEvidenceQuery.none(), attributionResolver);
    }

    /**
     * 全参构造：额外注入 WH009 判定器与证据查询（生产路径）。时钟默认 {@link Clock#systemUTC()}。
     *
     * @param planRuleEvaluator  WH009 判定器，可为 null（不产出 WH009）
     * @param planEvidenceQuery  计划证据只读查询，可为 null（等价无证据）
     */
    ViolationDisposer(ViolationReporter reporter, AuditMetrics metrics,
                      GovernanceController governanceController,
                      PlanCorroborator corroborator, PlanMetrics planMetrics,
                      PlanRuleEvaluator planRuleEvaluator, PlanEvidenceQuery planEvidenceQuery,
                      AttributionResolver attributionResolver) {
        this(reporter, metrics, governanceController, corroborator, planMetrics,
                planRuleEvaluator, planEvidenceQuery, attributionResolver, Clock.systemUTC());
    }

    /**
     * 注入时钟的全参构造（测试用固定 Clock 锁定到期边界，设计 §3.7 / AC-004-04/07）。
     * appName 守卫默认 {@link ExemptionAppNameGuard#shared()}（per-JVM 一次性 WARN）。
     *
     * @param clock 到期判定时钟，不可为 null（生产路径传 {@link Clock#systemUTC()}）
     */
    ViolationDisposer(ViolationReporter reporter, AuditMetrics metrics,
                      GovernanceController governanceController,
                      PlanCorroborator corroborator, PlanMetrics planMetrics,
                      PlanRuleEvaluator planRuleEvaluator, PlanEvidenceQuery planEvidenceQuery,
                      AttributionResolver attributionResolver, Clock clock) {
        this(reporter, metrics, governanceController, corroborator, planMetrics,
                planRuleEvaluator, planEvidenceQuery, attributionResolver, clock,
                ExemptionAppNameGuard.shared());
    }

    /**
     * 注入时钟 + appName 守卫的全参构造（测试用独立守卫确定性验证缺失分支接线，设计 §3.8）。
     *
     * @param clock        到期判定时钟，不可为 null（生产路径传 {@link Clock#systemUTC()}）
     * @param appNameGuard appName 缺失守卫；null 回退 {@link ExemptionAppNameGuard#shared()}
     *                     （生产恒用共享单例保证进程内至多一次 WARN，测试 new 独立实例避免闩锁污染）
     */
    ViolationDisposer(ViolationReporter reporter, AuditMetrics metrics,
                      GovernanceController governanceController,
                      PlanCorroborator corroborator, PlanMetrics planMetrics,
                      PlanRuleEvaluator planRuleEvaluator, PlanEvidenceQuery planEvidenceQuery,
                      AttributionResolver attributionResolver, Clock clock,
                      ExemptionAppNameGuard appNameGuard) {
        this.reporter = reporter;
        this.metrics = metrics;
        this.governanceController = governanceController;
        this.corroborator = corroborator;
        this.planMetrics = planMetrics;
        this.planRuleEvaluator = planRuleEvaluator;
        this.planEvidenceQuery = planEvidenceQuery == null ? PlanEvidenceQuery.none() : planEvidenceQuery;
        this.attributionResolver = attributionResolver;
        this.clock = clock;
        this.appNameGuard = appNameGuard == null ? ExemptionAppNameGuard.shared() : appNameGuard;
    }

    /**
     * 处置一批违规（本次 SQL 的全部结论）。
     *
     * <p>遇到第一个「真实生效的 ERROR」即构建阻断异常并<b>继续遍历</b>：
     * 剩下的违规仍要计数与上报 —— 只阻断不记录会让运维只看到「被拦了」，
     * 却不知道触发的是哪一条。</p>
     *
     * @param violations  规则给出的违规（不可为 null，可为空）
     * @param loadedConfig 本 SQL 的规则配置快照
     * @param auditConfig  全局审计配置
     * @param ctx          本次 SQL 的内部上下文（参数化指纹 + 内容摘要）
     * @return 阻断异常（无真实生效 ERROR 时为 null）
     */
    SQLException dispose(List<Violation> violations, RuleConfigLoader.LoadedConfig loadedConfig,
                         AuditConfig auditConfig, SqlContext ctx) {
        SQLException block = null;
        // 归因对「本批全部违规」是同一个值（同一条 SQL 由同一个方法发出），
        // 所以整批只解析一次：解析器内部有缓存，但这里再省掉 N 次缓存查询。
        String attribution = resolveAttribution(auditConfig, ctx.parameterizedFingerprint());
        // 到期判定整批用同一个「今天」（注入 Clock，默认 UTC）：跨零点不会一批里前后不一致。
        LocalDate today = LocalDate.now(clock);
        List<Violation> work = new ArrayList<Violation>(violations);
        // WH009：基于执行计划的全表扫描告警，在此与 AST 规则结论汇合。
        addPlanRuleViolation(work, loadedConfig, auditConfig, ctx);
        for (Violation violation : work) {
            RuleConfig ruleConfig = loadedConfig.getRuleConfig(violation.getRuleId());
            Corroboration corroboration = corroborateDown(violation,
                    effectiveLevel(violation, ruleConfig, auditConfig), ctx.contentDigest());
            ViolationLevel effective = corroboration.level;
            // 例外匹配（REQ-G8 单点收口；治理封顶/计划佐证之后、计数之前）：命中即放行——
            // 不计 incViolation、不上报违规、不阻断，只走 WAIVED 留痕 + ExemptionHits（设计 §3.2）。
            if (tryWaive(violation, effective, loadedConfig, auditConfig, ctx, today, attribution)) {
                continue;
            }
            if (metrics != null) {
                metrics.incViolation(violation.getRuleId(), effective);
            }
            // WH009 命中护栏指标：只在规则<b>实际生效</b>（治理后级别非 OFF）时计一次。
            // 与 AST 规则同口径（level=off 的规则在预过滤阶段就不产违规），避免关闭态指标虚增。
            countPlanRuleHit(violation, effective);
            Violation enriched = withFingerprint(violation, ctx.parameterizedFingerprint(), effective,
                    corroboration.evidence, attribution);
            block = reportOrBlock(block, violation, enriched, ruleConfig, auditConfig, effective, ctx);
        }
        return block;
    }

    /**
     * 例外匹配（REQ-004 / 设计 §3.2）：在有效级别算出后、计数前判定是否豁免。
     *
     * <p>顺序与边界（全部 fail-closed，绝不因缺失而放行）：</p>
     * <ul>
     *   <li>{@code effective == OFF}：规则已关闭，违规本不该存在，<b>不评估例外</b>（AC-004-02）；</li>
     *   <li>{@code appName} 缺失（null / 空白）：未注册应用身份，所有例外不生效，并经
     *       {@link ExemptionAppNameGuard} 触发进程内一次性 WARN（AC-003-01/03，fail-closed）；</li>
     *   <li>四元组无匹配条目（含指纹 null）：维持原处置（AC-004-03）；</li>
     *   <li>有条目但已过期：<b>失效回阻断</b> + WARN（entry 去重）+ ExemptionExpired，返回 false 走原处置（AC-004-04/05）；</li>
     *   <li>有条目且未到期：ExemptionHits + WAIVED 留痕，返回 true（不计数/不阻断，AC-004-01）。</li>
     * </ul>
     *
     * <p>匹配指纹用 {@code ctx.parameterizedFingerprint()}（= parameterize 输出），dbType 用
     * {@code violation.getDbType()}（与违规日志同源，运维可直接复制日志生成台账条目）。</p>
     *
     * @return true=已豁免（调用方跳过计数/上报/阻断）；false=维持原处置
     */
    private boolean tryWaive(Violation violation, ViolationLevel effective,
                             RuleConfigLoader.LoadedConfig loadedConfig, AuditConfig auditConfig,
                             SqlContext ctx, LocalDate today, String attribution) {
        if (effective == ViolationLevel.OFF) {
            return false;
        }
        String appName = auditConfig.getAppName();
        if (!appNameGuard.exemptionsEnabled(appName)) {
            return false;
        }
        String fingerprint = ctx.parameterizedFingerprint();
        ExemptionSet exemptions = loadedConfig.getExemptionSet();
        Optional<ExemptionEntry> found = exemptions.find(
                appName, fingerprint, violation.getRuleId(), violation.getDbType());
        if (!found.isPresent()) {
            return false;
        }
        ExemptionEntry entry = found.get();
        if (!entry.isEffectiveOn(today)) {
            waiveExpired(entry, violation, fingerprint);
            return false;
        }
        waiveHit(entry, violation, fingerprint, attribution);
        return true;
    }

    /** 例外命中：ExemptionHits（按 ruleId）+ WAIVED 留痕；不计数、不阻断（AC-004-01）。 */
    private void waiveHit(ExemptionEntry entry, Violation violation, String fingerprint, String attribution) {
        if (metrics != null) {
            metrics.incExemptionHit(violation.getRuleId());
        }
        reporter.reportWaived(entry, violation, fingerprint, attribution);
    }

    /** 例外过期：ExemptionExpired 逐次累加 + 过期 WARN（reporter 侧 entry 去重）；随后失效回阻断（AC-004-04/05）。 */
    private void waiveExpired(ExemptionEntry entry, Violation violation, String fingerprint) {
        if (metrics != null) {
            metrics.incExemptionExpired(violation.getRuleId());
        }
        reporter.reportExemptionExpired(entry, violation, fingerprint);
    }

    /**
     * 按有效级别上报或阻断（从 dispose 抽出，保持「首个 ERROR 形成阻断、后续 ERROR 仍计数但不重复上报」语义）。
     *
     * @param block 本批已形成的阻断异常（null 表示尚未阻断）
     * @return 更新后的阻断异常：reportable 分支原样返回；首个真实 ERROR 返回新阻断；其余原样返回
     */
    private SQLException reportOrBlock(SQLException block, Violation violation, Violation enriched,
                                       RuleConfig ruleConfig, AuditConfig auditConfig,
                                       ViolationLevel effective, SqlContext ctx) {
        if (isReportable(effective)) {
            reporter.report(enriched);
            return block;
        }
        if (effective == ViolationLevel.ERROR && block == null) {
            return disposeError(violation, enriched, ruleConfig, auditConfig, ctx.parameterizedFingerprint());
        }
        return block;
    }

    /**
     * WH009 产出：按执行计划判定大表全表扫描，命中则把一条 WARN 级违规加入工作集。
     *
     * <p><b>fail-open 边界</b>：判定器缺失 / 证据查询缺失 / 无证据 / 非全表扫 / 未达阈值
     * 一律<b>不产出</b>（不报，也绝不抛异常打断处置）。判定器内部已处理这些分支，
     * 这里只做「取证据 → 判定 → 命中则加一条」。</p>
     *
     * <p>之所以放在处置循环<b>之前</b>而非混入循环：WH009 不来自 AST 规则集，
     * 先显式汇入工作集，能让「本次处置涉及哪些规则」一目了然，也保证 WH009 同样走
     * 治理封顶 / 计数 / 上报的统一处置口径。</p>
     *
     * @param work         工作集（就地追加）
     * @param loadedConfig 本 SQL 的规则配置快照
     * @param auditConfig  全局审计配置
     * @param ctx          本次 SQL 上下文
     */
    private void addPlanRuleViolation(List<Violation> work, RuleConfigLoader.LoadedConfig loadedConfig,
                                      AuditConfig auditConfig, SqlContext ctx) {
        if (planRuleEvaluator == null || ctx.contentDigest() == null) {
            return;
        }
        // 规则级门控：WH009 默认 OFF。关闭时连证据都不查（省一次缓存查找），
        // 与 AST 规则「level=off 在预过滤阶段即跳过」的口径一致。
        RuleConfig wh009 = loadedConfig.getRuleConfig(PlanRuleEvaluator.RULE_ID);
        if (wh009 == null || !wh009.isEnabled() || wh009.getLevel() == ViolationLevel.OFF) {
            return;
        }
        PlanEvidence evidence;
        try {
            evidence = planEvidenceQuery.find(ctx.contentDigest());
        } catch (Throwable t) { // NOPMD AvoidCatchingThrowable 计划查询是旁路，绝不能拖垮处置
            if (LOG.isDebugEnabled()) {
                LOG.debug("whaleAudit WH009 计划证据查询异常，按无证据处理: {}", t.getClass().getName());
            }
            return;
        }
        PlanRuleEvaluator.Decision decision = planRuleEvaluator.evaluate(evidence);
        if (!decision.violated()) {
            return;
        }
        work.add(Violation.builder()
                .ruleId(PlanRuleEvaluator.RULE_ID)
                .level(wh009.getLevel())
                .dbType(auditConfig.getDbType())
                .violationDesc("执行计划显示大表全表扫描: " + decision.evidenceText())
                .build());
    }

    /**
     * WH009 命中护栏指标自增（{@code RuleViolations}）。
     *
     * <p>只在「违规属于 WH009 + 治理后级别非 OFF + 指标存在」时计一次：WH009 默认 off，
     * 关闭态必须<b>指标恒 0</b>（否则「规则没开但指标在涨」会误导排障）。</p>
     *
     * @param violation 待处置的违规
     * @param effective 治理/降级后的最终级别
     */
    private void countPlanRuleHit(Violation violation, ViolationLevel effective) {
        if (planMetrics == null || effective == ViolationLevel.OFF) {
            return;
        }
        if (PlanRuleEvaluator.RULE_ID.equals(violation.getRuleId())) {
            planMetrics.planRuleViolations(1L);
        }
    }

    /**
     * 解析本次 SQL 的归因文本（{@code 类名#方法名}）。
     *
     * <p>归因只影响日志可读性，不影响任何审计判定，因此：
     * <ul>
     *   <li>归因关闭 / 解析器缺失 / 无法归因 → 返回 {@code null}，不影响处置；</li>
     *   <li>任何异常都被解析器内部吞掉并降级为 UNKNOWN，这里再兜一层，
     *       确保「加归因」这件事永远不会让处置流程失败。</li>
     * </ul>
     *
     * @param auditConfig 全局审计配置
     * @param fingerprint SQL 指纹（归因缓存的键之一）
     * @return 归因文本；不可用时 {@code null}
     */
    private String resolveAttribution(AuditConfig auditConfig, String fingerprint) {
        if (attributionResolver == null || fingerprint == null) {
            return null;
        }
        try {
            if (!auditConfig.getAttributionConfig().isEnabled()) {
                return null;
            }
            Attribution resolved = attributionResolver.resolve(
                    auditConfig.getDbType(), auditConfig.getConfigVersion(), fingerprint);
            return resolved.isKnown() ? resolved.asText() : null;
        } catch (Throwable t) { // NOPMD AvoidCatchingThrowable 归因是锦上添花，绝不能拖垮处置
            if (LOG.isDebugEnabled()) {
                LOG.debug("whaleAudit 归因解析失败，按无归因处理: {}", t.getClass().getName());
            }
            return null;
        }
    }

    /**
     * 该级别是否需要走「上报」通道（WARN 与降级后的 INFO 都算）。
     *
     * <p><b>INFO 必须上报</b>：降级的目标是让违规退出告警规则，不是让它消失；
     * 若这里只放 WARN 通过，降级后的违规就会被计了数却永不输出，
     * 等于悄悄丢掉了 REQ-E7 明确禁止的「删」。</p>
     */
    private static boolean isReportable(ViolationLevel level) {
        return level == ViolationLevel.WARN || level == ViolationLevel.INFO;
    }

    /**
     * 有效级别解析（REQ-G8 dispose 单点收口）：治理封顶取
     * {@link GovernanceController#resolveEffectiveLevel}；控制器缺失或返回 null 时
     * fail-open 回退违规自带级别，杜绝 {@code ruleId|null} 计数。
     *
     * @param violation 违规
     * @param ruleConfig 该规则的配置（可为 null，治理层自行处理）
     * @param auditConfig 全局审计配置
     * @return 永不为 null 的级别
     */
    private ViolationLevel effectiveLevel(Violation violation, RuleConfig ruleConfig, AuditConfig auditConfig) {
        if (governanceController == null) {
            return violation.getLevel();
        }
        ViolationLevel effective = governanceController.resolveEffectiveLevel(ruleConfig, auditConfig);
        return effective == null ? violation.getLevel() : effective;
    }

    /**
     * WH006 计划佐证降级（REQ-E7）：WARN → INFO。
     *
     * <p>只在<b>已算出 WARN</b> 时尝试降级。理由：</p>
     * <ul>
     *   <li>{@code ERROR} 比 WARN 更严重，计划证据只能证明「索引被用上了」，
     *       不足以把一个可阻断的错误降成提示 —— 那是另一类决策，不该顺手做；</li>
     *   <li>{@code OFF} 表示规则被关闭，此时违规本就不该存在，降级无意义。</li>
     * </ul>
     *
     * @param violation   违规
     * @param effective   已算出的有效级别
     * @param contentDigest SQL 内容摘要（计划缓存键，<b>非</b>参数化指纹）
     * @return 佐证结果；不降级时 {@code level} 等于传入的 {@code effective}
     */
    private Corroboration corroborateDown(Violation violation, ViolationLevel effective, String contentDigest) {
        if (corroborator == null || effective != ViolationLevel.WARN) {
            return Corroboration.keep(effective);
        }
        if (!Whale006FunctionWrappedColumn.ID.equals(violation.getRuleId())) {
            // 佐证只对 WH006 开放：别的规则的「索引失效」结论不来自这个 AST 判据
            return Corroboration.keep(effective);
        }
        PlanCorroborator.Decision decision = corroborator.evaluate(contentDigest);
        if (!decision.downgradable()) {
            if (LOG.isDebugEnabled()) {
                LOG.debug("whaleAudit WH006 不降级: {}", decision.evidence());
            }
            return Corroboration.keep(effective);
        }
        if (planMetrics != null) {
            planMetrics.planDowngraded(1L);
        }
        if (LOG.isDebugEnabled()) {
            LOG.debug("whaleAudit WH006 降级为 INFO: {}", decision.evidence());
        }
        return new Corroboration(ViolationLevel.INFO, decision.evidence());
    }

    /**
     * ERROR 级别处置：阻断真实生效时构建阻断异常；shadow / prod 强制观测只计数不阻断。
     *
     * @param violation   原始违规（用于异常消息里的规则 ID 与描述）
     * @param enriched    已补齐指纹与级别的上报对象
     * @param ruleConfig  该规则配置（null 视为不阻断：没有配置就没有阻断依据）
     * @param auditConfig 全局审计配置
     * @param fingerprint SQL 指纹
     * @return 阻断异常；不需要阻断时为 null
     */
    private SQLException disposeError(Violation violation, Violation enriched, RuleConfig ruleConfig,
                                     AuditConfig auditConfig, String fingerprint) {
        boolean effective = auditConfig.isBlockingEffective() && ruleConfig != null && !ruleConfig.isShadow();
        if (!effective) {
            // shadow / prod 强制观测：只计数不阻断
            if (metrics != null) {
                metrics.incShadow();
            }
            reporter.report(enriched);
            return null;
        }
        if (metrics != null) {
            metrics.incBlocked();
        }
        reporter.report(enriched);
        return new SQLException(
                "whaleAudit 阻断 | ruleId=" + violation.getRuleId()
                        + " | fingerprint=\"" + fingerprint + "\""
                        + " | desc=\"" + violation.getViolationDesc() + "\""
                        + "（SQLState=" + WhaleAuditFilter.BLOCK_SQLSTATE
                        + ", vendorCode=" + WhaleAuditFilter.BLOCK_VENDOR_CODE
                        + "，应用可据此区分审计阻断与真实数据库故障）",
                WhaleAuditFilter.BLOCK_SQLSTATE, WhaleAuditFilter.BLOCK_VENDOR_CODE);
    }

    /**
     * 补齐指纹，并把<b>有效级别与降级依据</b>落到最终上报的违规对象上。
     *
     * <h3>为什么不能"已有 fingerprint 就直接返回原对象"（这里有过一个真 bug）</h3>
     * <p>原实现对「规则自己已设置 fingerprint」的违规直接 {@code return v}，
     * 于是 {@code effLevel} 根本没被写进去。加上降级能力之后，这条短路会让
     * <b>降级静默失效</b>：佐证已经判定降级、计数也按 INFO 记了，
     * 但真正上报的对象仍然是 WARN —— 日志里看不出降级，排查时会以为佐证没生效。</p>
     * <p>现在的判据是：只有<b>指纹无需补齐 且 级别无需改写 且 无证据要附</b>时才复用原对象，
     * 避免无谓地重建（这条路径每条 SQL 都会走）。</p>
     *
     * @param violation   原始违规
     * @param fingerprint SQL 指纹（可为 null）
     * @param effective   最终有效级别
     * @param planEvidence 降级依据（未降级为 null）
     * @param attribution  归因文本（未归因为 null）
     * @return 用于上报的违规
     */
    private static Violation withFingerprint(Violation violation, String fingerprint,
                                             ViolationLevel effective, String planEvidence,
                                             String attribution) {
        if (reusableAsIs(violation, fingerprint, effective, planEvidence, attribution)) {
            return violation;
        }
        return Violation.builder()
                .ruleId(violation.getRuleId())
                .level(effective)
                .sqlFingerprint(pickFingerprint(violation, fingerprint))
                .dbType(violation.getDbType())
                .tables(violation.getTables())
                .violationDesc(violation.getViolationDesc())
                .timestamp(violation.getTimestamp())
                .planEvidence(planEvidence)
                .attribution(attribution)
                .build();
    }

    /**
     * 原违规对象能否直接复用（无需重建）。
     *
     * <p>四个条件同源 —— 任何一项需要改写，就必须重建对象：</p>
     * <ul>
     *   <li>指纹已就绪，或本次没有可补的指纹；</li>
     *   <li>级别与有效级别一致；</li>
     *   <li>没有需要附上的降级证据；</li>
     *   <li>没有需要附上的归因（或原本已有相同归因）。</li>
     * </ul>
     */
    private static boolean reusableAsIs(Violation violation, String fingerprint,
                                        ViolationLevel effective, String planEvidence,
                                        String attribution) {
        return hasNothingToAppend(violation, planEvidence, attribution)
                && hasSameCoreFields(violation, fingerprint, effective);
    }

    /**
     * 是否有内容需要「补进」违规对象 —— 有就必须重建。
     *
     * <p>与 {@link #hasSameCoreFields} 拆开，是因为这两类判断的<b>触发原因不同</b>：
     * 这一组是「信息缺失待补」，另一组是「信息有出入待改」。
     * 合在一起数条件时，后来者很难弄清自己加的条件属于哪一类。
     */
    private static boolean hasNothingToAppend(Violation violation, String planEvidence, String attribution) {
        return planEvidence == null && isAttributionSettled(violation, attribution);
    }

    /** 归因是否已经就位（无需归因，或已有完全相同的归因） */
    private static boolean isAttributionSettled(Violation violation, String attribution) {
        return attribution == null || attribution.equals(violation.getAttribution());
    }

    /** 违规的核心字段（指纹、级别）是否已与本次处置结果一致 */
    private static boolean hasSameCoreFields(Violation violation, String fingerprint, ViolationLevel effective) {
        boolean fingerprintReady = violation.getSqlFingerprint() != null || fingerprint == null;
        return fingerprintReady && violation.getLevel() == effective;
    }

    /** 优先保留违规自带指纹，缺失时才用外部算出的指纹（null 保持 null）。 */
    private static String pickFingerprint(Violation violation, String fingerprint) {
        return violation.getSqlFingerprint() != null ? violation.getSqlFingerprint() : fingerprint;
    }

    /** 佐证结果：最终级别 + 降级依据（未降级时依据为 null）。 */
    private static final class Corroboration {
        private final ViolationLevel level;
        private final String evidence;

        private Corroboration(ViolationLevel level, String evidence) {
            this.level = level;
            this.evidence = evidence;
        }

        private static Corroboration keep(ViolationLevel level) {
            return new Corroboration(level, null);
        }
    }
}
