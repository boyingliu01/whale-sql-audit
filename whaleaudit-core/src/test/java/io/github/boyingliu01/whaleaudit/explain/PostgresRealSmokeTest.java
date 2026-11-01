package io.github.boyingliu01.whaleaudit.explain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;

/**
 * 真实 PostgreSQL 闭环冒烟（AC-026，{@code pg-real} profile）。
 *
 * <h3>一、它证明什么</h3>
 * <p>单测用的是固定夹具，证明的是<b>解析逻辑</b>；本类连到<b>真的 PostgreSQL</b>，
 * 走的是和生产代码完全相同的链路：</p>
 * <blockquote>
 * JDBC → {@code EXPLAIN (FORMAT JSON)} → {@link PostgresExplainPlanParser}
 * → {@link PgPlanJsonParser} → {@link PostgresPlanNormalizer}
 * → {@link PlanResult} → {@link PlanCorroborator}（WH006 佐证）/ {@link PlanRuleEvaluator}（WH009）
 * </blockquote>
 * <p>因此它能回答「PG 真实计划形状是否仍落在我们的映射口径内」——
 * 这正是 M2-A 单测无法回答的那一半（单测的夹具是<b>我们自己造的</b>，
 * 它证明解析器读得懂那份 JSON，不证明 PG 会产出那种 JSON）。</p>
 *
 * <h3>二、运行口径（AC-026）</h3>
 * <ul>
 *   <li><b>默认构建（profile 未激活）</b>：{@code WHALEAUDIT_PG_URL} 未设置 →
 *       整类跳过，原因串固定含 {@code SKIPPED_NO_PG_URL}。
 *       默认 mvn verify 既不需要外部 PG，也不需要 PG 驱动。</li>
 *   <li><b>真实库模式</b>：{@code WHALEAUDIT_PG_URL} 非空 →
 *       连接串从环境变量读；<b>连接或认证失败一律让测试失败</b>，
 *       绝不静默跳过（静默跳过会让「PG 侧契约对不上」这件事在 CI 上永远看不见）。</li>
 * </ul>
 *
 * <h3>三、为什么在目标库里建临时表而不是复用业务表</h3>
 * <p>冒烟必须能在<b>任意</b>实例上跑（宿主表名、数据量、索引一概未知），
 * 又不能碰宿主的数据。故自建一张<b>会话级临时表</b>：连接断开即消失，
 * 不留残留、不删宿主任何对象。行数取 2 万，使全表扫描的估算行数稳定为正、
 * 且足以让优化器在「等值命中」与「函数包裹」两种查询上给出不同计划。</p>
 *
 * <h3>四、本类不做什么</h3>
 * <p>本类只验「采集 → 解析 → 判定」这一段纯逻辑闭环，
 * <b>不</b>验采集层的连接借还、超时、熔断与失败分类（那是 M2-C 的
 * {@code PlanCollectorPgTest} 的职责）。两条链路分开验，失败时才知道问题出在哪一段。</p>
 */
@DisplayName("真实 PostgreSQL 采集→解析→判定闭环冒烟（pg-real）")
class PostgresRealSmokeTest { // NOPMD UseUtilityClass JUnit 测试类须可实例化且非 final，PMD 对测试类固有误报

    /** 连接串环境变量名。空白/未设置即跳过（SKIPPED_NO_PG_URL）。 */
    static final String URL_ENV = "WHALEAUDIT_PG_URL";

    /** 冒烟临时表名（会话级，不落入宿主 schema）。 */
    private static final String TABLE = "whaleaudit_pg_smoke";

    /** 冒烟表行数：足以让「全表扫描」与「索引定位」两种计划稳定分化。 */
    private static final int ROWS = 20000;

    private static final String CREATE_TABLE =
            "CREATE TEMP TABLE " + TABLE + " (id bigint NOT NULL, payload text)";

    private static final String INSERT_ROWS =
            "INSERT INTO " + TABLE + " SELECT g, 'p' || g FROM generate_series(1, " + ROWS + ") g";

    private static final String CREATE_ID_INDEX =
            "CREATE INDEX " + TABLE + "_id_idx ON " + TABLE + " (id)";

    private static final String CREATE_PAYLOAD_INDEX =
            "CREATE INDEX " + TABLE + "_payload_idx ON " + TABLE + " (payload)";

    private static final String ANALYZE_TABLE = "ANALYZE " + TABLE;

    /** 等值命中索引列：真实 PG 会走索引定位（Index Cond 存在）→ 索引有效。 */
    private static final String EXPLAIN_INDEXED =
            "EXPLAIN (FORMAT JSON) SELECT id FROM " + TABLE + " WHERE id = 42";

    /**
     * 函数包裹索引列：{@code upper(payload)} 无法用 payload 上的普通 btree 索引，
     * 真实 PG 必走全表扫描 → 索引无效。这正是 WH006 判定的真实场景。
     */
    private static final String EXPLAIN_FUNCTION_WRAPPED =
            "EXPLAIN (FORMAT JSON) SELECT id FROM " + TABLE + " WHERE upper(payload) = 'p42'";

    private static Connection connection;

    /** 未提供连接串时置位：各用例据此跳过（而不是让整类被中止、报告里看不到跳过）。 */
    private static boolean skipped;

    /** 跳过原因（含 {@code SKIPPED_NO_PG_URL}），直接进测试报告。 */
    private static String skipReason;

    // ------------------------------------------------------------------
    // 生命周期
    // ------------------------------------------------------------------

    @BeforeAll
    static void connectAndPrepare() {
        String url = resolveUrl();
        if (url == null) {
            skipped = true;
            skipReason = "SKIPPED_NO_PG_URL: 环境变量 " + URL_ENV + " 未设置或为空白，跳过真实 PostgreSQL 冒烟";
            return;
        }
        requireJdbcDriver(url);
        try {
            connection = DriverManager.getConnection(url);
        } catch (SQLException e) {
            // 不吞异常、不跳过：URL 已给出却连不上，说明环境或契约出了问题，必须让构建红。
            throw new AssertionError("已设置 " + URL_ENV + " 但连接真实 PostgreSQL 失败"
                    + "（连接/认证失败必须让测试失败，不得静默跳过）: " + e.getMessage(), e);
        }
        try {
            prepareSmokeTable();
        } catch (SQLException e) {
            throw new AssertionError("准备冒烟临时表失败: " + e.getMessage(), e);
        }
    }

    @AfterAll
    static void closeConnection() throws SQLException {
        if (connection != null) {
            connection.close();
        }
    }

    /**
     * 无外部 PG 时跳过本用例。
     *
     * <p>刻意放在<b>方法内</b>而不是 {@code @BeforeAll}：{@code @BeforeAll} 里的假设会让整类被中止，
     * 测试报告里表现为「0 个用例」，看不出「因为没有 PG 所以跳过」，
     * 也就无法区分「跳过」与「这个类根本没被执行」。</p>
     */
    private static void assumeRealPgAvailable() {
        assumeTrue(!skipped, skipReason);
    }

    // ------------------------------------------------------------------
    // 用例
    // ------------------------------------------------------------------

    @Test
    @DisplayName("真实采集 → JSON 解析 → 归一化：函数包裹列 → 全表扫描 + 索引无效")
    void functionWrappedColumnYieldsFullScan() throws SQLException {
        assumeRealPgAvailable();
        PlanResult plan = explain(EXPLAIN_FUNCTION_WRAPPED);

        assertThat(plan.accessType())
                .as("真实 PG 的 Seq Scan 必须映射为 AccessType.ALL")
                .isEqualTo(PlanResult.AccessType.ALL);
        assertThat(plan.indexUsage())
                .as("存在 Seq Scan 时按保守口径判 NONE（不得降级 WH006）")
                .isEqualTo(PlanResult.IndexUsage.NONE);
        assertThat(plan.estimatedRows())
                .as("全表扫描必须带出正数估算行数，否则 WH009 永不触发")
                .isPositive();
        assertThat(plan.usedKey()).as("无有效索引时不得有 usedKey").isNull();
    }

    @Test
    @DisplayName("WH006 佐证闭环：索引定位可降级，全表扫描保持原级别")
    void wh006CorroborationClosesOnRealPlans() throws SQLException {
        assumeRealPgAvailable();
        PlanCorroborator corroborator = new PlanCorroborator(true, null);

        PlanResult indexed = explain(EXPLAIN_INDEXED);
        assertThat(indexed.indexUsage())
                .as("等值命中索引列 → 真实 PG 计划应含 Index Cond → 索引有效")
                .isEqualTo(PlanResult.IndexUsage.EFFECTIVE);
        assertThat(indexed.usedKey())
                .as("有效索引名应作为佐证证据保留")
                .isEqualTo(TABLE + "_id_idx");
        assertThat(corroborator.judge(evidence(indexed)).downgradable())
                .as("计划确认索引有效 → WH006 判定失效，可降级")
                .isTrue();

        PlanResult wrapped = explain(EXPLAIN_FUNCTION_WRAPPED);
        assertThat(corroborator.judge(evidence(wrapped)).downgradable())
                .as("计划显示全表扫描 → WH006 判定成立，不得降级")
                .isFalse();
        assertThat(corroborator.judge(evidence(wrapped)).evidence())
                .as("佐证串只含计划元数据，不得回显 SQL 字面量")
                .doesNotContain("p42");
    }

    @Test
    @DisplayName("WH009 判定闭环：全表扫描且超阈值才告警")
    void wh009RuleClosesOnRealPlan() throws SQLException {
        assumeRealPgAvailable();
        PlanResult plan = explain(EXPLAIN_FUNCTION_WRAPPED);
        PlanEvidence evidence = evidence(plan);

        assertThat(new PlanRuleEvaluator(1L).evaluate(evidence).violated())
                .as("全表扫描且估算行数 >= 阈值 → WH009 告警")
                .isTrue();
        assertThat(new PlanRuleEvaluator(plan.estimatedRows() + 1L).evaluate(evidence).violated())
                .as("估算行数低于阈值 → WH009 不告警")
                .isFalse();
    }

    // ------------------------------------------------------------------
    // 辅助
    // ------------------------------------------------------------------

    /**
     * 连接串解析：空白一律视为「未提供」。
     *
     * <p>刻意把「未设置」与「只有空白」归为同一件事：环境变量被误设为空串是常见事故，
     * 若把它当成有效 URL，用户会看到一条连接串解析错误，而不是「你其实没提供地址」。</p>
     *
     * @return 去除首尾空白后的连接串；未提供时返回 null
     */
    static String resolveUrl() {
        return resolveUrl(System.getenv(URL_ENV));
    }

    /**
     * 连接串解析（可注入版本，便于断言「空白即跳过」的契约）。
     *
     * @param raw 原始环境变量值，可为 null
     * @return 去除首尾空白后的连接串；null 或空白返回 null
     */
    static String resolveUrl(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /** 缺驱动时给出可操作的诊断，而不是让 DriverManager 抛一句无上下文的报错。 */
    private static void requireJdbcDriver(String url) {
        try {
            DriverManager.getDriver(url);
        } catch (SQLException noDriver) {
            throw new IllegalStateException(
                    "已设置 " + URL_ENV + " 但 classpath 上没有 PostgreSQL JDBC 驱动。"
                    + "真实库冒烟请用 pg-real profile："
                    + "mvn -pl whaleaudit-core test -Ppg-real -Dtest=PostgresRealSmokeTest",
                    noDriver);
        }
    }

    /** 建冒烟临时表：两个普通 btree 索引 + ANALYZE，让计划形状可预期。 */
    private static void prepareSmokeTable() throws SQLException {
        try (Statement st = connection.createStatement()) {
            st.execute(CREATE_TABLE);
            st.execute(INSERT_ROWS);
            st.execute(CREATE_ID_INDEX);
            st.execute(CREATE_PAYLOAD_INDEX);
            st.execute(ANALYZE_TABLE);
        }
    }

    /**
     * 执行一条 EXPLAIN 并解析成计划结论。
     *
     * @param explainStatement 完整的 {@code EXPLAIN (FORMAT JSON) ...} 语句（编译期常量）
     * @return 解析出的计划结论
     */
    @SuppressFBWarnings(value = "SQL_INJECTION_JDBC",
            justification = "语句实参只有两个编译期常量（EXPLAIN_INDEXED / EXPLAIN_FUNCTION_WRAPPED），"
                    + "运行期唯一的外部输入是连接串，它不进 SQL 文本，无注入面")
    private static PlanResult explain(String explainStatement) throws SQLException {
        try (Statement st = connection.createStatement();
             ResultSet rs = st.executeQuery(explainStatement)) {
            return parsePlan(rs);
        }
    }

    /** 取当前行的计划结论（行定位留在采集层，本类只读当前行）。 */
    private static PlanResult parsePlan(ResultSet rs) throws SQLException {
        boolean hasRow = rs.next(); // NOPMD CheckResultSet 返回值被断言消费
        assertThat(hasRow).as("EXPLAIN (FORMAT JSON) 必须返回一行计划").isTrue();
        return new PostgresExplainPlanParser().parse(rs);
    }

    /** 造一条计划证据（时间戳与摘要在本冒烟里不参与判定）。 */
    private static PlanEvidence evidence(PlanResult plan) {
        return new PlanEvidence(plan, 0L, "sha256:pg-real-smoke", 1);
    }
}
