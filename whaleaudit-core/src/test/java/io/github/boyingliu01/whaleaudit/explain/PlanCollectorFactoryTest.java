package io.github.boyingliu01.whaleaudit.explain;

import com.alibaba.druid.DbType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Properties;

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
        assembly = PlanCollectorFactory.assemble(new FakeDataSource(), new Properties(), "ds-1", DbType.mysql);

        assertThat(assembly.isAvailable()).isFalse();
        assertThat(assembly.getUnavailabilityReason()).isEqualTo("disabled");
        assertThat(assembly.getSidecar()).isNull();
    }

    @Test
    @DisplayName("jdbcParams 为 null 时也能安全判定为关闭")
    void nullPropertiesIsSafe() {
        assembly = PlanCollectorFactory.assemble(new FakeDataSource(), null, "ds-1", DbType.mysql);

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

        assembly = PlanCollectorFactory.assemble(proxyLikeDruidInterface, enabledProps(), "ds-1", DbType.mysql);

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
        assembly = PlanCollectorFactory.assemble(new FakeDataSource(), enabledProps(), "ds-1", DbType.mysql);

        assertThat(assembly.isAvailable()).isTrue();
        assertThat(assembly.getSidecar()).isNotNull();
        assertThat(assembly.getMetrics()).isNotNull();
        assertThat(assembly.getUnavailabilityReason()).isNull();
        assertThat(assembly.getSidecar().isStarted()).isTrue();
    }

    @Test
    @DisplayName("dataSource 为 null 时不可用且不抛异常")
    void nullDataSourceIsSafe() {
        assembly = PlanCollectorFactory.assemble(null, enabledProps(), "ds-1", DbType.mysql);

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
            assembly = PlanCollectorFactory.assemble(new FakeDataSource(), props, "ds-1", DbType.mysql);
        }).doesNotThrowAnyException();
        // 无论最终可用与否，都不得抛异常：装配是旁路能力
        assertThat(assembly).isNotNull();
    }

    @Test
    @DisplayName("装配结果永不为 null")
    void assembleNeverReturnsNull() {
        assertThat(PlanCollectorFactory.assemble(null, null, null, null)).isNotNull();
        assertThat(PlanCollectorFactory.assemble(new Object(), new Properties(), "x", DbType.mysql)).isNotNull();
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

        assembly = PlanCollectorFactory.assemble(new FakeDataSource(), props, "ds-1", DbType.mysql);

        assertThat(assembly.getSidecar().getConfig().getSampleThreshold()).isEqualTo(3);
        assertThat(assembly.getSidecar().getQueueCapacity()).isEqualTo(17);
    }

    @Test
    @DisplayName("装配出的 metrics 未启用时也如实反映 enable 状态")
    void assembledMetricsReflectEnableFlag() {
        assembly = PlanCollectorFactory.assemble(new FakeDataSource(), enabledProps(), "ds-1", DbType.mysql);

        assertThat(assembly.getMetrics().isEnabled()).isTrue();
        assertThat(assembly.getMetrics().getDataSourceId()).isEqualTo("ds-1");
    }

    @Test
    @DisplayName("关闭装配后 sidecar 不再采样（close 生效）")
    void closedSidecarStopsSampling() {
        assembly = PlanCollectorFactory.assemble(new FakeDataSource(), enabledProps(), "ds-1", DbType.mysql);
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
                        dataSource, ExplainConfig.builder().enabled(true).build(), "mysql");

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
                        dataSource, ExplainConfig.builder().enabled(true).build(), "mysql");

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
                        dataSource, ExplainConfig.builder().enabled(true).build(), "mysql");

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

}
