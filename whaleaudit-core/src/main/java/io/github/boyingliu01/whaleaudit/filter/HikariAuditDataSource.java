package io.github.boyingliu01.whaleaudit.filter;

import io.github.boyingliu01.whaleaudit.governance.GovernanceController;
import io.github.boyingliu01.whaleaudit.metrics.AuditMetrics;

import javax.sql.DataSource;
import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Logger;

/** Explicit JDBC wrapper for HikariCP. The caller retains ownership of the underlying pool. */
public final class HikariAuditDataSource implements DataSource, AutoCloseable {
    private final DataSource delegate;
    private final AuditEngine engine;
    private final AtomicBoolean decoratorCompletenessDirty = new AtomicBoolean(false);
    private final HikariPoolMetrics poolMetrics = new HikariPoolMetrics();
    private final AtomicBoolean firstBorrow = new AtomicBoolean();

    private HikariAuditDataSource(DataSource delegate, Properties properties, String dataSourceId) {
        this.delegate = delegate;
        this.engine = new AuditEngine(delegate, properties, dataSourceId);
        this.engine.init();
    }

    public static HikariAuditDataSource wrap(DataSource delegate, Properties properties) {
        String id = properties == null ? null : properties.getProperty(WhaleAuditFilter.KEY_DATA_SOURCE_ID);
        return wrap(delegate, properties, id);
    }

    public static HikariAuditDataSource wrap(DataSource delegate, Properties properties, String dataSourceId) {
        if (delegate == null) {
            throw new IllegalArgumentException("delegate must not be null");
        }
        return new HikariAuditDataSource(delegate, properties, dataSourceId);
    }

    /** Stops auditing; does not close the caller-owned pool. */
    @Override
    public void close() {
        engine.destroy();
    }

    public void reload() {
        engine.reload();
    }

    public AuditMetrics getMetrics() {
        return engine.getMetrics();
    }

    public GovernanceController getGovernanceController() {
        return engine.getGovernanceController();
    }

    void markCompletenessDirty(String reason) {
        decoratorCompletenessDirty.set(true);
    }

    public boolean isDecoratorCompletenessDirty() {
        return decoratorCompletenessDirty.get();
    }

    public boolean isPoolMetricsAvailable() {
        return poolMetrics.isAvailable();
    }

    public String getPoolMetricsUnavailableReason() {
        return poolMetrics.getUnavailableReason();
    }

    public int getPoolActiveConnections() { return poolMetrics.getActiveConnections(); }
    public int getPoolIdleConnections() { return poolMetrics.getIdleConnections(); }
    public int getPoolTotalConnections() { return poolMetrics.getTotalConnections(); }
    public int getPoolThreadsAwaitingConnection() { return poolMetrics.getThreadsAwaitingConnection(); }

    @Override
    public Connection getConnection() throws SQLException {
        Connection connection = delegate.getConnection();
        return wrapConnection(connection);
    }

    @Override
    public Connection getConnection(String username, String password) throws SQLException {
        Connection connection = delegate.getConnection(username, password);
        return wrapConnection(connection);
    }

    private Connection wrapConnection(Connection connection) {
        checkRuntimeCompleteness();
        probeOnFirstBorrow(connection);
        return new AuditedConnection(connection, this);
    }

    private void checkRuntimeCompleteness() {
        try {
            RuntimeCompleteness.check(this);
        } catch (RuntimeException | LinkageError failure) {
            markCompletenessDirty("RUNTIME_CHECK_FAILED");
        }
    }

    private void probeOnFirstBorrow(Connection connection) {
        if (!firstBorrow.compareAndSet(false, true)) {
            return;
        }
        probeDialect(connection);
        probePoolMetrics();
    }

    private void probeDialect(Connection connection) {
        try {
            engine.runDbTypeProbe(connection);
        } catch (RuntimeException | LinkageError failure) {
            engine.failOpen(failure);
        }
    }

    private void probePoolMetrics() {
        try {
            poolMetrics.probe(delegate);
        } catch (RuntimeException | LinkageError failure) {
            poolMetrics.markQueryFailed();
        }
    }

    String checkedSql(String sql) throws SQLException {
        SQLException block = engine.audit(sql);
        if (block != null) {
            throw block;
        }
        return engine.applyMarking(sql);
    }

    @Override public PrintWriter getLogWriter() throws SQLException { return delegate.getLogWriter(); }
    @Override public void setLogWriter(PrintWriter out) throws SQLException { delegate.setLogWriter(out); }
    @Override public void setLoginTimeout(int seconds) throws SQLException { delegate.setLoginTimeout(seconds); }
    @Override public int getLoginTimeout() throws SQLException { return delegate.getLoginTimeout(); }
    @Override public Logger getParentLogger() throws SQLFeatureNotSupportedException { return delegate.getParentLogger(); }
    @Override public <T> T unwrap(Class<T> iface) throws SQLException {
        return iface.isInstance(this) ? iface.cast(this) : delegate.unwrap(iface);
    }
    @Override public boolean isWrapperFor(Class<?> iface) throws SQLException {
        return iface.isInstance(this) || delegate.isWrapperFor(iface);
    }
}
