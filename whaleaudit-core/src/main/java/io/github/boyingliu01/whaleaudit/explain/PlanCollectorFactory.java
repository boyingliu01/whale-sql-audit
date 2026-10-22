package io.github.boyingliu01.whaleaudit.explain;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.sql.Connection;
import java.util.Properties;

/**
 * 计划采集的条件装配器（设计 §6.1）：把「能不能采」「采的话怎么装配」收在一个地方。
 *
 * <h3>一、为什么这里要判 {@code instanceof javax.sql.DataSource}（本项目的最大陷阱）</h3>
 * <p>{@code WhaleAuditFilter.init()} 收到的是 {@code com.alibaba.druid.proxy.jdbc.DataSourceProxy}，
 * 而该接口<b>没有</b> {@code getConnection()}（只有 {@code getUrl()} / {@code getRawJdbcUrl()} /
 * {@code getConnectProperties()} 等 15 个方法）。但这个接口的<b>实际实现</b>是
 * {@code DruidDataSource}，它实现了 {@code ManagedDataSource extends javax.sql.DataSource}，
 * 因此<b>有</b> {@code getConnection()}。</p>
 *
 * <p>所以正确写法是<b>先判断实例类型再取连接</b>，而不是直接在 {@code DataSourceProxy} 上调用
 * （编译期就过不去），也不能因为拿不到就回落到 {@code DriverManager} ——
 * 那会绕过连接池创建第二条链路，既违反 HC-9，也会在真实部署里悄悄打开额外连接。</p>
 *
 * <h3>二、为什么取不到连接时"只是不采"而不是报错</h3>
 * <p>计划采集是<b>旁路增强</b>：它让 WH006 判断更准，但审计本身不依赖它。
 * 因此所有「拿不到」的情形（不是 DataSource、配置关闭、方言不支持）统一走
 * <b>fail-open</b>：记一个明确的指标（{@code unsupportedDialect} / WARN 一次）后返回 null，
 * 让 Filter 完全按原逻辑运行。绝不因为旁路不可用就影响业务 SQL。</p>
 *
 * <h3>三、为什么一次性 WARN 而不是每次都 WARN</h3>
 * <p>装配发生在 {@code init()}，一个应用生命周期内只走一次。但如果配置里写了
 * {@code explain.enabled=true} 而数据源包装器不支持取连接，这条 WARN 是运维唯一的线索，
 * 必须打出来；反之若每次采集都判断并打日志，就会变成日志噪声。</p>
 */
public final class PlanCollectorFactory {

    private static final Logger LOG = LoggerFactory.getLogger(PlanCollectorFactory.class);

    /** 熔断初始退避（30s，设计 §3.3.1）。 */
    static final long CIRCUIT_INITIAL_BACKOFF_MILLIS = 30_000L;

    /** 熔断退避上限（5min，设计 §3.3.1）。 */
    static final long CIRCUIT_MAX_BACKOFF_MILLIS = 300_000L;

    private PlanCollectorFactory() {
    }


    /**
     * 按配置尝试装配计划采集。
     *
     * @param dataSource    Filter 收到的数据源对象（可能为 null）
     * @param jdbcParams    连接属性（可能为 null）
     * @param dataSourceId  数据源标识（用于日志与 ObjectName）
     * @return 装配结果，<b>永不返回 null 也永不抛异常</b>
     */
    @SuppressFBWarnings(value = "REC_CATCH_EXCEPTION",
            justification = "装配属于旁路能力，任何异常都必须降级为「不采集」而不是打断 Filter 初始化（HC-1 fail-open）")
    public static Assembly assemble(Object dataSource, Properties jdbcParams, String dataSourceId) {
        try {
            return doAssemble(dataSource, jdbcParams, dataSourceId);
        } catch (Exception e) {
            // 只捕 Exception（覆盖 RuntimeException）：Error 不在此兜底 ——
            // OutOfMemoryError / StackOverflowError 时再执行一遍装配逻辑只会掩盖真问题
            if (LOG.isWarnEnabled()) {
                LOG.warn("whaleAudit 计划采集装配失败（fail-open，审计不受影响）: {}", e.getMessage());
            }
            return Assembly.unavailable("assembly-failed: " + e.getMessage());
        }
    }

    private static Assembly doAssemble(Object dataSource, Properties jdbcParams, String dataSourceId) {
        ExplainConfig config = ExplainConfig.fromProperties(jdbcParams);
        if (!config.isEnabled()) {
            // 默认关闭：这是正常态，不是错误，不打 WARN
            return Assembly.unavailable("disabled");
        }
        if (!(dataSource instanceof DataSource)) {
            // 关键分支：DataSourceProxy 没有 getConnection()，只有其实现（DruidDataSource）才实现了 DataSource
            if (LOG.isWarnEnabled()) {
                LOG.warn("whaleAudit 计划采集已启用但数据源不实现 javax.sql.DataSource（实际类型 {}），"
                        + "无法获取连接，跳过采集（不回落 DriverManager，见 HC-9）", typeOf(dataSource));
            }
            return Assembly.unavailable("data-source-not-a-javax.sql.DataSource: " + typeOf(dataSource));
        }
        return build(dataSource, config, dataSourceId);
    }

    /**
     * 真正装配：建指标 → 建 provider/采集器 → 建旁路 → 启动。
     *
     * <p>方言是否支持<b>不在这里判定</b>：那是采集侧（{@link PlanCollector}）的职责，
     * 它会对不支持的方言显式计 {@code planUnsupportedDialect} 并一次性 WARN（HC-4）。
     * 若这里也判一次，同一件事会出现两处真相，配置调整时容易只改一处。</p>
     */
    private static Assembly build(Object dataSource, ExplainConfig config, String dataSourceId) {
        PlanMetrics metrics = new PlanMetrics(dataSourceId, config.isEnabled());
        metrics.register();
        metrics.startSummaryLog();

        NanoClock clock = new SystemNanoClock();
        ExplainConnectionProvider provider = new DataSourceConnectionProvider((DataSource) dataSource, config);
        PlanCache cache = new PlanCache(config, clock);
        NegativePlanMemory memory = new NegativePlanMemory(config, clock);
        // 退避参数沿用设计 §3.3.1：初始 30s、上限 5min（不在 ExplainConfig 暴露，避免配置面过大）
        PlanCollectionCircuitBreaker breaker = new PlanCollectionCircuitBreaker(
                clock, CIRCUIT_INITIAL_BACKOFF_MILLIS, CIRCUIT_MAX_BACKOFF_MILLIS);
        PlanCollector collector = new PlanCollector(config, provider, new ExplainPlanParser(),
                cache, memory, breaker, clock, metrics);

        ExplainSidecar sidecar = new ExplainSidecar(config, collector, clock, metrics);
        sidecar.start();
        if (LOG.isInfoEnabled()) {
            LOG.info("whaleAudit 计划采集已启用: dialect={}, threshold={}, rateLimit={}/s, queue={}",
                    config.getDialect(), config.getSampleThreshold(), config.getRateLimitPerSecond(),
                    config.getQueueSize());
        }
        return Assembly.available(sidecar, metrics);
    }

    /** 取对象的类型名（用于日志，不涉及敏感信息）。 */
    private static String typeOf(Object target) {
        return target == null ? "null" : target.getClass().getName();
    }

    // ------------------------------------------------------------------
    // 内部类型（放在最后：Checkstyle InnerTypeLastCheck 要求方法先于内部类型）
    // ------------------------------------------------------------------

    /** 装配结果：要么可用（sidecar/metrics 非 null），要么不可用（原因可读）。 */
    public static final class Assembly {

        private final ExplainSidecar sidecar;
        private final PlanMetrics metrics;
        private final String unavailabilityReason;

        private Assembly(ExplainSidecar sidecar, PlanMetrics metrics, String unavailabilityReason) {
            this.sidecar = sidecar;
            this.metrics = metrics;
            this.unavailabilityReason = unavailabilityReason;
        }

        static Assembly available(ExplainSidecar sidecar, PlanMetrics metrics) {
            return new Assembly(sidecar, metrics, null);
        }

        static Assembly unavailable(String reason) {
            return new Assembly(null, null, reason);
        }

        /** 旁路线程；不可用时为 null。 */
        public ExplainSidecar getSidecar() {
            return sidecar;
        }

        /** 采集指标；不可用时为 null。 */
        public PlanMetrics getMetrics() {
            return metrics;
        }

        /** 不可用原因；可用时为 null。 */
        public String getUnavailabilityReason() {
            return unavailabilityReason;
        }

        /** 是否可用。 */
        public boolean isAvailable() {
            return sidecar != null;
        }
    }

    /**
     * 基于 {@link DataSource} 的连接提供者（设计 §3.1）。
     *
     * <p>职责只有一个：{@link #borrow()} 从池里借一个连接。借不到就抛 {@link java.sql.SQLException}
     * 由采集层归类为 {@code CONNECT_ERROR}，本类不做重试也不做超时控制 ——
     * 池自身的 {@code maxWait} 已经是超时边界，在此再包一层只会让「到底卡在哪」更难判断。</p>
     *
     * <p>关闭连接的责任在<b>调用方</b>（{@link PlanCollector} 用 try-with-resources）：
     * 本类若在借出时登记「待归还」清单，就等于把池的职责复制一份，反而多一个泄漏点。</p>
     */
    static final class DataSourceConnectionProvider implements ExplainConnectionProvider {

        private final DataSource dataSource;
        private final ExplainConfig config;

        DataSourceConnectionProvider(DataSource dataSource, ExplainConfig config) {
            this.dataSource = dataSource;
            this.config = config;
        }

        @Override
        public Connection borrow() throws java.sql.SQLException {
            Connection connection = dataSource.getConnection();
            if (connection == null) {
                throw new java.sql.SQLException("数据源返回了 null 连接");
            }
            // 采集只读：尽量把连接设为只读，降低误写风险（部分驱动不支持，失败不影响采集）
            makeReadOnlyQuietly(connection);
            return connection;
        }

        private static void makeReadOnlyQuietly(Connection connection) {
            try {
                connection.setReadOnly(true);
            } catch (java.sql.SQLException e) {
                // 只读是「锦上添花」，多数驱动在连接已进入事务时不允许切换，忽略即可
                if (LOG.isDebugEnabled()) {
                    LOG.debug("whaleAudit 连接无法设为只读（忽略）: {}", e.getMessage());
                }
            }
        }

        @Override
        public String toString() {
            return "DataSourceConnectionProvider(dialect=" + config.getDialect() + ")";
        }
    }
}
