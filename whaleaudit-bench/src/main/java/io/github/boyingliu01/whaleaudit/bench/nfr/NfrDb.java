package io.github.boyingliu01.whaleaudit.bench.nfr;

import com.alibaba.druid.pool.DruidDataSource;

import javax.management.MBeanServer;
import javax.management.ObjectName;
import java.lang.management.ManagementFactory;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.util.Properties;

/** 连接池、压测表与 JMX 指标快照。 */
final class NfrDb {

    static final String TABLE = "nfr_orders";
    static final int DEFAULT_ROWS = 10000;
    static final long BASE_EPOCH_MILLIS = 1767225600000L; // 2026-01-01T00:00:00Z

    enum Mode {
        BASELINE, L2, A
    }

    private final DruidDataSource dataSource;
    private final String dbType;
    private final String dsId;
    private final boolean auditEnabled;
    private final Mode mode;

    private NfrDb(DruidDataSource dataSource, String dbType, String dsId, Mode mode) {
        this.dataSource = dataSource;
        this.dbType = dbType;
        this.dsId = dsId;
        this.mode = mode;
        this.auditEnabled = mode != Mode.BASELINE;
    }

    static NfrDb open(NfrOptions options, Mode mode) throws SQLException {
        return open(options, mode, new Properties());
    }

    static NfrDb open(NfrOptions options, Mode mode, Properties extra) throws SQLException {
        String dbType = options.require("db");
        DruidDataSource ds = new DruidDataSource();
        ds.setUrl(options.jdbcUrl());
        ds.setUsername(options.get("user", "bench"));
        ds.setPassword(options.get("password", "bench"));
        ds.setDriverClassName("mysql".equals(dbType)
                ? "com.mysql.cj.jdbc.Driver" : "org.postgresql.Driver");
        int threads = options.getInt("threads", 8);
        // 并发扫描必须让池容量与线程数解耦：默认 2×threads 在 128 线程时要 256 条连接，
        // 超过 MySQL 151 / PG 100 的默认上限；显式 --pool-max 让被测并发与库容量各自可控。
        int poolMax = options.getInt("pool-max", Math.max(threads + 4, threads * 2));
        int poolInitial = Math.min(options.getInt("pool-initial", threads), poolMax);
        ds.setInitialSize(poolInitial);
        ds.setMinIdle(poolInitial);
        ds.setMaxActive(poolMax);
        ds.setMaxWait(options.getLong("pool-wait-ms", 10000L));
        ds.setPoolPreparedStatements(Boolean.parseBoolean(options.get("pool-ps", "true")));
        ds.setMaxPoolPreparedStatementPerConnectionSize(32);
        ds.setTestOnBorrow(false);
        ds.setTestWhileIdle(false);
        if (mode != Mode.BASELINE) {
            ds.setFilters("whaleAudit");
            Properties props = auditProperties(options, dbType, mode);
            if (extra != null) {
                props.putAll(extra);
            }
            ds.setConnectProperties(props);
        }
        ds.init();
        return new NfrDb(ds, dbType, options.get("ds-id", "nfr"), mode);
    }

    private static Properties auditProperties(NfrOptions options, String dbType, Mode mode) {
        Properties props = new Properties();
        props.setProperty("whale.audit.enabled", "true");
        props.setProperty("whale.audit.env", mode == Mode.L2 ? "prod" : "dev");
        // L2 与 prod 的强制 shadow 对齐；A 必须显式关掉 shadow 才可能阻断（三条件之一）
        props.setProperty("whale.audit.shadow", mode == Mode.L2 ? "true" : "false");
        props.setProperty("whale.audit.dbtype", dbType);
        props.setProperty("whale.audit.dataSourceId", options.get("ds-id", "nfr"));
        props.setProperty("whale.audit.rule.WH001.level", "error");
        props.setProperty("whale.audit.rule.WH002.level", "error");
        if (options.has("cache-max")) {
            props.setProperty("whale.audit.cacheMaxEntries", options.get("cache-max", "10000"));
        }
        props.setProperty("whale.audit.explain.enabled",
                options.get("explain", "false"));
        props.setProperty("whale.audit.explain.sample-threshold",
                options.get("explain-threshold", "10"));
        props.setProperty("whale.audit.explain.queue-size",
                options.get("explain-queue", "1024"));
        props.setProperty("whale.audit.explain.rate-limit",
                options.get("explain-rate", "10"));
        if (options.has("explain-dialect")) {
            props.setProperty("whale.audit.explain.dialect", options.get("explain-dialect", ""));
        }
        // issue #59：开启染色形态验证。默认关闭，只有显式 --marking=true 才打开。
        if (Boolean.parseBoolean(options.get("marking", "false"))) {
            props.setProperty("whale.audit.attribution.marking.enabled", "true");
            if (options.has("marking-dialects")) {
                props.setProperty("whale.audit.attribution.marking.dialects",
                        options.get("marking-dialects", ""));
            }
            if (options.has("marking-anchor-dialects")) {
                props.setProperty("whale.audit.attribution.marking.anchor-dialects",
                        options.get("marking-anchor-dialects", ""));
            }
        }
        String configFile = options.get("config-file", "");
        if (!configFile.isEmpty()) {
            System.setProperty("whale.audit.config.path", configFile);
        }
        return props;
    }

    DruidDataSource dataSource() {
        return dataSource;
    }

    String dbType() {
        return dbType;
    }

    String dataSourceId() {
        return dsId;
    }

    boolean auditEnabled() {
        return auditEnabled;
    }

    Mode mode() {
        return mode;
    }

    int activeCount() {
        return dataSource.getActiveCount();
    }

    int poolingCount() {
        return dataSource.getPoolingCount();
    }

    int maxActive() {
        return dataSource.getMaxActive();
    }

    String databaseVersion() {
        try (Connection connection = dataSource.getConnection();
             Statement st = connection.createStatement();
             java.sql.ResultSet rs = st.executeQuery(
                     "mysql".equals(dbType) ? "SELECT VERSION()" : "SELECT version()")) {
            return rs.next() ? rs.getString(1) : "unknown";
        } catch (SQLException e) {
            return "unknown: " + e.getMessage();
        }
    }

    /** 故障/契约用例专用的小表，避免污染压测主表；每次调用都重置为两行 flag=0。 */
    void ensureFaultTable() throws SQLException {
        try (Connection connection = dataSource.getConnection(); Statement st = connection.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS nfr_fault ("
                    + "id BIGINT PRIMARY KEY, flag INT NOT NULL)");
            // 必须带 WHERE：A 模式下无 WHERE 的 DML 会被审计阻断，连准备数据都做不了
            st.execute("DELETE FROM nfr_fault WHERE id >= 0");
            st.execute("INSERT INTO nfr_fault (id, flag) VALUES (1, 0)");
            st.execute("INSERT INTO nfr_fault (id, flag) VALUES (2, 0)");
        }
    }

    void ensureSchema(int rows, boolean reset) throws SQLException {
        try (Connection connection = dataSource.getConnection(); Statement st = connection.createStatement()) {
            if (reset) {
                st.execute("DROP TABLE IF EXISTS " + TABLE);
            }
            st.execute(createTableSql());
            if (countRows(connection) >= rows) {
                return;
            }
            seed(connection, rows);
        }
    }

    private String createTableSql() {
        if ("mysql".equals(dbType)) {
            return "CREATE TABLE IF NOT EXISTS " + TABLE + " ("
                    + "id BIGINT PRIMARY KEY, "
                    + "order_no VARCHAR(32) NOT NULL, "
                    + "customer_id BIGINT NOT NULL, "
                    + "status INT NOT NULL, "
                    + "amount DECIMAL(12,2) NOT NULL, "
                    + "created_at DATETIME NOT NULL, "
                    + "KEY idx_nfr_created_at (created_at), "
                    + "KEY idx_nfr_customer (customer_id)"
                    + ") ENGINE=InnoDB";
        }
        return "CREATE TABLE IF NOT EXISTS " + TABLE + " ("
                + "id BIGINT PRIMARY KEY, "
                + "order_no VARCHAR(32) NOT NULL, "
                + "customer_id BIGINT NOT NULL, "
                + "status INTEGER NOT NULL, "
                + "amount NUMERIC(12,2) NOT NULL, "
                + "created_at TIMESTAMP NOT NULL)";
    }

    private long countRows(Connection connection) throws SQLException {
        try (Statement st = connection.createStatement();
             java.sql.ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + TABLE)) {
            return rs.next() ? rs.getLong(1) : 0L;
        }
    }

    private void seed(Connection connection, int rows) throws SQLException {
        connection.setAutoCommit(false);
        String sql = "INSERT INTO " + TABLE
                + " (id, order_no, customer_id, status, amount, created_at) VALUES (?,?,?,?,?,?)";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            for (int i = 1; i <= rows; i++) {
                ps.setLong(1, i);
                ps.setString(2, "NO" + String.format("%08d", i));
                ps.setLong(3, i % 500L);
                ps.setInt(4, i % 5);
                ps.setBigDecimal(5, new java.math.BigDecimal("19.90"));
                ps.setTimestamp(6, new Timestamp(BASE_EPOCH_MILLIS + i * 60000L));
                ps.addBatch();
                if (i % 1000 == 0) {
                    ps.executeBatch();
                }
            }
            ps.executeBatch();
        }
        connection.commit();
        connection.setAutoCommit(true);
    }

    /** 读取连接池计数；用于证明压测结束后借出的连接已全部归还。 */
    PoolSnapshot poolSnapshot() {
        return new PoolSnapshot(dataSource.getActiveCount(), dataSource.getPoolingCount(),
                dataSource.getMaxActive(), dataSource.getWaitThreadCount(),
                dataSource.getConnectCount(), dataSource.getRecycleCount());
    }

    /** 读取审计 JMX 指标；未启用或读取失败返回 null 值。 */
    AuditSnapshot auditSnapshot() {
        if (!auditEnabled) {
            return new AuditSnapshot(0L, 0L, -1L, -1L);
        }
        MBeanServer server = ManagementFactory.getPlatformMBeanServer();
        try {
            ObjectName name = new ObjectName("whale.audit:type=Metrics,ds=\"nfr\"");
            long evaluations = number(server, name, "TotalEvaluations");
            long blocked = number(server, name, "BlockedCount");
            long shadow = number(server, name, "ShadowCount");
            long internalErrors = number(server, name, "InternalErrorCount");
            return new AuditSnapshot(evaluations, blocked, shadow, internalErrors);
        } catch (Exception e) {
            return new AuditSnapshot(-1L, -1L, -1L, -1L);
        }
    }

    private static long number(MBeanServer server, ObjectName name, String attribute) {
        try {
            Object value = server.getAttribute(name, attribute);
            return value instanceof Number ? ((Number) value).longValue() : -1L;
        } catch (Exception e) {
            return -1L;
        }
    }

    void close() {
        // 显式销毁 Filter：Druid 的 close() 不保证回调 Filter.destroy()，
        // 不销毁会让 JMX/调度线程在场景之间残留，资源生命周期证据就失真。
        for (com.alibaba.druid.filter.Filter filter : dataSource.getProxyFilters()) {
            filter.destroy();
        }
        dataSource.close();
    }

    /** 某一时刻的审计计数。 */
    static final class AuditSnapshot {
        final long evaluations;
        final long blocked;
        final long shadow;
        final long internalErrors;

        AuditSnapshot(long evaluations, long blocked, long shadow, long internalErrors) {
            this.evaluations = evaluations;
            this.blocked = blocked;
            this.shadow = shadow;
            this.internalErrors = internalErrors;
        }
    }

    /** 某一时刻的连接池计数。 */
    static final class PoolSnapshot {
        final int active;
        final int pooling;
        final int maxActive;
        final int waiting;
        final long connectCount;
        final long recycleCount;

        PoolSnapshot(int active, int pooling, int maxActive, int waiting,
                     long connectCount, long recycleCount) {
            this.active = active;
            this.pooling = pooling;
            this.maxActive = maxActive;
            this.waiting = waiting;
            this.connectCount = connectCount;
            this.recycleCount = recycleCount;
        }

        boolean drained() {
            return active == 0 && waiting == 0;
        }
    }
}
