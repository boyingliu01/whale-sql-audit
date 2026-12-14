package io.github.boyingliu01.whaleaudit.filter;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.ast.SQLStatement;

import io.github.boyingliu01.whaleaudit.api.RuleConfig;
import io.github.boyingliu01.whaleaudit.api.Violation;
import io.github.boyingliu01.whaleaudit.api.ViolationLevel;
import io.github.boyingliu01.whaleaudit.api.WhaleRule;
import io.github.boyingliu01.whaleaudit.cache.TemplateCache;
import io.github.boyingliu01.whaleaudit.config.AuditConfig;
import io.github.boyingliu01.whaleaudit.config.RuleConfigLoader;
import io.github.boyingliu01.whaleaudit.explain.PlanCache;
import io.github.boyingliu01.whaleaudit.fingerprint.SqlFingerprints;
import io.github.boyingliu01.whaleaudit.metrics.AuditMetrics;
import io.github.boyingliu01.whaleaudit.rules.WhaleRules;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;

/**
 * <b>评估阶段</b>：语句列表 → 违规 → 处置结论。
 *
 * <h3>为什么从 {@code WhaleAuditFilter} 拆出来</h3>
 * <p>这一段的逻辑是纯计算：参数化 → 模板缓存查询 → 规则执行 → 处置。它不碰
 * 连接、不碰线程、不碰配置加载，只依赖「缓存 + 规则 + 处置器」。放在 Filter 里时，
 * 它被约 30 个 Druid {@code Filter} 重写入口和全部生命周期代码包夹，
 * 既难以单独测试，也让「缓存命中路径与未命中路径的差异」这类关键分支不显眼。</p>
 *
 * <h3>缓存命中的语义差异（本类最重要的不变量）</h3>
 * <p>命中缓存时<b>不能</b>直接复用缓存结论：值敏感规则（{@code cacheable()==false}，
 * 如 WH005 校验具体字面量）的结论取决于本次 SQL 的字面量，必须每次实判。因此命中
 * 路径是「可缓存规则的缓存结论 + 值敏感规则的实判」。这条规则一旦写错，
 * 表现是「换个字面量后告警消失」，属于最难发现的一类回归。</p>
 *
 * <h3>fail-open 纪律</h3>
 * <p>单条规则抛异常只放行<b>该规则</b>，不影响其他规则；上层再兜一层全量 fail-open。
 * 两层都保留是有意的：单规则兜底保证「一条坏规则不会让整条 SQL 失去审计」，
 * 全量兜底保证「审计器的任何意外都不会打断业务」。</p>
 */
final class StatementEvaluator {

    private static final Logger LOG = LoggerFactory.getLogger(StatementEvaluator.class);

    private final TemplateCache templateCache;
    private final AuditMetrics metrics;
    private final String druidVersion;
    private final DisposerFactory disposerFactory;
    private final List<WhaleRule> rules;
    private final PlanFeed planFeed;

    /**
     * @param templateCache   模板缓存
     * @param metrics         审计指标（可为 null）
     * @param druidVersion    构建缓存键用的 Druid 版本号
     * @param disposerFactory 按当前装配构造处置器的工厂（见其注释）
     */
    StatementEvaluator(TemplateCache templateCache, AuditMetrics metrics,
                       String druidVersion, DisposerFactory disposerFactory) {
        this(templateCache, metrics, druidVersion, disposerFactory, PlanFeed.noop(), WhaleRules.defaults());
    }

    /**
     * 显式指定规则集合（测试用）。
     *
     * <p>为什么需要这个重载：{@link WhaleRules#defaults()} 是 {@code unmodifiableList}
     * 静态常量，测试无法往注册表里塞一条「会抛异常的规则」，于是
     * {@code checkRuleSafely} 的 fail-open 分支<b>根本无法被测到</b>。
     * 而这条分支恰恰是「一条坏规则不能拖垮整条 SQL 的审计」这一纪律的实现点 ——
     * 不可测的安全网等于没有安全网。注入规则集合只增加了可测性，
     * 生产路径仍走上面的两参构造器，行为不变。</p>
     */
    StatementEvaluator(TemplateCache templateCache, AuditMetrics metrics,
                       String druidVersion, DisposerFactory disposerFactory, List<WhaleRule> rules) {
        this(templateCache, metrics, druidVersion, disposerFactory, PlanFeed.noop(), rules);
    }

    /**
     * 注入采集供给（使用默认规则集）：生产路径。
     *
     * @param planFeed 计划采集供给（不可为 null；关闭态用 {@link PlanFeed#noop()}）
     */
    StatementEvaluator(TemplateCache templateCache, AuditMetrics metrics,
                       String druidVersion, DisposerFactory disposerFactory, PlanFeed planFeed) {
        this(templateCache, metrics, druidVersion, disposerFactory, planFeed, WhaleRules.defaults());
    }

    /**
     * 全参构造：注入采集供给（生产路径）。
     *
     * @param planFeed 计划采集供给（不可为 null；关闭态用 {@link PlanFeed#noop()}）
     */
    StatementEvaluator(TemplateCache templateCache, AuditMetrics metrics,
                       String druidVersion, DisposerFactory disposerFactory,
                       PlanFeed planFeed, List<WhaleRule> rules) {
        this.templateCache = templateCache;
        this.metrics = metrics;
        this.druidVersion = druidVersion;
        this.disposerFactory = disposerFactory;
        this.planFeed = planFeed == null ? PlanFeed.noop() : planFeed;
        this.rules = rules;
    }

    /**
     * 逐语句评估：任一语句返回阻断即短路返回。
     *
     * @param rawSql     原始 SQL（日志样本用）
     * @param statements 语句列表
     * @param dbType     方言
     * @param lc         本次加载结果（配置 + 规则）
     * @param ac         当前生效配置
     * @return 阻断用异常；null 表示放行
     */
    SQLException evaluate(String rawSql, List<SQLStatement> statements, DbType dbType,
                          RuleConfigLoader.LoadedConfig lc, AuditConfig ac) {
        // 采集供给按「一次执行」提交一次：多语句共用同一份原文/摘要，逐语句提交会让
        // 同一 digest 的采样计数被放大 N 倍；且 EXPLAIN 不允许多语句（必记 COLLECT_ERROR），
        // 故多语句直接不采样（宁缺不脏）。
        String sharedDigest = submitOnce(rawSql, statements, dbType, ac);
        for (SQLStatement st : statements) {
            SQLException block = evaluateOne(st, dbType, lc, ac, sharedDigest);
            if (block != null) {
                return block;
            }
        }
        return null;
    }

    /**
     * 本次执行是否/如何提交采集；返回各语句共享的内容摘要（未启用或多语句时为 null）。
     *
     * <p><b>关闭态零成本</b>：{@code isEnabled()==false} 时连 SHA-256 都不算、连 submit 都不调用，
     * 与 0.5.x 行为完全一致。</p>
     */
    private String submitOnce(String rawSql, List<SQLStatement> statements, DbType dbType,
                              AuditConfig ac) {
        if (!planFeed.isEnabled()) {
            return null;
        }
        if (statements != null && statements.size() > 1) {
            // 多语句：EXPLAIN 无法执行，采样必然失败并污染 COLLECT_ERROR 计数
            return null;
        }
        String contentDigest = computeContentDigest(rawSql);
        if (contentDigest == null) {
            return null;
        }
        planFeed.submit(rawSql, contentDigest, dbType, String.valueOf(ac.getConfigVersion()));
        return contentDigest;
    }

    /** 单条语句：参数化 → 缓存查询 → 规则评估 → 处置（采集已由 {@link #submitOnce} 统一提交）。 */
    private SQLException evaluateOne(SQLStatement st, DbType dbType,
                                     RuleConfigLoader.LoadedConfig lc, AuditConfig ac,
                                     String contentDigest) {
        String fingerprint = SqlFingerprints.parameterize(st, dbType);
        SqlContext ctx = new SqlContext(fingerprint, contentDigest);
        if (fingerprint == null) {
            // 参数化失败（罕见）：不缓存，直接实判
            List<Violation> violations = runRules(st, dbType, lc, false, new ArrayList<Violation>());
            return dispose(violations, lc, ac, ctx);
        }
        String key = TemplateCache.buildKey(dbType, druidVersion, ac.getConfigVersion(), fingerprint);
        List<Violation> cached = templateCache.get(key);
        if (cached != null) {
            // 缓存命中：按缓存结论处置 + 值敏感规则（WH005）每次实判
            if (metrics != null) {
                metrics.incCacheHit();
            }
            List<Violation> all = new ArrayList<Violation>(cached);
            all.addAll(runRules(st, dbType, lc, true, null));
            return dispose(all, lc, ac, ctx);
        }
        if (metrics != null) {
            metrics.incCacheMiss();
        }
        List<Violation> cacheableOut = new ArrayList<Violation>();
        List<Violation> violations = runRules(st, dbType, lc, false, cacheableOut);
        // 解析成功的语句写正缓存（仅可缓存规则的结论）；LRU 淘汰按差值同步到指标
        long evictionsBefore = templateCache.getEvictions();
        templateCache.put(key, cacheableOut);
        if (metrics != null) {
            metrics.incCacheEviction(templateCache.getEvictions() - evictionsBefore);
        }
        return dispose(violations, lc, ac, ctx);
    }

    /**
     * 计算内容摘要（{@code PlanCache.sqlDigest(rawSql)}）；采集关闭或 rawSql 为 null 时返回 null。
     *
     * <p>只在启用时算：关闭态若也做 SHA-256，会把「零开销」承诺悄悄变成每条 SQL 一次哈希。</p>
     */
    private String computeContentDigest(String rawSql) {
        if (rawSql == null) {
            return null;
        }
        return PlanCache.sqlDigest(rawSql);
    }

    /** 用<b>当前</b>装配构造处置器并处置（见 {@link DisposerFactory}）。 */
    private SQLException dispose(List<Violation> violations, RuleConfigLoader.LoadedConfig lc,
                                 AuditConfig ac, SqlContext ctx) {
        return disposerFactory.create().dispose(violations, lc, ac, ctx);
    }

    /**
     * 规则评估：预过滤（enabled/level/nodeTypes）→ check（每规则独立 try-catch fail-open）。
     *
     * @param onlyUncacheable true=只跑值敏感规则（缓存命中路径，WH005 每次实判）
     * @param cacheableOut    收集可缓存规则的结论（null=不收集）
     * @return 全部违规
     */
    private List<Violation> runRules(SQLStatement st, DbType dbType, RuleConfigLoader.LoadedConfig lc,
                                     boolean onlyUncacheable, List<Violation> cacheableOut) {
        List<Violation> result = new ArrayList<Violation>();
        for (WhaleRule rule : rules) {
            RuleConfig rc = lc.getRuleConfig(rule.id());
            if (ruleSkipped(rule, rc, st, onlyUncacheable)) {
                continue;
            }
            List<Violation> vs = checkRuleSafely(rule, st, dbType, rc);
            if (vs == null || vs.isEmpty()) {
                continue;
            }
            result.addAll(vs);
            if (cacheableOut != null && rule.cacheable()) {
                cacheableOut.addAll(vs);
            }
        }
        return result;
    }

    /**
     * 规则预过滤：未配置/关闭/级别 OFF、缓存命中路径的可缓存规则、节点类型不匹配 → 跳过。
     *
     * <p>{@code cacheable()} 是常量标记，判定顺序（配置 → 缓存路径 → nodeTypes）
     * 与原实现一致；顺序变化会改变指标计数（例如 nodeTypes 不匹配的规则是否计入
     * 「跳过」），因此不要重排。</p>
     */
    private static boolean ruleSkipped(WhaleRule rule, RuleConfig rc, SQLStatement st,
                                       boolean onlyUncacheable) {
        if (rc == null || !rc.isEnabled() || rc.getLevel() == ViolationLevel.OFF) {
            return true;
        }
        if (onlyUncacheable && rule.cacheable()) {
            return true;
        }
        return !appliesTo(rule, st);
    }

    /** 单规则执行：独立 try-catch fail-open，异常返回 null（放行该规则）。 */
    private List<Violation> checkRuleSafely(WhaleRule rule, SQLStatement st, DbType dbType, RuleConfig rc) {
        try {
            return rule.check(st, dbType, rc);
        } catch (Throwable t) { // NOPMD AvoidCatchingThrowable 有意的 fail-open 安全网：单规则异常不影响其他规则
            failOpen(t, rule);
            return null; // NOPMD ReturnEmptyCollectionRatherThanNull null=该规则未产出结论（fail-open 放行），调用方据此区分"空结果"
        }
    }

    /** nodeTypes 预过滤：规则自声明关心的语句根类型。 */
    private static boolean appliesTo(WhaleRule rule, SQLStatement st) {
        Set<Class<? extends com.alibaba.druid.sql.ast.SQLObject>> types = rule.nodeTypes();
        if (types == null || types.isEmpty()) {
            return true;
        }
        for (Class<?> t : types) {
            if (t.isInstance(st)) {
                return true;
            }
        }
        return false;
    }

    /** 单规则 fail-open 出口：放行该规则 + 计数 + 日志（带规则 ID，便于定位是哪条规则坏了）。 */
    @SuppressFBWarnings(value = "CRLF_INJECTION_LOGS",
            justification = "日志实参为内部状态/配置值/异常消息，非外部不可信输入，无日志注入面")
    private void failOpen(Throwable t, WhaleRule rule) {
        if (metrics != null) {
            metrics.incInternalError();
        }
        if (LOG.isWarnEnabled()) {
            LOG.warn("whaleAudit 规则 {} 执行异常，fail-open 放行该规则: {}", rule.id(), t.toString());
        }
    }

    /**
     * 处置器工厂：每次处置都<b>新建</b>处置器。
     *
     * <p>见 {@link ViolationDisposer} 构造器注释：治理控制器 / 佐证器 / 计划指标这三个
     * 依赖会在 {@code reload()} 与 {@code destroy()} 中被重新赋值或置空，
     * 长期持有处置器会让它看到已回收的旧对象。做成工厂而不是直接传实例，
     * 就是为了让「每次取当前装配」这件事在类型上无法忘记。</p>
     */
    interface DisposerFactory {
        /**
         * 按当前装配创建处置器。
         *
         * @return 新的处置器（调用方不缓存）
         */
        ViolationDisposer create();
    }
}
