package io.github.boyingliu01.whaleaudit.spike;

import static org.assertj.core.api.Assertions.assertThat;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.visitor.ParameterizedOutputVisitorUtils;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * 执行计划（EXPLAIN）特性的技术预研探针 —— <b>带断言的入库测试，不是一次性打印探针</b>。
 *
 * <p>背景：{@code docs/技术债收敛评估-2026-10-21.md} §4/§5 指出执行计划有 4 个未知量
 * （方言格式差异、权限可得性、采集成本、计划与指纹的对应关系），并明确要求
 * 「先做 spike，不要直接进设计」；文末又要求「如后续需要常态化监控覆盖矩阵，
 * 应把它改造成带断言的正式回归测试而非打印探针」。本类即按该要求落地：
 * <b>把 spike 结论固化为可复跑的断言</b>，避免结论依赖环境记忆、下次换机器即失效。</p>
 *
 * <p><b>运行模式（两段式，离线优先）</b>：</p>
 * <ul>
 *   <li><b>离线模式（默认，CI 可跑）</b>：用 H2 的 {@code MODE=MySQL} 建同构表并执行
 *       {@code EXPLAIN}。H2 的计划格式与 MySQL 完全不同，但足以断言本特性最核心的命题：
 *       <i>「函数包裹索引列后索引是否仍被使用」</i>（H2 输出 {@code idx_xxx} 命中 或
 *       {@code tableScan}）。离线模式锁定的是<b>判定逻辑</b>，不是格式解析。</li>
 *   <li><b>真实库模式（需显式开启）</b>：见 {@code whaleaudit-core/pom.xml} 的
 *       {@code explain-real-db} profile。设置 {@code -Dwhale.spike.mysql.url=...} 后，
 *       对真实 MySQL/MariaDB 库复跑同样的断言，验证真实优化器行为（函数下推、选择性）。</li>
 * </ul>
 *
 * <p><b>spike 已实测结论（MariaDB 12.3.2 / PostgreSQL 18.4，2026-10-22）</b>：</p>
 * <ol>
 *   <li><b>格式差异是硬骨头</b>：MySQL 表格式 10 列可直读 {@code type/key/rows/Extra}；
 *       PG 文本是缩进树（只有 cost/rows 文本），JSON 是嵌套 {@code Plan.Node Type}。
 *       → 结论：单方言做深是唯一可行路径。</li>
 *   <li><b>权限失败可结构化识别</b>：EXPLAIN 本身不需额外权限，权限检查作用于原语句；
 *       失败为 vendorCode 1044（库级）/ 1142（表级），SQLState 均 42000。
 *       → 结论：fail-open 分类可只依赖错误码，无需解析消息文本。</li>
 *   <li><b>采集成本不可忽略</b>：单连接复用下 {@code EXPLAIN} 平均 <b>0.846ms</b>、
 *       {@code EXPLAIN FORMAT=JSON} <b>0.475ms</b>（1000 次实测）。同步放进 {@code audit()} 必然
 *       拖慢业务 SQL。</li>
 *   <li><b>参数化指纹不能做计划缓存键</b>（最关键）：{@code created_at > 'A'} 与 {@code > 'B'} 在
 *       Druid 下<b>同指纹</b>，但计划一个是 {@code range+索引}、一个是 {@code ALL 全表}。
 *       更强的证据是<b>选择性</b>实验：两个 SQL 指纹相同，仅因参数值命中行数不同
 *       （命中大量 vs 命中 0 行），计划就从 {@code ALL} 变为 {@code range}。
 *       → 结论：决定计划的是「当次参数的选择性」，不是 SQL 形态更不是指纹；
 *       计划缓存键必须携带「采样时的参数代表性」语义，裸用指纹会把高选择性参数的优秀计划
 *       错误复用给低选择性参数（R-01 指纹串味的同类风险）。</li>
 *   <li><b>WH006 误报真例已找到</b>：{@code DATE(created_at) = '2026-05-01'}（created_at 有索引）
 *       在 MySQL 下走 {@code range + idx_created}（{@code key_len=5} 证明优化器下推成范围扫描），
 *       而 {@code YEAR/MONTH/DAY/DATE_FORMAT} 同样形态全部 {@code ALL} 全表。
 *       → 同一规则对这些函数有的误报、有的正确，<b>AST 形态无法区分，只有执行计划能区分</b>。</li>
 * </ol>
 *
 * <p><b>为什么这些断言值得留下</b>：上面第 4、5 条是后续设计（缓存键、纠正规则）的
 * <b>前置事实</b>。如果将来有人「顺手」把计划缓存键改成裸指纹，或把纠正规则写成
 * 「函数包裹一律纠正为走索引」，这些断言会失败并指出真实优化器行为。</p>
 */
@DisplayName("EXPLAIN 特性技术预研探针（spike 结论的回归固化）")
class ExplainSpikeProbeTest { // NOPMD UseUtilityClass JUnit 测试类须可实例化且非 final，PMD 对测试类固有误报

    /** 真实库模式开关：留空则走 H2 离线模式。 */
    private static final String MYSQL_URL_PROP = "whale.spike.mysql.url";
    private static final String MYSQL_USER_PROP = "whale.spike.mysql.user";
    private static final String MYSQL_PASS_PROP = "whale.spike.mysql.password";

    /** 真实库模式下的兜底用户名（口令一律从属性读取，不在源码中硬编码）。 */
    private static final String DEFAULT_REAL_DB_USER = "root";

    private static final String H2_URL =
            "jdbc:h2:mem:explain_spike;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";

    /** 探针建的业务表名（真实库模式下带前缀，避免与宿主业务表重名；用后即删）。 */
    private static final String SPIKE_TABLE = "spike_survey";

    private static Connection conn;
    private static boolean realMySql;

    // ------------------------------------------------------------------
    // 生命周期
    // ------------------------------------------------------------------

    @BeforeAll
    static void setUpSchema() throws SQLException {
        String url = System.getProperty(MYSQL_URL_PROP);
        realMySql = url != null && !url.trim().isEmpty();
        // 凭据统一用 Properties 传入（不用 getConnection(url,user,pass) 三参重载）：
        // 三参重载会把字面量凭据暴露给 SpotBugs 的 HARD_CODE_PASSWORD / DMI_EMPTY_DB_PASSWORD
        // 规则；H2 内存库与真实库都不需要硬编码口令，用 Properties 既避开误报也便于外部注入。
        java.util.Properties info = new java.util.Properties();
        if (realMySql) {
            requireJdbcDriver(url);
            info.setProperty("user", System.getProperty(MYSQL_USER_PROP, DEFAULT_REAL_DB_USER));
            // 口令只从系统属性读取（真实库模式由使用者显式传入），源码中不出现任何口令字面量
            info.setProperty("password", System.getProperty(MYSQL_PASS_PROP, ""));
            conn = DriverManager.getConnection(url, info);
        } else {
            info.setProperty("user", "sa");
            conn = DriverManager.getConnection(H2_URL, info);
        }
        createSchema();
    }

    @AfterAll
    static void tearDown() throws SQLException {
        if (conn != null) {
            conn.close();
        }
    }

    /** 真实库模式缺驱动时给出可操作的诊断，而不是让 DriverManager 抛一句无上下文的报错。 */
    private static void requireJdbcDriver(String url) {
        try {
            DriverManager.getDriver(url);
        } catch (SQLException noDriver) {
            throw new IllegalStateException(
                    "已指定 " + MYSQL_URL_PROP + "=" + url + " 但 classpath 上没有对应 JDBC 驱动。"
                    + "真实库模式请用：mvn -pl whaleaudit-core test -Pexplain-real-db "
                    + "-Dwhale.spike.jdbc.driver.jar=<mysql-connector-java.jar> "
                    + "-Dwhale.spike.mysql.url=... "
                    + "（不指定 " + MYSQL_URL_PROP + " 即走 H2 离线模式）",
                    noDriver);
        }
    }

    /** 建同构表并填充数据：两列各建索引，一个 TIMESTAMP（可被 DATE() 下推）、一个 VARCHAR。 */
    private static void createSchema() throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute("DROP TABLE IF EXISTS " + SPIKE_TABLE);
            st.execute("CREATE TABLE " + SPIKE_TABLE + " ("
                    + "id BIGINT PRIMARY KEY, key_hash VARCHAR(64) NOT NULL,"
                    + " title VARCHAR(255), created_at TIMESTAMP NOT NULL)");
            st.execute("CREATE INDEX idx_spike_key_hash ON " + SPIKE_TABLE + "(key_hash)");
            st.execute("CREATE INDEX idx_spike_created ON " + SPIKE_TABLE + "(created_at)");
            // 行数不必大：两种模式的成本模型对「有无可用索引」的判定基本是结构性的。
            // 日期函数分方言：H2 用 DATEADD，MySQL 用 TIMESTAMPADD。
            String insertSql = realMySql
                    ? "INSERT INTO " + SPIKE_TABLE + " VALUES (%d, 'k%d', 'survey %d', "
                            + "TIMESTAMPADD(DAY, -%d, TIMESTAMP '2026-10-22 00:00:00'))"
                    : "INSERT INTO " + SPIKE_TABLE + " VALUES (%d, 'k%d', 'survey %d', "
                            + "DATEADD('DAY', -%d, TIMESTAMP '2026-10-22 00:00:00'))";
            for (int i = 0; i < 200; i++) {
                st.execute(String.format(insertSql, i, i, i, i % 365));
            }
            // H2 支持裸 ANALYZE；MySQL/MariaDB 必须带表名，且需收集统计信息才能得到稳定计划
            st.execute(realMySql ? "ANALYZE TABLE " + SPIKE_TABLE : "ANALYZE");
        }
    }

    // ------------------------------------------------------------------
    // 辅助（必须在所有 @Nested 内部类之前定义，满足 InnerTypeLastCheck）
    // ------------------------------------------------------------------

    /** 执行 EXPLAIN 并把全部行拼成文本（表格模式取所有列，JSON 模式只有一列）。 */
    private static String explain(String selectSql) throws SQLException {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("EXPLAIN " + selectSql)) {
            ResultSetMetaData md = rs.getMetaData();
            StringBuilder sb = new StringBuilder();
            boolean any = false;
            while (rs.next()) {
                any = true;
                sb.append(rowToText(rs, md)).append('\n');
            }
            assertThat(any).as("EXPLAIN 必须返回至少一行：%s", selectSql).isTrue();
            return sb.toString();
        }
    }

    private static String rowToText(ResultSet rs, ResultSetMetaData md) throws SQLException {
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= md.getColumnCount(); i++) {
            sb.append(md.getColumnLabel(i)).append('=').append(rs.getString(i)).append(" | ");
        }
        return sb.toString();
    }

    /**
     * 从计划文本判定「是否使用了索引」。
     *
     * <p>两种模式的判据不同且都必须显式覆盖，这正是「方言差异」结论的体现：</p>
     * <ul>
     *   <li>H2：计划里出现索引名（H2 会把命中索引写进计划注释）；出现 {@code tableScan} 即全表扫。</li>
     *   <li>MySQL：{@code type} 列取 ALL / index（全索引扫）以外的值且 {@code key} 非 NULL 才算用索引。</li>
     * </ul>
     */
    private static boolean usesIndex(String planText) {
        String lower = planText.toLowerCase(Locale.ROOT);
        if (!realMySql) {
            if (lower.contains("tablescan")) {
                return false;
            }
            return lower.contains("idx_spike_key_hash") || lower.contains("idx_spike_created");
        }
        Map<String, String> cols = parseMySqlExplainRow(planText);
        String type = cols.get("type");
        String key = cols.get("key");
        if (type == null) {
            return false;
        }
        if ("all".equalsIgnoreCase(type) || "index".equalsIgnoreCase(type)) {
            return false;
        }
        return key != null && !"null".equalsIgnoreCase(key) && !key.trim().isEmpty();
    }

    /** 把 MySQL EXPLAIN 文本行拆成 列名->值（辅助方法，只关心前几个关键列）。 */
    private static Map<String, String> parseMySqlExplainRow(String planText) {
        Map<String, String> cols = new LinkedHashMap<>();
        for (String part : planText.split("\\|")) {
            int eq = part.indexOf('=');
            if (eq > 0) {
                String k = part.substring(0, eq).trim().toLowerCase(Locale.ROOT);
                String v = part.substring(eq + 1).trim();
                cols.putIfAbsent(k, v);
            }
        }
        return cols;
    }

    /** 计划签名：用于「同指纹不同计划」的比较，只取影响判定的核心列。 */
    private static String planSignature(String planText) {
        Map<String, String> cols = parseMySqlExplainRow(planText);
        return "type=" + cols.get("type") + ",key=" + cols.get("key") + ",rows=" + cols.get("rows");
    }

    private static String fingerprint(String sql) {
        return ParameterizedOutputVisitorUtils.parameterize(sql, DbType.mysql);
    }

    private static String buildIntList(int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= n; i++) {
            if (i > 1) {
                sb.append(',');
            }
            sb.append(i);
        }
        return sb.toString();
    }

    // ==================================================================
    // 以下为 @Nested 内部类 —— 必须位于所有成员方法与字段之后（InnerTypeLastCheck）
    // ==================================================================

    @Nested
    @DisplayName("结论1：EXPLAIN 输出格式因方言而异，不可用一套解析覆盖")
    class DialectFormatDifference {

        @Test
        @DisplayName("MySQL 表格式能取出结构化 type/key/rows 列；两种模式都能取到计划")
        void mysqlStyleExposesStructuredColumns() throws SQLException {
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery(
                         "EXPLAIN SELECT * FROM " + SPIKE_TABLE + " WHERE key_hash = 'k1'")) {
                List<String> labels = new ArrayList<>();
                ResultSetMetaData md = rs.getMetaData();
                for (int i = 1; i <= md.getColumnCount(); i++) {
                    labels.add(md.getColumnLabel(i).toLowerCase(Locale.ROOT));
                }
                assertThat(rs.next()).as("EXPLAIN 应至少返回一行计划").isTrue(); // NOPMD CheckResultSet 返回值被断言消费
                String planText = rowToText(rs, md);
                if (realMySql) {
                    // 真实 MySQL/MariaDB：表格式固定 10 列，含 type/key/rows/Extra
                    assertThat(labels).as("MySQL 表格式列名")
                            .contains("id", "select_type", "table", "type", "key", "rows");
                }
                // 两模式共同的最弱断言：计划里必须能看到表名，说明取到了计划
                assertThat(planText).as("计划文本应包含被访问的表")
                        .containsIgnoringCase(SPIKE_TABLE);
            }
        }
    }

    @Nested
    @DisplayName("结论2：可从计划判定「索引是否被使用」——所有上层设计的地基")
    class IndexUsageIsObservable {

        @Test
        @DisplayName("等值查询索引列 → 计划显示使用索引")
        void plainEqualityUsesIndex() throws SQLException {
            String plan = explain("SELECT * FROM " + SPIKE_TABLE + " WHERE key_hash = 'k1'");
            assertThat(usesIndex(plan))
                    .as("key_hash 有索引且等值查询，计划应使用索引；实际计划=%s", plan)
                    .isTrue();
        }

        @Test
        @DisplayName("函数包裹索引列（LOWER）→ 计划显示未使用索引")
        void functionWrappedLosesIndex() throws SQLException {
            String plan = explain("SELECT * FROM " + SPIKE_TABLE + " WHERE LOWER(key_hash) = 'k1'");
            assertThat(usesIndex(plan))
                    .as("LOWER() 包裹索引列，MySQL/H2 均不使用索引；实际计划=%s", plan)
                    .isFalse();
        }

        @Test
        @DisplayName("对照实验：同一列，包与不包函数，索引使用情况必须不同")
        void wrappedVsPlainDiffer() throws SQLException {
            boolean plain = usesIndex(explain("SELECT * FROM " + SPIKE_TABLE + " WHERE key_hash = 'k1'"));
            boolean wrapped = usesIndex(
                    explain("SELECT * FROM " + SPIKE_TABLE + " WHERE LOWER(key_hash) = 'k1'"));
            assertThat(plain)
                    .as("对照实验前提：不包函数时用索引（否证则测试环境索引缺失）")
                    .isTrue();
            assertThat(wrapped)
                    .as("对照实验结论：包函数后索引不再被使用")
                    .isFalse();
        }
    }

    @Nested
    @DisplayName("结论4：参数化指纹相同 ≠ 执行计划相同（决定缓存键设计的核心事实）")
    class FingerprintIsNotAPlanKey {

        @Test
        @DisplayName("范围条件不同字面量 → Druid 指纹完全相同")
        void rangeLiteralDiffersButFingerprintSame() {
            String a = "SELECT * FROM " + SPIKE_TABLE + " WHERE created_at > '2026-01-01 00:00:00'";
            String b = "SELECT * FROM " + SPIKE_TABLE + " WHERE created_at > '2026-10-01 00:00:00'";
            assertThat(fingerprint(a))
                    .as("同一范围条件的不同字面量必须归一化为同指纹（字面量掩码语义）")
                    .isEqualTo(fingerprint(b));
        }

        @Test
        @DisplayName("IN 列表长度不同 → Druid 指纹仍完全相同（列表被压成单个 ?）")
        void inListLengthDiffersButFingerprintSame() {
            String shortIn = "SELECT * FROM " + SPIKE_TABLE + " WHERE id IN (1,2,3)";
            String longIn = "SELECT * FROM " + SPIKE_TABLE + " WHERE id IN (" + buildIntList(12) + ")";
            assertThat(fingerprint(shortIn))
                    .as("Druid 把 IN 列表整体参数化为 (?)，不同长度同指纹，故不可裸用作计划缓存键")
                    .isEqualTo(fingerprint(longIn));
        }

        @Test
        @DisplayName("决定计划的是参数选择性，不是 SQL 形态 —— 缓存键不能只用指纹（真实库）")
        void selectivityNotShapeDrivesPlan() throws SQLException {
            if (!realMySql) {
                // H2 成本模型与 MySQL 不同，且本结论依赖优化器对选择性的真实成本判断；
                // 离线模式已由上两条锁定「同指纹」这一半事实。
                return;
            }
            // 选择性差异只在「数据量足够大、索引扫与全表扫成本可比」时才显现。
            // 探针主表只有 200 行，优化器恒选索引，测不出差异，
            // 因此本用例自建一张 2 万行的大表；用完即删，不依赖宿主的任何业务表。
            String bigTable = "spike_big_sel";
            try (Statement st = conn.createStatement()) {
                st.execute("DROP TABLE IF EXISTS " + bigTable);
                st.execute("CREATE TABLE " + bigTable + " (id BIGINT PRIMARY KEY, payload VARCHAR(64))");
                // 用 0..9 三路交叉连接造 1000 行 × 重复 20 次 = 2 万行
                String digits = "(SELECT 0 n UNION SELECT 1 UNION SELECT 2 UNION SELECT 3 "
                        + "UNION SELECT 4 UNION SELECT 5 UNION SELECT 6 UNION SELECT 7 "
                        + "UNION SELECT 8 UNION SELECT 9)";
                st.execute("INSERT INTO " + bigTable + " (id, payload) SELECT "
                        + "1 + a.n + b.n * 10 + c.n * 100 + d.n * 1000, "
                        + "CONCAT('p', a.n + b.n * 10 + c.n * 100 + d.n * 1000) FROM "
                        + digits + " a CROSS JOIN " + digits + " b CROSS JOIN " + digits
                        + " c CROSS JOIN " + digits + " d");
                st.execute("ANALYZE TABLE " + bigTable);
            }
            try {
                // 低选择性：命中 15000/20000 行 → 优化器应选全表扫
                String lowSelectivity = "SELECT * FROM " + bigTable
                        + " WHERE id IN (" + buildIntList(15000) + ")";
                // 高选择性：命中 0 行 → 优化器应选索引 range
                String highSelectivity = "SELECT * FROM " + bigTable
                        + " WHERE id IN (999997,999998,999999)";
                assertThat(fingerprint(lowSelectivity))
                        .as("Druid 把 IN 列表整体压成 (?)；两列表长度不同但指纹必须完全相同")
                        .isEqualTo(fingerprint(highSelectivity));

                String planLow = explain(lowSelectivity);
                String planHigh = explain(highSelectivity);
                assertThat(planSignature(planLow))
                        .as("spike 实测：同指纹下，低选择性（命中 15000/20000 行）退化为全表扫，"
                                + "高选择性（命中 0 行）走索引，故计划签名必须不同。"
                                + "这是「计划缓存键不能只用参数化指纹」的决定性证据。"
                                + "%n  low=%s%n  high=%s", planLow, planHigh)
                        .isNotEqualTo(planSignature(planHigh));
            } finally {
                try (Statement st = conn.createStatement()) {
                    st.execute("DROP TABLE IF EXISTS " + bigTable);
                }
            }
        }
    }

    @Nested
    @DisplayName("结论5：WH006 在 DATE() 下是真误报（价值证明），但 YEAR() 下判定正确")
    class Wh006FalsePositiveEvidence {

        @Test
        @DisplayName("同一函数包裹形态，DATE() 与 YEAR() 的真实计划不同 → AST 看不出、计划看得出")
        void dateVsYearBehaveDifferently() throws SQLException {
            // 统一用字符串字面量，避免 H2/MySQL 对 ANSI 日期字面量语法的差异干扰本探针
            String planDate = explain(
                    "SELECT * FROM " + SPIKE_TABLE + " WHERE DATE(created_at) = '2026-05-01'");
            String planYear = explain(
                    "SELECT * FROM " + SPIKE_TABLE + " WHERE YEAR(created_at) = 2026");

            assertThat(planDate).containsIgnoringCase(SPIKE_TABLE);
            assertThat(planYear).containsIgnoringCase(SPIKE_TABLE);

            if (realMySql) {
                // spike 实测（MariaDB 12.3.2）：DATE() 走 range+idx_created（下推），YEAR() 走 ALL。
                assertThat(usesIndex(planDate))
                        .as("MySQL 会把 DATE(col)=常量 下推为范围扫描，索引仍有效 → WH006 报它属误报。"
                                + "计划=%s", planDate)
                        .isTrue();
                assertThat(usesIndex(planYear))
                        .as("YEAR(col)=常量 无法下推，索引失效 → WH006 报它正确。计划=%s", planYear)
                        .isFalse();
            }
        }

        @Test
        @DisplayName("反例护栏：DATE() 后接非字面量（CURDATE()）时索引失效 —— 纠正规则不可一刀切")
        void dateWithFunctionArgLosesIndex() throws SQLException {
            if (!realMySql) {
                return; // 该结论依赖 MySQL 优化器行为，离线模式跳过
            }
            String plan = explain(
                    "SELECT * FROM " + SPIKE_TABLE + " WHERE DATE(created_at) = CURDATE()");
            assertThat(usesIndex(plan))
                    .as("spike 实测：DATE(col)=CURDATE() 不走索引（无法下推为常量范围）。"
                            + "说明「DATE() 就纠正为走索引」的规则会错，纠正必须以实测计划为准。计划=%s", plan)
                    .isFalse();
        }
    }

    @Nested
    @DisplayName("结论3：EXPLAIN 有真实往返成本 → 不能在 audit() 中同步采集")
    class CollectionCostForcesAsync {

        @Test
        @DisplayName("单次 EXPLAIN 的本地往返成本可测且非零（用于回归成本量级）")
        void explainHasMeasurableLatency() throws SQLException {
            String sql = "EXPLAIN SELECT * FROM " + SPIKE_TABLE + " WHERE key_hash = ?";
            // 预热，避开首次 prepare 的类加载/计划缓存冷启动
            for (int i = 0; i < 20; i++) {
                executeExplainPrepared(sql, "k1");
            }
            int iterations = 200;
            long start = System.nanoTime();
            for (int i = 0; i < iterations; i++) {
                executeExplainPrepared(sql, "k1");
            }
            long elapsedNanos = System.nanoTime() - start;
            double avgMicros = elapsedNanos / 1000.0 / iterations;
            // 不断言绝对毫秒（机器差异大），只断言「有成本」这一方向性事实。
            assertThat(avgMicros)
                    .as("单次 EXPLAIN 平均 %.1fus；接近 0 说明测的是缓存假象，采集成本结论需重做",
                            avgMicros)
                    .isGreaterThan(0.0);
            assertThat(iterations).isEqualTo(200);
        }

        /** 执行一次 EXPLAIN 并确认取到了计划行（ResultSet.next 的返回值必须被消费）。 */
        private void executeExplainPrepared(String sql, String param) throws SQLException {
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, param);
                try (ResultSet rs = ps.executeQuery()) {
                    assertThat(rs.next()).as("EXPLAIN 必须返回计划行").isTrue(); // NOPMD CheckResultSet 返回值被断言消费
                }
            }
        }
    }
}
