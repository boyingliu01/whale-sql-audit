package io.github.boyingliu01.whaleaudit.filter;

import com.alibaba.druid.filter.FilterAdapter;
import com.alibaba.druid.filter.FilterChain;
import com.alibaba.druid.proxy.jdbc.ConnectionProxy;
import com.alibaba.druid.proxy.jdbc.DataSourceProxy;
import com.alibaba.druid.proxy.jdbc.StatementProxy;
import io.github.boyingliu01.whaleaudit.cache.NegativeCache;
import io.github.boyingliu01.whaleaudit.cache.TemplateCache;
import io.github.boyingliu01.whaleaudit.explain.PlanCorroborator;
import io.github.boyingliu01.whaleaudit.governance.GovernanceController;
import io.github.boyingliu01.whaleaudit.metrics.AuditMetrics;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;

import java.sql.SQLException;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Druid 适配器：把 Druid Filter 链上的回调翻译成 {@link AuditEngine} 的池无关调用。
 *
 * <h3>职责边界（issue #79 子问题 1 的前置）</h3>
 * <p>本类<b>只做两件事</b>：</p>
 * <ol>
 *   <li>实现 Druid 的 {@code FilterAdapter} 回调，从链上拿到 SQL 文本并交回原始/染色后的 SQL；</li>
 *   <li>把 Druid 的 {@code DataSourceProxy} 与连接参数交给 {@link AuditEngine}。</li>
 * </ol>
 * <p>审计判定、缓存、治理、指标、旁路装配、热加载、生命周期<b>全部</b>在 engine 里。
 * 本类不认识 {@code RuleConfigLoader} / {@code TemplateCache} / {@code StatementEvaluator}，
 * 也不持有任何审计状态——这让「换一个连接池」只是<b>另写一个同等厚度的适配器</b>，
 * 而不是复制一份审计逻辑。</p>
 *
 * <h3>为什么 engine 不直接收 {@code DataSourceProxy}</h3>
 * <p>因为那样 engine 就要 import Druid 的连接池类型，「池无关」就只是句口号。
 * engine 收的是 {@code Object}（仅用于执行计划采集取连接，而
 * {@code PlanCollectorFactory.assemble} 的第一参本来就声明为 {@code Object}），
 * 于是 engine 的 import 里<b>没有任何 {@code com.alibaba.druid.filter} /
 * {@code .proxy} 包</b>——这条边界由 {@code PoolSeamBoundaryTest} 守着。</p>
 *
 * <h3>公开门面保持不变</h3>
 * <p>{@link #getMetrics()} / {@link #getGovernanceController()} / {@link #reload()} 等
 * 仍留在本类并委派给 engine：已有接入方（demo / bench / e2e / 测试）通过
 * {@code WhaleAuditFilter} 拿它们，改签名会破坏二进制兼容，而这与「拆 engine」
 * 是两件无关的事。</p>
 */
public class WhaleAuditFilter extends FilterAdapter {

    /** 阻断 SQLException 的固定 SQLState / vendorCode（设计 §3.5） */
    public static final String BLOCK_SQLSTATE = AuditEngine.BLOCK_SQLSTATE;
    public static final int BLOCK_VENDOR_CODE = AuditEngine.BLOCK_VENDOR_CODE;

    /** JDBC 参数中的数据源标识键（JMX ObjectName 区分多数据源） */
    public static final String KEY_DATA_SOURCE_ID = AuditEngine.KEY_DATA_SOURCE_ID;

    /** 审计引擎：本实例的全部审计状态与行为都在它里面。init 前为 null（回调直接放行）。 */
    private volatile AuditEngine engine;

    /** dbType 首连探测防重入：并发建连时仅一个线程真正执行（每池实例一次）。 */
    private final AtomicBoolean probeOnce = new AtomicBoolean(false);

    /**
     * init 之前注入的“模拟运行时 Druid 版本”（测试接缝）。
     *
     * <p>必需而非多余：{@code druidVersionWarningIsEmittedOnceAtInit} 要在
     * <b>装配发生之前</b>设定版本，才能验证“init 阶段也会告警”。拆 engine 后版本字段在
     * engine 上，而 engine 到 init 才创建——只给 engine 加 setter 会让这条用例失去时序。
     * 这里先接住，init 建好 engine 后转交。</p>
     */
    private volatile String preInitDruidVersion;

    // ------------------------------------------------------------------
    // 生命周期：只负责「把 Druid 的东西交给 engine」，其余全在 engine
    // ------------------------------------------------------------------

    @Override
    public void init(DataSourceProxy dataSource) {
        Properties jdbcParams = dataSource == null ? null : dataSource.getConnectProperties();
        String dsId = jdbcParams == null ? null : jdbcParams.getProperty(KEY_DATA_SOURCE_ID);
        AuditEngine e = new AuditEngine(dataSource, jdbcParams, dsId);
        String pendingVersion = this.preInitDruidVersion;
        if (pendingVersion != null) {
            e.setDruidVersionForTest(pendingVersion);
        }
        this.engine = e;
        e.init();
    }

    @Override
    public void destroy() {
        AuditEngine e = this.engine;
        if (e != null) {
            e.destroy();
        }
    }

    /** 手动热加载（JMX/测试入口）。 */
    public void reload() {
        AuditEngine e = this.engine;
        if (e != null) {
            e.reload();
        }
    }

    // ------------------------------------------------------------------
    // 观测入口（集成测试 / 运维）：委派给 engine，签名保持不变
    // ------------------------------------------------------------------

    public AuditMetrics getMetrics() {
        AuditEngine e = this.engine;
        return e == null ? null : e.getMetrics();
    }

    /** 治理控制器（集成测试 / 运维入口；init 失败 fail-open 时可能为 null） */
    public GovernanceController getGovernanceController() {
        AuditEngine e = this.engine;
        return e == null ? null : e.getGovernanceController();
    }

    // ------------------------------------------------------------------
    // 测试注入点：原样委派（这些是包内可见的测试接缝，语义未变）
    // ------------------------------------------------------------------

    /** 注入“模拟运行时 Druid 版本”；init 前调用会被暂存并在 init 时转交 engine。 */
    void setDruidVersionForTest(String version) {
        AuditEngine e = this.engine;
        if (e == null) {
            this.preInitDruidVersion = version;
            return;
        }
        e.setDruidVersionForTest(version);
    }

    void setCorroboratorForTest(PlanCorroborator corroborator) {
        AuditEngine e = this.engine;
        if (e != null) {
            e.setCorroboratorForTest(corroborator);
        }
    }

    void setPlanFeedForTest(PlanFeed planFeed) {
        AuditEngine e = this.engine;
        if (e != null) {
            e.setPlanFeedForTest(planFeed);
        }
    }

    // 以下包内可见访问器保留原签名：已有测试经它们观察 engine 状态（缓存是否被清、
    // 汇总日志是否调度）。它们是**测试接缝**而非产品 API，但仍不能随意改——
    // 改签名等于悄悄降低既有测试的观察能力。

    boolean summaryLogScheduled() {
        AuditEngine e = this.engine;
        return e != null && e.summaryLogScheduled();
    }

    TemplateCache templateCache() {
        AuditEngine e = this.engine;
        return e == null ? null : e.templateCache();
    }

    NegativeCache negativeCache() {
        AuditEngine e = this.engine;
        return e == null ? null : e.negativeCache();
    }

    // ------------------------------------------------------------------
    // 回调覆盖（签名 = druid 1.2.28 Filter 接口真实方法）
    // 每个回调的形状都一样：取 SQL → 交 engine 审计 → 阻断则抛 → 否则放行（必要时染色）
    // ------------------------------------------------------------------

    @Override
    public com.alibaba.druid.proxy.jdbc.ConnectionProxy connection_connect(
            FilterChain chain, Properties info) throws SQLException {
        com.alibaba.druid.proxy.jdbc.ConnectionProxy conn = chain.connection_connect(info);
        try {
            // 防重入状态留在适配器（每个引擎恰好对应一个池实例），engine 只做探测本身。
            AuditEngine e = this.engine;
            if (e != null && probeOnce.compareAndSet(false, true)) {
                e.runDbTypeProbe(conn);
            }
        } catch (Throwable t) { // NOPMD AvoidCatchingThrowable 有意的 fail-open 安全网：探测不影响建连
            // 探测不影响连接可用性：fail-open
            engine.failOpen(t);
        }
        return conn;
    }


    // ---- PreparedStatement 创建 ----


    @Override
    public com.alibaba.druid.proxy.jdbc.PreparedStatementProxy connection_prepareStatement(
            FilterChain chain, ConnectionProxy connection, String sql) throws SQLException {
        SQLException block = engine.audit(sql);
        if (block != null) {
            throw block;
        }
        return chain.connection_prepareStatement(connection, engine.applyMarking(sql));
    }

    @Override
    public com.alibaba.druid.proxy.jdbc.PreparedStatementProxy connection_prepareStatement(
            FilterChain chain, ConnectionProxy connection, String sql, int autoGeneratedKeys) throws SQLException {
        SQLException block = engine.audit(sql);
        if (block != null) {
            throw block;
        }
        return chain.connection_prepareStatement(connection, engine.applyMarking(sql), autoGeneratedKeys);
    }

    @Override
    public com.alibaba.druid.proxy.jdbc.PreparedStatementProxy connection_prepareStatement(
            FilterChain chain, ConnectionProxy connection, String sql, int[] columnIndexes) throws SQLException {
        SQLException block = engine.audit(sql);
        if (block != null) {
            throw block;
        }
        return chain.connection_prepareStatement(connection, engine.applyMarking(sql), columnIndexes);
    }

    @Override
    public com.alibaba.druid.proxy.jdbc.PreparedStatementProxy connection_prepareStatement(
            FilterChain chain, ConnectionProxy connection, String sql, String[] columnNames) throws SQLException {
        SQLException block = engine.audit(sql);
        if (block != null) {
            throw block;
        }
        return chain.connection_prepareStatement(connection, engine.applyMarking(sql), columnNames);
    }

    @Override
    public com.alibaba.druid.proxy.jdbc.PreparedStatementProxy connection_prepareStatement(
            FilterChain chain, ConnectionProxy connection, String sql, int resultSetType, int resultSetConcurrency)
            throws SQLException {
        SQLException block = engine.audit(sql);
        if (block != null) {
            throw block;
        }
        return chain.connection_prepareStatement(connection, engine.applyMarking(sql), resultSetType, resultSetConcurrency);
    }

    @Override
    public com.alibaba.druid.proxy.jdbc.PreparedStatementProxy connection_prepareStatement(
            FilterChain chain, ConnectionProxy connection, String sql, int resultSetType,
            int resultSetConcurrency, int resultSetHoldability) throws SQLException {
        SQLException block = engine.audit(sql);
        if (block != null) {
            throw block;
        }
        return chain.connection_prepareStatement(connection, engine.applyMarking(sql), resultSetType, resultSetConcurrency,
                resultSetHoldability);
    }

    // ---- CallableStatement 创建 ----

    @Override
    public com.alibaba.druid.proxy.jdbc.CallableStatementProxy connection_prepareCall(
            FilterChain chain, ConnectionProxy connection, String sql) throws SQLException {
        SQLException block = engine.audit(sql);
        if (block != null) {
            throw block;
        }
        return chain.connection_prepareCall(connection, sql);
    }

    @Override
    public com.alibaba.druid.proxy.jdbc.CallableStatementProxy connection_prepareCall(
            FilterChain chain, ConnectionProxy connection, String sql, int resultSetType, int resultSetConcurrency)
            throws SQLException {
        SQLException block = engine.audit(sql);
        if (block != null) {
            throw block;
        }
        return chain.connection_prepareCall(connection, sql, resultSetType, resultSetConcurrency);
    }

    @Override
    public com.alibaba.druid.proxy.jdbc.CallableStatementProxy connection_prepareCall(
            FilterChain chain, ConnectionProxy connection, String sql, int resultSetType,
            int resultSetConcurrency, int resultSetHoldability) throws SQLException {
        SQLException block = engine.audit(sql);
        if (block != null) {
            throw block;
        }
        return chain.connection_prepareCall(connection, sql, resultSetType, resultSetConcurrency, resultSetHoldability);
    }

    // ---- Statement 直传 ----

    @Override
    public com.alibaba.druid.proxy.jdbc.ResultSetProxy statement_executeQuery(
            FilterChain chain, StatementProxy statement, String sql) throws SQLException {
        SQLException block = engine.audit(sql);
        if (block != null) {
            throw block;
        }
        return chain.statement_executeQuery(statement, sql);
    }

    @Override
    public int statement_executeUpdate(FilterChain chain, StatementProxy statement, String sql) throws SQLException {
        SQLException block = engine.audit(sql);
        if (block != null) {
            throw block;
        }
        return chain.statement_executeUpdate(statement, sql);
    }

    @Override
    public int statement_executeUpdate(FilterChain chain, StatementProxy statement, String sql, int autoGeneratedKeys)
            throws SQLException {
        SQLException block = engine.audit(sql);
        if (block != null) {
            throw block;
        }
        return chain.statement_executeUpdate(statement, sql, autoGeneratedKeys);
    }

    @Override
    public int statement_executeUpdate(FilterChain chain, StatementProxy statement, String sql, int[] columnIndexes)
            throws SQLException {
        SQLException block = engine.audit(sql);
        if (block != null) {
            throw block;
        }
        return chain.statement_executeUpdate(statement, sql, columnIndexes);
    }

    @Override
    public int statement_executeUpdate(FilterChain chain, StatementProxy statement, String sql, String[] columnNames)
            throws SQLException {
        SQLException block = engine.audit(sql);
        if (block != null) {
            throw block;
        }
        return chain.statement_executeUpdate(statement, sql, columnNames);
    }

    @Override
    public boolean statement_execute(FilterChain chain, StatementProxy statement, String sql) throws SQLException {
        SQLException block = engine.audit(sql);
        if (block != null) {
            throw block;
        }
        return chain.statement_execute(statement, sql);
    }

    @Override
    public boolean statement_execute(FilterChain chain, StatementProxy statement, String sql, int autoGeneratedKeys)
            throws SQLException {
        SQLException block = engine.audit(sql);
        if (block != null) {
            throw block;
        }
        return chain.statement_execute(statement, sql, autoGeneratedKeys);
    }

    @Override
    public boolean statement_execute(FilterChain chain, StatementProxy statement, String sql, int[] columnIndexes)
            throws SQLException {
        SQLException block = engine.audit(sql);
        if (block != null) {
            throw block;
        }
        return chain.statement_execute(statement, sql, columnIndexes);
    }

    @Override
    public boolean statement_execute(FilterChain chain, StatementProxy statement, String sql, String[] columnNames)
            throws SQLException {
        SQLException block = engine.audit(sql);
        if (block != null) {
            throw block;
        }
        return chain.statement_execute(statement, sql, columnNames);
    }

    // ---- 批处理：回调不携带 SQL，从 StatementProxy 的 batch SQL 列表逐条取出（设计 §3.1） ----

    @Override
    public int[] statement_executeBatch(FilterChain chain, StatementProxy statement) throws SQLException {
        try {
            engine.auditBatchSqls(statement.getBatchSqlList());
        } catch (SQLException rethrow) {
            throw rethrow;
        } catch (Throwable t) { // NOPMD AvoidCatchingThrowable 有意的 fail-open 安全网：批处理审计异常不外溢
            engine.failOpen(t);
        }
        return chain.statement_executeBatch(statement);
    }
}
