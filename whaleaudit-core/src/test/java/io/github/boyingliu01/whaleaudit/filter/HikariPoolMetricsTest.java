package io.github.boyingliu01.whaleaudit.filter;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

class HikariPoolMetricsTest {
    @Test
    void reportsUnavailableBeforeFirstBorrowAndNeverGuessesAnotherPool() throws Exception {
        try (HikariDataSource pool = pool("metrics-off", false);
             HikariAuditDataSource audited = HikariAuditDataSource.wrap(pool, new Properties())) {
            assertNotYetProbed(audited);
            assertUnavailableAfterBorrow(audited);
        }
    }

    private static void assertNotYetProbed(HikariAuditDataSource audited) {
        assertThat(audited.getPoolMetricsUnavailableReason()).isEqualTo("NOT_YET_PROBED");
        assertThat(audited.getPoolActiveConnections()).isEqualTo(-1);
    }

    private static void assertUnavailableAfterBorrow(HikariAuditDataSource audited) throws Exception {
        try (Connection ignored = audited.getConnection()) {
            assertThat(audited.isPoolMetricsAvailable()).isFalse();
            assertThat(audited.getPoolMetricsUnavailableReason())
                    .isIn("MBEANS_NOT_REGISTERED", "MBEAN_NOT_FOUND");
        }
    }

    @Test
    void bindsOnlyTheBorrowedSourcePool() throws Exception {
        try (HikariDataSource first = pool("metrics-first", true);
             HikariDataSource second = pool("metrics-second", true);
             HikariAuditDataSource audited = HikariAuditDataSource.wrap(second, new Properties());
             Connection held = first.getConnection();
             Connection borrowed = audited.getConnection()) {
            assertBoundToBorrowedPool(audited);
        }
    }

    private static void assertBoundToBorrowedPool(HikariAuditDataSource audited) {
        assertThat(audited.isPoolMetricsAvailable()).isTrue();
        assertThat(audited.getPoolActiveConnections()).isEqualTo(1);
        assertThat(audited.getPoolIdleConnections()).isZero();
    }

    @Test
    void doesNotBindRegisteredPoolWithSameNameWhenSuppliedPoolHasMbeansDisabled() throws Exception {
        try (HikariDataSource registered = pool("metrics-duplicate", true);
             HikariDataSource supplied = pool("metrics-duplicate", false);
             HikariAuditDataSource audited = HikariAuditDataSource.wrap(supplied, new Properties());
             Connection unrelated = registered.getConnection();
             Connection borrowed = audited.getConnection()) {
            assertUnboundFromDuplicatePool(audited);
        }
    }

    private static void assertUnboundFromDuplicatePool(HikariAuditDataSource audited) {
        assertThat(audited.isPoolMetricsAvailable()).isFalse();
        assertThat(audited.getPoolMetricsUnavailableReason()).isEqualTo("MBEANS_NOT_REGISTERED");
        assertThat(audited.getPoolActiveConnections()).isEqualTo(-1);
    }

    private static HikariDataSource pool(String name, boolean register) {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:" + name + ";DB_CLOSE_DELAY=-1");
        config.setPoolName(name);
        config.setRegisterMbeans(register);
        config.setMinimumIdle(0);
        config.setMaximumPoolSize(2);
        return new HikariDataSource(config);
    }
}
