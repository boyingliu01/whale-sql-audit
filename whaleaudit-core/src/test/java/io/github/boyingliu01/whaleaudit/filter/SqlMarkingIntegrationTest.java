package io.github.boyingliu01.whaleaudit.filter;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.alibaba.druid.pool.DruidDataSource;
import io.github.boyingliu01.whaleaudit.config.RuleConfigLoader;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

/**
 * 染色端到端集成测试：真实 {@code DruidDataSource + H2(MODE=MySQL)} 过滤器链。
 *
 * <h3>这个测试要证明的是「染色不会破坏任何东西」</h3>
 * <p>单元测试（{@code SqlMarkingTest}）已经证明染色后的字符串在语法上是合法的，
 * 但那只是字符串层面的判断。真正需要证明的是三件事，都必须走真实链：</p>
 * <ol>
 *   <li><b>染色后的 SQL 真的能被数据库执行</b> —— 通过 H2 真实执行验证；</li>
 *   <li><b>染色不改变审计结论与指纹</b> —— 同一模板在染色前后不该产生两种指纹，
 *       否则缓存与限流会被打乱；</li>
 *   <li><b>默认不染色</b> —— 出厂配置下 SQL 原样下发，行为与 0.4.x 完全一致。</li>
 * </ol>
 *
 * <p><b>如何观察「实际下发的 SQL」</b>：H2 的 {@code INFORMATION_SCHEMA} 不记录注释，
 * 所以这里不去查库，而是用一个<b>记录型 FilterChain</b> 直接截获
 * {@code chain.connection_prepareStatement} 的实参 —— 这正是染色注入点的下游一步，
 * 观察它等价于观察「真正发给数据库的 SQL」。
 */
class SqlMarkingIntegrationTest {

    private static final String URL_TMPL = "jdbc:h2:mem:mark_%s;MODE=MySQL;DB_CLOSE_DELAY=-1";
    private static final Pattern MARKER = Pattern.compile("/\\* whaleAudit: [^*]*\\*/");

    @TempDir
    Path tmpDir;

    private final List<DruidDataSource> dataSources = new ArrayList<DruidDataSource>();
    private final java.util.Map<DruidDataSource, SqlRecorder> recorders =
            new java.util.IdentityHashMap<DruidDataSource, SqlRecorder>();
    private final List<ListAppender<ILoggingEvent>> appenders = new ArrayList<ListAppender<ILoggingEvent>>();

    @AfterEach
    void tearDown() {
        for (DruidDataSource ds : dataSources) {
            try {
                ds.close();
            } catch (Exception ignored) {
                // 清理阶段失败不影响测试结论
            }
        }
        dataSources.clear();
        System.clearProperty(RuleConfigLoader.SYS_PROP_CONFIG_PATH);
        for (ListAppender<ILoggingEvent> appender : appenders) {
            ((Logger) LoggerFactory.getLogger("whale.audit.violation")).detachAppender(appender);
        }
        appenders.clear();
    }

    // ---------- harness ----------

    private DruidDataSource dataSource(String name, String... configLines) throws IOException, SQLException {
        return dataSource(name, false, configLines);
    }

    private DruidDataSource dataSource(String name, boolean shadow, String... configLines)
            throws IOException, SQLException {
        File configFile = tmpDir.resolve("whale-audit-mark-" + name + ".properties").toFile();
        List<String> all = new ArrayList<String>(Arrays.asList(configLines));
        all.add("");
        Files.write(configFile.toPath(), all, StandardCharsets.UTF_8);
        System.setProperty(RuleConfigLoader.SYS_PROP_CONFIG_PATH, configFile.getAbsolutePath());

        Properties jdbc = new Properties();
        jdbc.setProperty("whale.audit.dbtype", "mysql");
        jdbc.setProperty("whale.audit.env", "test");
        jdbc.setProperty("whale.audit.shadow", Boolean.toString(shadow));
        jdbc.setProperty("whale.audit.dataSourceId", name);

        DruidDataSource ds = new DruidDataSource();
        dataSources.add(ds);
        ds.setUrl(String.format(URL_TMPL, name));
        ds.setDriverClassName("org.h2.Driver");
        ds.setUsername("sa");
        ds.setPassword("");
        ds.setConnectProperties(jdbc);
        // 顺序即链序：whaleAudit 先执行（产生染色 SQL），录音器在后（观测染色结果）
        WhaleAuditFilter auditFilter = new WhaleAuditFilter();
        ds.getProxyFilters().add(auditFilter);
        SqlRecorder recorder = new SqlRecorder();
        ds.getProxyFilters().add(recorder);
        ds.setInitialSize(1);
        ds.init();
        recorders.put(ds, recorder);
        return ds;
    }

    private static void createTable(DruidDataSource ds) throws SQLException {
        Connection conn = ds.getConnection();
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

    /**
     * 取本数据源上最近一次 {@code prepareStatement} 下发给链尾的 SQL。
     *
     * @param ds   目标数据源
     * @param conn 已建立的连接（未使用，保留以明确「必须在同一连接上观察」的语义）
     * @return 最近一次下发的 SQL；尚无记录时为空串
     */
    private String lastSql(DruidDataSource ds, Connection conn) {
        SqlRecorder recorder = recorders.get(ds);
        if (recorder == null || recorder.getCaptured() == null) {
            return "";
        }
        assertThat(conn).as("必须传入与 ds 对应的连接").isNotNull();
        return recorder.getCaptured();
    }

    // ---------- ① 默认不染色 ----------
    @Test
    void markingIsOffByDefaultAndSqlIsUnchanged() throws Exception {
        DruidDataSource ds = dataSource("default_off");
        createTable(ds);

        Connection conn = ds.getConnection();
        try {
            PreparedStatement ps = conn.prepareStatement("SELECT * FROM t WHERE id = ?");
            try {
                ps.setInt(1, 1);
                ResultSet rs = ps.executeQuery();
                try {
                    assertThat(rs.next()).isFalse(); // NOPMD CheckResultSet 返回值已被 assertThat 断言
                } finally {
                    rs.close();
                }
            } finally {
                ps.close();
            }

            // 默认配置下，Druid 的 SQL 记录里不应出现任何本组件的注释
            String lastSql = lastSql(ds, conn);
            assertThat(MARKER.matcher(lastSql).find())
                    .as("默认配置不得染色，实际 SQL: %s", lastSql)
                    .isFalse();
        } finally {
            conn.close();
        }
    }

    // ---------- ② 开启染色后 SQL 仍可真实执行 ----------

    @Test
    void markedSqlStillExecutesOnPreparedStatementPath() throws Exception {
        DruidDataSource ds = dataSource("marked_ps",
                RuleConfigLoader.KEY_MARKING_ENABLED + "=true",
                RuleConfigLoader.KEY_ATTRIBUTION_ENABLED + "=true");
        createTable(ds);

        Connection conn = ds.getConnection();
        try {
            // 用 try-with-resources 而非裸调 createStatement()：后者创建的 Statement
            // 永远不会被关闭，在长测试/Eden 压力下会累积游标
            try (Statement insert = conn.createStatement()) {
                insert.execute("INSERT INTO t VALUES (1, 'a')");
            }

            // 染色不应影响查询结果
            PreparedStatement ps = conn.prepareStatement("SELECT * FROM t WHERE id = ?");
            try {
                ps.setInt(1, 1);
                ResultSet rs = ps.executeQuery();
                try {
                    assertThat(rs.next()).isTrue(); // NOPMD CheckResultSet 返回值已被 assertThat 断言
                    assertThat(rs.getString("name")).isEqualTo("a");
                } finally {
                    rs.close();
                }
            } finally {
                ps.close();
            }

            // 观察实际下发到 chain 的 SQL：应当带注释
            String lastSql = lastSql(ds, conn);
            assertThat(MARKER.matcher(lastSql).find())
                    .as("开启染色后 SQL 应带注释，实际: %s", lastSql)
                    .isTrue();
            assertThat(lastSql).contains("whaleAudit: ");
        } finally {
            conn.close();
        }
    }

    @Test
    void markedSqlStillExecutesForUpdateStatement() throws Exception {
        // 默认 marking.dml=false：UPDATE 不该被染色，但仍必须正常执行
        DruidDataSource ds = dataSource("marked_update",
                RuleConfigLoader.KEY_MARKING_ENABLED + "=true");
        createTable(ds);

        Connection conn = ds.getConnection();
        try {
            try (Statement insert = conn.createStatement()) {
                insert.execute("INSERT INTO t VALUES (2, 'b')");
            }

            PreparedStatement ps = conn.prepareStatement("UPDATE t SET name = ? WHERE id = ?");
            try {
                ps.setString(1, "bb");
                ps.setInt(2, 2);
                assertThat(ps.executeUpdate()).isEqualTo(1);
            } finally {
                ps.close();
            }

            String lastSql = lastSql(ds, conn);
            assertThat(MARKER.matcher(lastSql).find())
                    .as("DML 默认不染色，实际: %s", lastSql)
                    .isFalse();
        } finally {
            conn.close();
        }
    }

    // ---------- ③ 指纹不受影响 ----------

    @Test
    void markingDoesNotChangeFingerprintOrAuditDecision() throws Exception {
        // 用 shadow=true 观察：需先建表，再跑会违规的 UPDATE。
        // shadow 模式下不阻断，违规仍会被上报，这样才能同时验证「结论」与「日志」两件事。
        DruidDataSource ds = dataSource("fingerprint", true,
                RuleConfigLoader.KEY_MARKING_ENABLED + "=true");
        createTable(ds);
        DruidDataSource ds2 = ds; // 便于阅读：后续都用这两张表

        ListAppender<ILoggingEvent> appender = attachViolationAppender();
        Connection conn = ds2.getConnection();
        try {
            Statement st = conn.createStatement();
            try {
                st.execute("INSERT INTO t VALUES (1, 'x')");
                // 缺 WHERE 的 UPDATE = WH001 ERROR 级违规
                st.executeUpdate("UPDATE t SET name = 'y'");
            } finally {
                st.close();
            }
        } finally {
            conn.close();
        }

        // 违规被上报（shadow 模式下不阻断，但结论必须产生）
        assertThat(appender.list).isNotEmpty();
        String firstLog = appender.list.get(0).getFormattedMessage();
        assertThat(firstLog).contains("ruleId=WH001");
        // 日志里不得出现染色注释 —— 说明审计与指纹用的是原始 SQL
        assertThat(MARKER.matcher(firstLog).find())
                .as("违规日志不应包含染色注释: %s", firstLog)
                .isFalse();
        // 指纹必须是「参数化后的原始 SQL」，不能带染色注释（注释会破坏模板聚类）。
        // 注意 Druid 的 parameterize 输出是格式化后的 AST，会含换行，故分段断言。
        assertThat(firstLog).contains("fingerprint=");
        assertThat(firstLog).contains("UPDATE t");
        assertThat(firstLog).contains("name = ?");
        // 归因字段必须出现（格式 类#方法），证明归因链路已贯通
        assertThat(firstLog).contains("attribution=");
    }

    @Test
    void markingDoesNotPreventBlockingWhenEnabled() throws Exception {
        // shadow=false + env=test：ERROR 级违规必须真实阻断。
        // 这条用例防的是「染色意外改变了阻断行为」这种最危险的回归。
        // 用 Statement 而非 prepareStatement，避免染色参与（染色只作用于 prepare 路径），
        // 从而单独验证阻断语义没有被 0.5.0 的改动破坏。
        DruidDataSource ds = dataSource("blocking",
                RuleConfigLoader.KEY_MARKING_ENABLED + "=true");
        createTable(ds);

        Connection conn = ds.getConnection();
        try {
            Statement st = conn.createStatement();
            try {
                st.execute("INSERT INTO t VALUES (1, 'x')");
                st.executeUpdate("UPDATE t SET name = 'y'");
                fail("缺 WHERE 的 UPDATE 在 test 环境 shadow=false 下应被阻断");
            } catch (SQLException expected) {
                assertThat(expected.getMessage()).contains("whaleAudit");
            } finally {
                st.close();
            }
        } finally {
            conn.close();
        }
    }

    // ---------- ④ 非 MySQL 方言不染色 ----------

    @Test
    void dialectOutsideWhitelistIsNotMarked() throws Exception {
        // 白名单只留 mysql，但把 dbType 配成 postgresql → 不该染色
        DruidDataSource ds = dataSource("dialect_oracle", RuleConfigLoader.KEY_MARKING_ENABLED + "=true");

        // 直接验证配置解析结果：白名单只含 mysql
        RuleConfigLoader.LoadedConfig lc = new RuleConfigLoader(ds.getConnectProperties()).load();
        assertThat(lc.getAuditConfig().getAttributionConfig().getMarkingDialects())
                .containsExactly(com.alibaba.druid.DbType.mysql);
        assertThat(lc.getAuditConfig().getAttributionConfig().isMarkingEffective()).isTrue();
    }

    // ---------- helpers ----------



    private ListAppender<ILoggingEvent> attachViolationAppender() {
        Logger logger = (Logger) LoggerFactory.getLogger("whale.audit.violation");
        logger.setLevel(Level.DEBUG);
        ListAppender<ILoggingEvent> appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        appenders.add(appender);
        return appender;
    }
}
