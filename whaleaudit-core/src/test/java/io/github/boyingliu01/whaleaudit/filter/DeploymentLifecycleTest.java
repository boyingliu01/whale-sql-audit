package io.github.boyingliu01.whaleaudit.filter;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.alibaba.druid.pool.DruidDataSource;
import io.github.boyingliu01.whaleaudit.config.RuleConfigLoader;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import javax.management.ObjectName;
import javax.management.MBeanServer;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * issue #58 部署形态验证（R13 / R01 / R05）的本地可测项：
 * <ul>
 *   <li>只读根文件系统：治理状态文件写失败 → 降级为内存态、业务不受影响、有明确告警；</li>
 *   <li>多副本共享状态文件：同一路径（无 {@code {ds}}）会互相覆盖 → 控制要求是「每 Pod 独立路径」；</li>
 *   <li>dsId 冲突后的业务可用性：重复 dsId 只影响 JMX，业务 SQL 仍正常执行；</li>
 *   <li>热重载 / 重复 init-destroy：残值（线程 / MBean）不累积。</li>
 * </ul>
 */
class DeploymentLifecycleTest {

    private static final String SYS_PROP_STATE = "whale.audit.governance.state.path";
    private static final String METRICS_LOGGER = "io.github.boyingliu01.whaleaudit.metrics.AuditMetrics";

    @TempDir
    Path tmpDir;

    private final List<DruidDataSource> dataSources = new ArrayList<DruidDataSource>();

    @BeforeEach
    void clearState() {
        System.clearProperty(SYS_PROP_STATE);
    }

    @AfterEach
    void tearDown() {
        for (DruidDataSource ds : dataSources) {
            try {
                ds.close();
            } catch (Exception ignored) {
                // 清理阶段关闭失败不影响结论
            }
        }
        dataSources.clear();
        System.clearProperty(SYS_PROP_STATE);
        System.clearProperty(RuleConfigLoader.SYS_PROP_CONFIG_PATH);
    }

    private DruidDataSource ds(String name, Properties overrides) throws SQLException {
        Properties jdbc = new Properties();
        jdbc.setProperty("whale.audit.dbtype", "mysql");
        jdbc.setProperty("whale.audit.env", "test");
        jdbc.setProperty("whale.audit.shadow", "true");
        jdbc.setProperty("whale.audit.governance.mode", "baseline");
        jdbc.setProperty("whale.audit.dataSourceId", name);
        if (overrides != null) {
            jdbc.putAll(overrides);
        }
        DruidDataSource ds = TestDataSources.create(name, jdbc, 1);
        dataSources.add(ds);
        return ds;
    }

    private static void execSql(DruidDataSource ds, String sql) throws SQLException {
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute(sql);
        }
    }

    private static long evaluate(DruidDataSource ds, String id) throws SQLException {
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS t_" + id + " (id INT PRIMARY KEY, name VARCHAR(32))");
            st.execute("SELECT 1 FROM t_" + id);
            // 无 WHERE 的 DELETE 触发 WH001
            st.execute("DELETE FROM t_" + id);
        }
        return 0L;
    }

    // ---------- 1. 只读根文件系统：写失败降级内存态 ----------

    @Test
    void readOnlyStateDirDegradesToMemoryAndBusinessStillWorks() throws Exception {
        Path roDir = Files.createDirectories(tmpDir.resolve("ro-state"));
        // 先让可写、放着目录本身总是失败的路径（指向一个目录而非文件）
        Files.setPosixFilePermissions(roDir, PosixFilePermissions.fromString("r-xr-xr-x"));
        System.setProperty(SYS_PROP_STATE, roDir + "/governance-{ds}.state");

        DruidDataSource ds = ds("ro-ds", null);
        // 业务可用：建表 + 查询 + 违规 UPDATE 正常返回（shadow=true 不阻断）
        execSql(ds, "CREATE TABLE t_ro (id INT PRIMARY KEY, name VARCHAR(32))");
        execSql(ds, "INSERT INTO t_ro VALUES (1, 'a')");
        try (Connection c = ds.getConnection(); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT count(*) FROM t_ro")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isEqualTo(1);
        }
        // 治理写盘失败不抛异常，审计照常
        WhaleAuditFilter filter = filterOf(ds);
        assertThat(filter).isNotNull();
        filter.getGovernanceController().setRuleGovernance("WH001", "enforced");
        // 状态文件没有被创建（目录只读 → 写失败，但缓存里 override 仍生效）
        assertThat(Files.exists(roDir.resolve("governance-ro-ds.state"))).isFalse();
        assertThat(filter.getGovernanceController().getRuleGovernance("WH001")).isEqualTo("enforced");
        // 恢复权限以便清理
        Files.setPosixFilePermissions(roDir, PosixFilePermissions.fromString("rwxr-xr-x"));
    }

    // ---------- 2. 多副本共享状态文件：同一路径互相覆盖 ----------

    @Test
    void sharedStateFileWithoutDsPlaceholderIsSharedAcrossReplicas() throws Exception {
        Path shared = tmpDir.resolve("governance.state");
        System.setProperty(SYS_PROP_STATE, shared.toString());

        DruidDataSource a = ds("replica-a", null);
        DruidDataSource b = ds("replica-b", null);
        WhaleAuditFilter fa = filterOf(a);
        WhaleAuditFilter fb = filterOf(b);
        fa.getGovernanceController().setRuleGovernance("WH001", "enforced");
        fb.getGovernanceController().setRuleGovernance("WH002", "enforced");
        // 同一路径：后写方覆盖前写方——证明「无 {ds} 时多副本/GV 会互相覆写」
        String content = new String(Files.readAllBytes(shared), "UTF-8");
        assertThat(content).doesNotContain("override.WH001")
                .contains("override.WH002");
        // 控制要求（文档化）：每 Pod 独立路径 → 不同 {ds} 时互不影响
        System.setProperty(SYS_PROP_STATE, tmpDir.toString() + "/governance-{ds}.state");
        DruidDataSource c = ds("replica-c", null);
        DruidDataSource d = ds("replica-d", null);
        filterOf(c).getGovernanceController().setRuleGovernance("WH001", "enforced");
        filterOf(d).getGovernanceController().setRuleGovernance("WH002", "enforced");
        assertThat(Files.exists(tmpDir.resolve("governance-replica-c.state"))).isTrue();
        assertThat(Files.exists(tmpDir.resolve("governance-replica-d.state"))).isTrue();
    }

    // ---------- 3. dsId 冲突后的业务可用性 ----------

    @Test
    void duplicateDsIdStillServesBusinessSql() throws Exception {
        ListAppender<ILoggingEvent> appender = new ListAppender<ILoggingEvent>();
        appender.start();
        Logger logger = (Logger) LoggerFactory.getLogger(METRICS_LOGGER);
        Level previous = logger.getLevel();
        logger.setLevel(Level.WARN);
        logger.addAppender(appender);
        try {
            DruidDataSource first = ds("dup-x", null);
            DruidDataSource second = ds("dup-x", null);
            // 两个都会正常完成 init；第二个的 JMX 注册冲突并 WARN，但业务 SQL 仍可用
            execSql(first, "CREATE TABLE t_dup (id INT PRIMARY KEY, name VARCHAR(32))");
            execSql(first, "INSERT INTO t_dup VALUES (1, 'x')");
            // 两个数据源都能正常查询（业务可用性断言，不只是告警断言）
            try (Connection c1 = first.getConnection(); Connection c2 = second.getConnection()) {
                try (Statement s1 = c1.createStatement(); Statement s2 = c2.createStatement()) {
                    try (ResultSet r1 = s1.executeQuery("SELECT count(*) FROM t_dup")) {
                        assertThat(r1.next()).isTrue();
                    }
                    try (ResultSet r2 = s2.executeQuery("SELECT 1")) {
                        assertThat(r2.next()).isTrue();
                    }
                }
            }
            // 再看冲突告警确实出现过
            boolean warned = false;
            for (ILoggingEvent e : appender.list) {
                if (e.getFormattedMessage().contains("ObjectName 冲突")
                        || e.getFormattedMessage().contains("冲突")) {
                    warned = true;
                }
            }
            assertThat(warned).as("dsId 冲突告警").isTrue();
        } finally {
            logger.setLevel(previous);
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    // ---------- 4. 重复 init/destroy：残值不累积（热重载/重部署近似） ----------

    @Test
    void repeatedInitDestroyLeavesNoResidual() throws Exception {
        for (int i = 0; i < 5; i++) {
            DruidDataSource ds = ds("cycle-" + i, null);
            execSql(ds, "CREATE TABLE t_cycle (id INT PRIMARY KEY)");
            filterOf(ds).destroy();
            ds.close();
        }
        // 等待回收（连接池线程异步退出）
        long deadline = System.currentTimeMillis() + 10000L;
        long threads = whaleThreads();
        long beans = whaleBeans();
        while ((threads != 0L || beans != 0L) && System.currentTimeMillis() < deadline) {
            Thread.sleep(50L);
            threads = whaleThreads();
            beans = whaleBeans();
        }
        assertThat(threads).as("残值线程").isEqualTo(0L);
        assertThat(beans).as("残值 MBean").isEqualTo(0L);
    }

    // ---------- 5. N 数据源容量（结构维度：每 ds 1 线程 + 3 MBean，不随 N 二次放大） ----------

    @Test
    void multiDataSourceCapacityIsLinearInN() throws Exception {
        int n = 3;
        for (int i = 0; i < n; i++) {
            DruidDataSource ds = ds("cap-" + i, null);
            execSql(ds, "CREATE TABLE IF NOT EXISTS t_cap (id INT PRIMARY KEY, name VARCHAR(32))");
            execSql(ds, "SELECT 1");
        }
        // 每个数据源各有一个调度线程；MBean：Metrics + Governance（+ 视配置的 PlanMetrics/Attribution）
        long threads = whaleThreads();
        long beans = whaleBeans();
        assertThat(threads).as("N=%d 的 whale 线程数（每 ds 1 个调度线程）", n).isEqualTo(n);
        assertThat(beans).as("N=%d 的 whale MBean 总数（每条 ds 至少 Metrics+Governance）", n)
                .isGreaterThanOrEqualTo(2L * n);
    }

    private static WhaleAuditFilter filterOf(DruidDataSource ds) {
        for (com.alibaba.druid.filter.Filter f : ds.getProxyFilters()) {
            if (f instanceof WhaleAuditFilter) {
                return (WhaleAuditFilter) f;
            }
        }
        return null;
    }

    private static long whaleThreads() {
        long count = 0L;
        for (Thread t : Thread.getAllStackTraces().keySet()) {
            if (t.getName() != null && t.getName().startsWith("whale-audit")) {
                count++;
            }
        }
        return count;
    }

    private static long whaleBeans() throws Exception {
        MBeanServer mbs = ManagementFactory.getPlatformMBeanServer();
        Set<ObjectName> names = mbs.queryNames(new ObjectName("whale.audit:*"), null);
        return names.size();
    }

}
