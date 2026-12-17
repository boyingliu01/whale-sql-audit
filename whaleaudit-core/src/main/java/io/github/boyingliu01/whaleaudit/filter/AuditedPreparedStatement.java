package io.github.boyingliu01.whaleaudit.filter;

/** Explicit JDBC forwarding adapter; SQL-bearing entry points are audited before delegation. */
class AuditedPreparedStatement extends AuditedStatement implements java.sql.PreparedStatement {
    AuditedPreparedStatement(java.sql.PreparedStatement target, HikariAuditDataSource audit, java.sql.Connection owner) { super(target, audit, owner); }
    @Override public java.sql.ResultSet executeQuery() throws java.sql.SQLException {
        return JdbcBackReferences.resultSet(((java.sql.PreparedStatement) target).executeQuery(), this);
    }
    @Override public int executeUpdate() throws java.sql.SQLException {
        return ((java.sql.PreparedStatement) target).executeUpdate();
    }
    @Override public void setNull(int p0, int p1) throws java.sql.SQLException {
        ((java.sql.PreparedStatement) target).setNull(p0, p1);
    }
    @Override public void setBoolean(int p0, boolean p1) throws java.sql.SQLException {
        ((java.sql.PreparedStatement) target).setBoolean(p0, p1);
    }
    @Override public void setByte(int p0, byte p1) throws java.sql.SQLException {
        ((java.sql.PreparedStatement) target).setByte(p0, p1);
    }
    @Override public void setShort(int p0, short p1) throws java.sql.SQLException {
        ((java.sql.PreparedStatement) target).setShort(p0, p1);
    }
    @Override public void setInt(int p0, int p1) throws java.sql.SQLException {
        ((java.sql.PreparedStatement) target).setInt(p0, p1);
    }
    @Override public void setLong(int p0, long p1) throws java.sql.SQLException {
        ((java.sql.PreparedStatement) target).setLong(p0, p1);
    }
    @Override public void setFloat(int p0, float p1) throws java.sql.SQLException {
        ((java.sql.PreparedStatement) target).setFloat(p0, p1);
    }
    @Override public void setDouble(int p0, double p1) throws java.sql.SQLException {
        ((java.sql.PreparedStatement) target).setDouble(p0, p1);
    }
    @Override public void setBigDecimal(int p0, java.math.BigDecimal p1) throws java.sql.SQLException {
        ((java.sql.PreparedStatement) target).setBigDecimal(p0, p1);
    }
    @Override public void setString(int p0, java.lang.String p1) throws java.sql.SQLException {
        ((java.sql.PreparedStatement) target).setString(p0, p1);
    }
    @Override public void setBytes(int p0, byte[] p1) throws java.sql.SQLException {
        ((java.sql.PreparedStatement) target).setBytes(p0, p1);
    }
    @Override public void setDate(int p0, java.sql.Date p1) throws java.sql.SQLException {
        ((java.sql.PreparedStatement) target).setDate(p0, p1);
    }
    @Override public void setTime(int p0, java.sql.Time p1) throws java.sql.SQLException {
        ((java.sql.PreparedStatement) target).setTime(p0, p1);
    }
    @Override public void setTimestamp(int p0, java.sql.Timestamp p1) throws java.sql.SQLException {
        ((java.sql.PreparedStatement) target).setTimestamp(p0, p1);
    }
    @Override public void setAsciiStream(int p0, java.io.InputStream p1, int p2) throws java.sql.SQLException {
        ((java.sql.PreparedStatement) target).setAsciiStream(p0, p1, p2);
    }
    @Override public void setUnicodeStream(int p0, java.io.InputStream p1, int p2) throws java.sql.SQLException {
        ((java.sql.PreparedStatement) target).setUnicodeStream(p0, p1, p2);
    }
    @Override public void setBinaryStream(int p0, java.io.InputStream p1, int p2) throws java.sql.SQLException {
        ((java.sql.PreparedStatement) target).setBinaryStream(p0, p1, p2);
    }
    @Override public void clearParameters() throws java.sql.SQLException {
        ((java.sql.PreparedStatement) target).clearParameters();
    }
    @Override public void setObject(int p0, java.lang.Object p1, int p2) throws java.sql.SQLException {
        ((java.sql.PreparedStatement) target).setObject(p0, p1, p2);
    }
    @Override public void setObject(int p0, java.lang.Object p1) throws java.sql.SQLException {
        ((java.sql.PreparedStatement) target).setObject(p0, p1);
    }
    @Override public boolean execute() throws java.sql.SQLException {
        return ((java.sql.PreparedStatement) target).execute();
    }
    @Override public void addBatch() throws java.sql.SQLException {
        ((java.sql.PreparedStatement) target).addBatch();
    }
    @Override public void setCharacterStream(int p0, java.io.Reader p1, int p2) throws java.sql.SQLException {
        ((java.sql.PreparedStatement) target).setCharacterStream(p0, p1, p2);
    }
    @Override public void setRef(int p0, java.sql.Ref p1) throws java.sql.SQLException {
        ((java.sql.PreparedStatement) target).setRef(p0, p1);
    }
    @Override public void setBlob(int p0, java.sql.Blob p1) throws java.sql.SQLException {
        ((java.sql.PreparedStatement) target).setBlob(p0, p1);
    }
    @Override public void setClob(int p0, java.sql.Clob p1) throws java.sql.SQLException {
        ((java.sql.PreparedStatement) target).setClob(p0, p1);
    }
    @Override public void setArray(int p0, java.sql.Array p1) throws java.sql.SQLException {
        ((java.sql.PreparedStatement) target).setArray(p0, p1);
    }
    @Override public java.sql.ResultSetMetaData getMetaData() throws java.sql.SQLException {
        return ((java.sql.PreparedStatement) target).getMetaData();
    }
    @Override public void setDate(int p0, java.sql.Date p1, java.util.Calendar p2) throws java.sql.SQLException {
        ((java.sql.PreparedStatement) target).setDate(p0, p1, p2);
    }
    @Override public void setTime(int p0, java.sql.Time p1, java.util.Calendar p2) throws java.sql.SQLException {
        ((java.sql.PreparedStatement) target).setTime(p0, p1, p2);
    }
    @Override public void setTimestamp(int p0, java.sql.Timestamp p1, java.util.Calendar p2) throws java.sql.SQLException {
        ((java.sql.PreparedStatement) target).setTimestamp(p0, p1, p2);
    }
    @Override public void setNull(int p0, int p1, java.lang.String p2) throws java.sql.SQLException {
        ((java.sql.PreparedStatement) target).setNull(p0, p1, p2);
    }
    @Override public void setURL(int p0, java.net.URL p1) throws java.sql.SQLException {
        ((java.sql.PreparedStatement) target).setURL(p0, p1);
    }
    @Override public java.sql.ParameterMetaData getParameterMetaData() throws java.sql.SQLException {
        return ((java.sql.PreparedStatement) target).getParameterMetaData();
    }
    @Override public void setRowId(int p0, java.sql.RowId p1) throws java.sql.SQLException {
        ((java.sql.PreparedStatement) target).setRowId(p0, p1);
    }
    @Override public void setNString(int p0, java.lang.String p1) throws java.sql.SQLException {
        ((java.sql.PreparedStatement) target).setNString(p0, p1);
    }
    @Override public void setNCharacterStream(int p0, java.io.Reader p1, long p2) throws java.sql.SQLException {
        ((java.sql.PreparedStatement) target).setNCharacterStream(p0, p1, p2);
    }
    @Override public void setNClob(int p0, java.sql.NClob p1) throws java.sql.SQLException {
        ((java.sql.PreparedStatement) target).setNClob(p0, p1);
    }
    @Override public void setClob(int p0, java.io.Reader p1, long p2) throws java.sql.SQLException {
        ((java.sql.PreparedStatement) target).setClob(p0, p1, p2);
    }
    @Override public void setBlob(int p0, java.io.InputStream p1, long p2) throws java.sql.SQLException {
        ((java.sql.PreparedStatement) target).setBlob(p0, p1, p2);
    }
    @Override public void setNClob(int p0, java.io.Reader p1, long p2) throws java.sql.SQLException {
        ((java.sql.PreparedStatement) target).setNClob(p0, p1, p2);
    }
    @Override public void setSQLXML(int p0, java.sql.SQLXML p1) throws java.sql.SQLException {
        ((java.sql.PreparedStatement) target).setSQLXML(p0, p1);
    }
    @Override public void setObject(int p0, java.lang.Object p1, int p2, int p3) throws java.sql.SQLException {
        ((java.sql.PreparedStatement) target).setObject(p0, p1, p2, p3);
    }
    @Override public void setAsciiStream(int p0, java.io.InputStream p1, long p2) throws java.sql.SQLException {
        ((java.sql.PreparedStatement) target).setAsciiStream(p0, p1, p2);
    }
    @Override public void setBinaryStream(int p0, java.io.InputStream p1, long p2) throws java.sql.SQLException {
        ((java.sql.PreparedStatement) target).setBinaryStream(p0, p1, p2);
    }
    @Override public void setCharacterStream(int p0, java.io.Reader p1, long p2) throws java.sql.SQLException {
        ((java.sql.PreparedStatement) target).setCharacterStream(p0, p1, p2);
    }
    @Override public void setAsciiStream(int p0, java.io.InputStream p1) throws java.sql.SQLException {
        ((java.sql.PreparedStatement) target).setAsciiStream(p0, p1);
    }
    @Override public void setBinaryStream(int p0, java.io.InputStream p1) throws java.sql.SQLException {
        ((java.sql.PreparedStatement) target).setBinaryStream(p0, p1);
    }
    @Override public void setCharacterStream(int p0, java.io.Reader p1) throws java.sql.SQLException {
        ((java.sql.PreparedStatement) target).setCharacterStream(p0, p1);
    }
    @Override public void setNCharacterStream(int p0, java.io.Reader p1) throws java.sql.SQLException {
        ((java.sql.PreparedStatement) target).setNCharacterStream(p0, p1);
    }
    @Override public void setClob(int p0, java.io.Reader p1) throws java.sql.SQLException {
        ((java.sql.PreparedStatement) target).setClob(p0, p1);
    }
    @Override public void setBlob(int p0, java.io.InputStream p1) throws java.sql.SQLException {
        ((java.sql.PreparedStatement) target).setBlob(p0, p1);
    }
    @Override public void setNClob(int p0, java.io.Reader p1) throws java.sql.SQLException {
        ((java.sql.PreparedStatement) target).setNClob(p0, p1);
    }
    @Override public void setObject(int p0, java.lang.Object p1, java.sql.SQLType p2, int p3) throws java.sql.SQLException {
        ((java.sql.PreparedStatement) target).setObject(p0, p1, p2, p3);
    }
    @Override public void setObject(int p0, java.lang.Object p1, java.sql.SQLType p2) throws java.sql.SQLException {
        ((java.sql.PreparedStatement) target).setObject(p0, p1, p2);
    }
    @Override public long executeLargeUpdate() throws java.sql.SQLException {
        return ((java.sql.PreparedStatement) target).executeLargeUpdate();
    }
}
