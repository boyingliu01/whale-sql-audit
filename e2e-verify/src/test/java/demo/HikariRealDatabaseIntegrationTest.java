package demo;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.github.boyingliu01.whaleaudit.pool.HikariAuditDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Locale;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Real database smoke tests; each is enabled only when its URL is supplied. */
class HikariRealDatabaseIntegrationTest {
    @Test
    @EnabledIfEnvironmentVariable(named = "WHALEAUDIT_HIKARI_MYSQL_URL", matches = ".+")
    void auditsRealMysqlAndCloseDoesNotClosePool() throws Exception {
        verifyDatabase("MYSQL", "mysql");
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "WHALEAUDIT_HIKARI_PG_URL", matches = ".+")
    void auditsRealPostgresqlAndCloseDoesNotClosePool() throws Exception {
        verifyDatabase("PG", "postgresql");
    }

    private static void verifyDatabase(String suffix, String dbType) throws Exception {
        String prefix = "WHALEAUDIT_HIKARI_" + suffix;
        verifyPool(poolConfig(prefix, suffix), dbType);
    }

    private static void verifyPool(HikariConfig config, String dbType) throws Exception {
        try (HikariDataSource pool = new HikariDataSource(config)) {
            verifyOpenPool(pool, dbType);
        }
    }

    private static void verifyOpenPool(HikariDataSource pool, String dbType) throws Exception {
        runAuditedFlow(pool, dbType);
        assertPoolRemainsUsable(pool);
    }

    private static HikariConfig poolConfig(String prefix, String suffix) {
        HikariConfig config = new HikariConfig();
        configureDataSource(config, prefix);
        configurePool(config, suffix);
        return config;
    }

    private static void configureDataSource(HikariConfig config, String prefix) {
        configureUrl(config, prefix);
        setCredentials(config, prefix);
    }

    private static void configureUrl(HikariConfig config, String prefix) {
        config.setJdbcUrl(System.getenv(prefix + "_URL"));
    }

    private static void configurePool(HikariConfig config, String suffix) {
        config.setMaximumPoolSize(2);
        config.setPoolName("whaleaudit-e2e-" + suffix.toLowerCase(Locale.ROOT));
    }

    private static void setCredentials(HikariConfig config, String prefix) {
        setUsername(config, System.getenv(prefix + "_USER"));
        setPassword(config, System.getenv(prefix + "_PASSWORD"));
    }

    private static void setUsername(HikariConfig config, String user) {
        if (user != null) {
            config.setUsername(user);
        }
    }

    private static void setPassword(HikariConfig config, String password) {
        if (password != null) {
            config.setPassword(password);
        }
    }

    private static void runAuditedFlow(HikariDataSource pool, String dbType) throws Exception {
        HikariAuditDataSource audited = HikariAuditDataSource.wrap(pool, auditProperties(dbType));
        closeAfterVerification(audited);
    }

    private static void closeAfterVerification(HikariAuditDataSource audited) throws Exception {
        try {
            verifyQueries(audited);
        } finally {
            audited.close();
        }
    }

    private static void verifyQueries(HikariAuditDataSource audited) throws Exception {
        try (Connection connection = audited.getConnection()) {
            verifyConnection(connection);
        }
    }

    private static void verifyConnection(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            assertOneRow(statement);
            assertBlockedDelete(statement);
        }
    }

    private static void assertOneRow(Statement statement) throws SQLException {
        try (ResultSet rows = statement.executeQuery("SELECT 1")) {
            assertSingleRow(rows);
        }
    }

    private static void assertSingleRow(ResultSet rows) throws SQLException {
        assertThat(rows.next()).isTrue();
        assertThat(rows.getInt(1)).isEqualTo(1);
    }

    private static void assertBlockedDelete(Statement statement) {
        SQLException blocked = assertThrows(SQLException.class,
                () -> statement.executeUpdate("DELETE FROM whaleaudit_hikari_e2e"));
        assertThat(blocked.getSQLState()).isEqualTo("WA001");
        assertThat(blocked.getErrorCode()).isEqualTo(93001);
    }

    private static void assertPoolRemainsUsable(HikariDataSource pool) throws SQLException {
        assertThat(pool.isClosed()).isFalse();
        try (Connection connection = pool.getConnection()) {
            assertThat(connection.isValid(2)).isTrue();
        }
    }

    private static Properties auditProperties(String dbType) {
        Properties properties = baseAuditProperties();
        setAuditIdentity(properties, dbType);
        return properties;
    }

    private static Properties baseAuditProperties() {
        Properties properties = new Properties();
        properties.setProperty("whale.audit.env", "test");
        properties.setProperty("whale.audit.shadow", "false");
        properties.setProperty("whale.audit.rule.WH001.level", "error");
        return properties;
    }

    private static void setAuditIdentity(Properties properties, String dbType) {
        properties.setProperty("whale.audit.dataSourceId", "hikari-e2e-" + dbType);
        properties.setProperty("whale.audit.dbtype", dbType);
    }
}
