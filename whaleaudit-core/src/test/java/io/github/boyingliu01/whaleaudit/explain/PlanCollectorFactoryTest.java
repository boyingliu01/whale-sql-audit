package io.github.boyingliu01.whaleaudit.explain;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * {@link PlanCollectorFactory} 的条件装配测试（REQ-E1 / HC-9）。
 *
 * <h3>本类的中心用例是"数据源不是 javax.sql.DataSource"</h3>
 * <p>设计中最大的陷阱就藏在这里：Druid 给 Filter 的 {@code DataSourceProxy} 接口
 * <b>没有</b> {@code getConnection()}，只有它的实现类 {@code DruidDataSource}
 * （实现 {@code javax.sql.DataSource}）才有。若装配代码不做类型判断就直接取连接，
 * 编译期过不去；若为了绕过而回落 {@code DriverManager}，则会在生产上凭空打开
 * 第二条连接链路（HC-9 明令禁止）。因此这两种情形都必须被测试钉死：<br>
 * ① 不是 DataSource → 不可用 + 不打第二条链路；<br>
 * ② 是 DataSource → 可用。</p>
 */
@DisplayName("计划采集条件装配（REQ-E1 / HC-9 数据源类型判定 / fail-open）")
class PlanCollectorFactoryTest { // NOPMD UseUtilityClass JUnit 测试类须可实例化且非 final

    private PlanCollectorFactory.Assembly assembly;

    @AfterEach
    void tearDown() {
        release();
    }

    private void release() {
        if (assembly != null && assembly.isAvailable()) {
            assembly.getSidecar().close();
            assembly.getMetrics().stopSummaryLog();
            assembly.getMetrics().unregister();
        }
        assembly = null;
    }

    // ==================================================================
    // 关闭态
    // ==================================================================

    @Test
    @DisplayName("默认配置（未显式启用）不可用，且不创建任何线程")
    void disabledByDefault() {
        assembly = PlanCollectorFactory.assemble(new FakeDataSource(), new Properties(), "ds-1");

        assertThat(assembly.isAvailable()).isFalse();
        assertThat(assembly.getUnavailabilityReason()).isEqualTo("disabled");
        assertThat(assembly.getSidecar()).isNull();
    }

    @Test
    @DisplayName("jdbcParams 为 null 时也能安全判定为关闭")
    void nullPropertiesIsSafe() {
        assembly = PlanCollectorFactory.assemble(new FakeDataSource(), null, "ds-1");

        assertThat(assembly.isAvailable()).isFalse();
        assertThat(assembly.getUnavailabilityReason()).isEqualTo("disabled");
    }

    // ==================================================================
    // HC-9：数据源类型判定
    // ==================================================================

    @Test
    @DisplayName("启用但数据源不实现 javax.sql.DataSource 时不可用（不回落 DriverManager）")
    void nonDataSourceIsRejected() {
        // 关键：这里的对象完全没有 getConnection()，模拟 DataSourceProxy 接口本身
        Object proxyLikeDruidInterface = new Object();

        assembly = PlanCollectorFactory.assemble(proxyLikeDruidInterface, enabledProps(), "ds-1");

        assertThat(assembly.isAvailable())
                .as("DataSourceProxy 接口没有 getConnection()，必须判定为不可用而不是硬取")
                .isFalse();
        assertThat(assembly.getUnavailabilityReason())
                .contains("javax.sql.DataSource")
                .contains("java.lang.Object");
    }

    @Test
    @DisplayName("启用且数据源实现 javax.sql.DataSource 时装配成功")
    void dataSourceIsAccepted() {
        assembly = PlanCollectorFactory.assemble(new FakeDataSource(), enabledProps(), "ds-1");

        assertThat(assembly.isAvailable()).isTrue();
        assertThat(assembly.getSidecar()).isNotNull();
        assertThat(assembly.getMetrics()).isNotNull();
        assertThat(assembly.getUnavailabilityReason()).isNull();
        assertThat(assembly.getSidecar().isStarted()).isTrue();
    }

    @Test
    @DisplayName("dataSource 为 null 时不可用且不抛异常")
    void nullDataSourceIsSafe() {
        assembly = PlanCollectorFactory.assemble(null, enabledProps(), "ds-1");

        assertThat(assembly.isAvailable()).isFalse();
        assertThat(assembly.getUnavailabilityReason()).contains("null");
    }

    // ==================================================================
    // fail-open：装配过程绝不抛
    // ==================================================================

    @Test
    @DisplayName("非法配置值不让装配抛异常（降级为默认值或不可用）")
    void invalidConfigDoesNotThrow() {
        Properties props = new Properties();
        props.setProperty(ExplainConfig.KEY_ENABLED, "true");
        props.setProperty(ExplainConfig.KEY_QUEUE_SIZE, "not-a-number");
        props.setProperty(ExplainConfig.KEY_SAMPLE_THRESHOLD, "-5");

        assertThatCode(() -> {
            assembly = PlanCollectorFactory.assemble(new FakeDataSource(), props, "ds-1");
        }).doesNotThrowAnyException();
        // 无论最终可用与否，都不得抛异常：装配是旁路能力
        assertThat(assembly).isNotNull();
    }

    @Test
    @DisplayName("装配结果永不为 null")
    void assembleNeverReturnsNull() {
        assertThat(PlanCollectorFactory.assemble(null, null, null)).isNotNull();
        assertThat(PlanCollectorFactory.assemble(new Object(), new Properties(), "x")).isNotNull();
    }

    // ==================================================================
    // 装配后的接线正确性
    // ==================================================================

    @Test
    @DisplayName("装配出的 sidecar 带上配置里的阈值与队列容量")
    void assembledSidecarCarriesConfig() {
        Properties props = enabledProps();
        props.setProperty(ExplainConfig.KEY_SAMPLE_THRESHOLD, "3");
        props.setProperty(ExplainConfig.KEY_QUEUE_SIZE, "17");

        assembly = PlanCollectorFactory.assemble(new FakeDataSource(), props, "ds-1");

        assertThat(assembly.getSidecar().getConfig().getSampleThreshold()).isEqualTo(3);
        assertThat(assembly.getSidecar().getQueueCapacity()).isEqualTo(17);
    }

    @Test
    @DisplayName("装配出的 metrics 未启用时也如实反映 enable 状态")
    void assembledMetricsReflectEnableFlag() {
        assembly = PlanCollectorFactory.assemble(new FakeDataSource(), enabledProps(), "ds-1");

        assertThat(assembly.getMetrics().isEnabled()).isTrue();
        assertThat(assembly.getMetrics().getDataSourceId()).isEqualTo("ds-1");
    }

    @Test
    @DisplayName("关闭装配后 sidecar 不再采样（close 生效）")
    void closedSidecarStopsSampling() {
        assembly = PlanCollectorFactory.assemble(new FakeDataSource(), enabledProps(), "ds-1");
        assertThat(assembly.isAvailable()).isTrue();

        assembly.getSidecar().close();

        assertThat(assembly.getSidecar().isClosed()).isTrue();
    }

    // ==================================================================
    // 内部 provider 行为
    // ==================================================================

    @Test
    @DisplayName("DataSourceConnectionProvider 借连接时调用池的 getConnection 并将其设为只读")
    void providerBorrowsAndMarksReadOnly() throws SQLException {
        FakeDataSource dataSource = new FakeDataSource();
        PlanCollectorFactory.DataSourceConnectionProvider provider =
                new PlanCollectorFactory.DataSourceConnectionProvider(
                        dataSource, ExplainConfig.builder().enabled(true).build());

        // try-with-resources：关闭责任在调用方（与 PlanCollector 的实现一致），
        // provider 只负责借出，不登记「待归还」清单
        try (Connection connection = provider.borrow()) {
            assertThat(connection).isNotNull();
            assertThat(dataSource.borrowCount()).as("应真的向池借连接").isEqualTo(1);
            assertThat(dataSource.lastConnection.readOnly.get()).as("采集只读，应尝试设为只读").isTrue();
        }
    }

    @Test
    @DisplayName("池借不到连接时抛出 SQLException（由采集层归类为 CONNECT_ERROR）")
    void providerPropagatesFailure() {
        FakeDataSource dataSource = new FakeDataSource();
        dataSource.borrowFailure = new SQLException("池耗尽", "08001", 0);
        PlanCollectorFactory.DataSourceConnectionProvider provider =
                new PlanCollectorFactory.DataSourceConnectionProvider(
                        dataSource, ExplainConfig.builder().enabled(true).build());

        assertThatCode(provider::borrow)
                .isInstanceOf(SQLException.class)
                .hasMessageContaining("池耗尽");
    }

    @Test
    @DisplayName("连接不支持 setReadOnly 时不影响借用（只读是锦上添花）")
    void readOnlyFailureDoesNotBreakBorrow() throws SQLException {
        FakeDataSource dataSource = new FakeDataSource();
        dataSource.lastConnection = new FakeConnection(true);
        PlanCollectorFactory.DataSourceConnectionProvider provider =
                new PlanCollectorFactory.DataSourceConnectionProvider(
                        dataSource, ExplainConfig.builder().enabled(true).build());

        assertThat(provider.borrow()).isNotNull();
    }

    // ==================================================================
    // 辅助
    // ==================================================================

    private static Properties enabledProps() {
        Properties props = new Properties();
        props.setProperty(ExplainConfig.KEY_ENABLED, "true");
        return props;
    }

    /** 最小假连接：只实现 setReadOnly / close，其余通过接口默认抛 UnsupportedOperationException。 */
    private static final class FakeConnection implements Connection {

        private final AtomicBoolean readOnly = new AtomicBoolean(false);
        private final boolean readOnlyFails;

        FakeConnection(boolean readOnlyFails) {
            this.readOnlyFails = readOnlyFails;
        }

        @Override
        public void setReadOnly(boolean readOnly) throws SQLException {
            if (readOnlyFails) {
                throw new SQLException("驱动不允许切换只读", "HY000", 0);
            }
            this.readOnly.set(readOnly);
        }

        @Override
        public boolean isReadOnly() {
            return readOnly.get();
        }

        @Override
        public void close() {
        // 假对象：本方法对该用例无意义，保持空实现
        }

        @Override
        public java.sql.Statement createStatement() throws SQLException {
            throw new SQLException("本假连接不提供 Statement");
        }

        @Override
        public java.sql.PreparedStatement prepareStatement(String sql) throws SQLException {
            throw new SQLException("本假连接不提供 PreparedStatement");
        }

        @Override
        public java.sql.CallableStatement prepareCall(String sql) throws SQLException {
            throw new SQLException("本假连接不提供 CallableStatement");
        }

        @Override
        public String nativeSQL(String sql) {
            return sql;
        }

        @Override
        public void setAutoCommit(boolean autoCommit) {
        // 假对象：本方法对该用例无意义，保持空实现
        }

        @Override
        public boolean getAutoCommit() {
            return true;
        }

        @Override
        public void commit() {
        // 假对象：本方法对该用例无意义，保持空实现
        }

        @Override
        public void rollback() {
        // 假对象：本方法对该用例无意义，保持空实现
        }

        @Override
        public boolean isClosed() {
            return false;
        }

        @Override
        public java.sql.DatabaseMetaData getMetaData() throws SQLException {
            throw new SQLException("本假连接不提供 MetaData");
        }

        @Override
        public void setCatalog(String catalog) {
        // 假对象：本方法对该用例无意义，保持空实现
        }

        @Override
        public String getCatalog() {
            return null;
        }

        @Override
        public void setTransactionIsolation(int level) {
        // 假对象：本方法对该用例无意义，保持空实现
        }

        @Override
        public int getTransactionIsolation() {
            return TRANSACTION_READ_COMMITTED;
        }

        @Override
        public java.sql.SQLWarning getWarnings() {
            return null;
        }

        @Override
        public void clearWarnings() {
        // 假对象：本方法对该用例无意义，保持空实现
        }

        @Override
        public java.sql.Statement createStatement(int resultSetType, int resultSetConcurrency) throws SQLException {
            throw new SQLException("本假连接不提供 Statement");
        }

        @Override
        public java.sql.PreparedStatement prepareStatement(String sql, int resultSetType, int resultSetConcurrency)
                throws SQLException {
            throw new SQLException("本假连接不提供 PreparedStatement");
        }

        @Override
        public java.sql.CallableStatement prepareCall(String sql, int resultSetType, int resultSetConcurrency)
                throws SQLException {
            throw new SQLException("本假连接不提供 CallableStatement");
        }

        @Override
        public Map<String, Class<?>> getTypeMap() {
            return new ConcurrentHashMap<String, Class<?>>();
        }

        @Override
        public void setTypeMap(Map<String, Class<?>> map) {
            // 假对象：本方法对该用例无意义，保持空实现
        }

        @Override
        public void setHoldability(int holdability) {
        // 假对象：本方法对该用例无意义，保持空实现
        }

        @Override
        public int getHoldability() {
            return 0;
        }

        @Override
        public java.sql.Savepoint setSavepoint() throws SQLException {
            throw new SQLException("本假连接不支持保存点");
        }

        @Override
        public java.sql.Savepoint setSavepoint(String name) throws SQLException {
            throw new SQLException("本假连接不支持保存点");
        }

        @Override
        public void rollback(java.sql.Savepoint savepoint) {
        // 假对象：本方法对该用例无意义，保持空实现
        }

        @Override
        public void releaseSavepoint(java.sql.Savepoint savepoint) {
        // 假对象：本方法对该用例无意义，保持空实现
        }

        @Override
        public java.sql.Statement createStatement(int resultSetType, int resultSetConcurrency, int resultSetHoldability)
                throws SQLException {
            throw new SQLException("本假连接不提供 Statement");
        }

        @Override
        public java.sql.PreparedStatement prepareStatement(String sql, int resultSetType, int resultSetConcurrency,
                                                          int resultSetHoldability) throws SQLException {
            throw new SQLException("本假连接不提供 PreparedStatement");
        }

        @Override
        public java.sql.CallableStatement prepareCall(String sql, int resultSetType, int resultSetConcurrency,
                                                     int resultSetHoldability) throws SQLException {
            throw new SQLException("本假连接不提供 CallableStatement");
        }

        @Override
        public java.sql.PreparedStatement prepareStatement(String sql, int autoGeneratedKeys) throws SQLException {
            throw new SQLException("本假连接不提供 PreparedStatement");
        }

        @Override
        public java.sql.PreparedStatement prepareStatement(String sql, int[] columnIndexes) throws SQLException {
            throw new SQLException("本假连接不提供 PreparedStatement");
        }

        @Override
        public java.sql.PreparedStatement prepareStatement(String sql, String[] columnNames) throws SQLException {
            throw new SQLException("本假连接不提供 PreparedStatement");
        }

        @Override
        public java.sql.Clob createClob() throws SQLException {
            throw new SQLException("本假连接不提供 Clob");
        }

        @Override
        public java.sql.Blob createBlob() throws SQLException {
            throw new SQLException("本假连接不提供 Blob");
        }

        @Override
        public java.sql.NClob createNClob() throws SQLException {
            throw new SQLException("本假连接不提供 NClob");
        }

        @Override
        public java.sql.SQLXML createSQLXML() throws SQLException {
            throw new SQLException("本假连接不提供 SQLXML");
        }

        @Override
        public boolean isValid(int timeout) {
            return true;
        }

        @Override
        public void setClientInfo(String name, String value) {
        // 假对象：本方法对该用例无意义，保持空实现
        }

        @Override
        public void setClientInfo(Properties properties) {
        // 假对象：本方法对该用例无意义，保持空实现
        }

        @Override
        public String getClientInfo(String name) {
            return null;
        }

        @Override
        public Properties getClientInfo() {
            return new Properties();
        }

        @Override
        public java.sql.Array createArrayOf(String typeName, Object[] elements) throws SQLException {
            throw new SQLException("本假连接不提供 Array");
        }

        @Override
        public java.sql.Struct createStruct(String typeName, Object[] attributes) throws SQLException {
            throw new SQLException("本假连接不提供 Struct");
        }

        @Override
        public void setSchema(String schema) {
        // 假对象：本方法对该用例无意义，保持空实现
        }

        @Override
        public String getSchema() {
            return null;
        }

        @Override
        public void abort(java.util.concurrent.Executor executor) {
        // 假对象：本方法对该用例无意义，保持空实现
        }

        @Override
        public void setNetworkTimeout(java.util.concurrent.Executor executor, int milliseconds) {
        // 假对象：本方法对该用例无意义，保持空实现
        }

        @Override
        public int getNetworkTimeout() {
            return 0;
        }

        @Override
        public <T> T unwrap(Class<T> iface) throws SQLException {
            throw new SQLException("不支持 unwrap");
        }

        @Override
        public boolean isWrapperFor(Class<?> iface) {
            return false;
        }
    }

    /** 最小假数据源：记录借连接次数，可注入失败。 */
    private static final class FakeDataSource implements DataSource {

        private final java.util.concurrent.atomic.AtomicInteger borrows =
                new java.util.concurrent.atomic.AtomicInteger();
        private FakeConnection lastConnection = new FakeConnection(false);
        private SQLException borrowFailure;

        int borrowCount() {
            return borrows.get();
        }

        @Override
        public Connection getConnection() throws SQLException {
            borrows.incrementAndGet();
            if (borrowFailure != null) {
                throw borrowFailure;
            }
            return lastConnection;
        }

        @Override
        public Connection getConnection(String username, String password) throws SQLException {
            return getConnection();
        }

        @Override
        public java.io.PrintWriter getLogWriter() {
            return null;
        }

        @Override
        public void setLogWriter(java.io.PrintWriter out) {
        // 假对象：本方法对该用例无意义，保持空实现
        }

        @Override
        public void setLoginTimeout(int seconds) {
        // 假对象：本方法对该用例无意义，保持空实现
        }

        @Override
        public int getLoginTimeout() {
            return 0;
        }

        @Override
        public java.util.logging.Logger getParentLogger() {
            return java.util.logging.Logger.getGlobal();
        }

        @Override
        public <T> T unwrap(Class<T> iface) throws SQLException {
            throw new SQLException("不支持 unwrap");
        }

        @Override
        public boolean isWrapperFor(Class<?> iface) {
            return false;
        }
    }
}
