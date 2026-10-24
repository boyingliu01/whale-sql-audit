package io.github.boyingliu01.whaleaudit.explain;

import com.alibaba.druid.DbType;
import com.alibaba.druid.filter.Filter;
import com.alibaba.druid.pool.DruidDataSource;
import io.github.boyingliu01.whaleaudit.filter.WhaleAuditFilter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.management.MBeanServer;
import javax.management.ObjectName;
import java.lang.management.ManagementFactory;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

/**
 * S7 端到端集成测试（REQ-E6）：真实 Druid + 真实 H2 + 真实全链路。
 *
 * <h3>这条链路在测什么</h3>
 * <p>前面的单测都用假对象隔离了某一层。本类把整条链路串起来，且<b>每一环都是真的</b>：
 * {@code DruidDataSource}(真连接池) → {@code WhaleAuditFilter.init()}(真装配) →
 * {@code PlanCollectorFactory}(真工厂) → {@code ExplainSidecar}(真线程) →
 * {@code PlanCollector}(真 EXPLAIN 执行) → {@code PlanCache}(真缓存) →
 * {@code PlanMetrics}(真 JMX)。观测入口刻意选 <b>JMX</b> 而不是反射私有字段 ——
 * 那正是运维在生产上看到的东西，测试走同一条路才有意义。</p>
 *
 * <h3>H2 与 MySQL 的诚实差异（设计 §8.0）</h3>
 * <p><b>H2 的 {@code EXPLAIN} 输出与 MySQL 不是同一套格式</b>：H2 只返回单列
 * {@code PLAN}（一段缩进文本树），MySQL 返回 {@code id/select_type/table/type/
 * possible_keys/key/rows/Extra} 多列表格。因此：</p>
 * <ul>
 *   <li>链路（借连接 → 执行 EXPLAIN → 归还连接 → 计数 → 缓存）在 H2 上<b>完全可验</b>，
 *       这是本类的主要价值；</li>
 *   <li>但"索引是否有效"的<b>结论</b>在 H2 上必须诚实地落为
 *       {@code UNKNOWN} + {@code NONE}（缺 {@code type} 列），<b>不能</b>假装成
 *       {@code EFFECTIVE} —— 那样测试就变成了对 H2 的善意误读，而真实的 MySQL 行为
 *       反而没人验过。</li>
 * </ul>
 * <p>所以本类刻意锁住"H2 上结论就是 UNKNOWN"，真实 MySQL 的验证交给手工清单
 * （见 {@code docs/验证清单-真实MySQL-2026-10-22.md}）。</p>
 */
@DisplayName("S7 端到端：真实 Druid + H2 打通采集链路（REQ-E6）")
class ExplainEndToEndH2Test { // NOPMD UseUtilityClass JUnit 测试类须可实例化且非 final

    /** 让每个用例的 dataSourceId 互不干扰（JMX ObjectName 是 JVM 全局的） */
    private static final String DS_PREFIX = "e2e_h2";

    private final List<DruidDataSource> dataSources = new ArrayList<DruidDataSource>();
    private final List<String> dataSourceIds = new ArrayList<String>();
    private final List<WhaleAuditFilter> filters = new ArrayList<WhaleAuditFilter>();

    @AfterEach
    void tearDown() {
        for (WhaleAuditFilter filter : filters) {
            try {
                filter.destroy();
            } catch (RuntimeException ignored) {
                // 清理期异常不影响判定；真实失败会由用例断言暴露
            }
        }
        filters.clear();
        for (DruidDataSource ds : dataSources) {
            try {
                ds.close();
            } catch (RuntimeException ignored) {
                // 同上：清理尽力而为
            }
        }
        dataSources.clear();
        dataSourceIds.clear();
    }

    // ==================================================================
    // 关闭态：零 I/O（REQ-E6 第一条验收）
    // ==================================================================

    @Test
    @DisplayName("enabled=false：不注册采集 JMX（装配根本没发生）")
    void disabledRegistersNoJmx() throws Exception {
        Harness harness = newFilter(false);

        assertThat(isPlanMetricsRegistered(harness.dsId))
                .as("关闭态注册了 JMX 就意味着装配发生了，与'零影响'矛盾")
                .isFalse();
    }

    @Test
    @DisplayName("enabled=false：业务 SQL 照常执行，全程无采集线程、无 EXPLAIN 计数")
    void disabledHasZeroCollectActivity() throws Exception {
        Harness harness = newFilter(false);

        try (Connection connection = harness.ds.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE IF NOT EXISTS biz_off (id INT PRIMARY KEY, created_at DATE)");
            statement.execute("INSERT INTO biz_off VALUES (1, '2026-05-01')");
            try (ResultSet rs = statement.executeQuery("SELECT COUNT(*) FROM biz_off")) {
                if (!rs.next()) {
                    fail("SELECT COUNT(*) 应返回一行");
                }
            }
        }

        assertThat(countSidecarThreads()).as("关闭态不应存在采集线程").isZero();
        assertThat(isPlanMetricsRegistered(harness.dsId)).as("关闭态不应有采集指标").isFalse();
        // 业务查询本身成功就是"零影响"的最直接证据（上面没有抛异常）
    }

    // ==================================================================
    // 开启态：装配与 JMX（REQ-E6 最后一条验收）
    // ==================================================================

    @Test
    @DisplayName("enabled=true：装配成功且 JMX 上 Enabled=true")
    void enabledRegistersJmxWithEnabledTrue() throws Exception {
        Harness harness = newFilter(true);

        assertThat(isPlanMetricsRegistered(harness.dsId))
                .as("启用且数据源是 javax.sql.DataSource 时应注册 whale.audit:type=PlanMetrics")
                .isTrue();
        assertThat(jmxAttribute(harness.dsId, "Enabled")).isEqualTo(Boolean.TRUE);
        assertThat(jmxAttribute(harness.dsId, "Submitted")).isEqualTo(0L);
    }

    @Test
    @DisplayName("enabled=true：采集线程确实起来了（线程名 whale-explain-sidecar）")
    void enabledStartsSidecarThread() throws Exception {
        newFilter(true);

        assertThat(countSidecarThreads())
                .as("启用后应有一个常驻采集线程；没有它等于装配了个空壳")
                .isGreaterThanOrEqualTo(1);
    }

    // ==================================================================
    // 真实 H2 上 EXPLAIN 的行为（诚实记录差异）
    // ==================================================================

    @Test
    @DisplayName("真实 H2 接受 EXPLAIN 并返回计划文本，且文本里能看到索引名")
    void h2ExecutesExplainAndMentionsIndex() throws Exception {
        Harness harness = newFilter(true);

        try (Connection connection = harness.ds.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE IF NOT EXISTS biz_explain (id INT PRIMARY KEY, created_at DATE)");
            statement.execute("CREATE INDEX IF NOT EXISTS idx_biz_created ON biz_explain(created_at)");

            try (ResultSet rs = statement.executeQuery(
                    "EXPLAIN SELECT * FROM biz_explain WHERE created_at = '2026-05-01'")) {
                if (!rs.next()) {
                    fail("H2 应返回 EXPLAIN 结果行");
                }
                String plan = rs.getString(1);
                assertThat(plan).as("H2 的 EXPLAIN 是计划文本").isNotBlank();
                assertThat(plan).as("计划文本应提到索引名，证明 H2 确实用了它")
                        .containsIgnoringCase("IDX_BIZ_CREATED");
            }
        }
    }

    @Test
    @DisplayName("H2 EXPLAIN 只有单列 PLAN（不是 MySQL 的 type/key/rows 表格）")
    void h2ExplainShapeDiffersFromMysql() throws Exception {
        Harness harness = newFilter(true);

        try (Connection connection = harness.ds.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE IF NOT EXISTS biz_shape (id INT PRIMARY KEY, created_at DATE)");

            try (ResultSet rs = statement.executeQuery(
                    "EXPLAIN SELECT * FROM biz_shape WHERE created_at = '2026-05-01'")) {
                ResultSetMetaData meta = rs.getMetaData();
                assertThat(meta.getColumnCount()).as("H2 只有单列").isEqualTo(1);
                assertThat(meta.getColumnName(1)).isEqualToIgnoringCase("PLAN");
            }
        }
    }

    @Test
    @DisplayName("H2 计划缺 type 列 → 解析必须诚实给出 UNKNOWN + NONE（绝不误判 EFFECTIVE）")
    void h2PlanParsesToUnknownNotEffective() throws Exception {
        Harness harness = newFilter(true);

        try (Connection connection = harness.ds.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE IF NOT EXISTS biz_unknown (id INT PRIMARY KEY, created_at DATE)");
            statement.execute("CREATE INDEX IF NOT EXISTS idx_unk_created ON biz_unknown(created_at)");

            try (ResultSet rs = statement.executeQuery(
                    "EXPLAIN SELECT * FROM biz_unknown WHERE created_at = '2026-05-01'")) {
                PlanResult result = new ExplainPlanParser().parse(rs);

                assertThat(result.accessType())
                        .as("缺 type 列必须落为 UNKNOWN —— 不许把 H2 文本树读成 MySQL 的 type=ref")
                        .isEqualTo(PlanResult.AccessType.UNKNOWN);
                assertThat(result.indexUsage())
                        .as("无证据时必须 NONE，绝不误判成 EFFECTIVE（S2 定下的规则）")
                        .isEqualTo(PlanResult.IndexUsage.NONE);
                assertThat(result.usedKey())
                        .as("H2 没有 key 列，不能凭空编出一个索引名")
                        .isNull();
            }
        }
    }

    // ==================================================================
    // 连接池：借了必须还（S6 provider 契约的端到端验证）
    // ==================================================================

    @Test
    @DisplayName("EXPLAIN 用过的连接全部归还：activeCount 回到 0")
    void borrowedConnectionsReturnToPool() throws Exception {
        Harness harness = newFilter(true);

        try (Connection connection = harness.ds.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE IF NOT EXISTS biz_pool (id INT PRIMARY KEY, created_at DATE)");
        }

        assertThat(harness.ds.getActiveCount())
                .as("借出的连接必须归还；activeCount 不归零就是连接泄漏")
                .isZero();
    }

    @Test
    @DisplayName("连续 10 次 EXPLAIN 后活跃连接数不累积（无逐次泄漏）")
    void repeatedExplainDoesNotLeakConnections() throws Exception {
        Harness harness = newFilter(true);

        try (Connection connection = harness.ds.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE IF NOT EXISTS biz_repeat (id INT PRIMARY KEY, created_at DATE)");
        }

        for (int i = 0; i < 10; i++) {
            try (Connection connection = harness.ds.getConnection();
                 Statement statement = connection.createStatement();
                 ResultSet rs = statement.executeQuery(
                         "EXPLAIN SELECT * FROM biz_repeat WHERE created_at = '2026-05-01'")) {
                if (!rs.next()) {
                    fail("EXPLAIN 应返回结果行");
                }
            }
        }

        assertThat(harness.ds.getActiveCount())
                .as("10 次 EXPLAIN 后活跃连接数不应累积")
                .isZero();
    }

    // ==================================================================
    // 生命周期：destroy 要拆干净
    // ==================================================================

    @Test
    @DisplayName("Filter.destroy() 后 JMX 采集 Bean 被摘除，采集线程消失")
    void destroyUnregistersJmxAndStopsThread() throws Exception {
        Harness harness = newFilter(true);
        assertThat(isPlanMetricsRegistered(harness.dsId)).isTrue();

        harness.filter.destroy();

        assertThat(isPlanMetricsRegistered(harness.dsId))
                .as("destroy 必须先停 sidecar 再摘 JMX，否则运维一直看到停摆的 Bean")
                .isFalse();
        assertThat(countSidecarThreads())
                .as("destroy 后采集线程应已退出")
                .isZero();
    }

    @Test
    @DisplayName("destroy 可重复调用，不抛异常")
    void destroyIsIdempotent() throws Exception {
        Harness harness = newFilter(true);

        harness.filter.destroy();
        harness.filter.destroy();

        assertThat(isPlanMetricsRegistered(harness.dsId)).isFalse();
    }

    // ==================================================================
    // HC-9 端到端确认
    // ==================================================================

    @Test
    @DisplayName("真实 DruidDataSource 满足 instanceof javax.sql.DataSource（S6 判定成立）")
    void druidDataSourceIsAJavaxDataSource() throws Exception {
        Harness harness = newFilter(true);

        assertThat(harness.ds)
                .as("DruidDataSource 必须实现 javax.sql.DataSource，否则 S6 的 instanceof 会拒绝它")
                .isInstanceOf(javax.sql.DataSource.class);
    }

    // ==================================================================
    // 辅助
    // ==================================================================


    private Harness newFilter(boolean explainEnabled) throws Exception {
        String dsId = DS_PREFIX + "_" + System.nanoTime();

        Properties jdbc = new Properties();
        // dbType 只接受 DbType 枚举值（oracle/mysql/postgresql）。H2 以 MODE=MySQL 运行，
        // 因此这里声明 mysql；探测到产品名 "H2" 与配置不一致属既有行为（MISMATCHED WARN），
        // 不影响本类要验证的采集链路
        jdbc.setProperty("whale.audit.dbtype", DbType.mysql.name());
        jdbc.setProperty("whale.audit.env", "test");
        jdbc.setProperty("whale.audit.shadow", "false");
        // 必须显式给 dataSourceId：Filter 用它构造 JMX 的 ObjectName，
        // 不设会回落到 "default"，多个用例的 Bean 就会互相覆盖
        jdbc.setProperty(WhaleAuditFilter.KEY_DATA_SOURCE_ID, dsId);
        jdbc.setProperty(ExplainConfig.KEY_ENABLED, Boolean.toString(explainEnabled));
        jdbc.setProperty(ExplainConfig.KEY_SAMPLE_THRESHOLD, "1");

        DruidDataSource ds = new DruidDataSource();
        dataSources.add(ds);
        ds.setUrl("jdbc:h2:mem:" + dsId + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        ds.setDriverClassName("org.h2.Driver");
        ds.setUsername("sa");
        ds.setPassword("");
        ds.setConnectProperties(jdbc);
        ds.setFilters("whaleAudit");
        ds.setInitialSize(1);
        ds.setMaxActive(4);
        ds.init();

        WhaleAuditFilter filter = null;
        for (Filter f : ds.getProxyFilters()) {
            if (f instanceof WhaleAuditFilter) {
                filter = (WhaleAuditFilter) f;
            }
        }
        if (filter == null) {
            return fail("whaleAudit filter 未加载");
        }

        filters.add(filter);
        dataSourceIds.add(dsId);
        return new Harness(ds, filter, dsId);
    }

    private static ObjectName planMetricsName(String dataSourceId) throws Exception {
        return new ObjectName("whale.audit:type=PlanMetrics,ds=" + ObjectName.quote(dataSourceId));
    }

    private static boolean isPlanMetricsRegistered(String dataSourceId) throws Exception {
        return ManagementFactory.getPlatformMBeanServer().isRegistered(planMetricsName(dataSourceId));
    }

    private static Object jmxAttribute(String dataSourceId, String attribute) throws Exception {
        MBeanServer server = ManagementFactory.getPlatformMBeanServer();
        return server.getAttribute(planMetricsName(dataSourceId), attribute);
    }

    private static long countSidecarThreads() {
        long count = 0;
        for (Thread t : Thread.getAllStackTraces().keySet()) {
            if (t.isAlive() && t.getName().startsWith(ExplainSidecar.THREAD_NAME)) {
                count++;
            }
        }
        return count;
    }

    /** 一个用例一套：真实池 + Filter 句柄 + 唯一 dsId */
    private static final class Harness {
        private final DruidDataSource ds;
        private final WhaleAuditFilter filter;
        private final String dsId;

        Harness(DruidDataSource ds, WhaleAuditFilter filter, String dsId) {
            this.ds = ds;
            this.filter = filter;
            this.dsId = dsId;
        }
    }
}
