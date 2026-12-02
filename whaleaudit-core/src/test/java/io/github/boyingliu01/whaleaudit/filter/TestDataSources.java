package io.github.boyingliu01.whaleaudit.filter;

import com.alibaba.druid.pool.DruidDataSource;
import java.sql.SQLException;
import java.util.Properties;

/**
 * 集成测试共用的 Druid 数据源装配。
 *
 * <p>2026-12-02 抽出：六个 filter 集成测试各自写了一遍「设 URL / 驱动 / 账号 /
 * connectProperties / filters=whaleAudit / initialSize / init」，元素级重复率
 * 在 15.7%–32.5% 之间反复触发 duplicate-code 告警。这些行是本仓库全部集成测试的
 * 共同前置（H2 内存库 + whaleAudit filter 链），抽出来既能降重复，也让「测试里
 * 的数据源应该长什么样」只有一个定义。</p>
 *
 * <p>调用方仍负责：选择 URL 里的库名、填充 {@code whale.audit.*} 业务配置、
 * 以及关闭自己创建的数据源。</p>
 */
final class TestDataSources {

    /** H2 内存库的通用连接串模板（{@code %s} 为库名后缀）。 */
    static final String URL_TEMPLATE = "jdbc:h2:mem:wa_%s;MODE=MySQL;DB_CLOSE_DELAY=-1";

    private static final String DRIVER = "org.h2.Driver";
    private static final String USER = "sa";
    private static final String PASSWORD = "";
    private static final String FILTERS = "whaleAudit";
    private static final int INITIAL_SIZE = 1;

    private TestDataSources() {
    }

    /**
     * 按通用形态建一个挂了 whaleAudit filter 的 H2 数据源。
     *
     * @param name        库名（同时用于 URL 后缀与排查时辨认）
     * @param jdbc        {@code whale.audit.*} 配置
     * @param initialSize 初始连接数
     */
    static DruidDataSource create(String name, Properties jdbc, int initialSize) throws SQLException {
        DruidDataSource ds = new DruidDataSource();
        ds.setUrl(String.format(URL_TEMPLATE, name));
        ds.setDriverClassName(DRIVER);
        ds.setUsername(USER);
        ds.setPassword(PASSWORD);
        ds.setConnectProperties(jdbc);
        ds.setFilters(FILTERS);
        ds.setInitialSize(initialSize);
        ds.init();
        return ds;
    }

    /** 初始连接数为 1 的常用形态。 */
    static DruidDataSource create(String name, Properties jdbc) throws SQLException {
        return create(name, jdbc, INITIAL_SIZE);
    }
}
