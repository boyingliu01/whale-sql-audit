package io.github.boyingliu01.whaleaudit.demo;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.github.boyingliu01.whaleaudit.pool.HikariAuditDataSource;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class HikariWrapperDemoTest {
    @Test
    void explicitWrapperAuditsSqlAndCloseLeavesPoolOpen() throws Exception {
        try (HikariDataSource pool = pool()) {
            verifyWrappedPool(pool);
            assertPoolRemainsOpen(pool);
        }
    }

    private static void verifyWrappedPool(HikariDataSource pool) throws Exception {
        try (HikariAuditDataSource audited = HikariWrapperDemo.wrap(pool, properties())) {
            assertBlocked(audited);
        }
    }

    private static HikariDataSource pool() {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:hikari-demo;DB_CLOSE_DELAY=-1");
        config.setUsername("sa");
        return new HikariDataSource(config);
    }

    private static Properties properties() {
        Properties properties = new Properties();
        properties.setProperty("whale.audit.env", "test");
        properties.setProperty("whale.audit.shadow", "false");
        properties.setProperty("whale.audit.rule.WH001.level", "error");
        properties.setProperty("whale.audit.dataSourceId", "hikari-demo");
        return properties;
    }

    private static void assertBlocked(HikariAuditDataSource audited) throws Exception {
        try (Connection connection = audited.getConnection(); Statement statement = connection.createStatement()) {
            SQLException blocked = assertThrows(SQLException.class,
                    () -> statement.executeUpdate("DELETE FROM demo_orders"));
            assertThat(blocked.getSQLState()).isEqualTo("WA001");
        }
    }

    private static void assertPoolRemainsOpen(HikariDataSource pool) throws Exception {
        assertThat(pool.isClosed()).isFalse();
        try (Connection connection = pool.getConnection()) {
            assertThat(connection.isValid(1)).isTrue();
        }
    }
}
