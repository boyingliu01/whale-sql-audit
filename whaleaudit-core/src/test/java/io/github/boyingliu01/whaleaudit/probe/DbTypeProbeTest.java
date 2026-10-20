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
    @SuppressFBWarnings(value = "OBL_UNSATISFIED_OBLIGATION", justification = "Mockito mock 对象，无真实资源需关闭")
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
    @SuppressFBWarnings(value = {"SQL_INJECTION_JDBC", "OBL_UNSATISFIED_OBLIGATION", "SQL_NONCONSTANT_STRING_PASSED_TO_EXECUTE"}, justification = "测试固定 SQL 串，无注入面；Mockito mock 对象，无真实资源需关闭；固定 SQL 串常量，无外部输入")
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
    @SuppressFBWarnings(value = {"SQL_INJECTION_JDBC", "OBL_UNSATISFIED_OBLIGATION", "SQL_NONCONSTANT_STRING_PASSED_TO_EXECUTE"}, justification = "测试固定 SQL 串，无注入面；Mockito mock 对象，无真实资源需关闭；固定 SQL 串常量，无外部输入")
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
    @SuppressFBWarnings(value = {"SQL_INJECTION_JDBC", "OBL_UNSATISFIED_OBLIGATION", "SQL_NONCONSTANT_STRING_PASSED_TO_EXECUTE"}, justification = "测试固定 SQL 串，无注入面；Mockito mock 对象，无真实资源需关闭；固定 SQL 串常量，无外部输入")
    void versionQueryFailsFallsBackToMetadata() throws Exception {
        when(stmt.executeQuery(anyString())).thenThrow(new SQLException("no privilege"));
        when(meta.getDatabaseProductName()).thenReturn("Oracle");

        DbTypeProbe.ProbeResult result = probe.probe(conn, DbType.oracle);

        assertThat(result.getStatus()).isEqualTo(DbTypeProbe.Status.MATCHED);
        assertThat(result.getMethod()).isEqualTo(DbTypeProbe.Method.METADATA);
    }

    @Test
    @SuppressFBWarnings(value = {"SQL_INJECTION_JDBC", "OBL_UNSATISFIED_OBLIGATION", "SQL_NONCONSTANT_STRING_PASSED_TO_EXECUTE"}, justification = "测试固定 SQL 串，无注入面；Mockito mock 对象，无真实资源需关闭；固定 SQL 串常量，无外部输入")
    void mismatchDetectedFromVersionQuery() throws Exception {
        // 0.3.1 起（issue #5）数字开头的版本串（含 "2.2.224 H2" 类）判 MATCHED——
        // 与 TiDB/OceanBase 同属显式接受的放宽面；MISMATCHED 反例改用字母开头产品串
        when(stmt.executeQuery(anyString())).thenReturn(rs);
        when(rs.next()).thenReturn(true); // NOPMD CheckResultSet mock 无游标语义
        when(rs.getString(1)).thenReturn("PostgreSQL 16.2");

        DbTypeProbe.ProbeResult result = probe.probe(conn, DbType.mysql);

        assertThat(result.getStatus()).isEqualTo(DbTypeProbe.Status.MISMATCHED);
        assertThat(result.getMethod()).isEqualTo(DbTypeProbe.Method.VERSION_QUERY);
        assertThat(result.getProductName()).contains("PostgreSQL");
    }

    @Test
    @SuppressFBWarnings(value = {"SQL_INJECTION_JDBC", "OBL_UNSATISFIED_OBLIGATION", "SQL_NONCONSTANT_STRING_PASSED_TO_EXECUTE"}, justification = "测试固定 SQL 串，无注入面；Mockito mock 对象，无真实资源需关闭；固定 SQL 串常量，无外部输入")
    void mismatchDetectedFromMetadata() throws Exception {
        when(stmt.executeQuery(anyString())).thenThrow(new SQLException("down"));
        when(meta.getDatabaseProductName()).thenReturn("PostgreSQL 15");

        DbTypeProbe.ProbeResult result = probe.probe(conn, DbType.mysql);

        assertThat(result.getStatus()).isEqualTo(DbTypeProbe.Status.MISMATCHED);
        assertThat(result.getMethod()).isEqualTo(DbTypeProbe.Method.METADATA);
    }

    @Test
    @SuppressFBWarnings(value = {"SQL_INJECTION_JDBC", "OBL_UNSATISFIED_OBLIGATION", "SQL_NONCONSTANT_STRING_PASSED_TO_EXECUTE"}, justification = "测试固定 SQL 串，无注入面；Mockito mock 对象，无真实资源需关闭；固定 SQL 串常量，无外部输入")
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

    // ---------- issue #5：mysql 裸版本串放宽（仅 case mysql 分支，DR-002） ----------

    @Test
    void bareVersionStringsMatchMysql() {
        // issue 实测形态 + 常见后缀变体
        assertThat(DbTypeProbe.matches(DbType.mysql, "5.6.51")).isTrue();
        assertThat(DbTypeProbe.matches(DbType.mysql, "5.7.42-log")).isTrue();
        assertThat(DbTypeProbe.matches(DbType.mysql, "8.0.33")).isTrue();
        assertThat(DbTypeProbe.matches(DbType.mysql, "10.5.18-MariaDB")).isTrue();
        // metadata 来源可能带首尾空白：trim 后匹配
        assertThat(DbTypeProbe.matches(DbType.mysql, "  5.6.51  ")).isTrue();
        // 显式接受行为：TiDB / OceanBase MySQL 模式等兼容库的数字开头版本串
        // 护栏：非 MySQL 兼容库上 SELECT VERSION() 通常失败并降级到字母开头的产品名
        assertThat(DbTypeProbe.matches(DbType.mysql, "5.7.25-TiDB-v6.5.0")).isTrue();
        assertThat(DbTypeProbe.matches(DbType.mysql, "5.7.25-OceanBase_CE")).isTrue();
        // 带其他库后缀的版本串同样在放宽面内（如 H2 兼容模式的 SELECT VERSION()）
        assertThat(DbTypeProbe.matches(DbType.mysql, "2.2.224 H2")).isTrue();
    }

    @Test
    void nonNumericProductNamesStillMismatchMysql() {
        // 反例面：其他数据库产品串均以字母开头，不匹配裸版本正则且不含 mysql
        assertThat(DbTypeProbe.matches(DbType.mysql, "PostgreSQL 16.2 (Ubuntu 16.2-1.pgdg22.04+1)")).isFalse();
        assertThat(DbTypeProbe.matches(DbType.mysql, "Oracle Database 19c Standard Edition")).isFalse();
        assertThat(DbTypeProbe.matches(DbType.mysql, "Microsoft SQL Server 2019 (RTM-CU22)")).isFalse();
        assertThat(DbTypeProbe.matches(DbType.mysql, "H2 2.2.224")).isFalse();
    }

    @Test
    void bareVersionRelaxationStaysInsideMysqlBranch() {
        // 锁死"放宽提升为全局规则"的回归：configured 配错 + 数字串 → 仍 MISMATCHED
        assertThat(DbTypeProbe.matches(DbType.postgresql, "5.6.51")).isFalse();
        assertThat(DbTypeProbe.matches(DbType.oracle, "8.0.33")).isFalse();
    }

    @Test
    void singleSegmentOrNonVersionStringsMismatchMysql() {
        // 单段数字 / 非版本数字串：无点分隔，不构成两段版本号
        assertThat(DbTypeProbe.matches(DbType.mysql, "5")).isFalse();
        assertThat(DbTypeProbe.matches(DbType.mysql, "12345")).isFalse();
        assertThat(DbTypeProbe.matches(DbType.mysql, "")).isFalse();
    }
}
