package io.github.boyingliu01.whaleaudit.filter;

import com.alibaba.druid.DbType;
import com.alibaba.druid.VERSION;
import com.alibaba.druid.filter.FilterAdapter;
import com.alibaba.druid.filter.FilterChain;
import com.alibaba.druid.proxy.jdbc.ConnectionProxy;
import com.alibaba.druid.proxy.jdbc.DataSourceProxy;
import com.alibaba.druid.proxy.jdbc.StatementProxy;
import io.github.boyingliu01.whaleaudit.attribution.Attribution;
import io.github.boyingliu01.whaleaudit.attribution.AttributionCache;
import io.github.boyingliu01.whaleaudit.attribution.AttributionResolver;
import io.github.boyingliu01.whaleaudit.attribution.SqlMarking;
import io.github.boyingliu01.whaleaudit.cache.NegativeCache;
import io.github.boyingliu01.whaleaudit.cache.TemplateCache;
import io.github.boyingliu01.whaleaudit.config.AuditConfig;
import io.github.boyingliu01.whaleaudit.config.AttributionConfig;
import io.github.boyingliu01.whaleaudit.config.DruidVersionGuard;
import io.github.boyingliu01.whaleaudit.config.RuleConfigLoader;
import io.github.boyingliu01.whaleaudit.explain.ExplainSidecar;
import io.github.boyingliu01.whaleaudit.explain.PlanCollectorFactory;
import io.github.boyingliu01.whaleaudit.explain.PlanCorroborator;
import io.github.boyingliu01.whaleaudit.explain.PlanEvidenceQuery;
import io.github.boyingliu01.whaleaudit.explain.PlanMetrics;
import io.github.boyingliu01.whaleaudit.explain.PlanRuleEvaluator;
import io.github.boyingliu01.whaleaudit.fingerprint.SqlFingerprints;
import io.github.boyingliu01.whaleaudit.governance.GovernanceController;
import io.github.boyingliu01.whaleaudit.metrics.AttributionMetrics;
import io.github.boyingliu01.whaleaudit.metrics.AuditMetrics;
import io.github.boyingliu01.whaleaudit.probe.DbTypeProbe;
import io.github.boyingliu01.whaleaudit.probe.InternalSqlMarker;
import io.github.boyingliu01.whaleaudit.rules.RuleAuditHook;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.SQLException;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;

/**
 * whaleAudit 核心 Filter：在 Druid filter 链中对程序侧 SQL 做 AST 级规范审计。
 *
 * <p><b>回调覆盖（设计 §3.1 矩阵，签名以 druid 1.2.28 真实 API 为准）</b>：
 * ul>
 *   <li>PreparedStatement 创建 → {@code connection_prepareStatement}（全部重载）</li>
 *   <li>CallableStatement 创建 → {@code connection_prepareCall}（全部重载）</li>
 *   <li>Statement 直传 → {@code statement_execute / executeQuery / executeUpdate}（全部重载）</li>
 *   <li>批处理 → {@code statement_executeBatch}（回调不携带 SQL，从
 *       {@link StatementProxy#getBatchSqlList()} 逐条取出）</li>
 *   <li>多语句 → {@code SQLUtils.parseStatements} 返回列表逐条处理</li>
 *   <li>resultSet 回调不携带 SQL，不涉及</li>
 * </ul></p>
 *
 * <p><b>评估流程</b>：kill switch → 内部 SQL 标记跳过 → 负缓存（解析失败结论）→
 * 解析（失败先走 RETURNING 剥离恢复——issue #12 方言盲区兜底；恢复成功继续正常
 * 评估并计 parseRecovered 指标。仍失败走 NegativeCache + parseFailAction 默认
 * ALLOW + WARN + 指标）→
 * 正缓存（键 = dbType|druid 版本|configVersion|参数化指纹；值敏感规则 WH005
 * cacheable=false 绕过缓存每次实判）→ 未命中逐语句过规则 → 处置
 * （warn 日志 / shadow 计数 / error 抛 SQLException(vendorCode=93001,
 * SQLState=WA001, 消息含规则 ID+指纹)）。</p>
 *
 * <p><b>dbType 首连校验（设计 §5）</b>：物理建连回调触发 {@link DbTypeProbe}
 * 降级链探测（每数据源仅一次，AtomicBoolean 防重入）；探测 SQL 经
 * {@link InternalSqlMarker} 标记，跳过自审计与指标计数。MISMATCHED →
 * ERROR 日志 + probeMismatch 指标（不拒绝启动）；UNKNOWN → 单次 WARN。</p>
 *
 * <p><b>fail-open 硬性要求</b>：解析失败、规则执行异常（每规则独立 try-catch）、
 * 缓存异常、任何审计器内部异常 → 一律放行 + 计数 + 日志，绝不让审计器自身故障
 * 影响业务 SQL。</p>
 */
public class WhaleAuditFilter extends FilterAdapter {

    private static final Logger LOG = LoggerFactory.getLogger(WhaleAuditFilter.class);

    /** 阻断 SQLException 的固定 SQLState / vendorCode（设计 §3.5） */
    public static final String BLOCK_SQLSTATE = "WA001";
    public static final int BLOCK_VENDOR_CODE = 93001;

    /** JDBC 参数中的数据源标识键（JMX ObjectName 区分多数据源） */
    public static final String KEY_DATA_SOURCE_ID = "whale.audit.dataSourceId";

    /** 外部配置文件热加载检测间隔（设计 §5：30s + 手动 JMX 触发） */
    static final long RELOAD_CHECK_SECONDS = 30;

    /** dbType 首连校验（设计 §5 降级链）：每 Filter 实例（= 每数据源）仅执行一次 */
    private final DbTypeProbe dbTypeProbe = new DbTypeProbe();

    /** 首连探测防重入：并发建连时仅一个线程真正执行探测 */
    private final AtomicBoolean probeOnce = new AtomicBoolean(false);

    /** RETURNING 剥离恢复 WARN 每实例仅打印一次（issue #12 观测降噪） */
    private final AtomicBoolean returningRecoveryLogged = new AtomicBoolean(false);

    /** Druid 版本下限 WARN 每实例仅打印一次；热加载首次启用审计时补打。 */
    private final AtomicBoolean druidVersionWarned = new AtomicBoolean(false);

    private volatile RuleConfigLoader loader;
    private volatile TemplateCache templateCache;
    private volatile NegativeCache negativeCache;
    private volatile AuditMetrics metrics;
    /**
     * 本实例在 {@link RuleAuditHook} 中的注册 key（P-01）。
     *
     * <p>每个 filter 实例持有一个独立 key，使多数据源场景下各自的
     * {@code UnknownNodeCounts} 互不覆盖；destroy 时只摘除自己那条，
     * 不会误伤其他仍存活的数据源。</p>
     */
    private volatile Object auditHookKey;
    private volatile ViolationReporter reporter;
    /** 分阶段治理控制器（REQ-G3~G7）；init 创建注册、destroy 注销 */
    private volatile GovernanceController governanceController;
    /**
     * 执行计划采集旁路（REQ-E1~E8）；默认关闭且可整体为 null。
     *
     * <p><b>为什么允许为 null 且不在此处做任何判断</b>：装配的全部条件判断都收在
     * {@code PlanCollectorFactory} 里（是否启用、方言、数据源能否取连接），
     * Filter 只负责「拿到就转交，拿不到就当没有」。这样审计主路径的代码里
     * 不会出现采集相关的分支，也让「旁路失败不影响审计」成为结构性保证而非纪律要求。</p>
     */
    private volatile ExplainSidecar planSidecar;
    /** 计划采集指标；与 {@link #planSidecar} 同生共死。 */
    private volatile PlanMetrics planMetrics;
    /**
     * WH006 计划佐证器（REQ-E7）；与 {@link #planSidecar} 同生共死。
     *
     * <p>仅在采集装配成功时才创建 —— 没有计划来源就不可能有佐证，
     * 留一个「永远查不到证据」的对象只会让调用方误以为降级能力已就绪。</p>
     */
    private volatile PlanCorroborator corroborator;
    /**
     * 计划采集供给（主路径把可采样 SQL 交给旁路）。默认 {@link PlanFeed#noop()}（关闭态零成本）。
     *
     * <p>与 {@link #planSidecar} 同生共死：装配成功时替换为 sidecar 适配实现，destroy 时复位 noop。</p>
     */
    private volatile PlanFeed planFeed = PlanFeed.noop();
    /** WH009 全表扫描判定器；仅在采集装配成功时创建，destroy 时置空。 */
    private volatile PlanRuleEvaluator planRuleEvaluator;
    /** 计划证据只读查询（供 WH009 取证据）；未装配时为 {@link PlanEvidenceQuery#none()}。 */
    private volatile PlanEvidenceQuery planEvidenceQuery = PlanEvidenceQuery.none();
    private volatile ScheduledExecutorService scheduler;
    /**
     * 运行时 Druid 版本；测试通过反射注入低版本以覆盖告警路径。
     * 字段名/语义与 {@code VERSION.getVersionNumber()} 的绑定被集成测试锁死，
     * 改名或换来源都会让测试失败，不是可随意重构的实现细节。
     */
    private volatile String druidVersion = VERSION.getVersionNumber();
    /** 周期汇总日志任务是否已调度（F5 开关观测口） */
    private volatile boolean summaryLogScheduled;

    /**
     * 归因解析器（v0.5.0）。{@code null} 表示归因未生效（关闭或初始化失败）。
     *
     * <p>与其它组件一样在 {@code init} 中按实例创建、{@code destroy} 中置空，
     * 保证多数据源之间互不共享状态。
     */
    private volatile AttributionResolver attributionResolver;

    /**
     * SQL 染色器（v0.5.0）。{@code null} 表示染色未生效。
     *
     * <p>注意它<b>默认就是「不染色」</b>——{@code marking.enabled} 出厂为 false，
     * 此时 {@link SqlMarking#apply} 直接原样返回 SQL。
     */
    private volatile SqlMarking sqlMarking;

    /** 归因/染色指标（v0.5.0）。与归因同生共死，{@code null} 时归因也视为不可用。 */
    private volatile AttributionMetrics attributionMetrics;

    // ------------------------------------------------------------------
    // 生命周期
    // ------------------------------------------------------------------

    @Override
    @SuppressFBWarnings(value = "CRLF_INJECTION_LOGS", justification = "CRLF_INJECTION_LOGS 日志实参为内部状态/配置值/异常消息，非外部不可信输入，无日志注入面")
    public void init(DataSourceProxy dataSource) {
        try {
            Properties jdbcParams = dataSource == null ? null : dataSource.getConnectProperties();
            this.loader = new RuleConfigLoader(jdbcParams);
            RuleConfigLoader.LoadedConfig lc = loader.current();
            AuditConfig ac = lc.getAuditConfig();

            this.templateCache = new TemplateCache(ac.getCacheMaxEntries());
            this.negativeCache = new NegativeCache(ac.getNegativeCacheMaxEntries(),
                    ac.getNegativeCacheTtlSeconds() * 1000L);
            String dsId = jdbcParams == null ? null : jdbcParams.getProperty(KEY_DATA_SOURCE_ID);
            // issue #71：把例外台账的健康度接到 JMX。用供给函数注入而不是传 loader 实例，
            // 是为了让 metrics 层不认识 config 层的具体类（架构上 metrics 只依赖 api/cache）。
            final RuleConfigLoader ledgerLoader = this.loader;
            this.metrics = new AuditMetrics(dsId,
                    () -> ledgerLoader.getExemptionLoadFailureCount(),
                    () -> ledgerLoader.getLastExemptionSuccessEpochMillis(),
                    () -> ledgerLoader.getExemptionEntryCount(),
                    () -> ledgerLoader.getLastExpiredExemptionCount());
            this.metrics.setStaleThresholdHours(readStaleAlertHours(jdbcParams, dsId));
            this.reporter = new ViolationReporter();
            registerJmx(dsId);

            // G4 未知节点计数：listener 由 filter 层注入 rules 层（rules 零依赖不破坏）
            // P-01：按本实例的 key 注册，多数据源互不覆盖；destroy 时只摘自己那条
            final AuditMetrics m = this.metrics;
            this.auditHookKey = new Object();
            RuleAuditHook.setListener(this.auditHookKey, new UnknownNodeListener(m));

            initScheduler(ac);
            initSidecars(ac, dataSource, jdbcParams, dsId);
            warnIfDruidTooOld(ac);

            LOG.info("whaleAudit filter 初始化完成: {}", ac);
        } catch (Throwable t) { // NOPMD AvoidCatchingThrowable 有意的 fail-open 安全网：初始化失败也绝不打断连接池
            // M4：初始化失败时回收已创建的资源（调度线程池/JMX/listener），全量 fail-open 放行
            rollbackInitFailure();
            LOG.error("whaleAudit filter 初始化失败，所有 SQL 直接放行（fail-open）", t);
        }
    }

    /** JMX 注册（init 阶段）：metrics 与治理控制器；注册失败各自降级（周期日志 / 仅内存），不阻断初始化 */
    @SuppressFBWarnings(value = "CRLF_INJECTION_LOGS", justification = "CRLF_INJECTION_LOGS 日志实参为内部状态/配置值/异常消息，非外部不可信输入，无日志注入面")
    private void registerJmx(String dsId) {
        if (metrics.register()) {
            if (LOG.isInfoEnabled()) {
                LOG.info("whaleAudit JMX 注册成功: {}", metrics.getObjectName());
            }
        } // 失败已降级为仅周期日志，不阻断

        // 分阶段治理控制器（REQ-G3~G7）：JMX 注册失败降级仅内存，不阻断初始化
        this.governanceController = new GovernanceController(dsId, metrics, loader);
        if (governanceController.register()) {
            if (LOG.isInfoEnabled()) {
                LOG.info("whaleAudit 治理 JMX 注册成功: {}", governanceController.getObjectName());
            }
        }
    }

    /**
     * 版本下限只告警不抛出：审计不可因依赖版本打断连接池。关闭态不提示。
     *
     * <p>init 与热加载都会调用：只配在 init 时检查的话，「启动时关闭、运行期
     * 再打开审计」的部署会绕过下限提示，L2 兜底的 ≤5% 承诺就成了无提示的空头支票。
     * 每实例只告警一次，避免 30s 周期复查刷屏。WARN 关闭期间不置位去重标记，
     * 因此重新打开日志级别后的补打时机是下一次 init/reload，而不是级别变化事件本身。</p>
     */
    private void warnIfDruidTooOld(AuditConfig ac) {
        if (!ac.isEnabled() || druidVersionWarned.get() || !LOG.isWarnEnabled()) {
            return;
        }
        String warning = DruidVersionGuard.warning(druidVersion);
        if (warning != null && druidVersionWarned.compareAndSet(false, true)) {
            LOG.warn(warning);
        }
    }

    /** 调度器与周期任务（init 阶段）：热加载检查（固定间隔）+ 可开关的指标汇总日志（F5） */
    private void initScheduler(AuditConfig ac) {
        this.scheduler = Executors.newSingleThreadScheduledExecutor(new DaemonThreadFactory("whale-audit-scheduler"));
        scheduler.scheduleWithFixedDelay(new Runnable() {
            @Override
            public void run() {
                scheduledReloadCheck();
            }
        }, RELOAD_CHECK_SECONDS, RELOAD_CHECK_SECONDS, TimeUnit.SECONDS);
        // F5：汇总日志受 summaryLogEnabled 开关控制（默认 true），false 不调度
        if (ac.isSummaryLogEnabled()) {
            scheduler.scheduleWithFixedDelay(new SummaryLogTask(), AuditMetrics.SUMMARY_PERIOD_MINUTES,
                    AuditMetrics.SUMMARY_PERIOD_MINUTES, TimeUnit.MINUTES);
            this.summaryLogScheduled = true;
        }
    }

    /**
     * 装配全部观察旁路（init 阶段）：计划采集（REQ-E1）与归因/染色（v0.5.0）。
     *
     * <p><b>为什么合并成一个方法</b>：两者都是「按配置决定是否挂上旁路」的装配动作，
     * 且都不影响主链路 —— 失败各自降级或保持未启用。分开写会让 init 里出现两个
     * 形状相同的调用，读者还得自己确认它们的失败语义是否一致。
     *
     * <p>归因关闭时<b>不创建解析器</b>：一个永远不被调用的解析器只会白占内存，
     * 还会让排查「为什么没归因」的人怀疑是解析器坏了。{@code null} 是明确的「未启用」。
     * 染色对象即使关闭也会创建：它的 {@code apply} 在关闭时直接原样返回，
     * 让调用点无需判空——少一处判空就少一处「忘了判空」的机会。
     *
     * <p>注意传入的是 {@code dataSource} 原始对象（类型 {@code DataSourceProxy}），
     * 由工厂内部判定它是否实现了 {@code javax.sql.DataSource} ——
     * 这正是不在 Filter 里直接调 {@code getConnection()} 的原因（HC-9）。
     */
    private void initSidecars(AuditConfig ac, DataSourceProxy dataSource, Properties jdbcParams, String dsId) {
        PlanCollectorFactory.Assembly assembly =
                PlanCollectorFactory.assemble(dataSource, jdbcParams, dsId, ac.getDbType());
        if (assembly.isAvailable()) {
            this.planSidecar = assembly.getSidecar();
            this.planMetrics = assembly.getMetrics();
            // 佐证器：查询入口只暴露「按 sqlDigest 查」这个窄接口，
            // 将来换 JMX 或别的来源不必改佐证器本身。
            // 记忆否决必须由佐证器自己判定 ——「记忆命中则不降级」是 REQ-E7 硬约束。
            final ExplainSidecar sidecar = assembly.getSidecar();
            this.corroborator = new PlanCorroborator(sidecar.getConfig().isCorroborate(),
                    sqlDigest -> sidecar.findPlanByDigest(sqlDigest),
                    sqlDigest -> sidecar.isDowngradeSuppressed(sqlDigest));
            // 采集供给：主路径把可采样 SQL 交给旁路（关闭态 sidecar 内部会忽略，isEnabled 亦为 false）
            this.planFeed = new SidecarPlanFeed(sidecar);
            // WH009 判定器：恒启用，最终产出由实时规则配置（WH009 level，默认 off）在处置层判定，
            // 使 WH009 开关可随配置热加载生效而无需重建本对象。
            this.planRuleEvaluator = new PlanRuleEvaluator(sidecar.getConfig().getFullScanRowsThreshold());
            // 计划证据只读查询（供 WH009 取证据），与佐证同一来源。
            this.planEvidenceQuery = sidecar::findPlanByDigest;
        } else if (LOG.isDebugEnabled()) {
            // 不可用是常态（默认关闭），只在 debug 记录原因，避免默认配置下产生噪声
            LOG.debug("whaleAudit 计划采集未启用: {}", assembly.getUnavailabilityReason());
        }

        AttributionConfig cfg = ac.getAttributionConfig();
        this.attributionMetrics = new AttributionMetrics(dsId);
        registerAttributionJmx(cfg);
        // issue #15：锚点方言集可配置，默认只有 postgresql（与 0.7.0.0 行为一致）。
        this.sqlMarking = new SqlMarking(cfg.isMarkingEffective(),
                cfg.isMarkingAllowNonSelect(), cfg.getMarkingDialects(),
                cfg.getMaxLength(), attributionMetrics, cfg.getAnchorDialects());
        if (!cfg.isEnabled()) {
            this.attributionResolver = null;
            if (LOG.isInfoEnabled()) {
                LOG.info("whaleAudit 归因未启用（{}），违规日志不含 attribution 字段",
                        RuleConfigLoader.KEY_ATTRIBUTION_ENABLED);
            }
            return;
        }
        this.attributionResolver = new AttributionResolver(cfg.getSkipPackages(), cfg.getMaxStackDepth(),
                AttributionResolver.StackCapture.THREAD, attributionMetrics,
                new AttributionCache(cfg.getCacheMaxEntries()));
        if (LOG.isInfoEnabled()) {
            LOG.info("whaleAudit 归因已启用: cacheMaxEntries={}, maxStackDepth={}, 染色={}",
                    cfg.getCacheMaxEntries(), cfg.getMaxStackDepth(),
                    cfg.isMarkingEffective() ? "开启(" + cfg.getMarkingDialects() + ")" : "关闭");
        }
    }

    /**
     * 注册归因指标 MBean（仅当归因或染色实际启用时——两者都关时这些计数器恒为 0，注册出来只会误导）。
     *
     * <p>注册失败是纯旁路降级：归因与染色不依赖 JMX，看不见指标不等于能力不可用。</p>
     */
    private void registerAttributionJmx(AttributionConfig cfg) {
        if (!cfg.isEnabled() && !cfg.isMarkingEffective()) {
            return;
        }
        if (attributionMetrics.register() && LOG.isInfoEnabled()) {
            LOG.info("whaleAudit 归因指标 JMX 注册成功: {}", attributionMetrics.getObjectName());
        }
    }

    /**
     * 初始化失败回收（M4/fail-open）：按创建的逆序不留半初始化对象——
     * 调度线程池关闭、治理控制器与 metrics MBean 注销、静态 listener 清空，
     * 所有字段回到「未初始化 → 回调直接放行」状态。
     */
    private void rollbackInitFailure() {
        ScheduledExecutorService s = this.scheduler; // NOPMD CloseResource 生命周期对象，init 失败路径统一关闭
        this.scheduler = null;
        if (s != null) {
            s.shutdownNow();
        }
        this.summaryLogScheduled = false;
        // 计划采集旁路一并回收：它是在 initScheduler 之后创建的，
        // 若初始化在更后面的步骤失败，不回收就会留下一条没有 owner 的采样线程
        destroyPlanCollection();
        // 治理控制器、metrics 与归因指标 MBean、归因/染色对象一并回收
        // （fail-open：不留半初始化对象，也不留已注册的 MBean）
        teardownInMemoryState();
        releaseAuditHook();
        // 初始化失败 → 全量 fail-open：所有回调直接放行
        this.loader = null;
    }

    /**
     * 回收内存态与已注册 MBean（destroy / 初始化失败共用）。
     *
     * <p>两个调用点原先各写一遍「取出字段 → 判空 → unregister → 置空」，
     * 既重复又让两个方法的圈复杂度都顶到阈值。抽出来既消重复也留出复杂度余量。</p>
     */
    private void teardownInMemoryState() {
        GovernanceController gc = this.governanceController;
        this.governanceController = null;
        if (gc != null) {
            gc.unregister();
        }
        AuditMetrics m = this.metrics;
        this.metrics = null;
        if (m != null) {
            m.unregister();
        }
        // 归因/染色本身无外部资源（纯内存缓存），但归因指标 MBean 需注销，否则泄漏
        AttributionMetrics am = this.attributionMetrics;
        this.attributionMetrics = null;
        if (am != null) {
            am.unregister();
        }
        this.attributionResolver = null;
        this.sqlMarking = null;
    }

    /**
     * 摘除本实例在 {@link RuleAuditHook} 中注册的 listener（P-01）。
     *
     * <p>只摘自己那条：早期实现调 {@code clearListener()} 会清空全局注册表，
     * 多数据源下一个 filter 销毁就让其他存活数据源全部失去 {@code UnknownNodeCounts}。
     * key 置空保证幂等（init 失败 / destroy 重复调用都安全）。</p>
     */
    private void releaseAuditHook() {
        Object key = this.auditHookKey;
        if (key != null) {
            RuleAuditHook.unregister(key);
            this.auditHookKey = null;
        }
    }

    @Override
    public void destroy() {
        ScheduledExecutorService s = this.scheduler; // NOPMD CloseResource 生命周期对象，destroy 中统一关闭
        this.scheduler = null;
        if (s != null) {
            s.shutdownNow();
        }
        destroyPlanCollection();
        teardownInMemoryState();
        releaseAuditHook();
        LOG.info("whaleAudit filter 已销毁");
    }

    /**
     * 仅供测试注入佐证器（包级可见）。
     *
     * <p>为什么需要它：真实降级链路要求执行计划给出 {@code EFFECTIVE}，而测试环境
     * 只有 H2 —— H2 的 {@code EXPLAIN} 返回单列文本树、没有 {@code type}/{@code key} 列，
     * 解析结果恒为 {@code UNKNOWN}+{@code NONE}，<b>永远走不到降级分支</b>。
     * 因此降级接线只能用桩计划验证；真实 MySQL 的降级效果由手动验证清单覆盖。</p>
     *
     * @param corroborator 佐证器，可为 null（等价于关闭）
     */
    void setCorroboratorForTest(PlanCorroborator corroborator) {
        this.corroborator = corroborator;
    }

    /**
     * 仅供测试：注入一个"已启用"的采集供给，使主路径计算内容摘要并按 contentDigest 走佐证/WH009。
     *
     * <p>真实启用 explain 会拉起采样线程并连数据源；而「佐证接线」这类用例只想验证
     * 「证据 → 级别改写」，不希望旁路线程介入。注入一个 {@code isEnabled()==true} 但
     * {@code submit} 为空实现的供给，即可在不触发采集的前提下让 contentDigest 被计算，
     * 从而驱动注入的桩佐证器 / 桩证据查询。</p>
     *
     * @param planFeed 测试供给；null 视为 {@link PlanFeed#noop()}
     */
    void setPlanFeedForTest(PlanFeed planFeed) {
        this.planFeed = planFeed == null ? PlanFeed.noop() : planFeed;
    }

    /** 释放计划采集资源（destroy 阶段）：先停旁路线程再摘 JMX，顺序不可反。 */
    private void destroyPlanCollection() {        // 佐证器先置空：它引用 sidecar，留着就多一条「旁路已停但佐证还在」的错配状态
        this.corroborator = null;
        // 采集供给与 WH009 判定也一并复位：feed 引用 sidecar，留着会在旁路已停后仍被主路径调用
        this.planFeed = PlanFeed.noop();
        this.planRuleEvaluator = null;
        this.planEvidenceQuery = PlanEvidenceQuery.none();
        ExplainSidecar sidecar = this.planSidecar;
        this.planSidecar = null;
        if (sidecar != null) {
            // close() 内部已保证幂等且不抛异常；仍有 null 检查以覆盖「从未启用」这一常态
            sidecar.close();
        }
        PlanMetrics pm = this.planMetrics;
        this.planMetrics = null;
        if (pm != null) {
            // 先停调度再注销：反过来的话，调度线程可能在 MBean 已摘除后仍尝试写指标
            pm.stopSummaryLog();
            pm.unregister();
        }
    }

    /**
     * 手动热加载（JMX/测试入口）。成功且配置内容变化时整体失效缓存。
     */
    @SuppressFBWarnings(value = "CRLF_INJECTION_LOGS", justification = "CRLF_INJECTION_LOGS 日志实参为内部状态/配置值/异常消息，非外部不可信输入，无日志注入面")
    public synchronized void reload() {
        if (loader == null) {
            return;
        }
        String before = configSignature();
        if (loader.reload()) {
            warnIfDruidTooOld(loader.current().getAuditConfig());
            String after = configSignature();
            if (!after.equals(before)) {
                templateCache.clear();
                negativeCache.clear();
                if (LOG.isInfoEnabled()) {
                    LOG.info("whaleAudit 配置热加载成功，缓存整体失效: {}", loader.current().getAuditConfig());
                }
            } else {
                LOG.info("whaleAudit 配置热加载完成，内容无变化");
            }
        }
    }

    /**
     * 配置内容签名（F3）：仅由配置内容构成，排除 configVersion——版本号只在内容
     * 变化时递增（RuleConfigLoader 侧守卫），签名不含版本可保证无变化 reload
     * 比对恒等，缓存不被周期性误清。
     */
    private String configSignature() {
        RuleConfigLoader.LoadedConfig lc = loader.current();
        AuditConfig ac = lc.getAuditConfig();
        return String.valueOf(ac.isEnabled()) + '|' + ac.isShadow() + '|' + ac.getEnv() + '|' + ac.getDbType()
                + '|' + ac.getCacheMaxEntries() + '|' + ac.getNegativeCacheMaxEntries()
                + '|' + ac.getNegativeCacheTtlSeconds() + '|' + ac.getParseFailAction()
                + '|' + ac.getMaxSqlBytes() + '|' + ac.getMaxBooleanTerms() + '|' + ac.getMaxParenDepth()
                + '|' + ac.isSummaryLogEnabled() + '|' + ac.getGovernanceMode()
                + '|' + ac.getAppName() + '|' + lc.getRules();
    }

    private void scheduledReloadCheck() {
        try {
            reload();
        } catch (Throwable t) { // NOPMD AvoidCatchingThrowable 有意的 fail-open 安全网：定时任务异常不外溢
            // WARN + 堆栈：配置热加载静默失效是运维盲区，30s 周期下持续失败应当可见（评审 C-Major-1）
            LOG.warn("whaleAudit 定时热加载检查异常（fail-open，沿用现有配置继续运行）", t);
        }
    }

    // ------------------------------------------------------------------
    // 回调覆盖（签名 = druid 1.2.28 Filter 接口真实方法）
    // ------------------------------------------------------------------

    // ---- 物理建连：首连触发 dbType 探测（设计 §5，每数据源仅一次） ----

    /**
     * 物理建连回调。真实连接由链尾完成（chain 返回后连接可用），
     * 首次建连时用该连接做 dbType 校验。探测绝不影响建连结果：
     * 探测自身异常按 fail-open 吞掉（计数 + WARN），不向建连方传播。
     */
    @Override
    public com.alibaba.druid.proxy.jdbc.ConnectionProxy connection_connect(
            FilterChain chain, Properties info) throws SQLException {
        com.alibaba.druid.proxy.jdbc.ConnectionProxy conn = chain.connection_connect(info);
        try {
            if (probeOnce.compareAndSet(false, true)) {
                runDbTypeProbe(conn);
            }
        } catch (Throwable t) { // NOPMD AvoidCatchingThrowable 有意的 fail-open 安全网：探测不影响建连
            // 探测不影响连接可用性：fail-open
            failOpen(t);
        }
        return conn;
    }

    /**
     * 首连 dbType 校验：MISMATCHED → WARN 日志 + 指标告警计数（不拒绝启动）；
     * UNKNOWN 单次 WARN（probe 内部）。
     *
     * <p><b>为什么是 WARN 而不是 ERROR</b>：配置方言与实际产品不符时，whaleAudit
     * 仍然正常工作——AST 解析走配置的方言，只是「解析口径与真实库可能不同」这一
     * 可能性被记录下来。用 ERROR 输出一条明写「不影响启动/连接」的消息，会让接入方
     * 误判为故障并去排查一个不存在的问题（实测在合法场景下就会触发：用 H2 先跑通
     * 链路、生产再切 MySQL 的常见做法，以及单元测试环境）。统观测信号由
     * {@code ProbeMismatchCount} 指标承担，不依赖日志级别。</p>
     */
    @SuppressFBWarnings(value = "CRLF_INJECTION_LOGS", justification = "CRLF_INJECTION_LOGS 日志实参为内部状态/配置值/异常消息，非外部不可信输入，无日志注入面")
    private void runDbTypeProbe(com.alibaba.druid.proxy.jdbc.ConnectionProxy conn) {
        if (conn == null || loader == null) {
            return;
        }
        DbType dbType = loader.current().getAuditConfig().getDbType();
        DbTypeProbe.ProbeResult result = dbTypeProbe.probe(conn, dbType);
        if (result.getStatus() == DbTypeProbe.Status.MISMATCHED) {
            AuditMetrics m = metrics;
            if (m != null) {
                m.incProbeMismatch();
            }
            logProbeMismatch(dbType, result);
        }
        // UNKNOWN 的降级链与单次 WARN 由 DbTypeProbe 内部处理
    }

    /**
     * 输出「配置方言与真实产品不符」的告警。
     *
     * <p>单独成方法而不是内联：消息含 3 个参数与字符串拼接，需要日志级别守卫
     * （低于 WARN 时不该付出求值成本），但把守卫内联进探测主流程会给它平白增加
     * 一个分支——探测逻辑本身与「这条日志是否输出」是两件事。</p>
     */
    @SuppressFBWarnings(value = "CRLF_INJECTION_LOGS", justification = "CRLF_INJECTION_LOGS 日志实参为内部状态/配置值/异常消息，非外部不可信输入，无日志注入面")
    private static void logProbeMismatch(DbType dbType, DbTypeProbe.ProbeResult result) {
        // PMD 只认「LOG.xxx 外层包一个 if」，认不出 early-return 形式的守卫，故显式抑制。
        // 本方法开头就是守卫，且方法只做这一件事——内联 if 反而会抬高 runDbTypeProbe 的 CCN。
        if (!LOG.isWarnEnabled()) {
            return;
        }
        LOG.warn("whaleAudit dbType 探测不匹配: 配置 dbType={}, 实际产品=\"{}\", 探测方式={}, " // NOPMD GuardLogStatement 本方法第 557 行已 early-return 守卫
                        + "解析方言与真实库可能不符（仅告警，不影响启动/连接；"
                        + "请确认 whale.audit.dbtype 配置是否正确）",
                dbType, result.getProductName(), result.getMethod());
    }

    // ---- PreparedStatement 创建 ----

    /**
     * 对将要下发给数据库的 SQL 应用染色（v0.5.0）。
     *
     * <p><b>为什么染色放在这里而不是 {@link #audit} 内部</b>：
     * {@code audit} 的职责是「判断该不该拦」，它的入参是<b>原始 SQL</b>；
     * 染色是「给已放行的 SQL 加注释」，属于「怎么把 SQL 交给数据库」。
     * 若在 audit 内部染色，指纹、缓存键、日志里的 SQL 都会带上注释 ——
     * 那会让同一模板在染色前后产生两种指纹，把缓存和限流全部打乱。
     *
     * <p><b>指纹为什么不受影响</b>：本方法只在 {@code audit(sql)} <b>之后</b>调用，
     * 此时指纹已基于原始 SQL 算完并写入缓存键。染色结果只流向 {@code chain}，
     * 不回流到审计判定。这个顺序是本设计成立的前提，改动时必须保持。
     *
     * <p>任何异常都返回原始 SQL（fail-open）：染色失败最多让人失去归因信息，
     * 绝不能让业务 SQL 执行失败。
     *
     * @param sql 原始 SQL
     * @return 染色后的 SQL；未启用染色或失败时返回原对象
     */
    private String applyMarking(String sql) {
        SqlMarking marking = this.sqlMarking;
        if (marking == null || !marking.isEnabled() || sql == null) {
            return sql;
        }
        try {
            AttributionResolver resolver = this.attributionResolver;
            if (resolver == null) {
                return sql;
            }
            RuleConfigLoader.LoadedConfig lc = loader == null ? null : loader.current();
            if (lc == null) {
                return sql;
            }
            AuditConfig ac = lc.getAuditConfig();
            String fingerprint = SqlFingerprints.parameterize(sql, ac.getDbType());
            if (fingerprint == null) {
                return sql;
            }
            Attribution attribution = resolver.resolve(ac.getDbType(), ac.getConfigVersion(), fingerprint);
            return marking.apply(sql, attribution, ac.getDbType());
        } catch (Throwable t) { // NOPMD AvoidCatchingThrowable 染色失败必须放行原始 SQL
            if (LOG.isWarnEnabled()) {
                LOG.warn("whaleAudit 染色失败，使用原始 SQL 执行: {}", t.getClass().getName());
            }
            return sql;
        }
    }

    @Override
    public com.alibaba.druid.proxy.jdbc.PreparedStatementProxy connection_prepareStatement(
            FilterChain chain, ConnectionProxy connection, String sql) throws SQLException {
        SQLException block = audit(sql);
        if (block != null) {
            throw block;
        }
        return chain.connection_prepareStatement(connection, applyMarking(sql));
    }

    @Override
    public com.alibaba.druid.proxy.jdbc.PreparedStatementProxy connection_prepareStatement(
            FilterChain chain, ConnectionProxy connection, String sql, int autoGeneratedKeys) throws SQLException {
        SQLException block = audit(sql);
        if (block != null) {
            throw block;
        }
        return chain.connection_prepareStatement(connection, applyMarking(sql), autoGeneratedKeys);
    }

    @Override
    public com.alibaba.druid.proxy.jdbc.PreparedStatementProxy connection_prepareStatement(
            FilterChain chain, ConnectionProxy connection, String sql, int[] columnIndexes) throws SQLException {
        SQLException block = audit(sql);
        if (block != null) {
            throw block;
        }
        return chain.connection_prepareStatement(connection, applyMarking(sql), columnIndexes);
    }

    @Override
    public com.alibaba.druid.proxy.jdbc.PreparedStatementProxy connection_prepareStatement(
            FilterChain chain, ConnectionProxy connection, String sql, String[] columnNames) throws SQLException {
        SQLException block = audit(sql);
        if (block != null) {
            throw block;
        }
        return chain.connection_prepareStatement(connection, applyMarking(sql), columnNames);
    }

    @Override
    public com.alibaba.druid.proxy.jdbc.PreparedStatementProxy connection_prepareStatement(
            FilterChain chain, ConnectionProxy connection, String sql, int resultSetType, int resultSetConcurrency)
            throws SQLException {
        SQLException block = audit(sql);
        if (block != null) {
            throw block;
        }
        return chain.connection_prepareStatement(connection, applyMarking(sql), resultSetType, resultSetConcurrency);
    }

    @Override
    public com.alibaba.druid.proxy.jdbc.PreparedStatementProxy connection_prepareStatement(
            FilterChain chain, ConnectionProxy connection, String sql, int resultSetType,
            int resultSetConcurrency, int resultSetHoldability) throws SQLException {
        SQLException block = audit(sql);
        if (block != null) {
            throw block;
        }
        return chain.connection_prepareStatement(connection, applyMarking(sql), resultSetType, resultSetConcurrency,
                resultSetHoldability);
    }

    // ---- CallableStatement 创建 ----

    @Override
    public com.alibaba.druid.proxy.jdbc.CallableStatementProxy connection_prepareCall(
            FilterChain chain, ConnectionProxy connection, String sql) throws SQLException {
        SQLException block = audit(sql);
        if (block != null) {
            throw block;
        }
        return chain.connection_prepareCall(connection, sql);
    }

    @Override
    public com.alibaba.druid.proxy.jdbc.CallableStatementProxy connection_prepareCall(
            FilterChain chain, ConnectionProxy connection, String sql, int resultSetType, int resultSetConcurrency)
            throws SQLException {
        SQLException block = audit(sql);
        if (block != null) {
            throw block;
        }
        return chain.connection_prepareCall(connection, sql, resultSetType, resultSetConcurrency);
    }

    @Override
    public com.alibaba.druid.proxy.jdbc.CallableStatementProxy connection_prepareCall(
            FilterChain chain, ConnectionProxy connection, String sql, int resultSetType,
            int resultSetConcurrency, int resultSetHoldability) throws SQLException {
        SQLException block = audit(sql);
        if (block != null) {
            throw block;
        }
        return chain.connection_prepareCall(connection, sql, resultSetType, resultSetConcurrency, resultSetHoldability);
    }

    // ---- Statement 直传 ----

    @Override
    public com.alibaba.druid.proxy.jdbc.ResultSetProxy statement_executeQuery(
            FilterChain chain, StatementProxy statement, String sql) throws SQLException {
        SQLException block = audit(sql);
        if (block != null) {
            throw block;
        }
        return chain.statement_executeQuery(statement, sql);
    }

    @Override
    public int statement_executeUpdate(FilterChain chain, StatementProxy statement, String sql) throws SQLException {
        SQLException block = audit(sql);
        if (block != null) {
            throw block;
        }
        return chain.statement_executeUpdate(statement, sql);
    }

    @Override
    public int statement_executeUpdate(FilterChain chain, StatementProxy statement, String sql, int autoGeneratedKeys)
            throws SQLException {
        SQLException block = audit(sql);
        if (block != null) {
            throw block;
        }
        return chain.statement_executeUpdate(statement, sql, autoGeneratedKeys);
    }

    @Override
    public int statement_executeUpdate(FilterChain chain, StatementProxy statement, String sql, int[] columnIndexes)
            throws SQLException {
        SQLException block = audit(sql);
        if (block != null) {
            throw block;
        }
        return chain.statement_executeUpdate(statement, sql, columnIndexes);
    }

    @Override
    public int statement_executeUpdate(FilterChain chain, StatementProxy statement, String sql, String[] columnNames)
            throws SQLException {
        SQLException block = audit(sql);
        if (block != null) {
            throw block;
        }
        return chain.statement_executeUpdate(statement, sql, columnNames);
    }

    @Override
    public boolean statement_execute(FilterChain chain, StatementProxy statement, String sql) throws SQLException {
        SQLException block = audit(sql);
        if (block != null) {
            throw block;
        }
        return chain.statement_execute(statement, sql);
    }

    @Override
    public boolean statement_execute(FilterChain chain, StatementProxy statement, String sql, int autoGeneratedKeys)
            throws SQLException {
        SQLException block = audit(sql);
        if (block != null) {
            throw block;
        }
        return chain.statement_execute(statement, sql, autoGeneratedKeys);
    }

    @Override
    public boolean statement_execute(FilterChain chain, StatementProxy statement, String sql, int[] columnIndexes)
            throws SQLException {
        SQLException block = audit(sql);
        if (block != null) {
            throw block;
        }
        return chain.statement_execute(statement, sql, columnIndexes);
    }

    @Override
    public boolean statement_execute(FilterChain chain, StatementProxy statement, String sql, String[] columnNames)
            throws SQLException {
        SQLException block = audit(sql);
        if (block != null) {
            throw block;
        }
        return chain.statement_execute(statement, sql, columnNames);
    }

    // ---- 批处理：回调不携带 SQL，从 StatementProxy 的 batch SQL 列表逐条取出（设计 §3.1） ----

    @Override
    public int[] statement_executeBatch(FilterChain chain, StatementProxy statement) throws SQLException {
        try {
            auditBatchSqls(statement.getBatchSqlList());
        } catch (SQLException rethrow) {
            throw rethrow;
        } catch (Throwable t) { // NOPMD AvoidCatchingThrowable 有意的 fail-open 安全网：批处理审计异常不外溢
            failOpen(t);
        }
        return chain.statement_executeBatch(statement);
    }

    /**
     * 逐条审计批处理 SQL。
     *
     * <p>抽出来只为压下 {@code statement_executeBatch} 的嵌套深度（原先是
     * try → if/else → for → if 四层）。语义完全不变，包括两点刻意设计：</p>
     * <ul>
     *   <li><b>空/缺失的批列表要计覆盖盲区</b>：{@code getBatchSqlList()} 返回 null 或空时，
     *       说明这条批处理调用拿不到 SQL 文本，属于「审计覆盖不到」而非「审计通过」，
     *       必须显式计数，否则覆盖率会虚高；</li>
     *   <li><b>任一语句阻断立即抛出，后续语句不再审计</b>：与单语句行为一致，
     *       避免「前三条已阻断、第四条又被放过」的半执行语义。</li>
     * </ul>
     *
     * @param batchSqls 批处理 SQL 列表，可为 null
     * @return 正常返回表示全部放行
     * @throws SQLException 任一语句被阻断
     */
    private void auditBatchSqls(List<String> batchSqls) throws SQLException {
        if (batchSqls == null || batchSqls.isEmpty()) {
            incCoverageGap();
            return;
        }
        for (String sql : batchSqls) {
            SQLException block = audit(sql);
            if (block != null) {
                throw block;
            }
        }
    }

    // ------------------------------------------------------------------
    // 审计主流程
    // ------------------------------------------------------------------

    /**
     * 审计一条 SQL。返回 null=放行；返回 SQLException=阻断（由回调抛给调用方）。
     *
     * <p>本方法自身绝不抛异常（全量 fail-open）。它只做「取配置 → 跳闸判断 →
     * 转交解析阶段 → 转交评估阶段」，具体分支逻辑分别在 {@link SqlParseStage}
     * 与 {@link StatementEvaluator} 里，这样 Filter 本身只保留装配与适配职责。</p>
     *
     * @param sql 待审计 SQL
     * @return null=放行；非 null=阻断（由调用方抛出）
     */
    private SQLException audit(String sql) {
        if (sql == null || sql.trim().isEmpty()) {
            // 取不到 SQL 的调用：覆盖盲区计数，不静默（设计 §3.1）
            incCoverageGap();
            return null;
        }
        try {
            RuleConfigLoader.LoadedConfig lc = loader.current();
            AuditConfig ac = lc.getAuditConfig();
            if (!ac.isEnabled() || InternalSqlMarker.isInternalSql()) {
                return null; // kill switch 关闭 / 本组件探测 SQL：直接放行（短路顺序与原判定一致）
            }
            AuditMetrics m = metrics;
            if (m != null) {
                m.incTotalEvaluations();
            }
            SqlParseStage.ParseOutcome parsed = parseStage(m).parse(sql, ac);
            if (!parsed.isParsed()) {
                return parsed.block();
            }
            return evaluator(m).evaluate(sql, parsed.statements(), ac.getDbType(), lc, ac);
        } catch (Throwable t) { // NOPMD AvoidCatchingThrowable 有意的 fail-open 安全网：审计主流程绝不抛异常
            failOpen(t);
            return null;
        }
    }

    /** 按当前装配构造解析阶段（每次新建：负缓存/上报器/指标都可能在 reload 中被替换）。 */
    private SqlParseStage parseStage(AuditMetrics m) {
        return new SqlParseStage(negativeCache, reporter, returningRecoveryLogged, m);
    }

    /** 按当前装配构造评估阶段（每次新建，理由同上；处置器再按调用时装配新建）。 */
    private StatementEvaluator evaluator(AuditMetrics m) {
        return new StatementEvaluator(templateCache, m, druidVersion,
                new StatementEvaluator.DisposerFactory() {
                    @Override
                    public ViolationDisposer create() {
                        return disposer();
                    }
                }, planFeed);
    }

    /** 覆盖盲区计数（fail-open 判空守卫） */
    private void incCoverageGap() {
        AuditMetrics m = metrics;
        if (m != null) {
            m.incCallbackCoverageGap();
        }
    }

    /**
     * 读取台账陈旧告警阈值（小时，issue #71 FC-02）：缺失或非法一律回落默认 7 天。
     *
     * <p>刻意不 fail-closed：这是一个<b>纯观测口径</b>的调参。配错时让审计行为
     * 受影响（比如因此放宽告警）比「忽略这个值、用默认阈值」更糟——后者至少不会
     * 因为一个手误改变系统行为。故非法值走 WARN + 默认。</p>
     */
    private static long readStaleAlertHours(Properties jdbcParams, String dsId) {
        long fallback = AuditMetrics.DEFAULT_STALE_THRESHOLD_HOURS;
        if (jdbcParams == null) {
            return fallback;
        }
        String raw = jdbcParams.getProperty(RuleConfigLoader.KEY_EXEMPTIONS_STALE_ALERT_HOURS);
        if (raw == null || raw.trim().isEmpty()) {
            return fallback;
        }
        try {
            long hours = Long.parseLong(raw.trim());
            if (hours > 0L) {
                return hours;
            }
            LOG.warn("whaleAudit {} 非法（须为正数），回落默认 {} 小时: ds={}",
                    RuleConfigLoader.KEY_EXEMPTIONS_STALE_ALERT_HOURS, fallback, dsId);
        } catch (NumberFormatException e) {
            LOG.warn("whaleAudit {} 非法（非数字），回落默认 {} 小时: ds={}",
                    RuleConfigLoader.KEY_EXEMPTIONS_STALE_ALERT_HOURS, fallback, dsId);
        }
        return fallback;
    }

    /**
     * 按<b>当前</b>装配构造一个处置器。
     *
     * <p>每次处置都新建（见 {@link ViolationDisposer} 构造器注释）：治理控制器 /
     * 佐证器 / 计划指标这三个字段都会在 {@code reload()} 与 {@code destroy()} 中被
     * 重新赋值或置空，长期持有会让处置看到已回收的旧对象。</p>
     */
    private ViolationDisposer disposer() {
        return new ViolationDisposer(DisposalContext.builder(reporter)
                .metrics(metrics)
                .governance(governanceController)
                .corroborator(corroborator)
                .planMetrics(planMetrics)
                .planEvaluation(planRuleEvaluator, planEvidenceQuery)
                .attribution(attributionResolver)
                .build());
    }

    /** fail-open 统一出口：放行 + 计数 + 日志，绝不让审计器自身故障影响业务 SQL */
    @SuppressFBWarnings(value = "CRLF_INJECTION_LOGS", justification = "CRLF_INJECTION_LOGS 日志实参为内部状态/配置值/异常消息，非外部不可信输入，无日志注入面")
    private void failOpen(Throwable t) {
        AuditMetrics m = metrics;
        if (m != null) {
            m.incInternalError();
        }
        if (LOG.isWarnEnabled()) {
            LOG.warn("whaleAudit 审计器内部异常，fail-open 放行: {}", t.toString());
        }
    }
    // ------------------------------------------------------------------
    // 观测入口（集成测试 / 运维）
    // ------------------------------------------------------------------

    public AuditMetrics getMetrics() {
        return metrics;
    }

    /** 治理控制器（集成测试 / 运维入口；init 失败 fail-open 时可能为 null） */
    public GovernanceController getGovernanceController() {
        return governanceController;
    }

    /** 周期汇总日志任务是否已调度（summaryLogEnabled=false 时为 false） */
    boolean summaryLogScheduled() {
        return summaryLogScheduled;
    }

    TemplateCache templateCache() {
        return templateCache;
    }

    NegativeCache negativeCache() {
        return negativeCache;
    }

    /**
     * G4 未知节点计数 listener：只持有目标 {@link AuditMetrics}，不引用外部 Filter 实例。
     *
     * <p>独立成静态类而非匿名类：匿名形态会被 SpotBugs 判为可静态化（SIC_INNER_SHOULD_BE_STATIC_ANON），
     * 而此处确实无隐式外部引用，具名静态类同时提升可读性与可测试性。</p>
     */
    private static final class UnknownNodeListener implements RuleAuditHook.Listener {
        private final AuditMetrics metrics;

        UnknownNodeListener(AuditMetrics metrics) {
            this.metrics = metrics;
        }

        @Override
        public void onUnknownNode(String nodeType) {
            metrics.onUnknownNode(nodeType);
        }
    }

    /** 命名 daemon 线程工厂（调度线程不阻止 JVM 退出）。 */
    private static final class DaemonThreadFactory implements ThreadFactory {
        private final String name;

        DaemonThreadFactory(String name) {
            this.name = name;
        }

        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, name);
            t.setDaemon(true);
            return t;
        }
    }

    /**
     * 周期汇总日志任务：<b>命名类而非匿名类</b>，把 fail-open 兜底从 {@code initScheduler} 的
     * 匿名体里提出来。
     *
     * <p>为什么值得单独成类：匿名 {@link Runnable} 让 {@code initScheduler()} 的缩进达到 6 层
     * （被 Gate 4 的 {@code clean-code.deep-nesting} 判为过深）。更深一层的问题是，
     * {@code scheduleWithFixedDelay} 有个反直觉的语义——任务抛一次异常，<b>后续所有执行都会被取消</b>，
     * 且异常被吞进 {@code Future} 不留痕迹。所以这里的 try-catch 不是风格问题，
     * 而是「汇总日志能不能持续出现」的唯一保障；写成命名类之后它可以被单独审阅，
     * 也不会在下次改动 {@code initScheduler} 时被顺手删掉。</p>
     */
    private final class SummaryLogTask implements Runnable {
        @Override
        public void run() {
            try {
                AuditMetrics mm = metrics;
                if (mm != null) {
                    mm.logSummary();
                }
            } catch (Throwable t) { // NOPMD AvoidCatchingThrowable 有意的 fail-open 安全网：汇总日志异常不影响调度线程
                LOG.warn("whaleAudit 指标汇总异常（fail-open，不影响调度线程）", t);
            }
        }
    }
}
