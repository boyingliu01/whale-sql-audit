package io.github.boyingliu01.whaleaudit.filter;

import com.alibaba.druid.DbType;
import com.alibaba.druid.filter.Filter;
import com.alibaba.druid.pool.DruidDataSource;
import io.github.boyingliu01.whaleaudit.explain.ExplainConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.management.MBeanServer;
import javax.management.ObjectName;
import java.lang.management.ManagementFactory;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

/**
 * S7 集成：真实 Druid + H2，验证采集供给闭合与 WH009 fail-open（REQ-001 / REQ-002 / REQ-003 / REQ-005）。
 *
 * <h3>为什么这个类非有不可</h3>
 * <p>v0.4.0 的致命缺陷是「生产从不调用 {@code sidecar.submit}」——主路径与旁路之间缺一根线。
 * 单测可以逐个验证各层，但<b>只有让真实 Filter 跑真实 SQL，才能证明那根线真的接上了</b>。
 * 因此这里用 JMX 上的 {@code Submitted} 计数作为观测点：它是运维在生产上看得到的、
 * 也是最能证伪「装了个空壳」的证据。</p>
 *
 * <h3>H2 的诚实边界</h3>
 * <p>H2 的 {@code EXPLAIN} 只有单列文本、缺 {@code type/key/rows}，解析恒为
 * {@code UNKNOWN}+{@code NONE}。所以 WH009 在 H2 上<b>结构上不可能命中</b>
 * （{@code accessType!=ALL}）——这恰好也验证了 fail-open：即便规则开启、供给畅通，
 * 拿不到可信证据时也绝不产出违规。</p>
 */
@DisplayName("S7 集成：采集供给闭合 + WH009 fail-open（REQ-001/REQ-003/REQ-005）")
class WhaleAuditPlanIntegrationTest { // NOPMD UseUtilityClass JUnit 测试类须可实例化且非 final

    private static final String DS_PREFIX = "s7integ";
    /** 采集线程名前缀（ExplainSidecar.THREAD_NAME 为包内可见，此处用同值字面量）。 */
    private static final String SIDECAR_THREAD_PREFIX = "whale-explain-sidecar";

    private final List<DruidDataSource> dataSources = new ArrayList<DruidDataSource>();
    private final List<String> dataSourceIds = new ArrayList<String>();
    private final List<WhaleAuditFilter> filters = new ArrayList<WhaleAuditFilter>();

    @AfterEach
    void tearDown() {
        for (WhaleAuditFilter filter : filters) {
            try {
                filter.destroy();
            } catch (RuntimeException ignored) {
                // 清理期异常不影响判定；真实失败由用例断言暴露
            }
        }
        filters.clear();
        for (DruidDataSource ds : dataSources) {
            try {
                ds.close();
            } catch (RuntimeException ignored) {
                // 同上
            }
        }
        dataSources.clear();
        dataSourceIds.clear();
    }

    // ==================================================================
    // 采集供给闭合：真实 Filter 主路径必须把 SQL 交给旁路
    // ==================================================================

    @Test
    @DisplayName("explain=on：真实业务 SELECT 经主路径 → JMX Submitted≥1（证明供给线真的接通）")
    void enabledFilterSubmitsFromMainPath() throws Exception {
        Harness h = newFilter(true, null);

        businessSelect(h);

        assertThat(jmxLong(h.dsId, "Submitted"))
                .as("生产缺陷复现点：主路径必须把 SQL 交出去。Submitted=0 就是'装了个空壳'")
                .isGreaterThanOrEqualTo(1L);
    }

    @Test
    @DisplayName("explain=off：无采集 JMX、无采集线程（关闭态零影响）")
    void disabledFilterHasNoCollection() throws Exception {
        Harness h = newFilter(false, null);

        businessSelect(h);

        assertThat(isPlanMetricsRegistered(h.dsId)).as("关闭态不应注册采集 JMX").isFalse();
        assertThat(countSidecarThreads()).as("关闭态不应有采集线程").isZero();
    }

    // ==================================================================
    // WH009 默认关闭零回归 + fail-open
    // ==================================================================

    @Test
    @DisplayName("WH009 默认 off：即便采集开启，也不产出任何 WH009 违规")
    void wh009DefaultOffProducesNoViolation() throws Exception {
        Harness h = newFilter(true, null); // 不给 WH009.level → 默认 off

        businessSelect(h);

        assertThat(jmxLong(h.dsId, "RuleViolations"))
                .as("默认 off 时 WH009 必须零产出（双闸门：采集开 ≠ 规则开）")
                .isZero();
    }

    @Test
    @DisplayName("WH009 显式 on：H2 计划为 UNKNOWN/NONE → fail-open，不误报（RuleViolations=0）")
    void wh009EnabledOnH2StaysFailOpen() throws Exception {
        // WH009=warn 且阈值压到最小（1），若判据不严苛，H2 全表扫本可能误报
        Harness h = newFilter(true, "warn", "1");

        businessSelect(h);

        assertThat(jmxLong(h.dsId, "RuleViolations"))
                .as("H2 计划缺 type 列 → UNKNOWN，非 ALL，绝不允许贡献 WH009 误报")
                .isZero();
    }

    // ==================================================================
    // 辅助
    // ==================================================================

    private void businessSelect(Harness h) throws Exception {
        try (Connection connection = h.ds.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE IF NOT EXISTS biz_s7 (id INT PRIMARY KEY, created_at DATE)");
            statement.execute("INSERT INTO biz_s7 VALUES (1, '2026-05-01')");
            try (ResultSet rs = statement.executeQuery("SELECT COUNT(*) FROM biz_s7 WHERE created_at = '2026-05-01'")) {
                if (!rs.next()) {
                    fail("SELECT COUNT(*) 应返回一行");
                }
            }
        }
    }

    private Harness newFilter(boolean explainEnabled, String wh009Level) throws Exception {
        return newFilter(explainEnabled, wh009Level, null);
    }

    private Harness newFilter(boolean explainEnabled, String wh009Level, String rowsThreshold) throws Exception {
        String dsId = DS_PREFIX + "_" + System.nanoTime();

        Properties jdbc = new Properties();
        jdbc.setProperty("whale.audit.dbtype", DbType.mysql.name());
        jdbc.setProperty("whale.audit.env", "test");
        jdbc.setProperty("whale.audit.shadow", "false");
        jdbc.setProperty(WhaleAuditFilter.KEY_DATA_SOURCE_ID, dsId);
        jdbc.setProperty(ExplainConfig.KEY_ENABLED, Boolean.toString(explainEnabled));
        jdbc.setProperty(ExplainConfig.KEY_SAMPLE_THRESHOLD, "1");
        if (wh009Level != null) {
            jdbc.setProperty("whale.audit.rule.WH009.level", wh009Level);
        }
        if (rowsThreshold != null) {
            jdbc.setProperty(ExplainConfig.KEY_RULE_FULL_SCAN_ROWS_THRESHOLD, rowsThreshold);
        }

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
        return new Harness(ds, dsId);
    }

    private static ObjectName planMetricsName(String dataSourceId) throws Exception {
        return new ObjectName("whale.audit:type=PlanMetrics,ds=" + ObjectName.quote(dataSourceId));
    }

    private static boolean isPlanMetricsRegistered(String dataSourceId) throws Exception {
        return ManagementFactory.getPlatformMBeanServer().isRegistered(planMetricsName(dataSourceId));
    }

    private static long jmxLong(String dataSourceId, String attribute) throws Exception {
        MBeanServer server = ManagementFactory.getPlatformMBeanServer();
        return ((Number) server.getAttribute(planMetricsName(dataSourceId), attribute)).longValue();
    }

    private static long countSidecarThreads() {
        long count = 0;
        for (Thread t : Thread.getAllStackTraces().keySet()) {
            if (t.isAlive() && t.getName().startsWith(SIDECAR_THREAD_PREFIX)) {
                count++;
            }
        }
        return count;
    }

    /** 一个用例一套：真实池 + 唯一 dsId（Filter 句柄已随 dataSources 生命周期托管）。 */
    private static final class Harness {
        private final DruidDataSource ds;
        private final String dsId;

        Harness(DruidDataSource ds, String dsId) {
            this.ds = ds;
            this.dsId = dsId;
        }
    }
}
