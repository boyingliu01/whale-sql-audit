package io.github.boyingliu01.whaleaudit.attribution;

// @no-test-required: 本文件自身即测试，无需配套测试类
import com.alibaba.druid.DbType;
import com.alibaba.druid.pool.DruidDataSource;
import com.alibaba.druid.sql.SQLUtils;
import com.alibaba.druid.sql.ast.SQLStatement;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import io.github.boyingliu01.whaleaudit.fingerprint.SqlFingerprints;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

/**
 * SQL 染色锚点测试（AC-009 / M1-E）。
 *
 * <h3>为什么要有锚点</h3>
 * <p>染色是把归因信息塞进业务 SQL。若把标记无脑拼在末尾，遇到两种形态就白染：</p>
 * <ul>
 *   <li>{@code SELECT 1 -- c}：末尾拼接的标记被行注释整段吞掉，
 *       数据库侧（慢日志）根本看不到归因信息；</li>
 *   <li>{@code SELECT 1;}：标记落在分号之后，不再属于这条语句。</li>
 * </ul>
 * <p>锚点规则：跳过尾部空白与尾部注释后，有效末尾是分号则插在分号之前；
 * 否则有尾部注释则插在注释之前；否则追加到末尾。</p>
 *
 * <h3>本类锁住什么</h3>
 * <ul>
 *   <li>九类锚点形态逐项断言（AC-009）；</li>
 *   <li>块注释 / 未闭合注释等边界（设计 B-MINOR-09）；</li>
 *   <li>染色后仍是<b>单条可执行语句</b>（H2 PostgreSQL 模式真实执行）；</li>
 *   <li>MySQL 既有行为不变（判定口径与指纹均不变）。</li>
 * </ul>
 */
class SqlMarkingAnchorTest {

    private static final Attribution DAO = Attribution.of("com.x.OrderDao", "findByUser");

    private static final String MARK = "/* whaleAudit: com.x.OrderDao#findByUser */";

    private static SqlMarking pgMarking() {
        return new SqlMarking(true, false,
                Collections.singletonList(DbType.postgresql), 200, null);
    }

    private static SqlMarking mysqlMarking() {
        return new SqlMarking(true, false,
                Collections.singletonList(DbType.mysql), 200, null);
    }

    // ---------- 九类锚点 ----------

    @Test
    void trailingSemicolonGetsMarkerBeforeIt() {
        String marked = pgMarking().apply("SELECT id FROM orders;", DAO, DbType.postgresql);
        assertThat(marked).isEqualTo("SELECT id FROM orders" + MARK + ";");
    }

    @Test
    void withoutSemicolonMarkerGoesToEnd() {
        String marked = pgMarking().apply("SELECT id FROM orders", DAO, DbType.postgresql);
        assertThat(marked).isEqualTo("SELECT id FROM orders" + MARK);
    }

    @Test
    void trailingSemicolonWithTrailingSpacesKeepsSpaces() {
        String marked = pgMarking().apply("SELECT id FROM orders ;  ", DAO, DbType.postgresql);
        assertThat(marked).isEqualTo("SELECT id FROM orders " + MARK + ";  ");
    }

    @Test
    void semicolonThenLineCommentKeepsMarkerBeforeSemicolon() {
        String marked = pgMarking().apply("SELECT id FROM orders; -- note", DAO, DbType.postgresql);
        assertThat(marked).isEqualTo("SELECT id FROM orders" + MARK + "; -- note");
    }

    @Test
    void lineCommentWithoutSemicolonGetsMarkerBeforeComment() {
        String marked = pgMarking().apply("SELECT id FROM orders -- note", DAO, DbType.postgresql);
        assertThat(marked).isEqualTo("SELECT id FROM orders " + MARK + "-- note");
    }

    @Test
    void multiStatementIsNotMarked() {
        String sql = "SELECT id FROM a; SELECT id FROM b";
        assertThat(pgMarking().apply(sql, DAO, DbType.postgresql)).isEqualTo(sql);
    }

    @Test
    void withDeleteIsNotTreatedAsSelect() {
        // 顶层是 DELETE：不是 SELECT，不该染色
        String sql = "WITH x AS (SELECT id FROM t) DELETE FROM t WHERE id = 1";
        assertThat(pgMarking().apply(sql, DAO, DbType.postgresql)).isEqualTo(sql);
    }

    @Test
    void dataModifyingCteIsNotTreatedAsSelect() {
        // 顶层是 SELECT，但 CTE 里是 DELETE：这条语句会写数据，不该按只读查询处理
        String sql = "WITH x AS (DELETE FROM t) SELECT id FROM u";
        assertThat(pgMarking().apply(sql, DAO, DbType.postgresql)).isEqualTo(sql);
    }

    @Test
    void alreadyMarkedIsNotMarkedTwice() {
        SqlMarking marking = pgMarking();
        String once = marking.apply("SELECT id FROM orders", DAO, DbType.postgresql);
        String twice = marking.apply(once, DAO, DbType.postgresql);
        assertThat(twice).isEqualTo(once);
    }

    @Test
    void alreadyMarkedBeforeSemicolonIsNotMarkedTwice() {
        // 标记落在分号之前，末尾不再是「标记结尾」——幂等判定不能只看字符串结尾
        SqlMarking marking = pgMarking();
        String once = marking.apply("SELECT id FROM orders;", DAO, DbType.postgresql);
        String twice = marking.apply(once, DAO, DbType.postgresql);
        assertThat(twice).isEqualTo(once);
        assertThat(countMarkers(twice)).isEqualTo(1);
    }

    @Test
    void invalidSqlIsNotMarked() {
        String sql = "SELECT FROM WHERE";
        assertThat(pgMarking().apply(sql, DAO, DbType.postgresql)).isEqualTo(sql);
    }

    // ---------- 块注释 / 未闭合注释（设计 B-MINOR-09）----------

    @Test
    void trailingBlockCommentGetsMarkerBeforeComment() {
        String marked = pgMarking().apply("SELECT id FROM orders /* c */", DAO, DbType.postgresql);
        assertThat(marked).isEqualTo("SELECT id FROM orders " + MARK + "/* c */");
    }

    @Test
    void semicolonThenBlockCommentKeepsMarkerBeforeSemicolon() {
        String marked = pgMarking().apply("SELECT id FROM orders; /* c */", DAO, DbType.postgresql);
        assertThat(marked).isEqualTo("SELECT id FROM orders" + MARK + "; /* c */");
    }

    @Test
    void semicolonInsideBlockCommentIsNotASeparator() {
        // 注释里的分号不是语句分隔符：标记必须落在注释之前，不能被顶到注释之后
        String marked = pgMarking().apply("SELECT id FROM orders /* ; */", DAO, DbType.postgresql);
        assertThat(marked).isEqualTo("SELECT id FROM orders " + MARK + "/* ; */");
    }

    @Test
    void semicolonInsideLineCommentIsNotASeparator() {
        String marked = pgMarking().apply("SELECT id FROM orders -- ;", DAO, DbType.postgresql);
        assertThat(marked).isEqualTo("SELECT id FROM orders " + MARK + "-- ;");
    }

    @Test
    void unclosedBlockCommentIsNotMarked() {
        // 未闭合块注释解析失败 → 保守不染
        String sql = "SELECT id FROM orders /* unclosed";
        assertThat(pgMarking().apply(sql, DAO, DbType.postgresql)).isEqualTo(sql);
    }

    @Test
    void semicolonInsideStringLiteralIsNotASeparator() {
        String marked = pgMarking().apply("SELECT ';' FROM orders", DAO, DbType.postgresql);
        assertThat(marked).isEqualTo("SELECT ';' FROM orders" + MARK);
    }

    // ---------- 染色后仍是单条语句 ----------

    @Test
    void markedSqlIsStillOneStatement() {
        String[] inputs = {
                "SELECT id FROM orders",
                "SELECT id FROM orders;",
                "SELECT id FROM orders; -- note",
                "SELECT id FROM orders -- note",
                "SELECT id FROM orders /* c */",
        };
        for (String sql : inputs) {
            String marked = pgMarking().apply(sql, DAO, DbType.postgresql);
            List<SQLStatement> statements = SQLUtils.parseStatements(marked, DbType.postgresql);
            assertThat(statements).as("染色后应是单条语句: %s", marked).hasSize(1);
        }
    }

    @Test
    @SuppressFBWarnings(value = {"SQL_INJECTION_JDBC", "SQL_NONCONSTANT_STRING_PASSED_TO_EXECUTE"},
            justification = "SQL 由被测代码生成（染色标记拼在业务 SQL 内），不含外部输入拼接")
    void markedSqlExecutesInH2PostgresMode() throws Exception {
        DruidDataSource ds = new DruidDataSource();
        ds.setUrl("jdbc:h2:mem:anchor_pg;MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
        ds.setDriverClassName("org.h2.Driver");
        ds.setUsername("sa");
        ds.setPassword("");
        try (Connection conn = ds.getConnection()) {
            try (Statement st = conn.createStatement()) {
                st.execute("CREATE TABLE orders (id INT PRIMARY KEY)");
                st.execute("INSERT INTO orders (id) VALUES (1)");
            }

            for (String sql : new String[]{
                    "SELECT id FROM orders",
                    "SELECT id FROM orders;",
                    "SELECT id FROM orders; -- note",
                    "SELECT id FROM orders -- note",
                    "SELECT id FROM orders /* c */"}) {
                String marked = pgMarking().apply(sql, DAO, DbType.postgresql);
                try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(marked)) {
                    if (!rs.next()) {
                        fail("染色后应可执行并返回一行: " + marked);
                    }
                    assertThat(rs.getInt("id")).isEqualTo(1);
                }
            }
        } finally {
            ds.close();
        }
    }

    // ---------- MySQL 行为不变 ----------

    @Test
    void mysqlStillMarksAndStaysSingleStatement() {
        String marked = mysqlMarking().apply("SELECT id FROM orders", DAO, DbType.mysql);
        assertThat(marked).isEqualTo("SELECT id FROM orders" + MARK);
        assertThat(SQLUtils.parseStatements(marked, DbType.mysql)).hasSize(1);
    }

    /**
     * MySQL 的标记<b>仍然追加在末尾</b>（0.6.x 语义），不随 PG 的锚点规则前移。
     *
     * <p>INV-1：既有方言发往数据库的 SQL 文本必须逐字不变。锚点规则会改变文本，
     * 因此以方言为门只对 PG 开放。</p>
     */
    @Test
    void mysqlKeepsMarkerAtEndForTrailingSemicolon() {
        String marked = mysqlMarking().apply("SELECT id FROM orders;", DAO, DbType.mysql);
        assertThat(marked).isEqualTo("SELECT id FROM orders;" + MARK);
    }

    /** MySQL：尾部行注释之后的标记仍然拼在末尾（0.6.x 语义）。 */
    @Test
    void mysqlKeepsMarkerAtEndForTrailingComment() {
        String marked = mysqlMarking().apply("SELECT id FROM orders -- note", DAO, DbType.mysql);
        assertThat(marked).isEqualTo("SELECT id FROM orders -- note" + MARK);
    }

    /** MySQL：尾部块注释之后的标记仍然拼在末尾（0.6.x 语义）。 */
    @Test
    void mysqlKeepsMarkerAtEndForTrailingBlockComment() {
        String marked = mysqlMarking().apply("SELECT id FROM orders /* c */", DAO, DbType.mysql);
        assertThat(marked).isEqualTo("SELECT id FROM orders /* c */" + MARK);
    }

    /**
     * MySQL：带写 CTE 的语句仍按 0.6.x 判定为可染色（顶层是 SELECT 即染色）。
     *
     * <p>PG 侧改为「写 CTE 不染色」（{@link #dataModifyingCteIsNotTreatedAsSelect}），
     * MySQL 侧不动，避免既有方言行为漂移。</p>
     */
    @Test
    void mysqlStillMarksStatementWithWriteCte() {
        String sql = "WITH x AS (UPDATE t SET c = 1) SELECT id FROM u";
        String marked = mysqlMarking().apply(sql, DAO, DbType.mysql);
        assertThat(marked).isEqualTo(sql + MARK);
    }

    /**
     * MySQL：伪装的标记（业务 SQL 自带同名注释）不构成「已染色」，仍会再染一次。
     *
     * <p>0.6.x 的判定是「标记在文本末尾」；这条 SQL 的伪标记后面还跟着分号，
     * 因此不满足末尾条件。PG 的锚点语义会把这种形态判为已染色（尾部只剩装饰），
     * 两者是有意保持的方言差异。</p>
     */
    @Test
    void mysqlStillTreatsSpoofedMarkerBeforeSemicolonAsNotMarked() {
        String sql = "SELECT id FROM orders /* whaleAudit: spoof */ ;";
        String marked = mysqlMarking().apply(sql, DAO, DbType.mysql);
        assertThat(marked).isEqualTo(sql + MARK);
    }

    /**
     * PG：业务 SQL 自带的同名注释不算「已染色」，仍会被染上（归因不丢）。
     *
     * <p>本工具注入的标记内容恒为 {@code 类名#方法名}；业务注释写成别的形态
     * （如 {@code spoof}）时不能顶替我们的标记，否则这条语句就永远没有归因。</p>
     */
    @Test
    void postgresDoesNotTreatBusinessCommentAsAlreadyMarked() {
        String sql = "SELECT id FROM orders /* whaleAudit: spoof */";
        String marked = pgMarking().apply(sql, DAO, DbType.postgresql);
        assertThat(marked).contains("whaleAudit: spoof").contains(MARK);
    }

    /** PG：本工具自己的标记仍然被认出来（幂等不受收紧影响）。 */
    @Test
    void postgresStillRecognizesOwnMarker() {
        SqlMarking marking = pgMarking();
        String once = marking.apply("SELECT id FROM orders", DAO, DbType.postgresql);
        assertThat(marking.apply(once, DAO, DbType.postgresql)).isEqualTo(once);
    }

    @Test
    void mysqlStillSkipsMultiStatementAndInvalidSql() {
        SqlMarking marking = mysqlMarking();
        String multi = "SELECT id FROM a; SELECT id FROM b";
        assertThat(marking.apply(multi, DAO, DbType.mysql)).isEqualTo(multi);
        String broken = "SELECT FROM WHERE";
        assertThat(marking.apply(broken, DAO, DbType.mysql)).isEqualTo(broken);
    }

    @Test
    void mysqlStillIsIdempotent() {
        SqlMarking marking = mysqlMarking();
        String once = marking.apply("SELECT id FROM orders", DAO, DbType.mysql);
        assertThat(marking.apply(once, DAO, DbType.mysql)).isEqualTo(once);
    }

    @Test
    void mysqlStillKeepsFingerprintUnchanged() {
        // 染色不改变指纹是整个方案成立的前提，锚点改动不能破坏它
        String sql = "SELECT id FROM orders WHERE user_id = ?";
        String marked = mysqlMarking().apply(sql, DAO, DbType.mysql);
        assertThat(stripWhitespace(SqlFingerprints.parameterize(marked, DbType.mysql)))
                .isEqualTo(stripWhitespace(SqlFingerprints.parameterize(sql, DbType.mysql)));
    }

    @Test
    void postgresKeepsFingerprintUnchanged() {
        // PG 侧同样成立：锚点只是移动了注释的位置，不改变语句结构
        String sql = "SELECT id FROM orders WHERE user_id = ?";
        String marked = pgMarking().apply(sql, DAO, DbType.postgresql);
        assertThat(stripWhitespace(SqlFingerprints.parameterize(marked, DbType.postgresql)))
                .isEqualTo(stripWhitespace(SqlFingerprints.parameterize(sql, DbType.postgresql)));
        assertThat(stripWhitespace(SqlFingerprints.parameterize(marked, DbType.postgresql)))
                .doesNotContain("whaleAudit");
    }

    /** 去掉所有空白，用于比较指纹的语义等价性（Druid 的 parameterize 输出带格式化换行）。 */
    private static String stripWhitespace(String s) {
        return s == null ? null : s.replaceAll("\\s+", "");
    }

    @Test
    void postgresIsAcceptedWhenExplicitlyWhitelisted() {
        SqlMarking marking = new SqlMarking(true, false,
                Arrays.asList(DbType.mysql, DbType.postgresql), 200, null);
        assertThat(marking.getDialects()).contains(DbType.postgresql);
        assertThat(marking.apply("SELECT id FROM orders", DAO, DbType.postgresql))
                .contains("whaleAudit");
    }

    private static int countMarkers(String sql) {
        int count = 0;
        int idx = sql.indexOf("whaleAudit");
        while (idx >= 0) {
            count++;
            idx = sql.indexOf("whaleAudit", idx + 1);
        }
        return count;
    }
}
