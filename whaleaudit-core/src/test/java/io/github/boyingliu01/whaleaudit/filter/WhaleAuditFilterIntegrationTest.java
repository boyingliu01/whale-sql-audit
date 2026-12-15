package io.github.boyingliu01.whaleaudit.filter;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.alibaba.druid.pool.DruidDataSource;
import io.github.boyingliu01.whaleaudit.api.ViolationLevel;
import io.github.boyingliu01.whaleaudit.config.RuleConfigLoader;
import io.github.boyingliu01.whaleaudit.governance.GovernanceRollup;
import io.github.boyingliu01.whaleaudit.governance.RuleGovernanceStatus;
import io.github.boyingliu01.whaleaudit.metrics.AuditMetrics;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import javax.sql.DataSource;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.fail;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;

/**
 * C1 集成测试：DruidDataSource + H2(mysql 模式) 真实 filter 链。
 * 配置来源：classpath 默认 ← 外部文件（系统属性）← JDBC 参数（connectProperties）。
 */
class WhaleAuditFilterIntegrationTest {

    private static final String URL_TMPL =
            "jdbc:h2:mem:wa_%s;MODE=MySQL;DB_CLOSE_DELAY=-1";

    @TempDir
    Path tmpDir;

    private final List<DruidDataSource> dataSources = new ArrayList<DruidDataSource>();
    private final List<ListAppender<ILoggingEvent>> appenders = new ArrayList<ListAppender<ILoggingEvent>>();

    @AfterEach
    void tearDown() {
        for (DruidDataSource ds : dataSources) {
            try {
                ds.close();
            } catch (Exception ignored) {
                // 清理阶段的数据源关闭失败可忽略，不影响测试结论
            }
        }
        dataSources.clear();
        System.clearProperty(RuleConfigLoader.SYS_PROP_CONFIG_PATH);
        for (ListAppender<ILoggingEvent> appender : appenders) {
            ((Logger) LoggerFactory.getLogger("whale.audit.violation")).detachAppender(appender);
            ((Logger) LoggerFactory.getLogger("whale.audit.parse")).detachAppender(appender);
        }
        appenders.clear();
    }

    // ---------- harness ----------

    private Harness harness(String name, Properties jdbcOverrides, String... configLines) throws SQLException, IOException {
        File configFile = tmpDir.resolve("whale-audit-ext-" + name + ".properties").toFile();
        writeConfig(configFile, configLines);
        System.setProperty(RuleConfigLoader.SYS_PROP_CONFIG_PATH, configFile.getAbsolutePath());

        Properties jdbc = new Properties();
        jdbc.setProperty("whale.audit.dbtype", "mysql");
        jdbc.setProperty("whale.audit.env", "test");
        jdbc.setProperty("whale.audit.shadow", "false");
        jdbc.setProperty("whale.audit.dataSourceId", name);
        if (jdbcOverrides != null) {
            jdbc.putAll(jdbcOverrides);
        }

        DruidDataSource ds = TestDataSources.create(name, jdbc, 1);
        dataSources.add(ds);

        WhaleAuditFilter filter = null;
        for (com.alibaba.druid.filter.Filter f : ds.getProxyFilters()) {
            if (f instanceof WhaleAuditFilter) {
                filter = (WhaleAuditFilter) f;
                break;
            }
        }
        if (filter == null) {
            fail("whaleAudit filter 未被 druid 短名加载");
        }
        return new Harness(ds, configFile, filter);
    }

    private static void writeConfig(File file, String... lines) throws IOException {
        List<String> all = new ArrayList<String>(Arrays.asList(lines));
        all.add(""); // 末尾换行
        Files.write(file.toPath(), all, StandardCharsets.UTF_8);
    }

    /** 写例外台账 YAML（每 id 一条，指纹按序号互异避免四元组去重）；供 REQ-002 缓存隔离用例。 */
    private static void writeLedger(File file, String... ids) throws IOException {
        StringBuilder sb = new StringBuilder();
        int i = 0;
        for (String id : ids) {
            sb.append("- id: \"").append(id).append("\"\n")
                    .append("  appName: \"nightly-job\"\n")
                    .append("  dbType: \"mysql\"\n")
                    .append("  rule: \"WH001\"\n")
                    .append("  fingerprint: \"SELECT * FROM t").append(i++).append(" WHERE id = ?\"\n")
                    .append("  reason: \"夜间 job 合法全表扫描\"\n")
                    .append("  owner: \"dba\"\n")
                    .append("  reviewBy: \"2099-12-31\"\n");
        }
        Files.write(file.toPath(), sb.toString().getBytes(StandardCharsets.UTF_8));
    }

    private void initTable(Harness h) throws SQLException {
        Connection conn = h.ds.getConnection();
        try {
            Statement st = conn.createStatement();
            try {
                st.execute("CREATE TABLE t (id INT PRIMARY KEY, name VARCHAR(32))");
            } finally {
                st.close();
            }
        } finally {
            conn.close();
        }
    }

    private ListAppender<ILoggingEvent> attachViolationLogger() {
        Logger logger = (Logger) LoggerFactory.getLogger("whale.audit.violation");
        ListAppender<ILoggingEvent> appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        appenders.add(appender);
        return appender;
    }

    // ---------- 场景 1：filters 短名注册生效 ----------

    @Test
    void shortNameRegistersFilterViaDruidFilterProperties() throws Exception {
        Harness h = harness("s1", null, "whale.audit.rule.WH001.level=error");
        assertThat(h.filter).isNotNull();
        assertThat(h.metrics).isNotNull();
        // init 时即完成首次配置加载
        assertThat(h.metrics.getTotalEvaluations()).isEqualTo(0);
    }

    // ---------- 场景 1b：Druid 版本下限告警的装配行为 ----------

    @Test
    void druidVersionWarningIsEmittedOnceOnReload() throws Exception {
        Harness h = harness("ver-warn", null, "whale.audit.rule.WH001.level=error");
        WatchLog log = watch(WhaleAuditFilter.class);
        try {
            setDruidVersion(h.filter, "1.2.25");
            h.filter.reload();
            h.filter.reload();
            assertThat(versionWarns(log.appender)).isEqualTo(1);
        } finally {
            log.detach();
        }
    }

    @Test
    void druidVersionWarningIsSilentWhenAuditDisabled() throws Exception {
        Harness h = harness("ver-off", null,
                "whale.audit.enabled=false", "whale.audit.rule.WH001.level=error");
        WatchLog log = watch(WhaleAuditFilter.class);
        try {
            setDruidVersion(h.filter, "1.2.25");
            h.filter.reload();
            assertThat(versionWarns(log.appender)).isZero();
        } finally {
            log.detach();
        }
    }

    /** 启动时审计关闭、运行期通过热加载打开：下限告警必须补打且只打一次。 */
    @Test
    void druidVersionWarningAppearsWhenReloadEnablesAudit() throws Exception {
        Harness h = harness("ver-enable", null,
                "whale.audit.enabled=false", "whale.audit.rule.WH001.level=error");
        WatchLog log = watch(WhaleAuditFilter.class);
        try {
            setDruidVersion(h.filter, "1.2.25");
            h.filter.reload();
            assertThat(versionWarns(log.appender)).as("关闭态不告警").isZero();

            writeConfig(h.configFile, "whale.audit.enabled=true", "whale.audit.rule.WH001.level=error");
            h.filter.reload();
            assertThat(versionWarns(log.appender)).as("热加载打开审计后补打").isEqualTo(1);

            h.filter.reload();
            assertThat(versionWarns(log.appender)).as("后续热加载不重复").isEqualTo(1);
        } finally {
            log.detach();
        }
    }

    /** 字段默认值来源必须锁死为运行时 Druid 版本，来源被换掉时立刻失败。 */
    @Test
    void druidVersionDefaultsToRuntimeDruidVersion() throws Exception {
        // 原用例反射读 WhaleAuditFilter.druidVersion 的默认值。拆 engine 后该字段在 engine 上，
        // 而 engine 的默认值来源若被换掉（比如改成硬编码常量），L2 的 ≤5% 承诺就会在
        // 低版本 Druid 上无提示失效 —— 这条锁定必须继续存在，只是换到 engine 上断言。
        AuditEngine fresh = new AuditEngine(null, null, "ver-default");
        assertThat(fresh.druidVersionForTest())
                .isEqualTo(com.alibaba.druid.VERSION.getVersionNumber());
    }

    /** init 阶段（真正启动装配）也必须只告警一次，而不是只有热重载路径覆盖。 */
    @Test
    void druidVersionWarningIsEmittedOnceAtInit() throws Exception {
        File configFile = tmpDir.resolve("whale-audit-ext-ver-init.properties").toFile();
        writeConfig(configFile, "whale.audit.rule.WH001.level=error");
        System.setProperty(RuleConfigLoader.SYS_PROP_CONFIG_PATH, configFile.getAbsolutePath());

        Properties jdbc = new Properties();
        jdbc.setProperty("whale.audit.dbtype", "mysql");
        jdbc.setProperty("whale.audit.env", "test");
        jdbc.setProperty("whale.audit.dataSourceId", "ver-init");

        WhaleAuditFilter filter = new WhaleAuditFilter();
        setDruidVersion(filter, "1.2.25");

        DruidDataSource ds = new DruidDataSource();
        dataSources.add(ds);
        ds.setUrl(String.format(URL_TMPL, "ver_init"));
        ds.setDriverClassName("org.h2.Driver");
        ds.setUsername("sa");
        ds.setPassword("");
        ds.setConnectProperties(jdbc);
        ds.setInitialSize(1);
        ds.getProxyFilters().add(filter);

        WatchLog log = watch(WhaleAuditFilter.class);
        try {
            ds.init();
            assertThat(versionWarns(log.appender)).isEqualTo(1);
            filter.reload();
            assertThat(versionWarns(log.appender)).as("热重载不重复告警").isEqualTo(1);
        } finally {
            log.detach();
        }
    }

    /**
     * 注入运行时 Druid 版本 —— 经由 engine 的**包内测试接缝**，不再反射改私有字段。
     *
     * <p>为什么改法：拆 engine 后 {@code druidVersion} 属于 engine，反射改
     * {@code WhaleAuditFilter} 的字段已无意义。与其让测试反射去戳内部结构
     * （一改实现就红，且红在「反射找不到字段」而不是「行为不对」），
     * 不如给一个语义明确的接缝：它表达的正是「模拟运行时 Druid 版本」。</p>
     */
    private static void setDruidVersion(WhaleAuditFilter filter, String version) {
        filter.setDruidVersionForTest(version);
    }

    /** 取 filter 内部的 engine（测试接缝）。 */
    private static AuditEngine engineOf(WhaleAuditFilter filter) throws Exception {
        java.lang.reflect.Field field = WhaleAuditFilter.class.getDeclaredField("engine");
        field.setAccessible(true);
        AuditEngine engine = (AuditEngine) field.get(filter);
        assertThat(engine).as("filter 必须已完成 init").isNotNull();
        return engine;
    }

    private static long versionWarns(ListAppender<ILoggingEvent> appender) {
        long count = 0;
        for (ILoggingEvent event : appender.list) {
            if (event.getLevel() == Level.WARN
                    && event.getFormattedMessage().contains("Druid >= 1.2.28")) {
                count++;
            }
        }
        return count;
    }

    // ---------- 场景 2：warn 日志输出（结构化字段） ----------

    @Test
    void warnViolationLoggedWithStructuredFields() throws Exception {
        Harness h = harness("s2", null, ""); // 默认级别：WH002=warn
        initTable(h);
        ListAppender<ILoggingEvent> appender = attachViolationLogger();

        Connection conn = h.ds.getConnection();
        try {
            try (Statement st = conn.createStatement();
                 ResultSet ignored = st.executeQuery("SELECT * FROM t")) {
                // 执行查询即触发 WH002 violation WARN 日志
            }
        } finally {
            conn.close();
        }

        assertThat(appender.list).isNotEmpty();
        ILoggingEvent event = appender.list.get(0);
        assertThat(event.getLevel()).isEqualTo(Level.WARN);
        String msg = event.getFormattedMessage();
        assertThat(msg).contains("WH002");
        assertThat(msg).contains("WARN");
        assertThat(msg).contains("mysql");
        assertThat(msg).contains("t");
        // 指纹字段已由 filter 层补齐（规则层未填时），参数化输出含原语句要素
        assertThat(msg).doesNotContain("fingerprint=\"null\"");
        assertThat(msg).contains("SELECT");
    }

    // ---------- 场景 3：error 阻断（vendorCode=93001 / SQLState=WA001） ----------

    @Test
    void errorLevelBlocksAndThrowsVendorCodeAndSqlState() throws Exception {
        Harness h = harness("s3", null, "whale.audit.rule.WH001.level=error");
        initTable(h);

        Connection conn = h.ds.getConnection();
        try {
            try (Statement st = conn.createStatement()) {
                assertThatThrownBy(() -> st.executeUpdate("DELETE FROM t"))
                        .isInstanceOf(SQLException.class)
                        .satisfies(e -> {
                            SQLException se = (SQLException) e;
                            assertThat(se.getErrorCode()).isEqualTo(93001);
                            assertThat(se.getSQLState()).isEqualTo("WA001");
                            assertThat(se.getMessage()).contains("WH001");
                        });
            }
        } finally {
            conn.close();
        }
        assertThat(h.metrics.getBlockedCount()).isEqualTo(1);
    }

    // ---------- 场景 4：shadow=true 同 SQL 不抛异常只计数 ----------

    @Test
    void shadowModeCountsInsteadOfBlocking() throws Exception {
        Properties overrides = new Properties();
        overrides.setProperty("whale.audit.shadow", "true");
        Harness h = harness("s4", overrides, "whale.audit.rule.WH001.level=error");
        initTable(h);

        Connection conn = h.ds.getConnection();
        try {
            try (Statement st = conn.createStatement()) {
                int rows = st.executeUpdate("DELETE FROM t"); // 不抛异常
                assertThat(rows).isEqualTo(0);
            }
        } finally {
            conn.close();
        }
        assertThat(h.metrics.getShadowCount()).isEqualTo(1);
        assertThat(h.metrics.getBlockedCount()).isEqualTo(0);
        assertThat(h.metrics.getViolationCounts()).containsEntry("WH001|ERROR", 1L);
    }

    // ---------- 场景 5：kill switch enabled=false 热放行 ----------

    @Test
    void killSwitchHotDisablesAuditing() throws Exception {
        Harness h = harness("s5", null,
                "whale.audit.enabled=true",
                "whale.audit.rule.WH001.level=error");
        initTable(h);

        Connection conn = h.ds.getConnection();
        try {
            try (Statement st = conn.createStatement()) {
                assertThatThrownBy(() -> st.executeUpdate("DELETE FROM t"))
                        .isInstanceOf(SQLException.class)
                        .hasMessageContaining("WH001");

                // 热关闭：改外部文件 + reload，同 SQL 立即放行
                writeConfig(h.configFile,
                        "whale.audit.enabled=false",
                        "whale.audit.rule.WH001.level=error");
                h.filter.reload();

                long evals = h.metrics.getTotalEvaluations();
                st.executeUpdate("DELETE FROM t"); // 放行
                // kill switch 生效后不再评估（直接放行）
                assertThat(h.metrics.getTotalEvaluations()).isEqualTo(evals);
            }
        } finally {
            conn.close();
        }
    }

    // ---------- 场景 6：旁路路径均被审计 ----------

    @Test
    void bypassPathsAreAudited() throws Exception {
        Harness h = harness("s6", null, "");
        initTable(h);

        Connection conn = h.ds.getConnection();
        try {
            long before = h.metrics.getTotalEvaluations();

            // ① Statement.execute 直传 SQL
            try (Statement st = conn.createStatement()) {
                st.execute("SELECT 1");
            }

            // ② executeBatch：StatementProxy batch SQL 列表逐条
            try (Statement batch = conn.createStatement()) {
                batch.addBatch("INSERT INTO t VALUES (1, 'a')");
                batch.addBatch("INSERT INTO t VALUES (2, 'b')");
                batch.executeBatch();
            }

            // ③ prepareCall（CallableStatement 路径）
            try (CallableStatement ignored = conn.prepareCall("CALL 1")) {
                // 触发 prepareCall 审计路径即可
            }

            long after = h.metrics.getTotalEvaluations();
            // 1(execute) + 2(batch 两条) + 1(prepareCall)
            assertThat(after - before).isEqualTo(4);
        } finally {
            conn.close();
        }
    }

    // ---------- 场景 7：fail-open 解析失败业务不报错 ----------

    @Test
    void parseFailureFailsOpenAndUsesNegativeCache() throws Exception {
        Harness h = harness("s7", null, "");
        initTable(h);

        Connection conn = h.ds.getConnection();
        try {
            long parseFails = h.metrics.getParseFailCount();

            try (Statement st = conn.createStatement()) {
                // Oracle PL/SQL 块喂 mysql 方言 → druid 解析失败 → fail-open 放行
                try {
                    st.execute("BEGIN plsql_proc(1); END;");
                } catch (SQLException e) {
                    // 允许 H2 语法错误，但绝不可能是审计阻断
                    assertThat(e.getErrorCode()).isNotEqualTo(93001);
                    assertThat(e.getSQLState()).isNotEqualTo("WA001");
                }
                assertThat(h.metrics.getParseFailCount()).isEqualTo(parseFails + 1);

                // 第二次同 SQL：负缓存命中（不再解析），parse-fail 仍计数
                long negHits = h.metrics.getNegativeCacheHits();
                try {
                    st.execute("BEGIN plsql_proc(1); END;");
                } catch (SQLException ignored) {
                    // 预期失败场景：负缓存命中后语法错误仍会抛出，异常即验证目标（计数断言在下方）
                }
                assertThat(h.metrics.getNegativeCacheHits()).isEqualTo(negHits + 1);
                assertThat(h.metrics.getParseFailCount()).isEqualTo(parseFails + 2);

                // 业务 SQL 照常执行
                try (ResultSet rs = st.executeQuery("SELECT 1")) { // NOPMD CheckResultSet 块内已调用 next() 并断言
                    assertThat(rs.next()).isTrue(); // NOPMD CheckResultSet next() 返回值被断言消费
                }
            }
        } finally {
            conn.close();
        }
    }

    // ---------- 场景 7b：RETURNING 剥离恢复（issue #12） ----------

    @Test
    void returningRecoveryEvaluatesInsteadOfFailingOpen() throws Exception {
        // PG 方言配置：Druid 1.2.25 不支持 DELETE...RETURNING，直接解析失败
        Properties overrides = new Properties();
        overrides.setProperty("whale.audit.dbtype", "postgresql");
        overrides.setProperty("whale.audit.rule.WH001.level", "error");
        Harness h = harness("s7b", overrides, "");
        initTable(h);

        Connection conn = h.ds.getConnection();
        try (Statement st = conn.createStatement()) {
            long parseFails = h.metrics.getParseFailCount();
            long recovered = h.metrics.getParseRecoveredCount();

            // ① 无 WHERE 的 DELETE...RETURNING：修复前 fail-open 放行（WH001 漏报），
            //    修复后剥顶层 RETURNING 恢复解析 → WH001(error) 真实阻断（93001/WA001）
            assertThatThrownBy(() -> st.executeUpdate("DELETE FROM t RETURNING id"))
                    .isInstanceOf(SQLException.class)
                    .satisfies(e -> {
                        SQLException se = (SQLException) e;
                        assertThat(se.getErrorCode()).isEqualTo(93001);
                        assertThat(se.getSQLState()).isEqualTo("WA001");
                    });
            assertThat(h.metrics.getParseRecoveredCount()).isEqualTo(recovered + 1);
            assertThat(h.metrics.getParseFailCount()).isEqualTo(parseFails);

            // ② 带 WHERE 的 DELETE...RETURNING（Prisma delete 真实形态）：恢复后 WH001 不判；
            //    H2 可能不接受该语法而抛错，但绝不可能是审计阻断
            try {
                st.executeUpdate("DELETE FROM t WHERE id = 1 RETURNING id");
            } catch (SQLException e) {
                assertThat(e.getErrorCode()).isNotEqualTo(93001);
                assertThat(e.getSQLState()).isNotEqualTo("WA001");
            }
            assertThat(h.metrics.getParseRecoveredCount()).isEqualTo(recovered + 2);
            assertThat(h.metrics.getParseFailCount()).isEqualTo(parseFails);
        } finally {
            conn.close();
        }
    }

    // ---------- 场景 7c：嵌套块注释不误剥（issue #12 加固） ----------

    @Test
    void nestedBlockCommentReturningNotStripped() throws Exception {
        Properties overrides = new Properties();
        overrides.setProperty("whale.audit.dbtype", "postgresql");
        overrides.setProperty("whale.audit.rule.WH001.level", "error");
        Harness h = harness("s7c", overrides, "");
        initTable(h);

        Connection conn = h.ds.getConnection();
        try (Statement st = conn.createStatement()) {
            long parseFails = h.metrics.getParseFailCount();
            long recovered = h.metrics.getParseRecoveredCount();

            // 嵌套块注释内含 RETURNING、主语句带 WHERE：修复前误剥成无 WHERE → WH001 假阳性阻断；
            // 修复后嵌套注释深度正确，RETURNING 留在注释内，按带 WHERE 评估 → 不阻断
            try {
                st.executeUpdate("DELETE FROM t /* outer /* inner */ RETURNING x */ WHERE id = 1");
            } catch (SQLException e) {
                assertThat(e.getErrorCode()).isNotEqualTo(93001);
                assertThat(e.getSQLState()).isNotEqualTo("WA001");
            }
            // 未进入恢复（无顶层 RETURNING 可剥）→ parseRecovered 不增；
            // Druid 1.2.28 起该形态可直接解析，parseFail 也不再增加
            assertThat(h.metrics.getParseRecoveredCount()).isEqualTo(recovered);
            assertThat(h.metrics.getParseFailCount()).isEqualTo(parseFails);
        } finally {
            conn.close();
        }
    }

    // ---------- 场景 8：热加载后缓存整体失效、新级别生效 ----------

    @Test
    void hotReloadInvalidatesCacheAndAppliesNewLevel() throws Exception {
        Harness h = harness("s8", null, "whale.audit.rule.WH001.level=error");
        initTable(h);

        Connection conn = h.ds.getConnection();
        try {
            try (Statement st = conn.createStatement()) {
                assertThatThrownBy(() -> st.executeUpdate("DELETE FROM t"))
                        .isInstanceOf(SQLException.class);

                // 外部文件改级别 → reload → 立即生效（缓存键含 configVersion，整体失效）
                writeConfig(h.configFile, "whale.audit.rule.WH001.level=warn");
                h.filter.reload();

                long hitsBefore = h.metrics.getCacheHits();
                st.executeUpdate("DELETE FROM t"); // 不再阻断
                assertThat(h.metrics.getCacheHits()).isEqualTo(hitsBefore);

                // 再改回 error → 再阻断（证明是配置驱动，非缓存残留）
                writeConfig(h.configFile, "whale.audit.rule.WH001.level=error");
                h.filter.reload();
                assertThatThrownBy(() -> st.executeUpdate("DELETE FROM t"))
                        .isInstanceOf(SQLException.class);
            }
        } finally {
            conn.close();
        }
    }

    // ---------- F1：parseFailAction=BLOCK 受 prod shadow 不变量约束 ----------

    @Test
    void prodParseFailBlockDegradesToShadowInsteadOfBlocking() throws Exception {
        // prod 强制 shadow=true → isBlockingEffective()=false → BLOCK 降级：不抛异常，shadow 计数
        Properties overrides = new Properties();
        overrides.setProperty("whale.audit.env", "prod");
        overrides.setProperty("whale.audit.shadow", "true"); // 显式 true，避免与 harness 默认 false 触发 G1 fail-fast
        overrides.setProperty(RuleConfigLoader.KEY_PARSE_FAIL_ACTION, "BLOCK");
        Harness h = harness("f1a", overrides, "");
        initTable(h);

        Connection conn = h.ds.getConnection();
        try {
            try (Statement st = conn.createStatement()) {
                long parseFails = h.metrics.getParseFailCount();
                long shadows = h.metrics.getShadowCount();

                try {
                    st.execute("BEGIN plsql_proc(1); END;"); // mysql 方言解析失败
                } catch (SQLException e) {
                    // 允许 H2 语法错误，但绝不可能是审计阻断（G1：prod 只观测不阻断）
                    assertThat(e.getErrorCode()).isNotEqualTo(93001);
                    assertThat(e.getSQLState()).isNotEqualTo("WA001");
                }
                assertThat(h.metrics.getParseFailCount()).isEqualTo(parseFails + 1);
                assertThat(h.metrics.getShadowCount()).isEqualTo(shadows + 1);
            }
        } finally {
            conn.close();
        }
    }

    @Test
    void parseFailBlockThrowsWhenBlockingEffective() throws Exception {
        // test 环境 + shadow=false → 阻断真实生效 → 解析失败按 93001/WA001 抛出
        Properties overrides = new Properties();
        overrides.setProperty(RuleConfigLoader.KEY_PARSE_FAIL_ACTION, "BLOCK");
        Harness h = harness("f1b", overrides, "");
        initTable(h);

        Connection conn = h.ds.getConnection();
        try {
            try (Statement st = conn.createStatement()) {
                assertThatThrownBy(() -> st.execute("BEGIN plsql_proc(1); END;"))
                        .isInstanceOf(SQLException.class)
                        .satisfies(e -> {
                            SQLException se = (SQLException) e;
                            assertThat(se.getErrorCode()).isEqualTo(93001);
                            assertThat(se.getSQLState()).isEqualTo("WA001");
                        });
            }
        } finally {
            conn.close();
        }
    }

    // ---------- F3：无变化 reload 不清缓存 ----------

    @Test
    void noChangeReloadDoesNotClearCaches() throws Exception {
        Harness h = harness("f3", null, "");
        initTable(h);

        Connection conn = h.ds.getConnection();
        try {
            try (Statement st = conn.createStatement()) {
                try (ResultSet ignored = st.executeQuery("SELECT id FROM t WHERE id = 1")) {
                    // miss + 写入模板缓存
                }
                int sizeBefore = h.filter.templateCache().size();
                assertThat(sizeBefore).isGreaterThan(0);

                h.filter.reload(); // 配置无变化

                // 缓存不被清空，同 SQL 仍命中
                assertThat(h.filter.templateCache().size()).isEqualTo(sizeBefore);
                long hitsBefore = h.metrics.getCacheHits();
                try (ResultSet ignored = st.executeQuery("SELECT id FROM t WHERE id = 1")) {
                    // 命中模板缓存
                }
                assertThat(h.metrics.getCacheHits()).isEqualTo(hitsBefore + 1);
            }
        } finally {
            conn.close();
        }
    }

    // ---------- REQ-003：appName 纳入 configSignature，变更触发缓存清理 ----------

    @Test
    void appNameChangeReloadClearsCache() throws Exception {
        Harness h = harness("appname", null, "");
        initTable(h);
        Connection conn = h.ds.getConnection();
        try {
            try (Statement st = conn.createStatement()) {
                try (ResultSet ignored = st.executeQuery("SELECT id FROM t WHERE id = 1")) {
                    // 写入模板缓存
                }
                assertThat(h.filter.templateCache().size()).isGreaterThan(0);
                // 外部文件新增 appName → configSignature 变化 → 缓存整体失效（AC-003-04）
                writeConfig(h.configFile, "whale.audit.appName=nightly-job");
                h.filter.reload();
                assertThat(h.filter.templateCache().size()).isZero();
            }
        } finally {
            conn.close();
        }
    }

    // ---------- REQ-002：台账变更不清模板缓存（configSignature 排除 ExemptionSet） ----------

    @Test
    void ledgerChangeReloadDoesNotClearCache() throws Exception {
        File ledger = tmpDir.resolve("wa-ledger.yaml").toFile();
        writeLedger(ledger, "EX-1");
        Properties overrides = new Properties();
        // 正斜杠避开 .properties 反斜杠转义； Paths.get 在 Windows 同样接受
        overrides.setProperty(RuleConfigLoader.KEY_EXEMPTIONS_PATH, ledger.getAbsolutePath().replace('\\', '/'));
        Harness h = harness("ledger", overrides, "");
        initTable(h);
        Connection conn = h.ds.getConnection();
        try {
            try (Statement st = conn.createStatement()) {
                try (ResultSet ignored = st.executeQuery("SELECT id FROM t WHERE id = 1")) {
                    // 写入模板缓存
                }
                int sizeBefore = h.filter.templateCache().size();
                assertThat(sizeBefore).isGreaterThan(0);
                // 仅改台账 YAML 内容（新增条目），properties 不变 → configSignature 不变 → 缓存不清（AC-002-03）
                writeLedger(ledger, "EX-1", "EX-2");
                h.filter.reload();
                assertThat(h.filter.templateCache().size())
                        .as("台账增删不清模板缓存（configSignature 排除 ExemptionSet）").isEqualTo(sizeBefore);
            }
        } finally {
            conn.close();
        }
    }

    // ---------- F5：summaryLogEnabled 开关 ----------

    @Test
    void summaryLogDisabledDoesNotScheduleSummaryTask() throws Exception {
        Properties overrides = new Properties();
        overrides.setProperty(RuleConfigLoader.KEY_SUMMARY_LOG_ENABLED, "false");
        Harness h = harness("f5a", overrides, "");
        assertThat(h.filter.summaryLogScheduled()).isFalse();
    }

    @Test
    void summaryLogEnabledByDefaultSchedulesSummaryTask() throws Exception {
        Harness h = harness("f5b", null, "");
        assertThat(h.filter.summaryLogScheduled()).isTrue();
    }

    // ---------- 场景 9：8 线程混合查询 p99 延迟基准（记录口径） ----------

    @Test
    @SuppressFBWarnings(value = "SIC_INNER_SHOULD_BE_STATIC_ANON", justification = "匿名类捕获外部实例状态，改静态会破坏封装")
    void p99LatencyBaselineWithEightThreads() throws Exception {
        Harness h = harness("s9", null, "");
        initTable(h);

        final int threads = 8;
        final int opsPerThread = 250;
        final CountDownLatch startLatch = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads); // NOPMD CloseResource 测试结束后 finally 中统一关闭
        List<Future<List<Long>>> futures = new ArrayList<Future<List<Long>>>();
        final AtomicInteger seq = new AtomicInteger();

        for (int i = 0; i < threads; i++) {
            futures.add(pool.submit(new LatencyProbe(h.ds, startLatch, seq, opsPerThread)));
        }

        startLatch.countDown();
        List<Long> all = new ArrayList<Long>(threads * opsPerThread);
        try {
            for (Future<List<Long>> f : futures) {
                all.addAll(f.get());
            }
        } finally {
            pool.shutdownNow();
        }

        long[] arr = new long[all.size()];
        for (int i = 0; i < all.size(); i++) {
            arr[i] = all.get(i);
        }
        Arrays.sort(arr);
        int p50Idx = (int) Math.ceil(arr.length * 0.50) - 1;
        int p99Idx = (int) Math.ceil(arr.length * 0.99) - 1;
        double p50Ms = arr[p50Idx] / 1_000_000.0;
        double p99Ms = arr[p99Idx] / 1_000_000.0;

        // 口径：whaleAudit+H2 双解析叠加（druid 解析一次 + H2 执行），8 线程混合命中/未命中。
        // 记录到测试报告，不做硬阈值断言（CI 机器噪声大），只 sanity check 量级。
        System.out.printf("[whaleAudit p99 baseline] threads=%d ops=%d p50=%.3fms p99=%.3fms totalEvals=%d%n",
                threads, arr.length, p50Ms, p99Ms, h.metrics.getTotalEvaluations());
        assertThat(p99Ms).isLessThan(1000.0);
        assertThat(arr.length).isEqualTo(threads * opsPerThread);
    }

    // ---------- 场景 10：LRU 淘汰同步到 CacheEvictions 指标 ----------

    @Test
    void cacheEvictionSyncedToMetrics() throws Exception {
        Properties overrides = new Properties();
        overrides.setProperty(RuleConfigLoader.KEY_CACHE_MAX_ENTRIES, "1");
        Harness h = harness("s10", overrides, "");
        initTable(h);

        assertThat(h.metrics.getCacheEvictions()).isEqualTo(0);

        Connection conn = h.ds.getConnection();
        try {
            try (Statement st = conn.createStatement()) {
                st.executeQuery("SELECT id FROM t WHERE id = 1").close(); // 写入模板 #1
                st.executeQuery("SELECT id FROM t WHERE id = 2").close(); // 写入模板 #2 → LRU 淘汰 #1
            }
        } finally {
            conn.close();
        }

        // 缓存层真实淘汰发生，且指标同步计数（修复前指标恒为 0）
        assertThat(h.filter.templateCache().getEvictions()).isGreaterThan(0);
        assertThat(h.metrics.getCacheEvictions()).isGreaterThan(0);
    }

    // ---------- 场景 11：治理 baseline 封顶——error 规则不阻断、计 WARN（REQ-G1/REQ-G8） ----------

    @Test
    void governanceBaselineCapsErrorToWarnAndNeverBlocks() throws Exception {
        Properties overrides = new Properties();
        overrides.setProperty("whale.audit.governance.mode", "baseline");
        Harness h = harness("s11", overrides, "whale.audit.rule.WH001.level=error");
        initTable(h);

        Connection conn = h.ds.getConnection();
        try {
            try (Statement st = conn.createStatement()) {
                int rows = st.executeUpdate("DELETE FROM t"); // baseline 先告警：不阻断
                assertThat(rows).isEqualTo(0);
            }
        } finally {
            conn.close();
        }

        // 处置/上报/指标统一使用有效级别：ERROR 被封顶计为 WARN
        assertThat(h.metrics.getBlockedCount()).isEqualTo(0);
        assertThat(h.metrics.getShadowCount()).isEqualTo(0);
        assertThat(h.metrics.getViolationCounts()).containsEntry("WH001|WARN", 1L);
        assertThat(h.metrics.getViolationCounts()).doesNotContainKey("WH001|ERROR");

        // rollup 视图：phase=BASELINE、effective=WARN、基线未拍 cleared=N/A
        GovernanceRollup rollup = h.filter.getGovernanceController().getRollup();
        RuleGovernanceStatus s = rollup.getStatus("WH001");
        assertThat(s.getGovernancePhase()).isEqualTo("BASELINE");
        assertThat(s.getConfiguredLevel()).isEqualTo(ViolationLevel.ERROR);
        assertThat(s.getEffectiveLevel()).isEqualTo(ViolationLevel.WARN);
        assertThat(s.getCurrentWarn()).isEqualTo(1L);
        assertThat(rollup.getTotalWarn()).isEqualTo(1L);
    }

    // ---------- 场景 12：运行期逐类型提升 enforced——真实阻断（REQ-G6 step4） ----------

    @Test
    void governancePromoteToEnforcedBlocksType() throws Exception {
        Properties overrides = new Properties();
        overrides.setProperty("whale.audit.governance.mode", "baseline");
        Harness h = harness("s12", overrides, "whale.audit.rule.WH001.level=error");
        initTable(h);

        // 提升前：不阻断
        Connection conn = h.ds.getConnection();
        try {
            try (Statement st = conn.createStatement()) {
                st.executeUpdate("DELETE FROM t");
            }
        } finally {
            conn.close();
        }
        assertThat(h.metrics.getBlockedCount()).isEqualTo(0);

        // 运行期热提升 WH001（无需重启）→ 解除封顶 → 真实阻断
        h.filter.getGovernanceController().setRuleGovernance("WH001", "enforced");

        Connection conn2 = h.ds.getConnection();
        try {
            try (Statement st = conn2.createStatement()) {
                assertThatThrownBy(() -> st.executeUpdate("DELETE FROM t"))
                        .isInstanceOf(SQLException.class)
                        .satisfies(e -> {
                            SQLException se = (SQLException) e;
                            assertThat(se.getErrorCode()).isEqualTo(93001);
                            assertThat(se.getSQLState()).isEqualTo("WA001");
                            assertThat(se.getMessage()).contains("WH001");
                        });
            }
        } finally {
            conn2.close();
        }
        assertThat(h.metrics.getBlockedCount()).isEqualTo(1);
        // 提升后处置级别回到 ERROR
        assertThat(h.metrics.getViolationCounts()).containsEntry("WH001|ERROR", 1L);
        // 回退通道：enforced → baseline 立即恢复告警态（S3）
        h.filter.getGovernanceController().setRuleGovernance("WH001", "baseline");
        assertThat(h.metrics.getBlockedCount()).isEqualTo(1);
    }

    // ---------- harness（命名内部类按规范置于类末尾） ----------

    private static final class Harness {
        final DruidDataSource ds;
        final File configFile;
        final WhaleAuditFilter filter;
        final AuditMetrics metrics;

        Harness(DruidDataSource ds, File configFile, WhaleAuditFilter filter) {
            this.ds = ds;
            this.configFile = configFile;
            this.filter = filter;
            this.metrics = filter.getMetrics();
        }
    }
    /**
     * p99 基线压测的单个工作线程：先等统一起跑信号，再跑 {@code opsPerThread} 条查询，
     * 逐条记录「执行耗时」。
     *
     * <p>做成命名 {@link Callable} 而不是匿名类，只为把 {@code call()} 的缩进从 5 层
     * （方法 → 匿名类 → 方法 → try → try）降下来；语义完全不变。</p>
     *
     * <p>两条关键口径必须保持：</p>
     * <ul>
     *   <li><b>每 10 条有 1 条是新 SQL</b>（{@code seq} 自增），其余重复同一句 ——
     *       这样 90% 走模板缓存命中、10% 走完整解析 + 规则，混合负载才有意义；</li>
     *   <li><b>计时段只包住 {@code executeQuery}</b>，不含建连与 {@code createStatement}：
     *       目标是审计链路本身的增量开销，把连接开销算进来会淹没信号。</li>
     * </ul>
     */
    private static final class LatencyProbe implements Callable<List<Long>> {

        private final DataSource dataSource;
        private final CountDownLatch startLatch;
        private final AtomicInteger seq;
        private final int opsPerThread;

        LatencyProbe(DataSource dataSource, CountDownLatch startLatch, AtomicInteger seq, int opsPerThread) {
            this.dataSource = dataSource;
            this.startLatch = startLatch;
            this.seq = seq;
            this.opsPerThread = opsPerThread;
        }

        @Override
        public List<Long> call() throws Exception {
            startLatch.await();
            List<Long> latencies = new ArrayList<Long>(opsPerThread);
            Connection conn = dataSource.getConnection();
            try {
                runOps(conn, latencies);
            } finally {
                conn.close();
            }
            return latencies;
        }

        private void runOps(Connection conn, List<Long> latencies) throws SQLException {
            try (Statement st = conn.createStatement()) {
                for (int op = 0; op < opsPerThread; op++) {
                    String sql = (op % 10 == 0)
                            ? "SELECT id FROM t WHERE id = " + seq.incrementAndGet() // novel → 解析+规则
                            : "SELECT id FROM t WHERE id = 7";                       // 模板 → 缓存命中
                    long begin = System.nanoTime();
                    try (ResultSet ignored = st.executeQuery(sql)) {
                        // 执行查询计入延迟样本
                    }
                    latencies.add(System.nanoTime() - begin);
                }
            }
        }
    }

    /** 临时挂一个 logback appender 观察 WhaleAuditFilter 的输出。 */
    private static WatchLog watch(Class<?> owner) {
        return new WatchLog((Logger) LoggerFactory.getLogger(owner));
    }

    /** 已挂上 ListAppender 的 logger 观察器（用完调用 detach）。 */
    static final class WatchLog {
        private final Logger logger;
        final ListAppender<ILoggingEvent> appender = new ListAppender<ILoggingEvent>();

        WatchLog(Logger logger) {
            this.logger = logger;
            appender.start();
            logger.addAppender(appender);
        }

        void detach() {
            logger.detachAppender(appender);
        }
    }
}
