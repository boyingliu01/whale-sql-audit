package io.github.boyingliu01.whaleaudit.filter;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.SQLException;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class HikariAuditDataSourceTest {
    @Test
    void connectionSqlEntrypointsBlock() throws Exception {
        try (HikariAuditDataSource audited = blockingAuditedSource("hikari_entries", "hikari-entries");
             Connection connection = audited.getConnection()) {
            assertConnectionEntrypointsBlocked(connection);
        }
    }

    @Test
    void statementSqlEntrypointsBlock() throws Exception {
        try (HikariAuditDataSource audited = blockingAuditedSource("hikari_statement_entries", "hikari-statement-entries");
             Connection connection = audited.getConnection();
             Statement statement = connection.createStatement()) {
            assertStatementEntrypointsBlocked(statement);
            assertThat(statement.getConnection()).isSameAs(connection);
        }
    }

    private static HikariAuditDataSource blockingAuditedSource(String name, String dataSourceId) {
        return HikariAuditDataSource.wrap(dataSource(name), blockingProperties(dataSourceId));
    }

    private static void assertConnectionEntrypointsBlocked(Connection connection) {
        assertSqlState(() -> connection.prepareStatement("DELETE FROM t"));
        assertSqlState(() -> connection.prepareCall("DELETE FROM t"));
    }

    private static void assertStatementEntrypointsBlocked(Statement statement) {
        assertSqlState(() -> statement.addBatch("DELETE FROM t"));
        assertSqlState(() -> statement.executeLargeUpdate("DELETE FROM t"));
    }

    private static void assertSqlState(SqlCall call) {
        assertThat(assertThrows(SQLException.class, call::run).getSQLState()).isEqualTo("WA001");
    }

    private static JdbcDataSource dataSource(String name) {
        JdbcDataSource raw = new JdbcDataSource();
        raw.setURL("jdbc:h2:mem:" + name + ";MODE=MySQL");
        return raw;
    }

    private static Properties blockingProperties(String dataSourceId) {
        Properties props = new Properties();
        props.setProperty("whale.audit.env", "test");
        props.setProperty("whale.audit.shadow", "false");
        props.setProperty("whale.audit.rule.WH001.level", "error");
        props.setProperty("whale.audit.dataSourceId", dataSourceId);
        return props;
    }

    @Test
    void standardStatementBatchWorks() throws Exception {
        try (HikariAuditDataSource audited = blockingAuditedSource("hikari_batch", "hikari-batch");
             Connection connection = audited.getConnection();
             Statement statement = connection.createStatement()) {
            createBatchTable(statement);
            assertStatementBatchWorks(statement);
        }
    }

    @Test
    void standardPreparedBatchAndCallableQueryWork() throws Exception {
        try (HikariAuditDataSource audited = blockingAuditedSource("hikari_batch_prepared", "hikari-batch-prepared");
             Connection connection = audited.getConnection()) {
            createBatchTable(connection);
            assertPreparedBatchWorks(connection);
            assertCallableQueryWorks(connection);
        }
    }

    private static void createBatchTable(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            createBatchTable(statement);
        }
    }

    private static void createBatchTable(Statement statement) throws SQLException {
        statement.execute("CREATE TABLE t(id INT PRIMARY KEY)");
    }

    private static void assertStatementBatchWorks(Statement statement) throws SQLException {
        statement.addBatch("INSERT INTO t VALUES (1)");
        assertThat(statement.executeBatch()).containsExactly(1);
    }

    private static void assertPreparedBatchWorks(Connection connection) throws SQLException {
        try (PreparedStatement prepared = connection.prepareStatement("INSERT INTO t VALUES (?)")) {
            addPreparedBatchRows(prepared);
            assertThat(prepared.executeBatch()).containsExactly(1, 1);
        }
    }

    private static void addPreparedBatchRows(PreparedStatement prepared) throws SQLException {
        prepared.setInt(1, 2);
        prepared.addBatch();
        prepared.setInt(1, 3);
        prepared.addBatch();
    }

    private static void assertCallableQueryWorks(Connection connection) throws SQLException {
        try (java.sql.CallableStatement call = connection.prepareCall("SELECT 1")) {
            assertThat(call.executeQuery().next()).isTrue();
        }
    }

    @Test
    void executeOverloadsAreBlocked() throws Exception {
        withBlockingStatement(HikariAuditDataSourceTest::assertExecuteOverloadsBlocked);
    }

    @Test
    void updateOverloadsAreBlocked() throws Exception {
        withBlockingStatement(HikariAuditDataSourceTest::assertUpdateOverloadsBlocked);
    }

    @Test
    void largeUpdateOverloadsAreBlocked() throws Exception {
        withBlockingStatement(HikariAuditDataSourceTest::assertLargeUpdateOverloadsBlocked);
    }

    @Test
    void queryAndBatchEntrypointsAreBlocked() throws Exception {
        withBlockingStatement(HikariAuditDataSourceTest::assertQueryAndBatchEntrypointsBlocked);
    }

    private static void withBlockingStatement(StatementCheck check) throws Exception {
        try (HikariAuditDataSource audited = blockingAuditedSource("hikari_overloads", "hikari-overloads");
             Connection connection = audited.getConnection();
             Statement statement = connection.createStatement()) {
            check.verify(statement);
        }
    }

    private interface StatementCheck {
        void verify(Statement statement);
    }

    private static void assertQueryAndBatchEntrypointsBlocked(Statement statement) {
        assertBlocked(() -> statement.executeQuery("DELETE FROM t"));
        assertBlocked(() -> statement.addBatch("DELETE FROM t"));
    }

    private static void assertExecuteOverloadsBlocked(Statement statement) {
        assertBlocked(() -> statement.execute("DELETE FROM t"));
        assertBlocked(() -> statement.execute("DELETE FROM t", Statement.NO_GENERATED_KEYS));
        assertBlocked(() -> statement.execute("DELETE FROM t", new int[]{1}));
        assertBlocked(() -> statement.execute("DELETE FROM t", new String[]{"id"}));
    }

    private static void assertUpdateOverloadsBlocked(Statement statement) {
        assertBlocked(() -> statement.executeUpdate("DELETE FROM t"));
        assertBlocked(() -> statement.executeUpdate("DELETE FROM t", Statement.NO_GENERATED_KEYS));
        assertBlocked(() -> statement.executeUpdate("DELETE FROM t", new int[]{1}));
        assertBlocked(() -> statement.executeUpdate("DELETE FROM t", new String[]{"id"}));
    }

    private static void assertLargeUpdateOverloadsBlocked(Statement statement) {
        assertBlocked(() -> statement.executeLargeUpdate("DELETE FROM t"));
        assertBlocked(() -> statement.executeLargeUpdate("DELETE FROM t", Statement.NO_GENERATED_KEYS));
        assertBlocked(() -> statement.executeLargeUpdate("DELETE FROM t", new int[]{1}));
        assertBlocked(() -> statement.executeLargeUpdate("DELETE FROM t", new String[]{"id"}));
    }

    private static void assertBlocked(SqlCall call) {
        SQLException error = assertThrows(SQLException.class, call::run);
        assertThat(error.getSQLState()).isEqualTo("WA001");
        assertThat(error.getErrorCode()).isEqualTo(93001);
    }

    private interface SqlCall {
        void run() throws SQLException;
    }

    @Test
    void firstBorrowProbesOriginalConnectionWithoutPreventingBorrow() throws Exception {
        Properties props = new Properties();
        props.setProperty("whale.audit.env", "test");
        props.setProperty("whale.audit.dataSourceId", "hikari-probe");
        try (HikariAuditDataSource audited = HikariAuditDataSource.wrap(dataSource("hikari_probe"), props)) {
            assertFirstBorrowProbed(audited);
        }
    }

    private static void assertFirstBorrowProbed(HikariAuditDataSource audited) throws Exception {
        try (Connection connection = audited.getConnection()) {
            assertThat(audited.getMetrics()).isNotNull();
            assertThat(connection.isValid(1)).isTrue();
            assertThat(audited.getMetrics().getProbeMismatchCount()).isEqualTo(1L);
            assertSecondBorrowDoesNotRepeatProbe(audited);
        }
    }

    private static void assertSecondBorrowDoesNotRepeatProbe(HikariAuditDataSource audited) throws Exception {
        try (Connection second = audited.getConnection()) {
            assertThat(second.isValid(1)).isTrue();
            assertThat(audited.getMetrics().getProbeMismatchCount()).isEqualTo(1L);
        }
    }

    @Test
    void realHikariPoolReturnsConnectionsAndAuditsSql() throws Exception {
        HikariConfig config = hikariPoolConfig();
        try (HikariDataSource pool = new HikariDataSource(config);
             HikariAuditDataSource audited = HikariAuditDataSource.wrap(pool, hikariPoolProperties())) {
            assertPoolBlocksViolation(audited);
            assertPoolResultSetBackReference(audited);
            assertPoolMetadataBackReference(audited);
        }
    }

    private static HikariConfig hikariPoolConfig() {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:hikari_pool;MODE=MySQL;DB_CLOSE_DELAY=-1");
        config.setUsername("sa");
        config.setMaximumPoolSize(1);
        config.setPoolName("hikari-audit-it");
        return config;
    }

    private static Properties hikariPoolProperties() {
        Properties props = new Properties();
        props.setProperty("whale.audit.env", "test");
        props.setProperty("whale.audit.shadow", "false");
        props.setProperty("whale.audit.rule.WH001.level", "error");
        props.setProperty("whale.audit.dataSourceId", "hikari-pool-it");
        return props;
    }

    private static void assertPoolBlocksViolation(HikariAuditDataSource audited) throws Exception {
        try (Connection connection = audited.getConnection(); Statement statement = connection.createStatement()) {
            assertThat(java.lang.reflect.Proxy.isProxyClass(connection.getClass())).isFalse();
            assertBlocked(() -> statement.executeUpdate("DELETE FROM t"));
        }
    }

    private static void assertPoolResultSetBackReference(HikariAuditDataSource audited) throws Exception {
        try (Connection connection = audited.getConnection();
             PreparedStatement prepared = connection.prepareStatement("SELECT 1");
             java.sql.ResultSet rows = prepared.executeQuery()) {
            assertThat(rows.getStatement()).isSameAs(prepared);
        }
    }

    private static void assertPoolMetadataBackReference(HikariAuditDataSource audited) throws Exception {
        try (Connection connection = audited.getConnection()) {
            assertThat(connection.getMetaData().getConnection()).isSameAs(connection);
        }
    }

    @Test
    void twoArgumentConnectionAndUnwrapDelegateToPool() throws Exception {
        try (HikariAuditDataSource audited = HikariAuditDataSource.wrap(twoArgumentDataSource(), new Properties());
             Connection connection = audited.getConnection("sa", "")) {
            assertWrapperDelegationWorks(connection);
            assertThat(connection.isValid(1)).isTrue();
        }
    }

    private static JdbcDataSource twoArgumentDataSource() {
        JdbcDataSource raw = new JdbcDataSource();
        raw.setURL("jdbc:h2:mem:hikari_unwrap;MODE=MySQL;DB_CLOSE_DELAY=-1");
        raw.setUser("sa");
        return raw;
    }

    private static void assertWrapperDelegationWorks(Connection connection) throws SQLException {
        assertThat(connection.isWrapperFor(java.sql.Wrapper.class)).isTrue();
        assertThat(connection.unwrap(java.sql.Wrapper.class)).isNotNull();
    }

    @Test
    void wrappedStatementBlocksViolationBeforeSendingToDatabase() throws Exception {
        JdbcDataSource raw = dataSource("hikari_tracer");
        raw.setUser("sa");
        try (HikariAuditDataSource audited = HikariAuditDataSource.wrap(raw, blockingProperties("hikari-tracer"))) {
            assertConcreteStatementBlocksViolation(audited);
            assertPreparedQueryWorksAfterViolation(audited);
        }
    }

    private static void assertConcreteStatementBlocksViolation(HikariAuditDataSource audited) throws Exception {
        try (Connection connection = audited.getConnection();
             Statement statement = connection.createStatement()) {
            assertThat(java.lang.reflect.Proxy.isProxyClass(connection.getClass())).isFalse();
            assertThat(java.lang.reflect.Proxy.isProxyClass(statement.getClass())).isFalse();
            assertBlocked(() -> statement.executeUpdate("DELETE FROM t"));
        }
    }

    private static void assertPreparedQueryWorksAfterViolation(HikariAuditDataSource audited) throws Exception {
        try (Connection connection = audited.getConnection();
             PreparedStatement prepared = connection.prepareStatement("SELECT 1")) {
            assertThat(prepared.executeQuery().next()).isTrue();
        }
    }
}
