package io.github.boyingliu01.whaleaudit.filter;

import com.alibaba.druid.DbType;
import com.alibaba.druid.VERSION;
import com.alibaba.druid.filter.FilterAdapter;
import com.alibaba.druid.filter.FilterChain;
import com.alibaba.druid.proxy.jdbc.ConnectionProxy;
import com.alibaba.druid.proxy.jdbc.DataSourceProxy;
import com.alibaba.druid.proxy.jdbc.StatementProxy;
import com.alibaba.druid.sql.ast.SQLStatement;
import io.github.boyingliu01.whaleaudit.api.RuleConfig;
import io.github.boyingliu01.whaleaudit.api.Violation;
import io.github.boyingliu01.whaleaudit.api.ViolationLevel;
import io.github.boyingliu01.whaleaudit.api.WhaleRule;
import io.github.boyingliu01.whaleaudit.cache.NegativeCache;
import io.github.boyingliu01.whaleaudit.cache.TemplateCache;
import io.github.boyingliu01.whaleaudit.config.AuditConfig;
import io.github.boyingliu01.whaleaudit.config.RuleConfigLoader;
import io.github.boyingliu01.whaleaudit.explain.ExplainConfig;
import io.github.boyingliu01.whaleaudit.explain.ExplainSidecar;
import io.github.boyingliu01.whaleaudit.explain.PlanCollectorFactory;
import io.github.boyingliu01.whaleaudit.explain.PlanCorroborator;
import io.github.boyingliu01.whaleaudit.explain.PlanEvidence;
import io.github.boyingliu01.whaleaudit.explain.PlanMetrics;
import io.github.boyingliu01.whaleaudit.fingerprint.SqlFingerprints;
import io.github.boyingliu01.whaleaudit.governance.GovernanceController;
import io.github.boyingliu01.whaleaudit.metrics.AuditMetrics;
import io.github.boyingliu01.whaleaudit.probe.DbTypeProbe;
import io.github.boyingliu01.whaleaudit.probe.InternalSqlMarker;
import io.github.boyingliu01.whaleaudit.rules.RuleAuditHook;
import io.github.boyingliu01.whaleaudit.rules.Whale006FunctionWrappedColumn;
import io.github.boyingliu01.whaleaudit.rules.WhaleRules;
import io.github.boyingliu01.whaleaudit.sql.SqlParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;

/**
 * whaleAudit 核心 Filter：在 Druid filter 链中对程序侧 SQL 做 AST 级规范审计。
 *
 * <p><b>回调覆盖（设计 §3.1 矩阵，签名以 druid 1.2.25 真实 API 为准）</b>：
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
    private volatile ScheduledExecutorService scheduler;
    private volatile String druidVersion = VERSION.getVersionNumber();
    /** 周期汇总日志任务是否已调度（F5 开关观测口） */
    private volatile boolean summaryLogScheduled;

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
            this.metrics = new AuditMetrics(dsId);
            this.reporter = new ViolationReporter();
            registerJmx(dsId);

            // G4 未知节点计数：listener 由 filter 层注入 rules 层（rules 零依赖不破坏）
            // P-01：按本实例的 key 注册，多数据源互不覆盖；destroy 时只摘自己那条
            final AuditMetrics m = this.metrics;
            this.auditHookKey = new Object();
            RuleAuditHook.setListener(this.auditHookKey, new UnknownNodeListener(m));

            initScheduler(ac);
            initPlanCollection(dataSource, jdbcParams, dsId);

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
            scheduler.scheduleWithFixedDelay(new Runnable() {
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
            }, AuditMetrics.SUMMARY_PERIOD_MINUTES, AuditMetrics.SUMMARY_PERIOD_MINUTES, TimeUnit.MINUTES);
            this.summaryLogScheduled = true;
        }
    }

    /**
     * 装配执行计划采集旁路（init 阶段，REQ-E1）。
     *
     * <p>本方法刻意<b>不写任何 try/catch</b>：所有失败都已由
     * {@code PlanCollectorFactory.assemble} 内部降级为「不可用」并返回，
     * 而它自己又保证永不抛异常。若在这里再包一层 catch，就等于承认工厂可能抛异常 ——
     * 那会让后续维护者以为「这里有失败可能」，从而在别处也加防御，最终到处都是 try/catch。</p>
     *
     * <p>注意传入的是 {@code dataSource} 原始对象（类型 {@code DataSourceProxy}），
     * 由工厂内部判定它是否实现了 {@code javax.sql.DataSource} ——
     * 这正是不在 Filter 里直接调 {@code getConnection()} 的原因（HC-9）。</p>
     */
    private void initPlanCollection(DataSourceProxy dataSource, Properties jdbcParams, String dsId) {
        PlanCollectorFactory.Assembly assembly =
                PlanCollectorFactory.assemble(dataSource, jdbcParams, dsId);
        if (assembly.isAvailable()) {
            this.planSidecar = assembly.getSidecar();
            this.planMetrics = assembly.getMetrics();
            this.corroborator = buildCorroborator(assembly.getSidecar());
        } else if (LOG.isDebugEnabled()) {
            // 不可用是常态（默认关闭），只在 debug 记录原因，避免默认配置下产生噪声
            LOG.debug("whaleAudit 计划采集未启用: {}", assembly.getUnavailabilityReason());
        }
    }

    /**
     * 构建 WH006 计划佐证器（REQ-E7）。
     *
     * <p>{@code corroborate} 默认 false：此时佐证器恒返回「不降级」，行为与 v0.3.4
     * 完全一致，连计划缓存都不会去查（见 {@link PlanCorroborator#evaluate}）。</p>
     *
     * <p>查询入口做成 lambda 而非直接持有 sidecar：佐证器只会「按 key 查缓存」，
     * 给它一个更窄的接口，将来若要把查询换成 JMX 或别的来源，不必改佐证器。</p>
     */
    private static PlanCorroborator buildCorroborator(final ExplainSidecar sidecar) {
        ExplainConfig cfg = sidecar.getConfig();
        PlanCorroborator.PlanLookup lookup = new PlanCorroborator.PlanLookup() {
            @Override
            public PlanEvidence find(String sqlDigest) {
                // 按指纹查（不是按缓存键）：佐证只有 sqlDigest，拼不出
                // dbType|sqlDigest|schemaVersion|configVersion 四元组键
                return sidecar.findPlanByDigest(sqlDigest);
            }
        };
        // 记忆否决必须交给佐证器自己判定，不能指望调用方记得查：
        // 「记忆命中则不降级」是 REQ-E7 硬约束，留在外层就留了漏报口子
        PlanCorroborator.MemoryProbe memory = new PlanCorroborator.MemoryProbe() {
            @Override
            public boolean suppress(String sqlDigest) {
                return sidecar.isDowngradeSuppressed(sqlDigest);
            }
        };
        return new PlanCorroborator(cfg.isCorroborate(), lookup, memory);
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
        // 治理控制器一并回收（fail-open 不留半初始化对象）
        GovernanceController gc = this.governanceController;
        this.governanceController = null;
        if (gc != null) {
            gc.unregister();
        }
        // 已注册的 metrics MBean 与静态 listener 同步回收，防泄漏（盲评 m4）
        AuditMetrics m0 = this.metrics;
        if (m0 != null) {
            m0.unregister();
        }
        this.metrics = null;
        releaseAuditHook();
        // 初始化失败 → 全量 fail-open：所有回调直接放行
        this.loader = null;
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
        GovernanceController gc = this.governanceController;
        this.governanceController = null;
        if (gc != null) {
            gc.unregister();
        }
        AuditMetrics m = this.metrics;
        if (m != null) {
            m.unregister();
        }
        this.metrics = null;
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

    /** 释放计划采集资源（destroy 阶段）：先停旁路线程再摘 JMX，顺序不可反。 */
    private void destroyPlanCollection() {        // 佐证器先置空：它引用 sidecar，留着就多一条「旁路已停但佐证还在」的错配状态
        this.corroborator = null;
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
                + '|' + ac.isSummaryLogEnabled() + '|' + ac.getGovernanceMode() + '|' + lc.getRules();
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
    // 回调覆盖（签名 = druid 1.2.25 Filter 接口真实方法）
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

    /** 首连 dbType 校验：MISMATCHED → ERROR 日志 + 指标告警计数（不拒绝启动）；UNKNOWN 单次 WARN（probe 内部） */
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
            LOG.error("whaleAudit dbType 探测不匹配: 配置 dbType={}, 实际产品=\"{}\", 探测方式={}, "
                            + "解析方言与真实库可能不符（仅告警，不影响启动/连接）",
                    dbType, result.getProductName(), result.getMethod());
        }
        // UNKNOWN 的降级链与单次 WARN 由 DbTypeProbe 内部处理
    }

    // ---- PreparedStatement 创建 ----

    @Override
    public com.alibaba.druid.proxy.jdbc.PreparedStatementProxy connection_prepareStatement(
            FilterChain chain, ConnectionProxy connection, String sql) throws SQLException {
        SQLException block = audit(sql);
        if (block != null) {
            throw block;
        }
        return chain.connection_prepareStatement(connection, sql);
    }

    @Override
    public com.alibaba.druid.proxy.jdbc.PreparedStatementProxy connection_prepareStatement(
            FilterChain chain, ConnectionProxy connection, String sql, int autoGeneratedKeys) throws SQLException {
        SQLException block = audit(sql);
        if (block != null) {
            throw block;
        }
        return chain.connection_prepareStatement(connection, sql, autoGeneratedKeys);
    }

    @Override
    public com.alibaba.druid.proxy.jdbc.PreparedStatementProxy connection_prepareStatement(
            FilterChain chain, ConnectionProxy connection, String sql, int[] columnIndexes) throws SQLException {
        SQLException block = audit(sql);
        if (block != null) {
            throw block;
        }
        return chain.connection_prepareStatement(connection, sql, columnIndexes);
    }

    @Override
    public com.alibaba.druid.proxy.jdbc.PreparedStatementProxy connection_prepareStatement(
            FilterChain chain, ConnectionProxy connection, String sql, String[] columnNames) throws SQLException {
        SQLException block = audit(sql);
        if (block != null) {
            throw block;
        }
        return chain.connection_prepareStatement(connection, sql, columnNames);
    }

    @Override
    public com.alibaba.druid.proxy.jdbc.PreparedStatementProxy connection_prepareStatement(
            FilterChain chain, ConnectionProxy connection, String sql, int resultSetType, int resultSetConcurrency)
            throws SQLException {
        SQLException block = audit(sql);
        if (block != null) {
            throw block;
        }
        return chain.connection_prepareStatement(connection, sql, resultSetType, resultSetConcurrency);
    }

    @Override
    public com.alibaba.druid.proxy.jdbc.PreparedStatementProxy connection_prepareStatement(
            FilterChain chain, ConnectionProxy connection, String sql, int resultSetType,
            int resultSetConcurrency, int resultSetHoldability) throws SQLException {
        SQLException block = audit(sql);
        if (block != null) {
            throw block;
        }
        return chain.connection_prepareStatement(connection, sql, resultSetType, resultSetConcurrency, resultSetHoldability);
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
            List<String> batchSqls = statement.getBatchSqlList();
            if (batchSqls == null || batchSqls.isEmpty()) {
                AuditMetrics m = metrics;
                if (m != null) {
                    m.incCallbackCoverageGap();
                }
            } else {
                for (String sql : batchSqls) {
                    SQLException block = audit(sql);
                    if (block != null) {
                        throw block;
                    }
                }
            }
        } catch (SQLException rethrow) {
            throw rethrow;
        } catch (Throwable t) { // NOPMD AvoidCatchingThrowable 有意的 fail-open 安全网：批处理审计异常不外溢
            failOpen(t);
        }
        return chain.statement_executeBatch(statement);
    }

    // ------------------------------------------------------------------
    // 审计主流程
    // ------------------------------------------------------------------

    /**
     * 审计一条 SQL。返回 null=放行；返回 SQLException=阻断（由回调抛给调用方）。
     * 本方法自身绝不抛异常（全量 fail-open）。
     */
    private SQLException audit(String sql) {
        if (isMissingSql(sql)) {
            // 取不到 SQL 的调用：覆盖盲区计数，不静默（设计 §3.1）
            incCoverageGap();
            return null;
        }
        try {
            RuleConfigLoader.LoadedConfig lc = loader.current();
            AuditConfig ac = lc.getAuditConfig();
            if (auditSkipped(ac)) {
                return null; // kill switch 关闭 / 本组件探测 SQL：直接放行（短路顺序与原判定一致）
            }
            AuditMetrics m = metrics;
            if (m != null) {
                m.incTotalEvaluations();
            }

            // ① 负缓存：解析失败结论命中则不重复解析（fail-open 结论为 null 也直接放行，绝不继续解析）
            String negKey = NegativeCache.keyOf(sql);
            if (negativeCache.get(negKey)) {
                negativeCacheHit(sql, m);
                return parseFailResult(ac, sql);
            }

            // ② 解析（多语句返回列表逐条处理）。解析失败走 RETURNING 剥离恢复
            //    （issue #12：Druid 1.2.25 PG 方言不支持 DELETE...RETURNING，
            //    Prisma/Hibernate delete 全形态；恢复成功继续正常评估，不写负缓存）
            List<SQLStatement> statements;
            try {
                SqlParser.ParseResult pr = SqlParser.parse(sql, ac.getDbType());
                statements = pr.getStatements();
                if (pr.isRecovered()) {
                    onReturningRecovered(sql, m);
                }
            } catch (Exception e) {
                return parseFailureResult(sql, ac, negKey, m, rootMessage(e), true);
            }
            if (statements == null || statements.isEmpty()) {
                return parseFailureResult(sql, ac, negKey, m, "empty-statement-list", false);
            }

            // ③ 逐语句评估
            return evaluateStatements(sql, statements, ac.getDbType(), lc, ac);
        } catch (Throwable t) { // NOPMD AvoidCatchingThrowable 有意的 fail-open 安全网：审计主流程绝不抛异常
            failOpen(t);
            return null;
        }
    }

    /** SQL 缺失或空白：无法审计的回调覆盖盲区 */
    private static boolean isMissingSql(String sql) {
        return sql == null || sql.trim().isEmpty();
    }

    /** 覆盖盲区计数（fail-open 判空守卫） */
    private void incCoverageGap() {
        AuditMetrics m = metrics;
        if (m != null) {
            m.incCallbackCoverageGap();
        }
    }

    /** 审计跳过判定：kill switch 关闭优先于内部 SQL 标记（短路顺序不变） */
    private static boolean auditSkipped(AuditConfig ac) {
        return !ac.isEnabled() || InternalSqlMarker.isInternalSql();
    }

    /** 负缓存命中：计数 + 上报（返回值由调用方统一走 parseFailResult，fail-open 时为 null 也直接放行） */
    private void negativeCacheHit(String sql, AuditMetrics m) {
        if (m != null) {
            m.incNegativeCacheHit();
            m.incParseFail();
        }
        reporter.reportParseFailure(sql, "negative-cache-hit");
    }

    /**
     * 解析失败处置：按需写负缓存 + 计数 + 上报 + 配置化处置结果。
     * 仅解析异常路径写负缓存（putNegativeCache=true）；空语句列表不写。
     */
    private SQLException parseFailureResult(String sql, AuditConfig ac, String negKey, AuditMetrics m,
                                            String reason, boolean putNegativeCache) {
        if (putNegativeCache) {
            negativeCache.put(negKey);
        }
        if (m != null) {
            m.incParseFail();
        }
        reporter.reportParseFailure(sql, reason);
        return parseFailResult(ac, sql);
    }

    /**
     * RETURNING 剥离恢复命中（issue #12）：计数 + 每 Filter 实例仅一次 WARN。
     * 高频 ORM delete 路径按次 WARN 会刷屏，持续性观测由 parseRecovered 指标
     * （JMX + 5 分钟汇总日志）承担；单次 WARN 保证方言盲区兜底首次可见。
     */
    @SuppressFBWarnings(value = "CRLF_INJECTION_LOGS", justification = "CRLF_INJECTION_LOGS 日志实参为内部状态/配置值/异常消息，非外部不可信输入，无日志注入面")
    private void onReturningRecovered(String sql, AuditMetrics m) {
        if (m != null) {
            m.incParseRecovered();
        }
        if (returningRecoveryLogged.compareAndSet(false, true) && LOG.isWarnEnabled()) {
            LOG.warn("whaleAudit 解析恢复：直接解析失败，剥离顶层 RETURNING 后重试成功"
                    + "（Druid 方言盲区兜底，issue #12；该提示每数据源仅打印一次，"
                    + "持续计数见 parseRecovered 指标）| sample=\"{}\"", truncate(sql));
        }
    }

    /** 逐语句评估：任一语句返回阻断即短路返回 */
    private SQLException evaluateStatements(String sql, List<SQLStatement> statements, DbType dbType,
                                            RuleConfigLoader.LoadedConfig lc, AuditConfig ac) {
        for (SQLStatement st : statements) {
            SQLException block = evaluateStatement(sql, st, dbType, lc, ac);
            if (block != null) {
                return block;
            }
        }
        return null;
    }

    /** 单条语句：缓存查询 → 规则评估 → 处置 */
    private SQLException evaluateStatement(String rawSql, SQLStatement st, DbType dbType,
                                           RuleConfigLoader.LoadedConfig lc, AuditConfig ac) {
        String fingerprint = SqlFingerprints.parameterize(st, dbType);
        List<Violation> violations;
        if (fingerprint == null) {
            // 参数化失败（罕见）：不缓存，直接实判
            violations = runRules(st, dbType, lc, false, new ArrayList<Violation>());
            return dispose(violations, lc, ac, truncate(rawSql));
        }
        String key = TemplateCache.buildKey(dbType, druidVersion, ac.getConfigVersion(), fingerprint);
        List<Violation> cached = templateCache.get(key);
        AuditMetrics m = metrics;
        if (cached != null) {
            // 缓存命中：按缓存结论处置 + 值敏感规则（WH005）每次实判
            if (m != null) {
                m.incCacheHit();
            }
            List<Violation> all = new ArrayList<Violation>(cached);
            all.addAll(runRules(st, dbType, lc, true, null));
            return dispose(all, lc, ac, fingerprint);
        }
        if (m != null) {
            m.incCacheMiss();
        }
        List<Violation> cacheableOut = new ArrayList<Violation>();
        violations = runRules(st, dbType, lc, false, cacheableOut);
        // 解析成功的语句写正缓存（仅可缓存规则的结论）；LRU 淘汰按差值同步到指标
        long evictionsBefore = templateCache.getEvictions();
        templateCache.put(key, cacheableOut);
        if (m != null) {
            m.incCacheEviction(templateCache.getEvictions() - evictionsBefore);
        }
        return dispose(violations, lc, ac, fingerprint);
    }

    /**
     * 规则评估：预过滤（enabled/level/nodeTypes）→ check（每规则独立 try-catch fail-open）。
     *
     * @param onlyUncacheable true=只跑值敏感规则（缓存命中路径，WH005 每次实判）
     * @param cacheableOut    收集可缓存规则的结论（null=不收集）
     */
    private List<Violation> runRules(SQLStatement st, DbType dbType, RuleConfigLoader.LoadedConfig lc,
                                     boolean onlyUncacheable, List<Violation> cacheableOut) {
        List<Violation> result = new ArrayList<Violation>();
        for (WhaleRule rule : WhaleRules.defaults()) {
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
     * 规则预过滤：未配置/关闭/级别 OFF、缓存命中路径的值敏感规则、节点类型不匹配 → 跳过。
     * cacheable() 为常量标记，判定顺序（配置 → 缓存路径 → nodeTypes）与原实现一致。
     */
    private static boolean ruleSkipped(WhaleRule rule, RuleConfig rc, SQLStatement st, boolean onlyUncacheable) {
        if (rc == null || !rc.isEnabled() || rc.getLevel() == ViolationLevel.OFF) {
            return true;
        }
        if (onlyUncacheable && rule.cacheable()) {
            return true;
        }
        return !appliesTo(rule, st);
    }

    /** 单规则执行：独立 try-catch fail-open，异常返回 null（放行该规则） */
    private List<Violation> checkRuleSafely(WhaleRule rule, SQLStatement st, DbType dbType, RuleConfig rc) {
        try {
            return rule.check(st, dbType, rc);
        } catch (Throwable t) { // NOPMD AvoidCatchingThrowable 有意的 fail-open 安全网：单规则异常不影响其他规则
            // 每规则独立 fail-open：放行 + 计数 + 日志
            failOpen(t);
            return null;
        }
    }

    /** nodeTypes 预过滤：规则自声明关心的语句根类型 */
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

    /**
     * 处置：按<b>有效级别</b>（治理封顶后，REQ-G8 dispose 单点收口）+ 全局
     * shadow/isBlockingEffective 决定 warn 日志 / shadow 计数 / error 阻断。
     * 指标计数、指纹补齐、上报分支全部使用同一有效级别，保证口径一致。
     */
    private SQLException dispose(List<Violation> violations, RuleConfigLoader.LoadedConfig lc,
                                 AuditConfig ac, String fingerprint) {
        SQLException block = null;
        AuditMetrics m = metrics;
        GovernanceController gc = this.governanceController;
        for (Violation v : violations) {
            RuleConfig rc = lc.getRuleConfig(v.getRuleId());
            Corroboration corroboration = corroborateDown(v, effectiveLevel(v, rc, ac, gc), fingerprint);
            ViolationLevel eff = corroboration.level;
            if (m != null) {
                m.incViolation(v.getRuleId(), eff);
            }
            Violation enriched = withFingerprint(v, fingerprint, eff, corroboration.evidence);
            if (isReportable(eff)) {
                reporter.report(enriched);
            } else if (eff == ViolationLevel.ERROR && block == null) {
                block = disposeError(v, enriched, rc, ac, m, fingerprint);
            }
        }
        return block;
    }

    /**
     * 该级别是否需要走「上报」通道（WARN 与降级后的 INFO 都算）。
     *
     * <p>抽成方法有两个理由：一是 {@link #dispose} 里多一个 {@code ||} 就会把它的
     * CCN 抬过 Gate 3 的 ratchet 基线；二是这条语义值得单独说明 ——
     * <b>INFO 必须上报</b>。降级的目标是让违规退出告警规则，不是让它消失；
     * 若这里只放 WARN 通过，降级后的违规就会被计了数却永不输出，
     * 等于悄悄丢掉了 REQ-E7 明确禁止的「删」。</p>
     */
    private static boolean isReportable(ViolationLevel level) {
        return level == ViolationLevel.WARN || level == ViolationLevel.INFO;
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
     * @param v           违规
     * @param eff         已算出的有效级别
     * @param fingerprint SQL 指纹
     * @return 佐证结果；不降级时 {@code level} 等于传入的 {@code eff}
     */
    private Corroboration corroborateDown(Violation v, ViolationLevel eff, String fingerprint) {
        PlanCorroborator c = this.corroborator;
        if (c == null || eff != ViolationLevel.WARN) {
            return Corroboration.keep(eff);
        }
        if (!Whale006FunctionWrappedColumn.ID.equals(v.getRuleId())) {
            // 佐证只对 WH006 开放：别的规则的「索引失效」结论不来自这个 AST 判据
            return Corroboration.keep(eff);
        }
        PlanCorroborator.Decision decision = c.evaluate(fingerprint);
        if (!decision.downgradable()) {
            if (LOG.isDebugEnabled()) {
                LOG.debug("whaleAudit WH006 不降级: {}", decision.evidence());
            }
            return Corroboration.keep(eff);
        }
        PlanMetrics pm = this.planMetrics;
        if (pm != null) {
            pm.planDowngraded(1L);
        }
        if (LOG.isDebugEnabled()) {
            LOG.debug("whaleAudit WH006 降级为 INFO: {}", decision.evidence());
        }
        return new Corroboration(ViolationLevel.INFO, decision.evidence());
    }

    /**
     * 有效级别解析（REQ-G8 dispose 单点收口）：治理封顶取 resolveEffectiveLevel，
     * gc 缺失或解析结果为 null（rc 未知，理论不可达）时 fail-open 回退违规自带级别，
     * 杜绝 ruleId|null 计数。判定顺序与原实现一致。
     */
    private static ViolationLevel effectiveLevel(Violation v, RuleConfig rc, AuditConfig ac,
                                                 GovernanceController gc) {
        if (gc == null) {
            return v.getLevel();
        }
        ViolationLevel eff = gc.resolveEffectiveLevel(rc, ac);
        return eff == null ? v.getLevel() : eff;
    }

    /** ERROR 级别处置：阻断真实生效时构建阻断异常；shadow / prod 强制观测只计数不阻断 */
    private SQLException disposeError(Violation v, Violation enriched, RuleConfig rc, AuditConfig ac,
                                      AuditMetrics m, String fingerprint) {
        boolean effective = ac.isBlockingEffective() && rc != null && !rc.isShadow();
        if (!effective) {
            // shadow / prod 强制观测：只计数不阻断
            if (m != null) {
                m.incShadow();
            }
            reporter.report(enriched);
            return null;
        }
        if (m != null) {
            m.incBlocked();
        }
        reporter.report(enriched);
        return new SQLException(
                "whaleAudit 阻断 | ruleId=" + v.getRuleId()
                        + " | fingerprint=\"" + fingerprint + "\""
                        + " | desc=\"" + v.getViolationDesc() + "\""
                        + "（SQLState=" + BLOCK_SQLSTATE + ", vendorCode=" + BLOCK_VENDOR_CODE
                        + "，应用可据此区分审计阻断与真实数据库故障）",
                BLOCK_SQLSTATE, BLOCK_VENDOR_CODE);
    }

    /**
     * 规则层未填 sqlFingerprint 时（参数化输出属 filter 层职责），用本次评估的
     * 参数化指纹补齐，保证违规日志结构化字段完整（设计 §3.2）；
     * 级别写入治理封顶后的有效级别（REQ-G8）。
     */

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
     * @param v           原始违规
     * @param fingerprint SQL 指纹（可为 null）
     * @param effLevel    最终有效级别
     * @param planEvidence 降级依据（未降级为 null）
     * @return 用于上报的违规
     */
    private static Violation withFingerprint(Violation v, String fingerprint, ViolationLevel effLevel,
                                             String planEvidence) {
        if (reusableAsIs(v, fingerprint, effLevel, planEvidence)) {
            return v;
        }
        return Violation.builder()
                .ruleId(v.getRuleId())
                .level(effLevel)
                .sqlFingerprint(pickFingerprint(v, fingerprint))
                .dbType(v.getDbType())
                .tables(v.getTables())
                .violationDesc(v.getViolationDesc())
                .timestamp(v.getTimestamp())
                .planEvidence(planEvidence)
                .build();
    }

    /**
     * 原违规对象能否直接复用（无需重建）。
     *
     * <p>拆成方法是为了让 {@link #withFingerprint} 的判定保持单层分支：把三个条件
     * 挤在一个 {@code if} 里会让它的 CCN 越过 Gate 3 的 ratchet 基线。
     * 这三个条件本身同源 —— 任何一项需要改写，就必须重建对象。</p>
     */
    private static boolean reusableAsIs(Violation v, String fingerprint, ViolationLevel effLevel,
                                        String planEvidence) {
        boolean fingerprintReady = v.getSqlFingerprint() != null || fingerprint == null;
        return fingerprintReady && v.getLevel() == effLevel && planEvidence == null;
    }

    /** 优先保留违规自带指纹，缺失时才用外部算出的指纹（null 保持 null）。 */
    private static String pickFingerprint(Violation v, String fingerprint) {
        return v.getSqlFingerprint() != null ? v.getSqlFingerprint() : fingerprint;
    }

    /**
     * 解析失败处置：默认 ALLOW；配置 BLOCK 且阻断真实生效（isBlockingEffective）时
     * 阻断（同 93001/WA001 语义）。prod/shadow 强制观测（G1）时降级：不阻断，
     * warn 记录 + shadow 计数（与违规 error 处置同口径）。
     */
    @SuppressFBWarnings(value = "CRLF_INJECTION_LOGS", justification = "CRLF_INJECTION_LOGS 日志实参为内部状态/配置值/异常消息，非外部不可信输入，无日志注入面")
    private SQLException parseFailResult(AuditConfig ac, String sql) {
        if (ac.getParseFailAction() == AuditConfig.ParseFailAction.BLOCK) {
            if (ac.isBlockingEffective()) {
                return new SQLException(
                        "whaleAudit 阻断（解析失败，parseFailAction=BLOCK） | sample=\"" + truncate(sql) + "\"",
                        BLOCK_SQLSTATE, BLOCK_VENDOR_CODE);
            }
            // prod 只观测不阻断（G1）：降级为 shadow 计数 + warn 日志
            AuditMetrics m = metrics;
            if (m != null) {
                m.incShadow();
            }
            if (LOG.isWarnEnabled()) {
                LOG.warn("whaleAudit 解析失败配置 parseFailAction=BLOCK，但阻断未生效（prod/shadow 强制观测），"
                        + "降级放行 | sample=\"{}\"", truncate(sql));
            }
        }
        return null;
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

    @SuppressFBWarnings(value = "CRLF_INJECTION_LOGS", justification = "CRLF_INJECTION_LOGS 日志实参为内部状态/配置值/异常消息，非外部不可信输入，无日志注入面")
    private static String truncate(String s) {
        if (s == null) {
            return "null";
        }
        return s.length() > 200 ? s.substring(0, 200) + "..." : s;
    }

    private static String rootMessage(Throwable t) {
        String msg = t.getMessage();
        return msg == null || msg.isEmpty() ? t.getClass().getSimpleName() : msg;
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
     * 佐证结果：最终级别 + 降级依据（未降级时依据为 null）。
     *
     * <p>用不可变小对象而不是「写成员字段再由调用方读」，是因为 dispose 可能被
     * 多个业务线程并发调用（Filter 的回调天然是多线程的），共享可变字段会让
     * A 线程的证据串到 B 线程的违规上 —— 这种串扰极难复现，且证据会误导排查。</p>
     *
     * <p>放在类的最后：Checkstyle {@code InnerTypeLast} 要求内部类型在所有成员之后。</p>
     */
    private static final class Corroboration {

        private final ViolationLevel level;
        private final String evidence;

        private Corroboration(ViolationLevel level, String evidence) {
            this.level = level;
            this.evidence = evidence;
        }

        /** 未降级（绝大多数情况）。 */
        private static Corroboration keep(ViolationLevel level) {
            return new Corroboration(level, null);
        }
    }
}
