package io.github.boyingliu01.whaleaudit.pool;

import javax.sql.DataSource;
import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.Properties;
import java.util.logging.Logger;

import io.github.boyingliu01.whaleaudit.governance.GovernanceController;
import io.github.boyingliu01.whaleaudit.metrics.AuditMetrics;

/** Public pool-layer facade for the explicit Hikari JDBC adapter. */
public final class HikariAuditDataSource implements DataSource, AutoCloseable {
    private final io.github.boyingliu01.whaleaudit.filter.HikariAuditDataSource delegate;

    private HikariAuditDataSource(io.github.boyingliu01.whaleaudit.filter.HikariAuditDataSource delegate) {
        this.delegate = delegate;
    }

    public static HikariAuditDataSource wrap(DataSource source, Properties properties) {
        return new HikariAuditDataSource(
                io.github.boyingliu01.whaleaudit.filter.HikariAuditDataSource.wrap(source, properties));
    }

    public static HikariAuditDataSource wrap(DataSource source, Properties properties, String dataSourceId) {
        return new HikariAuditDataSource(
                io.github.boyingliu01.whaleaudit.filter.HikariAuditDataSource.wrap(source, properties, dataSourceId));
    }

    @Override public void close() { delegate.close(); }
    public void reload() { delegate.reload(); }
    public AuditMetrics getMetrics() { return delegate.getMetrics(); }
    public GovernanceController getGovernanceController() { return delegate.getGovernanceController(); }
    public boolean isDecoratorCompletenessDirty() { return delegate.isDecoratorCompletenessDirty(); }
    public boolean isPoolMetricsAvailable() { return delegate.isPoolMetricsAvailable(); }
    public String getPoolMetricsUnavailableReason() { return delegate.getPoolMetricsUnavailableReason(); }
    public int getPoolActiveConnections() { return delegate.getPoolActiveConnections(); }
    public int getPoolIdleConnections() { return delegate.getPoolIdleConnections(); }
    public int getPoolTotalConnections() { return delegate.getPoolTotalConnections(); }
    public int getPoolThreadsAwaitingConnection() { return delegate.getPoolThreadsAwaitingConnection(); }

    @Override public Connection getConnection() throws SQLException { return delegate.getConnection(); }
    @Override public Connection getConnection(String user, String password) throws SQLException {
        return delegate.getConnection(user, password);
    }
    @Override public PrintWriter getLogWriter() throws SQLException { return delegate.getLogWriter(); }
    @Override public void setLogWriter(PrintWriter out) throws SQLException { delegate.setLogWriter(out); }
    @Override public void setLoginTimeout(int seconds) throws SQLException { delegate.setLoginTimeout(seconds); }
    @Override public int getLoginTimeout() throws SQLException { return delegate.getLoginTimeout(); }
    @Override public Logger getParentLogger() throws SQLFeatureNotSupportedException { return delegate.getParentLogger(); }
    @Override public <T> T unwrap(Class<T> iface) throws SQLException { return delegate.unwrap(iface); }
    @Override public boolean isWrapperFor(Class<?> iface) throws SQLException { return delegate.isWrapperFor(iface); }
}
