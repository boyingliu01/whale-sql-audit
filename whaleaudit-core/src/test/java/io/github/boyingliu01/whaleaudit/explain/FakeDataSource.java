package io.github.boyingliu01.whaleaudit.explain;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 最小假数据源：记录借连接次数，可注入失败。
 *
 * <p>只实现 {@code getConnection()} 并统计调用次数；其余 {@link DataSource} 方法交给
 * 默认的抛异常实现。用于验证 {@code PlanCollectorFactory} 的装配逻辑
 * （是否真的在探测前借了连接、失败时是否降级）而不需要真实数据库。</p>
 */
final class FakeDataSource implements DataSource {

    private final AtomicInteger borrows = new AtomicInteger();
    FakeConnection lastConnection = new FakeConnection(false);
    SQLException borrowFailure;

    int borrowCount() {
        return borrows.get();
    }

    @Override
    public Connection getConnection() throws SQLException {
        borrows.incrementAndGet();
        if (borrowFailure != null) {
            throw borrowFailure;
        }
        return lastConnection;
    }

    @Override
    public Connection getConnection(String username, String password) throws SQLException {
        return getConnection();
    }

    @Override
    public java.io.PrintWriter getLogWriter() {
        return null;
    }

    @Override
    public void setLogWriter(java.io.PrintWriter out) {
    // 假对象：本方法对该用例无意义，保持空实现
    }

    @Override
    public void setLoginTimeout(int seconds) {
    // 假对象：本方法对该用例无意义，保持空实现
    }

    @Override
    public int getLoginTimeout() {
        return 0;
    }

    @Override
    public java.util.logging.Logger getParentLogger() {
        return java.util.logging.Logger.getGlobal();
    }

    @Override
    public <T> T unwrap(Class<T> iface) throws SQLException {
        throw new SQLException("不支持 unwrap");
    }

    @Override
    public boolean isWrapperFor(Class<?> iface) {
        return false;
    }
}
