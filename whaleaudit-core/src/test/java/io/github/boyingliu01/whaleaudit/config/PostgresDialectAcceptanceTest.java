package io.github.boyingliu01.whaleaudit.config;

import com.alibaba.druid.DbType;

import io.github.boyingliu01.whaleaudit.cache.TemplateCache;
import io.github.boyingliu01.whaleaudit.probe.DbTypeProbe;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**

 * PostgreSQL 在静态链路（配置 → 缓存键 → 染色白名单 → 首连探测）的接受度。
 *
 * <p>这些能力在 0.6.1.0 已具备通用实现，本测试把它们锁定为 PG 的显式契约，
 * 防止后续改动悄悄把 postgresql 从方言白名单里挤出去。</p>
 */
class PostgresDialectAcceptanceTest {

    private static final String NO_CLASSPATH = "no-such-whale-audit.properties";

    private AuditConfig loadAudit(Properties props) {
        return new RuleConfigLoader(NO_CLASSPATH, props).load().getAuditConfig();
    }

    @Test
    void dbTypePostgresqlAcceptedWithCaseAndWhitespace() {
        Properties props = new Properties();
        props.setProperty(RuleConfigLoader.KEY_DB_TYPE, "  PostgreSQL  ");

        assertThat(loadAudit(props).getDbType()).isEqualTo(DbType.postgresql);
    }

    @Test
    void cacheKeyCarriesPostgresqlDialectSegment() {
        String pgKey = TemplateCache.buildKey(DbType.postgresql, "1.2.25", 7L, "fp");
        String mysqlKey = TemplateCache.buildKey(DbType.mysql, "1.2.25", 7L, "fp");

        assertThat(pgKey).startsWith("postgresql|");
        assertThat(pgKey).isNotEqualTo(mysqlKey);
    }

    @Test
    void markingDialectWhitelistAcceptsPostgresql() {
        Properties props = new Properties();
        props.setProperty(RuleConfigLoader.KEY_MARKING_ENABLED, "true");
        props.setProperty(RuleConfigLoader.KEY_MARKING_DIALECTS, "postgresql");

        AttributionConfig attribution = loadAudit(props).getAttributionConfig();

        assertThat(attribution.getMarkingDialects()).containsExactly(DbType.postgresql);
        assertThat(attribution.isMarkingEffective()).isTrue();
    }

    @Test
    @SuppressFBWarnings(value = {"SQL_INJECTION_JDBC", "OBL_UNSATISFIED_OBLIGATION",
            "SQL_NONCONSTANT_STRING_PASSED_TO_EXECUTE"},
            justification = "测试固定 SQL 串，无注入面；Mockito mock 对象，无真实资源需关闭")
    void firstConnectionProbeMatchesPostgresql() throws Exception {
        Connection conn = mock(Connection.class); // NOPMD CloseResource Mockito mock 无真实资源
        Statement stmt = mock(Statement.class); // NOPMD CloseResource Mockito mock 无真实资源
        ResultSet rs = mock(ResultSet.class); // NOPMD CloseResource Mockito mock 无真实资源
        DatabaseMetaData meta = mock(DatabaseMetaData.class);
        when(conn.createStatement()).thenReturn(stmt);
        when(conn.getMetaData()).thenReturn(meta);
        when(stmt.executeQuery(anyString())).thenReturn(rs);
        when(rs.next()).thenReturn(true); // NOPMD CheckResultSet mock 无游标语义
        when(rs.getString(1)).thenReturn("PostgreSQL 16.2 (Ubuntu 16.2-1.pgdg22.04+1)");

        DbTypeProbe.ProbeResult result = new DbTypeProbe().probe(conn, DbType.postgresql);

        assertThat(result.getStatus()).isEqualTo(DbTypeProbe.Status.MATCHED);
        assertThat(result.getMethod()).isEqualTo(DbTypeProbe.Method.VERSION_QUERY);
        assertThat(result.getProductName()).contains("PostgreSQL");
        verify(stmt).executeQuery("SELECT version()");
    }
}
