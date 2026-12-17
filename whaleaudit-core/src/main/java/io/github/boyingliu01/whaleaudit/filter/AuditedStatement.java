package io.github.boyingliu01.whaleaudit.filter;

/** Explicit JDBC forwarding adapter; SQL-bearing entry points are audited before delegation. */
class AuditedStatement implements java.sql.Statement {
    final java.sql.Statement target;
    final HikariAuditDataSource audit;
    final java.sql.Connection owner;
    AuditedStatement(java.sql.Statement target, HikariAuditDataSource audit, java.sql.Connection owner) { this.target=target; this.audit=audit; this.owner=owner; }
    @Override public <T> T unwrap(java.lang.Class<T> p0) throws java.sql.SQLException {
        return target.unwrap(p0);
    }
    @Override public boolean isWrapperFor(java.lang.Class<?> p0) throws java.sql.SQLException {
        return target.isWrapperFor(p0);
    }
    @Override public java.sql.ResultSet executeQuery(java.lang.String p0) throws java.sql.SQLException {
        String sql = audit.checkedSql(p0);
        return JdbcBackReferences.resultSet(target.executeQuery(sql), this);
    }
    @Override public int executeUpdate(java.lang.String p0) throws java.sql.SQLException {
        String sql = audit.checkedSql(p0);
        return target.executeUpdate(sql);
    }
    @Override public void close() throws java.sql.SQLException {
        target.close();
    }
    @Override public int getMaxFieldSize() throws java.sql.SQLException {
        return target.getMaxFieldSize();
    }
    @Override public void setMaxFieldSize(int p0) throws java.sql.SQLException {
        target.setMaxFieldSize(p0);
    }
    @Override public int getMaxRows() throws java.sql.SQLException {
        return target.getMaxRows();
    }
    @Override public void setMaxRows(int p0) throws java.sql.SQLException {
        target.setMaxRows(p0);
    }
    @Override public void setEscapeProcessing(boolean p0) throws java.sql.SQLException {
        target.setEscapeProcessing(p0);
    }
    @Override public int getQueryTimeout() throws java.sql.SQLException {
        return target.getQueryTimeout();
    }
    @Override public void setQueryTimeout(int p0) throws java.sql.SQLException {
        target.setQueryTimeout(p0);
    }
    @Override public void cancel() throws java.sql.SQLException {
        target.cancel();
    }
    @Override public java.sql.SQLWarning getWarnings() throws java.sql.SQLException {
        return target.getWarnings();
    }
    @Override public void clearWarnings() throws java.sql.SQLException {
        target.clearWarnings();
    }
    @Override public void setCursorName(java.lang.String p0) throws java.sql.SQLException {
        target.setCursorName(p0);
    }
    @Override public boolean execute(java.lang.String p0) throws java.sql.SQLException {
        String sql = audit.checkedSql(p0);
        return target.execute(sql);
    }
    @Override public java.sql.ResultSet getResultSet() throws java.sql.SQLException {
        return JdbcBackReferences.resultSet(target.getResultSet(), this);
    }
    @Override public int getUpdateCount() throws java.sql.SQLException {
        return target.getUpdateCount();
    }
    @Override public boolean getMoreResults() throws java.sql.SQLException {
        return target.getMoreResults();
    }
    @Override public void setFetchDirection(int p0) throws java.sql.SQLException {
        target.setFetchDirection(p0);
    }
    @Override public int getFetchDirection() throws java.sql.SQLException {
        return target.getFetchDirection();
    }
    @Override public void setFetchSize(int p0) throws java.sql.SQLException {
        target.setFetchSize(p0);
    }
    @Override public int getFetchSize() throws java.sql.SQLException {
        return target.getFetchSize();
    }
    @Override public int getResultSetConcurrency() throws java.sql.SQLException {
        return target.getResultSetConcurrency();
    }
    @Override public int getResultSetType() throws java.sql.SQLException {
        return target.getResultSetType();
    }
    @Override public void addBatch(java.lang.String p0) throws java.sql.SQLException {
        String sql = audit.checkedSql(p0);
        target.addBatch(sql);
    }
    @Override public void clearBatch() throws java.sql.SQLException {
        target.clearBatch();
    }
    @Override public int[] executeBatch() throws java.sql.SQLException {
        return target.executeBatch();
    }
    @Override public java.sql.Connection getConnection() throws java.sql.SQLException {
        return owner;
    }
    @Override public boolean getMoreResults(int p0) throws java.sql.SQLException {
        return target.getMoreResults(p0);
    }
    @Override public java.sql.ResultSet getGeneratedKeys() throws java.sql.SQLException {
        return JdbcBackReferences.resultSet(target.getGeneratedKeys(), this);
    }
    @Override public int executeUpdate(java.lang.String p0, int p1) throws java.sql.SQLException {
        String sql = audit.checkedSql(p0);
        return target.executeUpdate(sql, p1);
    }
    @Override public int executeUpdate(java.lang.String p0, int[] p1) throws java.sql.SQLException {
        String sql = audit.checkedSql(p0);
        return target.executeUpdate(sql, p1);
    }
    @Override public int executeUpdate(java.lang.String p0, java.lang.String[] p1) throws java.sql.SQLException {
        String sql = audit.checkedSql(p0);
        return target.executeUpdate(sql, p1);
    }
    @Override public boolean execute(java.lang.String p0, int p1) throws java.sql.SQLException {
        String sql = audit.checkedSql(p0);
        return target.execute(sql, p1);
    }
    @Override public boolean execute(java.lang.String p0, int[] p1) throws java.sql.SQLException {
        String sql = audit.checkedSql(p0);
        return target.execute(sql, p1);
    }
    @Override public boolean execute(java.lang.String p0, java.lang.String[] p1) throws java.sql.SQLException {
        String sql = audit.checkedSql(p0);
        return target.execute(sql, p1);
    }
    @Override public int getResultSetHoldability() throws java.sql.SQLException {
        return target.getResultSetHoldability();
    }
    @Override public boolean isClosed() throws java.sql.SQLException {
        return target.isClosed();
    }
    @Override public void setPoolable(boolean p0) throws java.sql.SQLException {
        target.setPoolable(p0);
    }
    @Override public boolean isPoolable() throws java.sql.SQLException {
        return target.isPoolable();
    }
    @Override public void closeOnCompletion() throws java.sql.SQLException {
        target.closeOnCompletion();
    }
    @Override public boolean isCloseOnCompletion() throws java.sql.SQLException {
        return target.isCloseOnCompletion();
    }
    @Override public long getLargeUpdateCount() throws java.sql.SQLException {
        return target.getLargeUpdateCount();
    }
    @Override public void setLargeMaxRows(long p0) throws java.sql.SQLException {
        target.setLargeMaxRows(p0);
    }
    @Override public long getLargeMaxRows() throws java.sql.SQLException {
        return target.getLargeMaxRows();
    }
    @Override public long[] executeLargeBatch() throws java.sql.SQLException {
        return target.executeLargeBatch();
    }
    @Override public long executeLargeUpdate(java.lang.String p0) throws java.sql.SQLException {
        String sql = audit.checkedSql(p0);
        return target.executeLargeUpdate(sql);
    }
    @Override public long executeLargeUpdate(java.lang.String p0, int p1) throws java.sql.SQLException {
        String sql = audit.checkedSql(p0);
        return target.executeLargeUpdate(sql, p1);
    }
    @Override public long executeLargeUpdate(java.lang.String p0, int[] p1) throws java.sql.SQLException {
        String sql = audit.checkedSql(p0);
        return target.executeLargeUpdate(sql, p1);
    }
    @Override public long executeLargeUpdate(java.lang.String p0, java.lang.String[] p1) throws java.sql.SQLException {
        String sql = audit.checkedSql(p0);
        return target.executeLargeUpdate(sql, p1);
    }
}
