package io.github.boyingliu01.whaleaudit.probe;

import com.alibaba.druid.DbType;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class DbTypeProbeTest {

    private Connection conn;
    private Statement stmt;
    private ResultSet rs;
    private DatabaseMetaData meta;
    private DbTypeProbe probe;

    @BeforeEach
    void setUp() throws Exception {
        conn = mock(Connection.class);
        stmt = mock(Statement.class);
        rs = mock(ResultSet.class);
        meta = mock(DatabaseMetaData.class);
        probe = new DbTypeProbe();

        when(conn.createStatement()).thenReturn(stmt);
        when(conn.getMetaData()).thenReturn(meta);
    }

    @Test
    @SuppressFBWarnings(value = "SQL_INJECTION_JDBC", justification = "测试固定 SQL 串，无注入面")
    void versionQueryMatched() throws Exception {
        when(stmt.executeQuery(anyString())).thenReturn(rs);
        when(rs.next()).thenReturn(true); // NOPMD CheckResultSet mock 无游标语义
        when(rs.getString(1)).thenReturn("8.0.34 MySQL Community Server");

        DbTypeProbe.ProbeResult result = probe.probe(conn, DbType.mysql);

        assertThat(result.getStatus()).isEqualTo(DbTypeProbe.Status.MATCHED);
        assertThat(result.getMethod()).isEqualTo(DbTypeProbe.Method.VERSION_QUERY);
        assertThat(result.getProductName()).contains("MySQL");
    }

    @Test
    @SuppressFBWarnings(value = "SQL_INJECTION_JDBC", justification = "测试固定 SQL 串，无注入面")
    void markerSetDuringVersionQueryAndClearedAfter() throws Exception {
        final boolean[] markerDuringQuery = {false};
        when(stmt.executeQuery(anyString())).thenAnswer(invocation -> {
            markerDuringQuery[0] = InternalSqlMarker.isInternalSql();
            return rs;
        });
        when(rs.next()).thenReturn(true); // NOPMD CheckResultSet mock 无游标语义
        when(rs.getString(1)).thenReturn("8.0.34");

        probe.probe(conn, DbType.mysql);

        assertThat(markerDuringQuery[0]).isTrue();
        assertThat(InternalSqlMarker.isInternalSql()).isFalse();
    }

    @Test
    @SuppressFBWarnings(value = "SQL_INJECTION_JDBC", justification = "测试固定 SQL 串，无注入面")
    void versionQueryFailsFallsBackToMetadata() throws Exception {
        when(stmt.executeQuery(anyString())).thenThrow(new SQLException("no privilege"));
        when(meta.getDatabaseProductName()).thenReturn("Oracle");

        DbTypeProbe.ProbeResult result = probe.probe(conn, DbType.oracle);

        assertThat(result.getStatus()).isEqualTo(DbTypeProbe.Status.MATCHED);
        assertThat(result.getMethod()).isEqualTo(DbTypeProbe.Method.METADATA);
    }

    @Test
    @SuppressFBWarnings(value = "SQL_INJECTION_JDBC", justification = "测试固定 SQL 串，无注入面")
    void mismatchDetectedFromVersionQuery() throws Exception {
        when(stmt.executeQuery(anyString())).thenReturn(rs);
        when(rs.next()).thenReturn(true); // NOPMD CheckResultSet mock 无游标语义
        when(rs.getString(1)).thenReturn("2.2.224 H2");

        DbTypeProbe.ProbeResult result = probe.probe(conn, DbType.mysql);

        assertThat(result.getStatus()).isEqualTo(DbTypeProbe.Status.MISMATCHED);
        assertThat(result.getProductName()).contains("H2");
    }

    @Test
    @SuppressFBWarnings(value = "SQL_INJECTION_JDBC", justification = "测试固定 SQL 串，无注入面")
    void mismatchDetectedFromMetadata() throws Exception {
        when(stmt.executeQuery(anyString())).thenThrow(new SQLException("down"));
        when(meta.getDatabaseProductName()).thenReturn("PostgreSQL 15");

        DbTypeProbe.ProbeResult result = probe.probe(conn, DbType.mysql);

        assertThat(result.getStatus()).isEqualTo(DbTypeProbe.Status.MISMATCHED);
        assertThat(result.getMethod()).isEqualTo(DbTypeProbe.Method.METADATA);
    }

    @Test
    @SuppressFBWarnings(value = "SQL_INJECTION_JDBC", justification = "测试固定 SQL 串，无注入面")
    void allFailReturnsUnknownWithWarnOnceAndCount() throws Exception {
        when(stmt.executeQuery(anyString())).thenThrow(new SQLException("down"));
        when(conn.getMetaData()).thenThrow(new SQLException("down"));

        DbTypeProbe.ProbeResult first = probe.probe(conn, DbType.mysql);
        DbTypeProbe.ProbeResult second = probe.probe(conn, DbType.mysql);

        assertThat(first.getStatus()).isEqualTo(DbTypeProbe.Status.UNKNOWN);
        assertThat(first.getMethod()).isEqualTo(DbTypeProbe.Method.NONE);
        assertThat(second.getStatus()).isEqualTo(DbTypeProbe.Status.UNKNOWN);
        // 计数标志：每次失败都计数；WARN 只输出一次
        assertThat(probe.getUnknownCount()).isEqualTo(2);
        assertThat(probe.isWarnLogged()).isTrue();
        // 不抛异常即可达此处
    }

    @Test
    void versionQueryForDialects() {
        assertThat(DbTypeProbe.versionQuery(DbType.oracle))
                .isEqualTo("SELECT banner FROM v$version WHERE ROWNUM = 1");
        assertThat(DbTypeProbe.versionQuery(DbType.mysql)).isEqualTo("SELECT VERSION()");
        assertThat(DbTypeProbe.versionQuery(DbType.postgresql)).isEqualTo("SELECT version()");
    }

    @Test
    void dialectMatchingRules() {
        assertThat(DbTypeProbe.matches(DbType.oracle, "Oracle Database 19c")).isTrue();
        assertThat(DbTypeProbe.matches(DbType.mysql, "MySQL 8.0")).isTrue();
        assertThat(DbTypeProbe.matches(DbType.mysql, "MariaDB 10.6")).isTrue();
        assertThat(DbTypeProbe.matches(DbType.postgresql, "PostgreSQL 15")).isTrue();
        assertThat(DbTypeProbe.matches(DbType.mysql, "Oracle")).isFalse();
        assertThat(DbTypeProbe.matches(DbType.oracle, null)).isFalse();
    }
}
