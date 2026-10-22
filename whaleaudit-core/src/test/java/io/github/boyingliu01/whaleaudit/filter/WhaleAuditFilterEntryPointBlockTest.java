package io.github.boyingliu01.whaleaudit.filter;

import com.alibaba.druid.pool.DruidDataSource;
import io.github.boyingliu01.whaleaudit.config.RuleConfigLoader;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.fail;

/**
 * R-04 补测：{@link WhaleAuditFilter} 全部**受审计入口**的阻断路径。
 *
 * <p>补测动机（技术债收敛评估 §3.4 R-04）：本类分支覆盖长期停在 59.4%，
 * 且未覆盖部分集中在「真正阻断业务 SQL」的路径上 —— 恰恰是风险最高、
 * 最不能出错的路径。本迭代（v0.4.0）要改动 Filter 编排（接入 EXPLAIN 旁路采集），
 * 按文档要求必须先补齐这些分支，作为后续改动的安全网。
 *
 * <p>本测试只覆盖阻断语义，不重复 {@code WhaleAuditFilterIntegrationTest} 已有的
 * 放行/告警/热加载等场景。阻断语义的三要素在所有入口必须一致：
 * <ol>
 *   <li>抛出 {@link SQLException}（不是运行时异常，Druid/业务方可按 JDBC 惯例处理）</li>
 *   <li>{@code errorCode == 93001}（vendorCode，便于业务侧识别来自审计）</li>
 *   <li>{@code SQLState == "WA001"}（标准 SQLState，便于中间件/监控识别）</li>
 * </ol>
 */
@edu.umd.cs.findbugs.annotations.SuppressFBWarnings(
        value = "SQL_INJECTION_JDBC",
        justification = "SQL_INJECTION_JDBC 本测试的目的是验证审计器对各 JDBC 入口的拦截能力，"
                + "必须用 Statement/Connection 直传 SQL 字面量才能覆盖这些重载；"
                + "SQL 均为测试内写死的常量，不含任何外部输入")
class WhaleAuditFilterEntryPointBlockTest { // NOPMD UseUtilityClass JUnit 测试类须可实例化且非 final

    private static final String URL_TMPL = "jdbc:h2:mem:waep_%s;MODE=MySQL;DB_CLOSE_DELAY=-1";
    private static final int BLOCK_VENDOR_CODE = 93001;
    private static final String BLOCK_SQLSTATE = "WA001";

    @TempDir
    Path tmpDir;

    private final List<DruidDataSource> dataSources = new ArrayList<DruidDataSource>();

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
    }

    // ---------- harness ----------

    /**
     * 构造 error 级阻断配置的 harness：DELETE 会被 WH001(error) 阻断。
     * 与 {@code WhaleAuditFilterIntegrationTest} 保持一致的真实 Druid+H2 链路。
     */
    private Harness blockingHarness(String name) throws SQLException, IOException {
        File configFile = tmpDir.resolve("whale-audit-block-" + name + ".properties").toFile();
        Files.write(configFile.toPath(),
                Arrays.asList("whale.audit.rule.WH001.level=error", ""), StandardCharsets.UTF_8);
        System.setProperty(RuleConfigLoader.SYS_PROP_CONFIG_PATH, configFile.getAbsolutePath());

        Properties jdbc = new Properties();
        jdbc.setProperty("whale.audit.dbtype", "mysql");
        jdbc.setProperty("whale.audit.env", "test");
        jdbc.setProperty("whale.audit.shadow", "false");
        jdbc.setProperty("whale.audit.dataSourceId", name);

        DruidDataSource ds = new DruidDataSource();
        dataSources.add(ds);
        ds.setUrl(String.format(URL_TMPL, name));
        ds.setDriverClassName("org.h2.Driver");
        ds.setUsername("sa");
        ds.setPassword("");
        ds.setConnectProperties(jdbc);
        ds.setFilters("whaleAudit");
        ds.setInitialSize(1);
        ds.init();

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
        initTable(ds);
        return new Harness(ds, filter);
    }

    private static void initTable(DruidDataSource ds) throws SQLException {
        Connection conn = ds.getConnection();
        try {
            Statement st = conn.createStatement();
            try {
                st.execute("CREATE TABLE IF NOT EXISTS t (id INT PRIMARY KEY, name VARCHAR(32))");
            } finally {
                st.close();
            }
        } finally {
            conn.close();
        }
    }

    /**
     * 断言异常满足审计阻断的三要素。
     *
     * <p>注意：调用方**直接调用**本方法而不是传方法引用 {@code ::assertBlocked}，
     * 因为 PMD 的 UnusedPrivateMethod 无法识别方法引用，会误报未使用。
     */
    private static void assertBlocked(Throwable thrown) {
        assertThat(thrown).isInstanceOf(SQLException.class);
        SQLException se = (SQLException) thrown;
        assertThat(se.getErrorCode()).as("vendorCode").isEqualTo(BLOCK_VENDOR_CODE);
        assertThat(se.getSQLState()).as("SQLState").isEqualTo(BLOCK_SQLSTATE);
    }

    // ---------- 受审计入口的阻断路径（参数化覆盖全部重载） ----------

    @ParameterizedTest(name = "{0}")
    @EnumSource(AuditedEntry.class)
    @DisplayName("每个受审计入口都必须能阻断违规 SQL（93001 / WA001）")
    void everyAuditedEntryBlocksViolatingSql(AuditedEntry entry) throws Exception {
        Harness h = blockingHarness("block_" + entry.name().toLowerCase(Locale.ROOT));
        Connection conn = h.ds.getConnection();
        try {
            // DELETE 无 WHERE —— WH001 违规，配置为 error 级 → 必须阻断
            assertThatThrownBy(() -> entry.run(conn, "DELETE FROM t"))
                    .as("入口 %s 应阻断违规 SQL", entry.label)
                    .satisfies(t -> assertBlocked((Throwable) t));
        } finally {
            conn.close();
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(AuditedEntry.class)
    @DisplayName("每个受审计入口在合规 SQL 上都必须放行（阻断不是误伤）")
    void everyAuditedEntryAllowsCompliantSql(AuditedEntry entry) throws Exception {
        Harness h = blockingHarness("allow_" + entry.name().toLowerCase(Locale.ROOT));
        Connection conn = h.ds.getConnection();
        try {
            // DML 入口用「带 WHERE 的 DELETE」（WH001 只针对无 WHERE 的 UPDATE/DELETE）；
            // 查询类入口用 SELECT。两者的共同点是：该重载能接受、且审计判定为合规。
            String compliantSql = entry.isDmlOnly()
                    ? "DELETE FROM t WHERE id = -1"
                    : "SELECT id, name FROM t WHERE id > 0";
            entry.run(conn, compliantSql);
        } finally {
            conn.close();
        }
    }

    // ---------- 批处理入口 ----------

    @Nested
    @DisplayName("批处理入口")
    class Batch {

        @Test
        @DisplayName("statement_executeBatch 中任一条违规即阻断整批")
        void batchWithViolatingSqlIsBlocked() throws Exception {
            Harness h = blockingHarness("batch_block");
            Connection conn = h.ds.getConnection();
            try (Statement st = conn.createStatement()) {
                st.addBatch("INSERT INTO t (id, name) VALUES (1, 'a')");
                st.addBatch("DELETE FROM t");
                assertThatThrownBy(st::executeBatch)
                        .as("批次中含违规 SQL 应阻断")
                        .satisfies(t -> assertBlocked((Throwable) t));
            } finally {
                conn.close();
            }
        }

        @Test
        @DisplayName("statement_executeBatch 全部合规时正常执行")
        void batchWithCompliantSqlPasses() throws Exception {
            Harness h = blockingHarness("batch_allow");
            Connection conn = h.ds.getConnection();
            try (Statement st = conn.createStatement()) {
                st.addBatch("INSERT INTO t (id, name) VALUES (2, 'b')");
                st.addBatch("INSERT INTO t (id, name) VALUES (3, 'c')");
                int[] result = st.executeBatch();
                assertThat(result).as("合规批次应返回影响行数").isNotEmpty();
            } finally {
                conn.close();
            }
        }
    }

    // ================= 内部类型（必须置于所有方法与字段之后，满足 InnerTypeLastCheck） =================

    /**
     * 受审计入口枚举 —— 每个枚举值就是 Filter 的一个 SQL 入口重载。
     *
     * <p>之所以把它们枚举出来参数化测试，是因为这些重载**逻辑完全同构**（audit → block? → 委托），
     * 逐个写近 20 个几乎一样的 @Test 只会制造冗余；但**每一个都必须被验证**，
     * 因为漏掉任何一个都意味着业务方可绕过审计（换一个 JDBC 重载即可）。
     */
    enum AuditedEntry {
        PREPARE_STATEMENT("Connection.prepareStatement(sql)", (conn, sql) -> {
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.getClass();
            }
        }),
        PREPARE_STATEMENT_AUTOGEN_KEYS("Connection.prepareStatement(sql, autoGeneratedKeys)", (conn, sql) -> {
            try (PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
                ps.getClass();
            }
        }),
        PREPARE_STATEMENT_COLUMN_INDEXES("Connection.prepareStatement(sql, int[])", (conn, sql) -> {
            try (PreparedStatement ps = conn.prepareStatement(sql, new int[]{1})) {
                ps.getClass();
            }
        }),
        PREPARE_STATEMENT_COLUMN_NAMES("Connection.prepareStatement(sql, String[])", (conn, sql) -> {
            try (PreparedStatement ps = conn.prepareStatement(sql, new String[]{"id"})) {
                ps.getClass();
            }
        }),
        PREPARE_STATEMENT_TYPE_CONCURRENCY("Connection.prepareStatement(sql, type, concurrency)", (conn, sql) -> {
            try (PreparedStatement ps = conn.prepareStatement(sql,
                    ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY)) {
                ps.getClass();
            }
        }),
        PREPARE_STATEMENT_TYPE_CONCURRENCY_HOLDABILITY(
                "Connection.prepareStatement(sql, type, concurrency, holdability)", (conn, sql) -> {
                    try (PreparedStatement ps = conn.prepareStatement(sql,
                            ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY,
                            ResultSet.CLOSE_CURSORS_AT_COMMIT)) {
                        ps.getClass();
                    }
                }),
        PREPARE_CALL("Connection.prepareCall(sql)", (conn, sql) -> {
            try (CallableStatement cs = conn.prepareCall(sql)) {
                cs.getClass();
            }
        }),
        PREPARE_CALL_TYPE_CONCURRENCY("Connection.prepareCall(sql, type, concurrency)", (conn, sql) -> {
            try (CallableStatement cs = conn.prepareCall(sql,
                    ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY)) {
                cs.getClass();
            }
        }),
        PREPARE_CALL_TYPE_CONCURRENCY_HOLDABILITY(
                "Connection.prepareCall(sql, type, concurrency, holdability)", (conn, sql) -> {
                    try (CallableStatement cs = conn.prepareCall(sql,
                            ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY,
                            ResultSet.CLOSE_CURSORS_AT_COMMIT)) {
                        cs.getClass();
                    }
                }),
        STATEMENT_EXECUTE("Statement.execute(sql)", (conn, sql) -> {
            try (Statement st = conn.createStatement()) {
                st.execute(sql);
            }
        }),
        STATEMENT_EXECUTE_AUTOGEN_KEYS("Statement.execute(sql, autoGeneratedKeys)", (conn, sql) -> {
            try (Statement st = conn.createStatement()) {
                st.execute(sql, Statement.RETURN_GENERATED_KEYS);
            }
        }),
        STATEMENT_EXECUTE_COLUMN_INDEXES("Statement.execute(sql, int[])", (conn, sql) -> {
            try (Statement st = conn.createStatement()) {
                st.execute(sql, new int[]{1});
            }
        }),
        STATEMENT_EXECUTE_COLUMN_NAMES("Statement.execute(sql, String[])", (conn, sql) -> {
            try (Statement st = conn.createStatement()) {
                st.execute(sql, new String[]{"id"});
            }
        }),
        STATEMENT_EXECUTE_UPDATE("Statement.executeUpdate(sql)", (conn, sql) -> {
            try (Statement st = conn.createStatement()) {
                st.executeUpdate(sql);
            }
        }),
        STATEMENT_EXECUTE_UPDATE_AUTOGEN_KEYS("Statement.executeUpdate(sql, autoGeneratedKeys)", (conn, sql) -> {
            try (Statement st = conn.createStatement()) {
                st.executeUpdate(sql, Statement.RETURN_GENERATED_KEYS);
            }
        }),
        STATEMENT_EXECUTE_UPDATE_COLUMN_INDEXES("Statement.executeUpdate(sql, int[])", (conn, sql) -> {
            try (Statement st = conn.createStatement()) {
                st.executeUpdate(sql, new int[]{1});
            }
        }),
        STATEMENT_EXECUTE_UPDATE_COLUMN_NAMES("Statement.executeUpdate(sql, String[])", (conn, sql) -> {
            try (Statement st = conn.createStatement()) {
                st.executeUpdate(sql, new String[]{"id"});
            }
        }),
        STATEMENT_EXECUTE_QUERY("Statement.executeQuery(sql)", (conn, sql) -> {
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery(sql)) {
                if (rs.next()) {
                    // 阻断路径不应到达这里；消费结果集以满足 PMD CheckResultSet
                    fail("executeQuery 未被阻断");
                }
            }
        });

        final String label;
        final SqlExec exec;

        AuditedEntry(String label, SqlExec exec) {
            this.label = label;
            this.exec = exec;
        }

        void run(Connection conn, String sql) throws SQLException {
            exec.run(conn, sql);
        }

        /**
         * 该入口在「放行」验证时适合用哪类合规 SQL。
         *
         * <p>{@code executeUpdate} 只能承接 DML：合规的 DML 是「带 WHERE 条件的 DELETE」
         * （WH001 只针对无 WHERE 的 UPDATE/DELETE）；查询类入口则用 SELECT。
         * 曾经在这里统一用 SELECT 导致 4 个 DML 入口被 H2 拒绝
         * （JdbcSQLNonTransient: Method is not allowed for a query）—— 是用例本身的问题，
         * 不是产品缺陷，记录在此避免重犯。
         */
        boolean isDmlOnly() {
            return this == STATEMENT_EXECUTE_UPDATE
                    || this == STATEMENT_EXECUTE_UPDATE_AUTOGEN_KEYS
                    || this == STATEMENT_EXECUTE_UPDATE_COLUMN_INDEXES
                    || this == STATEMENT_EXECUTE_UPDATE_COLUMN_NAMES;
        }
    }

    /** 一个 SQL 执行动作（用 JDBC 公共 API，避免直接依赖 Druid 内部类型）。 */
    @FunctionalInterface
    interface SqlExec {
        void run(Connection conn, String sql) throws SQLException;
    }

    /** 与主集成测试同构的 harness 容器。 */
    private static final class Harness {
        final DruidDataSource ds;
        final WhaleAuditFilter filter;

        Harness(DruidDataSource ds, WhaleAuditFilter filter) {
            this.ds = ds;
            this.filter = filter;
        }
    }
}
