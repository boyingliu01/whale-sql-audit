package com.hj.whaleaudit.filter;

import com.alibaba.druid.DbType;
import com.alibaba.druid.VERSION;
import com.alibaba.druid.filter.FilterAdapter;
import com.alibaba.druid.filter.FilterChain;
import com.alibaba.druid.proxy.jdbc.ConnectionProxy;
import com.alibaba.druid.proxy.jdbc.DataSourceProxy;
import com.alibaba.druid.proxy.jdbc.StatementProxy;
import com.alibaba.druid.sql.SQLUtils;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.hj.whaleaudit.api.RuleConfig;
import com.hj.whaleaudit.api.Violation;
import com.hj.whaleaudit.api.ViolationLevel;
import com.hj.whaleaudit.api.WhaleRule;
import com.hj.whaleaudit.cache.NegativeCache;
import com.hj.whaleaudit.cache.TemplateCache;
import com.hj.whaleaudit.config.AuditConfig;
import com.hj.whaleaudit.config.RuleConfigLoader;
import com.hj.whaleaudit.fingerprint.SqlFingerprints;
import com.hj.whaleaudit.governance.GovernanceController;
import com.hj.whaleaudit.metrics.AuditMetrics;
import com.hj.whaleaudit.probe.DbTypeProbe;
import com.hj.whaleaudit.probe.InternalSqlMarker;
import com.hj.whaleaudit.rules.RuleAuditHook;
import com.hj.whaleaudit.rules.WhaleRules;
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
 * 解析（失败走 NegativeCache + parseFailAction 默认 ALLOW + WARN + 指标）→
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

    private volatile RuleConfigLoader loader;
    private volatile TemplateCache templateCache;
    private volatile NegativeCache negativeCache;
    private volatile AuditMetrics metrics;
    private volatile ViolationReporter reporter;
    /** 分阶段治理控制器（REQ-G3~G7）；init 创建注册、destroy 注销 */
    private volatile GovernanceController governanceController;
    private volatile ScheduledExecutorService scheduler;
    private volatile String druidVersion = VERSION.getVersionNumber();
    /** 周期汇总日志任务是否已调度（F5 开关观测口） */
    private volatile boolean summaryLogScheduled;

    public WhaleAuditFilter() {
    }

    // ------------------------------------------------------------------
    // 生命周期
    // ------------------------------------------------------------------

    @Override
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
            if (metrics.register()) {
                LOG.info("whaleAudit JMX 注册成功: {}", metrics.getObjectName());
            } // 失败已降级为仅周期日志，不阻断

            // 分阶段治理控制器（REQ-G3~G7）：JMX 注册失败降级仅内存，不阻断初始化
            this.governanceController = new GovernanceController(dsId, metrics, loader);
            if (governanceController.register()) {
                LOG.info("whaleAudit 治理 JMX 注册成功: {}", governanceController.getObjectName());
            }

            // G4 未知节点计数：listener 由 filter 层注入 rules 层（rules 零依赖不破坏）
            final AuditMetrics m = this.metrics;
            RuleAuditHook.setListener(new RuleAuditHook.Listener() {
                @Override
                public void onUnknownNode(String nodeType) {
                    m.onUnknownNode(nodeType);
                }
            });

            ThreadFactory tf = new ThreadFactory() {
                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "whale-audit-scheduler");
                    t.setDaemon(true);
                    return t;
                }
            };
            this.scheduler = Executors.newSingleThreadScheduledExecutor(tf);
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
                        } catch (Throwable t) {
                            LOG.debug("whaleAudit 指标汇总异常: {}", t.toString());
                        }
                    }
                }, AuditMetrics.SUMMARY_PERIOD_MINUTES, AuditMetrics.SUMMARY_PERIOD_MINUTES, TimeUnit.MINUTES);
                this.summaryLogScheduled = true;
            }

            LOG.info("whaleAudit filter 初始化完成: {}", ac);
        } catch (Throwable t) {
            // M4：初始化失败时回收已创建的调度线程池
            ScheduledExecutorService s = this.scheduler;
            this.scheduler = null;
            if (s != null) {
                s.shutdownNow();
            }
            this.summaryLogScheduled = false;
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
            RuleAuditHook.clearListener();
            // 初始化失败 → 全量 fail-open：所有回调直接放行
            this.loader = null;
            LOG.error("whaleAudit filter 初始化失败，所有 SQL 直接放行（fail-open）", t);
        }
    }

    @Override
    public void destroy() {
        ScheduledExecutorService s = this.scheduler;
        this.scheduler = null;
        if (s != null) {
            s.shutdownNow();
        }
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
        RuleAuditHook.clearListener();
        LOG.info("whaleAudit filter 已销毁");
    }

    /**
     * 手动热加载（JMX/测试入口）。成功且配置内容变化时整体失效缓存。
     */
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
                LOG.info("whaleAudit 配置热加载成功，缓存整体失效: {}", loader.current().getAuditConfig());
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
        } catch (Throwable t) {
            LOG.debug("whaleAudit 定时热加载检查异常: {}", t.toString());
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
        } catch (Throwable t) {
            // 探测不影响连接可用性：fail-open
            failOpen(t);
        }
        return conn;
    }

    /** 首连 dbType 校验：MISMATCHED → ERROR 日志 + 指标告警计数（不拒绝启动）；UNKNOWN 单次 WARN（probe 内部） */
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
        } catch (Throwable t) {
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
        if (sql == null || sql.trim().isEmpty()) {
            // 取不到 SQL 的调用：覆盖盲区计数，不静默（设计 §3.1）
            AuditMetrics m = metrics;
            if (m != null) {
                m.incCallbackCoverageGap();
            }
            return null;
        }
        try {
            RuleConfigLoader.LoadedConfig lc = loader.current();
            AuditConfig ac = lc.getAuditConfig();
            if (!ac.isEnabled()) {
                return null; // kill switch：直接放行
            }
            if (InternalSqlMarker.isInternalSql()) {
                return null; // 本组件探测 SQL：跳过审计
            }
            AuditMetrics m = metrics;
            if (m != null) {
                m.incTotalEvaluations();
            }

            // ① 负缓存：解析失败结论命中则不重复解析
            String negKey = NegativeCache.keyOf(sql);
            if (negativeCache.get(negKey)) {
                if (m != null) {
                    m.incNegativeCacheHit();
                    m.incParseFail();
                }
                reporter.reportParseFailure(sql, "negative-cache-hit");
                return parseFailResult(ac, sql);
            }

            // ② 解析（多语句返回列表逐条处理）
            List<SQLStatement> statements;
            try {
                statements = SQLUtils.parseStatements(sql, ac.getDbType());
            } catch (Exception e) {
                negativeCache.put(negKey);
                if (m != null) {
                    m.incParseFail();
                }
                reporter.reportParseFailure(sql, rootMessage(e));
                return parseFailResult(ac, sql);
            }
            if (statements == null || statements.isEmpty()) {
                if (m != null) {
                    m.incParseFail();
                }
                reporter.reportParseFailure(sql, "empty-statement-list");
                return parseFailResult(ac, sql);
            }

            // ③ 逐语句评估
            for (SQLStatement st : statements) {
                SQLException block = evaluateStatement(sql, st, ac.getDbType(), lc, ac);
                if (block != null) {
                    return block;
                }
            }
            return null;
        } catch (Throwable t) {
            failOpen(t);
            return null;
        }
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
            if (rc == null || !rc.isEnabled() || rc.getLevel() == ViolationLevel.OFF) {
                continue;
            }
            boolean cacheable = rule.cacheable();
            if (onlyUncacheable && cacheable) {
                continue;
            }
            if (!appliesTo(rule, st)) {
                continue;
            }
            List<Violation> vs;
            try {
                vs = rule.check(st, dbType, rc);
            } catch (Throwable t) {
                // 每规则独立 fail-open：放行 + 计数 + 日志
                failOpen(t);
                continue;
            }
            if (vs == null || vs.isEmpty()) {
                continue;
            }
            result.addAll(vs);
            if (cacheableOut != null && cacheable) {
                cacheableOut.addAll(vs);
            }
        }
        return result;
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
            // 有效级别解析（fail-open 判空守卫：gc 缺失或解析 null 回退配置级别，绝不静默丢弃）
            RuleConfig rc = lc.getRuleConfig(v.getRuleId());
            ViolationLevel eff = gc == null ? v.getLevel() : gc.resolveEffectiveLevel(rc, ac);
            if (eff == null) {
                eff = v.getLevel(); // rc 未知（理论不可达）时 fail-open 回退，杜绝 ruleId|null 计数
            }
            if (m != null) {
                m.incViolation(v.getRuleId(), eff);
            }
            Violation enriched = withFingerprint(v, fingerprint, eff);
            if (eff == ViolationLevel.WARN) {
                reporter.report(enriched);
            } else if (eff == ViolationLevel.ERROR && block == null) {
                boolean effective = ac.isBlockingEffective() && rc != null && !rc.isShadow();
                if (effective) {
                    if (m != null) {
                        m.incBlocked();
                    }
                    reporter.report(enriched);
                    block = new SQLException(
                            "whaleAudit 阻断 | ruleId=" + v.getRuleId()
                                    + " | fingerprint=\"" + fingerprint + "\""
                                    + " | desc=\"" + v.getViolationDesc() + "\""
                                    + "（SQLState=" + BLOCK_SQLSTATE + ", vendorCode=" + BLOCK_VENDOR_CODE
                                    + "，应用可据此区分审计阻断与真实数据库故障）",
                            BLOCK_SQLSTATE, BLOCK_VENDOR_CODE);
                } else {
                    // shadow / prod 强制观测：只计数不阻断
                    if (m != null) {
                        m.incShadow();
                    }
                    reporter.report(enriched);
                }
            }
        }
        return block;
    }

    /**
     * 规则层未填 sqlFingerprint 时（参数化输出属 filter 层职责），用本次评估的
     * 参数化指纹补齐，保证违规日志结构化字段完整（设计 §3.2）；
     * 级别写入治理封顶后的有效级别（REQ-G8）。
     */
    private static Violation withFingerprint(Violation v, String fingerprint, ViolationLevel effLevel) {
        if (v.getSqlFingerprint() != null || fingerprint == null) {
            return v;
        }
        return Violation.builder()
                .ruleId(v.getRuleId())
                .level(effLevel)
                .sqlFingerprint(fingerprint)
                .dbType(v.getDbType())
                .tables(v.getTables())
                .violationDesc(v.getViolationDesc())
                .timestamp(v.getTimestamp())
                .build();
    }

    /**
     * 解析失败处置：默认 ALLOW；配置 BLOCK 且阻断真实生效（isBlockingEffective）时
     * 阻断（同 93001/WA001 语义）。prod/shadow 强制观测（G1）时降级：不阻断，
     * warn 记录 + shadow 计数（与违规 error 处置同口径）。
     */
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
            LOG.warn("whaleAudit 解析失败配置 parseFailAction=BLOCK，但阻断未生效（prod/shadow 强制观测），"
                    + "降级放行 | sample=\"{}\"", truncate(sql));
        }
        return null;
    }

    /** fail-open 统一出口：放行 + 计数 + 日志，绝不让审计器自身故障影响业务 SQL */
    private void failOpen(Throwable t) {
        AuditMetrics m = metrics;
        if (m != null) {
            m.incInternalError();
        }
        LOG.warn("whaleAudit 审计器内部异常，fail-open 放行: {}", t.toString());
    }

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
}
