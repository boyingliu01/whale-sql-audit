package io.github.boyingliu01.whaleaudit.explain;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 最小假连接：只实现 {@code setReadOnly} / {@code close}，其余方法抛
 * {@link SQLException}（模拟「驱动不支持该能力」）。
 *
 * <h3>为什么单独成文件</h3>
 * <p>{@link Connection} 有 50 多个方法且没有默认实现，假件必须逐个写出来才编译得过——
 * 这段接口样板有 300 多行。它原本和 {@link PlanCollectorFactoryTest} 挤在同一个类里，
 * 结果是打开测试文件先看到 300 行「其余方法一律抛异常」，真正有价值的断言被埋在最后。
 * 拆成独立文件后，测试类只回答「工厂在各种配置下应返回什么」，
 * 本文件只回答「怎么造一个假连接」。</p>
 *
 * <h3>为什么其余方法抛 SQLException 而不是 UnsupportedOperationException</h3>
 * <p>真实 JDBC 驱动对不支持的能力正是抛 {@link SQLException}
 * （{@code SQLFeatureNotSupportedException} 是其子类）。假件照此行为，
 * 被测代码的 {@code catch (SQLException)} 分支才会真的被走到。</p>
 */
final class FakeConnection implements Connection {

    final AtomicBoolean readOnly = new AtomicBoolean(false);
    private final boolean readOnlyFails;

    FakeConnection(boolean readOnlyFails) {
        this.readOnlyFails = readOnlyFails;
   }

    @Override
    public void setReadOnly(boolean readOnly) throws SQLException {
        if (readOnlyFails) {
            throw new SQLException("驱动不允许切换只读", "HY000", 0);
       }
        this.readOnly.set(readOnly);
   }

    @Override
    public boolean isReadOnly() {
        return readOnly.get();
   }

    @Override
    public void close() {
    // 假对象：本方法对该用例无意义，保持空实现
   }

    @Override
    public java.sql.Statement createStatement() throws SQLException {
        throw new SQLException("本假连接不提供 Statement");
   }

    @Override
    public java.sql.PreparedStatement prepareStatement(String sql) throws SQLException {
        throw new SQLException("本假连接不提供 PreparedStatement");
   }

    @Override
    public java.sql.CallableStatement prepareCall(String sql) throws SQLException {
        throw new SQLException("本假连接不提供 CallableStatement");
   }

    @Override
    public String nativeSQL(String sql) {
        return sql;
   }

    @Override
    public void setAutoCommit(boolean autoCommit) {
    // 假对象：本方法对该用例无意义，保持空实现
   }

    @Override
    public boolean getAutoCommit() {
        return true;
   }

    @Override
    public void commit() {
    // 假对象：本方法对该用例无意义，保持空实现
   }

    @Override
    public void rollback() {
    // 假对象：本方法对该用例无意义，保持空实现
   }

    @Override
    public boolean isClosed() {
        return false;
   }

    @Override
    public java.sql.DatabaseMetaData getMetaData() throws SQLException {
        throw new SQLException("本假连接不提供 MetaData");
   }

    @Override
    public void setCatalog(String catalog) {
    // 假对象：本方法对该用例无意义，保持空实现
   }

    @Override
    public String getCatalog() {
        return null;
   }

    @Override
    public void setTransactionIsolation(int level) {
    // 假对象：本方法对该用例无意义，保持空实现
   }

    @Override
    public int getTransactionIsolation() {
        return TRANSACTION_READ_COMMITTED;
   }

    @Override
    public java.sql.SQLWarning getWarnings() {
        return null;
   }

    @Override
    public void clearWarnings() {
    // 假对象：本方法对该用例无意义，保持空实现
   }

    @Override
    public java.sql.Statement createStatement(int resultSetType, int resultSetConcurrency) throws SQLException {
        throw new SQLException("本假连接不提供 Statement");
   }

    @Override
    public java.sql.PreparedStatement prepareStatement(String sql, int resultSetType, int resultSetConcurrency)
            throws SQLException {
        throw new SQLException("本假连接不提供 PreparedStatement");
   }

    @Override
    public java.sql.CallableStatement prepareCall(String sql, int resultSetType, int resultSetConcurrency)
            throws SQLException {
        throw new SQLException("本假连接不提供 CallableStatement");
   }

    @Override
    public Map<String, Class<?>> getTypeMap() {
        return new ConcurrentHashMap<String, Class<?>>();
   }

    @Override
    public void setTypeMap(Map<String, Class<?>> map) {
        // 假对象：本方法对该用例无意义，保持空实现
   }

    @Override
    public void setHoldability(int holdability) {
    // 假对象：本方法对该用例无意义，保持空实现
   }

    @Override
    public int getHoldability() {
        return 0;
   }

    @Override
    public java.sql.Savepoint setSavepoint() throws SQLException {
        throw new SQLException("本假连接不支持保存点");
   }

    @Override
    public java.sql.Savepoint setSavepoint(String name) throws SQLException {
        throw new SQLException("本假连接不支持保存点");
   }

    @Override
    public void rollback(java.sql.Savepoint savepoint) {
    // 假对象：本方法对该用例无意义，保持空实现
   }

    @Override
    public void releaseSavepoint(java.sql.Savepoint savepoint) {
    // 假对象：本方法对该用例无意义，保持空实现
   }

    @Override
    public java.sql.Statement createStatement(int resultSetType, int resultSetConcurrency, int resultSetHoldability)
            throws SQLException {
        throw new SQLException("本假连接不提供 Statement");
   }

    @Override
    public java.sql.PreparedStatement prepareStatement(String sql, int resultSetType, int resultSetConcurrency,
                                                      int resultSetHoldability) throws SQLException {
        throw new SQLException("本假连接不提供 PreparedStatement");
   }

    @Override
    public java.sql.CallableStatement prepareCall(String sql, int resultSetType, int resultSetConcurrency,
                                                 int resultSetHoldability) throws SQLException {
        throw new SQLException("本假连接不提供 CallableStatement");
   }

    @Override
    public java.sql.PreparedStatement prepareStatement(String sql, int autoGeneratedKeys) throws SQLException {
        throw new SQLException("本假连接不提供 PreparedStatement");
   }

    @Override
    public java.sql.PreparedStatement prepareStatement(String sql, int[] columnIndexes) throws SQLException {
        throw new SQLException("本假连接不提供 PreparedStatement");
   }

    @Override
    public java.sql.PreparedStatement prepareStatement(String sql, String[] columnNames) throws SQLException {
        throw new SQLException("本假连接不提供 PreparedStatement");
   }

    @Override
    public java.sql.Clob createClob() throws SQLException {
        throw new SQLException("本假连接不提供 Clob");
   }

    @Override
    public java.sql.Blob createBlob() throws SQLException {
        throw new SQLException("本假连接不提供 Blob");
   }

    @Override
    public java.sql.NClob createNClob() throws SQLException {
        throw new SQLException("本假连接不提供 NClob");
   }

    @Override
    public java.sql.SQLXML createSQLXML() throws SQLException {
        throw new SQLException("本假连接不提供 SQLXML");
   }

    @Override
    public boolean isValid(int timeout) {
        return true;
   }

    @Override
    public void setClientInfo(String name, String value) {
    // 假对象：本方法对该用例无意义，保持空实现
   }

    @Override
    public void setClientInfo(Properties properties) {
    // 假对象：本方法对该用例无意义，保持空实现
   }

    @Override
    public String getClientInfo(String name) {
        return null;
   }

    @Override
    public Properties getClientInfo() {
        return new Properties();
   }

    @Override
    public java.sql.Array createArrayOf(String typeName, Object[] elements) throws SQLException {
        throw new SQLException("本假连接不提供 Array");
   }

    @Override
    public java.sql.Struct createStruct(String typeName, Object[] attributes) throws SQLException {
        throw new SQLException("本假连接不提供 Struct");
   }

    @Override
    public void setSchema(String schema) {
    // 假对象：本方法对该用例无意义，保持空实现
   }

    @Override
    public String getSchema() {
        return null;
   }

    @Override
    public void abort(java.util.concurrent.Executor executor) {
    // 假对象：本方法对该用例无意义，保持空实现
   }

    @Override
    public void setNetworkTimeout(java.util.concurrent.Executor executor, int milliseconds) {
    // 假对象：本方法对该用例无意义，保持空实现
   }

    @Override
    public int getNetworkTimeout() {
        return 0;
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
