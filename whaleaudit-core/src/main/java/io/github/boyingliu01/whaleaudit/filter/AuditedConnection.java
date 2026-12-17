package io.github.boyingliu01.whaleaudit.filter;

/** Explicit JDBC forwarding adapter; SQL-bearing entry points are audited before delegation. */
class AuditedConnection implements java.sql.Connection {
    final java.sql.Connection target;
    final HikariAuditDataSource audit;
    AuditedConnection(java.sql.Connection target, HikariAuditDataSource audit) { this.target=target; this.audit=audit; }
    @Override public <T> T unwrap(java.lang.Class<T> p0) throws java.sql.SQLException {
        return target.unwrap(p0);
    }
    @Override public boolean isWrapperFor(java.lang.Class<?> p0) throws java.sql.SQLException {
        return target.isWrapperFor(p0);
    }
    @Override public java.sql.Statement createStatement() throws java.sql.SQLException {
        return new AuditedStatement(target.createStatement(), audit, this);
    }
    @Override public java.sql.PreparedStatement prepareStatement(java.lang.String p0) throws java.sql.SQLException {
        String sql = audit.checkedSql(p0);
        return new AuditedPreparedStatement(target.prepareStatement(sql), audit, this);
    }
    @Override public java.sql.CallableStatement prepareCall(java.lang.String p0) throws java.sql.SQLException {
        String sql = audit.checkedSql(p0);
        return new AuditedCallableStatement(target.prepareCall(sql), audit, this);
    }
    @Override public java.lang.String nativeSQL(java.lang.String p0) throws java.sql.SQLException {
        return target.nativeSQL(p0);
    }
    @Override public void setAutoCommit(boolean p0) throws java.sql.SQLException {
        target.setAutoCommit(p0);
    }
    @Override public boolean getAutoCommit() throws java.sql.SQLException {
        return target.getAutoCommit();
    }
    @Override public void commit() throws java.sql.SQLException {
        target.commit();
    }
    @Override public void rollback() throws java.sql.SQLException {
        target.rollback();
    }
    @Override public void close() throws java.sql.SQLException {
        target.close();
    }
    @Override public boolean isClosed() throws java.sql.SQLException {
        return target.isClosed();
    }
    @Override public java.sql.DatabaseMetaData getMetaData() throws java.sql.SQLException {
        return JdbcBackReferences.metadata(target.getMetaData(), this);
    }
    @Override public void setReadOnly(boolean p0) throws java.sql.SQLException {
        target.setReadOnly(p0);
    }
    @Override public boolean isReadOnly() throws java.sql.SQLException {
        return target.isReadOnly();
    }
    @Override public void setCatalog(java.lang.String p0) throws java.sql.SQLException {
        target.setCatalog(p0);
    }
    @Override public java.lang.String getCatalog() throws java.sql.SQLException {
        return target.getCatalog();
    }
    @Override public void setTransactionIsolation(int p0) throws java.sql.SQLException {
        target.setTransactionIsolation(p0);
    }
    @Override public int getTransactionIsolation() throws java.sql.SQLException {
        return target.getTransactionIsolation();
    }
    @Override public java.sql.SQLWarning getWarnings() throws java.sql.SQLException {
        return target.getWarnings();
    }
    @Override public void clearWarnings() throws java.sql.SQLException {
        target.clearWarnings();
    }
    @Override public java.sql.Statement createStatement(int p0, int p1) throws java.sql.SQLException {
        return new AuditedStatement(target.createStatement(p0, p1), audit, this);
    }
    @Override public java.sql.PreparedStatement prepareStatement(java.lang.String p0, int p1, int p2) throws java.sql.SQLException {
        String sql = audit.checkedSql(p0);
        return new AuditedPreparedStatement(target.prepareStatement(sql, p1, p2), audit, this);
    }
    @Override public java.sql.CallableStatement prepareCall(java.lang.String p0, int p1, int p2) throws java.sql.SQLException {
        String sql = audit.checkedSql(p0);
        return new AuditedCallableStatement(target.prepareCall(sql, p1, p2), audit, this);
    }
    @Override public java.util.Map<java.lang.String,java.lang.Class<?>> getTypeMap() throws java.sql.SQLException {
        return target.getTypeMap();
    }
    @Override public void setTypeMap(java.util.Map<java.lang.String,java.lang.Class<?>> p0) throws java.sql.SQLException {
        target.setTypeMap(p0);
    }
    @Override public void setHoldability(int p0) throws java.sql.SQLException {
        target.setHoldability(p0);
    }
    @Override public int getHoldability() throws java.sql.SQLException {
        return target.getHoldability();
    }
    @Override public java.sql.Savepoint setSavepoint() throws java.sql.SQLException {
        return target.setSavepoint();
    }
    @Override public java.sql.Savepoint setSavepoint(java.lang.String p0) throws java.sql.SQLException {
        return target.setSavepoint(p0);
    }
    @Override public void rollback(java.sql.Savepoint p0) throws java.sql.SQLException {
        target.rollback(p0);
    }
    @Override public void releaseSavepoint(java.sql.Savepoint p0) throws java.sql.SQLException {
        target.releaseSavepoint(p0);
    }
    @Override public java.sql.Statement createStatement(int p0, int p1, int p2) throws java.sql.SQLException {
        return new AuditedStatement(target.createStatement(p0, p1, p2), audit, this);
    }
    @Override public java.sql.PreparedStatement prepareStatement(java.lang.String p0, int p1, int p2, int p3) throws java.sql.SQLException {
        String sql = audit.checkedSql(p0);
        return new AuditedPreparedStatement(target.prepareStatement(sql, p1, p2, p3), audit, this);
    }
    @Override public java.sql.CallableStatement prepareCall(java.lang.String p0, int p1, int p2, int p3) throws java.sql.SQLException {
        String sql = audit.checkedSql(p0);
        return new AuditedCallableStatement(target.prepareCall(sql, p1, p2, p3), audit, this);
    }
    @Override public java.sql.PreparedStatement prepareStatement(java.lang.String p0, int p1) throws java.sql.SQLException {
        String sql = audit.checkedSql(p0);
        return new AuditedPreparedStatement(target.prepareStatement(sql, p1), audit, this);
    }
    @Override public java.sql.PreparedStatement prepareStatement(java.lang.String p0, int[] p1) throws java.sql.SQLException {
        String sql = audit.checkedSql(p0);
        return new AuditedPreparedStatement(target.prepareStatement(sql, p1), audit, this);
    }
    @Override public java.sql.PreparedStatement prepareStatement(java.lang.String p0, java.lang.String[] p1) throws java.sql.SQLException {
        String sql = audit.checkedSql(p0);
        return new AuditedPreparedStatement(target.prepareStatement(sql, p1), audit, this);
    }
    @Override public java.sql.Clob createClob() throws java.sql.SQLException {
        return target.createClob();
    }
    @Override public java.sql.Blob createBlob() throws java.sql.SQLException {
        return target.createBlob();
    }
    @Override public java.sql.NClob createNClob() throws java.sql.SQLException {
        return target.createNClob();
    }
    @Override public java.sql.SQLXML createSQLXML() throws java.sql.SQLException {
        return target.createSQLXML();
    }
    @Override public boolean isValid(int p0) throws java.sql.SQLException {
        return target.isValid(p0);
    }
    @Override public void setClientInfo(java.lang.String p0, java.lang.String p1) throws java.sql.SQLClientInfoException {
        target.setClientInfo(p0, p1);
    }
    @Override public void setClientInfo(java.util.Properties p0) throws java.sql.SQLClientInfoException {
        target.setClientInfo(p0);
    }
    @Override public java.lang.String getClientInfo(java.lang.String p0) throws java.sql.SQLException {
        return target.getClientInfo(p0);
    }
    @Override public java.util.Properties getClientInfo() throws java.sql.SQLException {
        return target.getClientInfo();
    }
    @Override public java.sql.Array createArrayOf(java.lang.String p0, java.lang.Object[] p1) throws java.sql.SQLException {
        return target.createArrayOf(p0, p1);
    }
    @Override public java.sql.Struct createStruct(java.lang.String p0, java.lang.Object[] p1) throws java.sql.SQLException {
        return target.createStruct(p0, p1);
    }
    @Override public void setSchema(java.lang.String p0) throws java.sql.SQLException {
        target.setSchema(p0);
    }
    @Override public java.lang.String getSchema() throws java.sql.SQLException {
        return target.getSchema();
    }
    @Override public void abort(java.util.concurrent.Executor p0) throws java.sql.SQLException {
        target.abort(p0);
    }
    @Override public void setNetworkTimeout(java.util.concurrent.Executor p0, int p1) throws java.sql.SQLException {
        target.setNetworkTimeout(p0, p1);
    }
    @Override public int getNetworkTimeout() throws java.sql.SQLException {
        return target.getNetworkTimeout();
    }
}
