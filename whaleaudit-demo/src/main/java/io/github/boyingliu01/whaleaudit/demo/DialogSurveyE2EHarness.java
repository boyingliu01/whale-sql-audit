package io.github.boyingliu01.whaleaudit.demo;

import com.alibaba.druid.DbType;
import com.alibaba.druid.filter.Filter;
import com.alibaba.druid.pool.DruidDataSource;
import com.alibaba.druid.wall.WallFilter;
import io.github.boyingliu01.whaleaudit.filter.WhaleAuditFilter;
import io.github.boyingliu01.whaleaudit.probe.DbTypeProbe;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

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
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;

/**
 * 场景 6：dialog-survey 真实 SQL 端到端验证（Path B）。
 *
 * <p>引擎级验证（RegressionCasesTest 纯字符串喂规则）之后，本场景把同一批
 * dialog-survey 真实 SQL 送进<b>真实 Druid 连接池 + whaleAudit filter 链</b>，
 * 验证生产拦截路径：</p>
 * <ul>
 *   <li>链路判定一致性：25 条真实 SQL 在链路上触发的规则 == 引擎级 expectRules
 *       （指标差量法收集，不受违规日志限流窗口影响）；</li>
 *   <li>双 JDBC 路径覆盖：带 {@code ?} 占位走 PreparedStatement（connection_prepareStatement
 *       回调，准备时即审计），其余走 Statement 直传（statement_execute 回调）；</li>
 *   <li>阻断语义：外部配置切 WH001=error + shadow=false，无 WHERE DELETE 被真实阻断
 *       （vendorCode=93001 / SQLState=WA001）；</li>
 *   <li>白名单逃生门端到端复验：{@code DELETE FROM "AuditLog"} 配白名单 {@code AuditLog}
 *       放行（引擎级引号归一化修复的链路级确认，走 RuleConfigLoader 真实配置加载路径，
 *       与引擎级测试 harness 的直接构造路径互为补位）；</li>
 *   <li>方言探测 fail-open：H2 PG 兼容模式按 PG 语义应答 version()（probe(postgresql)
 *       =MATCHED，配置自洽）；以 oracle 探测判 MISMATCHED 验证探测语义，探测结论不影响
 *       连接可用性（MISMATCHED 仅 ERROR 日志 + 指标，不拒绝连接）。</li>
 * </ul>
 *
 * <p>方言对齐：语料为 PostgreSQL 方言（dialog-survey = Prisma + PG），通过外部配置
 * 运行期覆盖 {@code whale.audit.dbtype=postgresql}，与引擎级套件2 同口径；wall 方言
 * 同步切 postgresql（{@code "AuditLog"} 在 mysql 方言下是字符串字面量，wall 会误判），
 * 场景结束恢复，不影响既有 5 场景。</p>
 *
 * <p>H2 PostgreSQL 兼容模式（application.yml MODE=PostgreSQL）下 {@code "引号"标识符}、
 * {@code ::date} 强转、布尔字面量均可执行；RETURNING / ON CONFLICT 不被 H2 支持，
 * 且 Druid 1.2.25 PG 方言的 wall 解析器同样不支持 RETURNING（prepare 阶段抛
 * "sql injection violation"）——两类执行异常均按 fail-open 容忍（审计判定发生在
 * 执行/wall 之前，不受影响；非审计异常由 {@link AuditBlockClassifier} 甄别）。
 * <b>生产提示</b>：真 PG + wall 同方言下 RETURNING 类 SQL 同样会被 Druid wall
 * 误拦，接入方需按 §4.1 归属矩阵评估 wall 开关或链序。</p>
 */
@Component
public class DialogSurveyE2EHarness {

    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(DialogSurveyE2EHarness.class);

    /** SQL 占位符（PreparedStatement 路径判别） */
    private static final char PLACEHOLDER = '?';
    /** String.indexOf 未找到返回值（避免 if 条件里的裸字面量） */
    private static final int NOT_FOUND = -1;

    private final DruidDataSource dataSource;
    private final WhaleAuditFilter filter;

    /** 非审计执行异常容忍计数（H2 PG 能力边界 / wall 方言限制，写进报告） */
    private int tolerated;

    public DialogSurveyE2EHarness(DruidDataSource dataSource) {
        this.dataSource = dataSource;
        this.filter = DemoHarnessSupport.whaleAuditFilter(dataSource);
    }

    // ---------------------------------------------------------------
    // 语料：dialog-survey 真实 SQL（源 whaleaudit-core 测试区
    // regression/dialog-survey-realistic.properties，引擎级 25/25 MATCH）
    // expectRules 与引擎级 expectRules 逐条一致，链路判定以此对照
    // ---------------------------------------------------------------


    private static final List<Case> CASES = buildCases();

    private static List<Case> buildCases() {
        List<Case> list = new ArrayList<Case>();
        list.add(new Case("i01", "INSERT INTO \"Interview\" (\"id\", \"userId\", \"templateId\", \"planId\", \"status\", \"currentQuestion\", \"followupCount\", \"maxFollowups\", \"version\", \"sendStatus\", \"createdAt\", \"updatedAt\", \"nudgeCount\") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, ?) RETURNING \"id\"", "", "访谈创建（Prisma INSERT + RETURNING）"));
        list.add(new Case("i02", "SELECT \"id\", \"userId\", \"templateId\", \"planId\", \"status\", \"currentQuestion\", \"followupCount\", \"maxFollowups\", \"version\", \"sendStatus\", \"sentAt\", \"sendError\", \"startedAt\", \"completedAt\", \"reportPath\", \"createdAt\", \"updatedAt\", \"nudgeCount\" FROM \"Interview\" WHERE \"id\" = ?", "", "按主键查访谈"));
        list.add(new Case("i03", "SELECT \"id\", \"status\", \"createdAt\" FROM \"Interview\" WHERE \"userId\" = ? ORDER BY \"createdAt\" DESC LIMIT ? OFFSET ?", "", "用户访谈列表分页（绑定分页不判 WH005）"));
        list.add(new Case("i04", "UPDATE \"Interview\" SET \"status\" = ?, \"version\" = ?, \"updatedAt\" = CURRENT_TIMESTAMP WHERE \"id\" = ? AND \"version\" = ?", "", "乐观锁状态迁移"));
        list.add(new Case("i05", "UPDATE \"Interview\" SET \"status\" = ?, \"updatedAt\" = CURRENT_TIMESTAMP WHERE \"id\" = ? AND \"status\" IN ('PENDING', 'WAITING')", "", "受限状态迁移"));
        list.add(new Case("i06", "SELECT \"id\", \"userId\", \"status\" FROM \"Interview\" ORDER BY \"createdAt\" LIMIT 20 OFFSET 20000", "WH005", "管理端深分页（字面量 offset）"));
        list.add(new Case("i07", "SELECT \"id\" FROM \"Interview\" WHERE \"createdAt\"::date = '2026-10-12'", "", "按日筛选（::date 强转不算函数包裹）"));
        list.add(new Case("i08", "SELECT \"id\" FROM \"Interview\" WHERE \"status\" = 'ACTIVE' OR \"sendStatus\" = 'FAILED'", "WH008", "OR 条件筛选"));
        list.add(new Case("m01", "INSERT INTO \"Message\" (\"id\", \"interviewId\", \"role\", \"content\", \"createdAt\") VALUES (?, ?, ?, ?, CURRENT_TIMESTAMP)", "", "追加对话消息"));
        list.add(new Case("m02", "DELETE FROM \"Message\" WHERE \"interviewId\" = ?", "", "按访谈清理消息"));
        list.add(new Case("r01", "SELECT \"id\", \"questionId\", \"content\", \"isFollowup\", \"followupDepth\" FROM \"Response\" WHERE \"interviewId\" = ? ORDER BY \"createdAt\"", "", "拉取答题记录"));
        list.add(new Case("r02", "SELECT \"id\", \"content\" FROM \"Response\" WHERE \"content\" LIKE '%satisfied'", "WH004", "后缀模糊匹配（前导通配）"));
        list.add(new Case("t01", "SELECT * FROM \"Template\" WHERE \"status\" = 'PUBLISHED' ORDER BY \"createdAt\" DESC", "WH002", "管理端模板列表裸 SELECT *"));
        list.add(new Case("t02", "SELECT \"id\", \"name\", \"description\", \"content\", \"dimensions\", \"analysisConfig\", \"version\", \"status\" FROM \"Template\" WHERE \"status\" = 'PUBLISHED' ORDER BY \"createdAt\" DESC", "", "显式列写法（合规样板）"));
        list.add(new Case("p01", "UPDATE \"InterviewPlan\" SET \"sentCount\" = \"sentCount\" + 1, \"updatedAt\" = CURRENT_TIMESTAMP WHERE \"id\" = ?", "", "计划发送计数自增"));
        list.add(new Case("b01", "SELECT \"sentiment\", COUNT(*) FROM \"AnalysisReport\" WHERE \"interviewId\" IN (SELECT \"id\" FROM \"Interview\" WHERE \"planId\" = ?) GROUP BY \"sentiment\"", "WH007", "批量报告聚合（IN 子查询）"));
        list.add(new Case("b02", "SELECT \"i\".\"id\", \"i\".\"status\", \"t\".\"name\" FROM \"Interview\" \"i\" JOIN \"Template\" \"t\" ON \"i\".\"templateId\" = \"t\".\"id\" WHERE \"i\".\"planId\" = ?", "", "报告视图 JOIN（显式 ON）"));
        list.add(new Case("b03", "SELECT * FROM \"BatchAnalysisReport\" WHERE \"planId\" = ? AND \"status\" = 'COMPLETED' ORDER BY \"createdAt\" DESC", "WH002", "批量报告列表裸 SELECT *"));
        list.add(new Case("f01", "SELECT \"id\", \"interviewId\", \"errorType\" FROM \"AnalysisFailure\" WHERE \"retried\" = false AND \"retryCount\" < 3", "", "失败重试捞取（PG 布尔字面量）"));
        list.add(new Case("f02", "INSERT INTO \"AnalysisFailure\" (\"id\", \"interviewId\", \"errorType\", \"errorMessage\", \"createdAt\", \"retried\", \"retryCount\") VALUES (?, ?, ?, ?, CURRENT_TIMESTAMP, false, 0) ON CONFLICT (\"interviewId\", \"errorType\") DO UPDATE SET \"retryCount\" = \"AnalysisFailure\".\"retryCount\" + 1", "", "失败记录 upsert（ON CONFLICT）"));
        list.add(new Case("ar01", "INSERT INTO \"AnalysisReport\" (\"id\", \"interviewId\", \"content\", \"sentiment\", \"createdAt\") VALUES (?, ?, ?, ?, CURRENT_TIMESTAMP)", "", "分析报告落库"));
        list.add(new Case("k01", "SELECT \"id\", \"keyHash\", \"role\" FROM \"ApiKey\" WHERE \"keyHash\" = ? AND \"revoked\" = false", "", "API Key 鉴权查询"));
        list.add(new Case("k02", "UPDATE \"ApiKey\" SET \"revoked\" = true WHERE \"id\" = ?", "", "吊销 API Key"));
        list.add(new Case("u01", "SELECT \"id\" FROM \"ApiKey\" WHERE LOWER(\"keyHash\") = ?", "WH006", "大小写不敏感哈希查询（函数包裹列）"));
        list.add(new Case("a01", "DELETE FROM \"AuditLog\" WHERE \"expiresAt\" < CURRENT_TIMESTAMP", "", "AuditLog TTL 清理"));
        return list;
    }

    // ---------------------------------------------------------------
    // 场景 6 主流程
    // ---------------------------------------------------------------

    public void runScenario() throws Exception {
        StringBuilder report = buildHeader();

        tolerated = 0; // 重放安全：runner（上下文加载）与测试方法可能各跑一遍
        initSchema();

        // 外部配置：方言对齐 postgresql + WH008 开 warn（classpath 默认 off，
        // 引擎级语料 i08 预期 WH008 命中，链路同口径才可比）
        DemoHarnessSupport.writeConfig("whale.audit.dbtype=postgresql",
                "whale.audit.rule.WH008.level=warn",
                "whale.audit.rule.WH008.enabled=true");
        WallFilter wall = findWallFilter();
        String wallDbTypeBefore = wall == null ? null : wall.getDbType();
        try {
            filter.reload();
            if (wall != null) {
                wall.setDbType(DbType.postgresql);
            }

            int consistent = runAllCases(report);

            // ---- 附加断言 1：阻断语义（WH001=error + shadow=false）----
            assertBlocking(report);

            // ---- 附加断言 2：白名单逃生门端到端复验 ----
            assertWhitelistPassThrough(report);

            // ---- 附加断言 3：方言探测 fail-open 边界 ----
            assertProbeFailOpen(report);

            writeReport(report);
            LOG.info("[demo] PASS | 场景6 dialog-survey 端到端：{} 条链路判定与引擎级一致", consistent);
        } finally {
            if (wall != null && wallDbTypeBefore != null) {
                wall.setDbType(wallDbTypeBefore);
            }
            DemoHarnessSupport.clearConfig(filter);
        }
    }

    /** 报告抬头（标题 + 分隔线）。 */
    private static StringBuilder buildHeader() {
        StringBuilder report = new StringBuilder();
        report.append("dialog-survey 真实 SQL 端到端验证报告（Druid filter 链，dbType=postgresql 外部覆盖）\n");
        report.append("================================================================\n\n");
        return report;
    }

    /**
     * 逐条重放语料并与引擎级期望比对，把每条的结论追加进报告。
     *
     * <p>抽出来是为了让 {@code runScenario} 只剩「配置 → 重放 → 断言 → 收尾」四步。
     * 比对语义不变：{@code fired.equals(c.expectRules)} 精确集合相等（多触发与漏触发都是失败），
     * 断言失败即抛出，不会「先记完报告再报错」。</p>
     *
     * @param report 报告累积
     * @return 一致的语料条数
     */
    private int runAllCases(StringBuilder report) throws Exception {
        int consistent = 0;
        for (Case c : CASES) {
            Set<String> fired = executeAndCollect(c);
            boolean match = fired.equals(c.expectRules);
            if (match) {
                consistent++;
            }
            report.append(String.format("[%s] %-5s | fired=%-18s | expect=%-18s | %s%n",
                    match ? "MATCH" : "MISMATCH", c.id, fired, c.expectRules, c.desc));
            assertThat(fired)
                    .as("场景6 %s：链路触发规则应与引擎级 expectRules 一致（%s）", c.id, c.desc)
                    .isEqualTo(c.expectRules);
        }
        report.append(String.format("%n汇总: 总计 %d | 一致 %d | 偏差 %d%n",
                CASES.size(), consistent, CASES.size() - consistent));
        report.append(String.format("非审计执行异常容忍: %d 条（H2 PG 能力边界/wall 方言限制，审计判定不受影响）%n",
                tolerated));
        return consistent;
    }

    /** 执行单条语料并用指标差量收集链路触发的规则（指标硬计数，不受日志限流影响）。
     *  violationCounts 键格式为 ruleId|LEVEL（如 WH002|WARN），归一化取 ruleId。 */
    @SuppressFBWarnings(value = {"SQL_INJECTION_JDBC", "SQL_PREPARED_STATEMENT_GENERATED_FROM_NONCONSTANT_STRING"}, justification = "demo 语料为预置 SQL 常量，无外部输入；固定 SQL 串常量，无外部输入")
    private Set<String> executeAndCollect(Case c) throws SQLException {
        Map<String, Long> before = snapshot();
        executeTolerant(c.sql);
        Map<String, Long> after = snapshot();
        Set<String> fired = new TreeSet<String>();
        for (Map.Entry<String, Long> e : after.entrySet()) {
            long delta = e.getValue() - before.getOrDefault(e.getKey(), 0L);
            if (delta > 0) {
                fired.add(ruleIdOf(e.getKey()));
            }
        }
        return fired;
    }

    /** "WH002|WARN" → "WH002" */
    private static String ruleIdOf(String key) {
        int bar = key.indexOf('|');
        return bar == NOT_FOUND ? key : key.substring(0, bar);
    }

    private Map<String, Long> snapshot() {
        return new LinkedHashMap<String, Long>(filter.getMetrics().getViolationCounts());
    }

    /** 带 ? 走 PreparedStatement 路径，其余 Statement 直传；非审计异常一律容忍。
     *
     *  <p>容忍范围覆盖 prepare 阶段：wall 在 connection_prepareStatement 回调里
     *  以自己的方言解析 SQL，Druid PG 方言不支持的构造（RETURNING / ON CONFLICT）
     *  会被 wall 判 "sql injection violation" 抛出——审计判定发生在 wall 之前
     *  （链序 stat,whaleAudit,wall），指标已计数，此处按 fail-open 容忍即可。
     *  与 WhaleAuditDemoHarness.executeTolerant 的 catch 口径一致。</p> */
    @SuppressFBWarnings(value = "SQL_INJECTION_JDBC", justification = "demo 语料为预置 SQL 常量，无外部输入")
    private void executeTolerant(String sql) throws SQLException {
        try (Connection conn = dataSource.getConnection()) {
            executeOn(conn, sql);
        } catch (SQLException e) {
            tolerate(e, sql);
        }
    }

    /**
     * 在给定连接上执行一条探针 SQL：含 {@code ?} 占位符时走 PreparedStatement 并逐个绑定，
     * 否则走普通 Statement。
     *
     * <p>抽出来只为压下 {@code executeTolerant} 的嵌套深度（原本是
     * try → if/else → try → for）。语义不变：占位符判定与绑定值都不变，
     * 异常仍向上抛给 {@code executeTolerant} 的 catch 交给 {@code tolerate()} 决定
     * 是「预期内的审计阻断」还是「链路异常」。</p>
     *
     * @param conn 连接
     * @param sql  探针 SQL
     * @throws SQLException 执行失败
     */
    @SuppressFBWarnings(value = "SQL_INJECTION_JDBC", justification = "demo 语料为预置 SQL 常量，无外部输入")
    private static void executeOn(Connection conn, String sql) throws SQLException {
        if (sql.indexOf(PLACEHOLDER) != NOT_FOUND) {
            executePrepared(conn, sql);
            return;
        }
        try (Statement st = conn.createStatement()) {
            st.execute(sql);
        }
    }

    /** 占位符路径：逐个绑定探针值后执行。 */
    @SuppressFBWarnings(value = {"SQL_INJECTION_JDBC", "SQL_PREPARED_STATEMENT_GENERATED_FROM_NONCONSTANT_STRING"}, justification = "demo 语料为预置 SQL 常量，无外部输入")
    private static void executePrepared(Connection conn, String sql) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 1; i <= countPlaceholders(sql); i++) {
                ps.setString(i, "e2e-probe");
            }
            ps.execute();
        }
    }

    @SuppressFBWarnings(value = "CRLF_INJECTION_LOGS", justification = "CRLF_INJECTION_LOGS 日志实参为内部状态/配置值/异常消息，非外部不可信输入，无日志注入面")
    private void tolerate(SQLException e, String sql) throws SQLException {
        if (AuditBlockClassifier.isAuditBlock(e)) {
            // 本批语料在 warn/off 口径下不应被阻断；出现即链路异常
            throw new AssertionError("场景6：语料 SQL 被审计阻断（预期 warn 口径放行）: " + sql, e);
        }
        tolerated++;
        if (LOG.isDebugEnabled()) {
            LOG.debug("[demo] 场景6 容忍非审计执行异常（H2 PG 能力边界/wall 方言限制）: {}", e.getMessage());
        }
    }

    private static int countPlaceholders(String sql) {
        int n = 0;
        for (int i = 0; i < sql.length(); i++) {
            if (sql.charAt(i) == PLACEHOLDER) {
                n++;
            }
        }
        return n;
    }

    // ---------------------------------------------------------------
    // 附加断言 1：WH001=error + shadow=false → 真实阻断（93001/WA001）
    // ---------------------------------------------------------------

    private void assertBlocking(StringBuilder report) throws Exception {
        long blockedBefore = filter.getMetrics().getBlockedCount();
        DemoHarnessSupport.writeConfig("whale.audit.dbtype=postgresql",
                "whale.audit.rule.WH001.level=error",
                "whale.audit.rule.WH001.shadow=false",
                "whale.audit.shadow=false");
        try {
            filter.reload();
            try (Connection conn = dataSource.getConnection(); Statement st = conn.createStatement()) {
                try {
                    st.executeUpdate("DELETE FROM \"AuditLog\"");
                    throw new AssertionError("场景6 阻断断言：WH001=error 应阻断无 WHERE 的 DELETE");
                } catch (SQLException expected) {
                    assertThat(AuditBlockClassifier.isAuditBlock(expected)).isTrue();
                    assertThat(expected.getErrorCode()).isEqualTo(WhaleAuditFilter.BLOCK_VENDOR_CODE);
                    assertThat(expected.getSQLState()).isEqualTo("WA001");
                    assertThat(expected.getMessage()).contains("WH001");
                }
            }
            assertThat(filter.getMetrics().getBlockedCount()).isEqualTo(blockedBefore + 1);
            report.append("\n[阻断断言] WH001=error+shadow=false：无 WHERE DELETE 被阻断（93001/WA001），blocked +1\n");
        } finally {
            DemoHarnessSupport.clearConfig(filter);
        }
    }

    // ---------------------------------------------------------------
    // 附加断言 2：白名单逃生门端到端复验（引号修复的链路确认）
    // ---------------------------------------------------------------

    private void assertWhitelistPassThrough(StringBuilder report) throws Exception {
        // 白名单条目不带引号；SQL 标识符带引号（Druid PG 方言提取带引号表名）——
        // 引擎级已修（RuleConfig 构造器归一化），此处走真实配置加载路径复验
        DemoHarnessSupport.writeConfig("whale.audit.dbtype=postgresql",
                "whale.audit.rule.WH001.level=error",
                "whale.audit.rule.WH001.shadow=false",
                "whale.audit.shadow=false",
                "whale.audit.rule.WH001.tableWhitelist=AuditLog");
        try {
            filter.reload();
            try (Connection conn = dataSource.getConnection(); Statement st = conn.createStatement()) {
                st.executeUpdate("DELETE FROM \"AuditLog\""); // 白名单放行：不抛审计阻断
            }
            report.append("[白名单断言] DELETE FROM \"AuditLog\" + 白名单 AuditLog：放行（逃生门端到端生效）\n");
        } finally {
            DemoHarnessSupport.clearConfig(filter);
        }
    }

    /** H2 PG 兼容模式建最小 schema：带引号标识符（对齐 Prisma 生成风格），仅阻断/白名单断言需要真实表 */
    private void initSchema() throws SQLException {
        try (Connection conn = dataSource.getConnection(); Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS \"AuditLog\" ("
                    + "\"id\" VARCHAR(64) PRIMARY KEY, "
                    + "\"action\" VARCHAR(64), "
                    + "\"entityType\" VARCHAR(64), "
                    + "\"entityId\" VARCHAR(64), "
                    + "\"userId\" VARCHAR(64), "
                    + "\"details\" TEXT, "
                    + "\"ipAddress\" VARCHAR(64), "
                    + "\"createdAt\" TIMESTAMP, "
                    + "\"expiresAt\" TIMESTAMP)");
        }
    }

    // ---------------------------------------------------------------
    // 附加断言 3：方言探测 fail-open 边界（H2 PG 兼容模式的探测语义）
    // ---------------------------------------------------------------

    /** 附加断言 3：方言探测语义与 fail-open 边界。
     *
     *  <p>两个确定性断言：①H2 的 PostgreSQL 兼容模式按 PG 语义应答
     *  {@code SELECT version()}（返回串含 postgre 字样），probe(postgresql)
     *  判 MATCHED——场景 6 的方言配置与底层自洽；②以 oracle 探测判
     *  MISMATCHED——验证探测对配错方言的识别能力。探测结论（含不匹配）
     *  不影响连接可用性：探测后同一连接 {@code SELECT 1} 正常即 fail-open
     *  的端到端证明（MISMATCHED 仅 ERROR 日志 + 指标，不拒绝连接）。</p>
     *
     *  <p>直接对真实连接显式探测（filter 首连 probeOnce 只触发一次、时机
     *  不可控，这里显式复验探测语义本身）。</p> */
    private void assertProbeFailOpen(StringBuilder report) throws SQLException {
        DbTypeProbe probe = new DbTypeProbe();
        DbTypeProbe.ProbeResult pgResult;
        DbTypeProbe.ProbeResult oracleResult;
        try (Connection conn = dataSource.getConnection()) {
            pgResult = probe.probe(conn, DbType.postgresql);
            oracleResult = probe.probe(conn, DbType.oracle);
            // fail-open 证明：探测（含 MISMATCHED 结论）不影响连接可用性
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery("SELECT 1")) {
                assertThat(rs.next()).as("场景6：探测后连接应仍可用").isTrue(); // NOPMD CheckResultSet mock 的 ResultSet 无游标语义
                assertThat(rs.getInt(1)).isEqualTo(1);
            }
        }
        report.append(String.format(
                "[探测断言] H2(PG兼容模式) 底层：probe(postgresql)=%s / product=%s（H2 按 PG 语义应答 version()，配置自洽）；probe(oracle)=%s（配错方言判不匹配）%n",
                pgResult.getStatus(), pgResult.getProductName(), oracleResult.getStatus()));
        report.append("[探测断言] 探测结论（含 MISMATCHED）不影响连接可用性：SELECT 1 正常（fail-open）\n");
        assertThat(pgResult.getStatus())
                .as("场景6：H2 PG 兼容模式应答 version() 含 postgre 字样，probe(postgresql) 应判 MATCHED")
                .isEqualTo(DbTypeProbe.Status.MATCHED);
        assertThat(oracleResult.getStatus())
                .as("场景6：H2(PG模式) 配 oracle 应判 MISMATCHED（探测语义）")
                .isEqualTo(DbTypeProbe.Status.MISMATCHED);
    }

    // ---------------------------------------------------------------
    // 基础设施
    // ---------------------------------------------------------------

    private WallFilter findWallFilter() {
        for (Filter f : dataSource.getProxyFilters()) {
            if (f instanceof WallFilter) {
                return (WallFilter) f;
            }
        }
        return null;
    }

    private void writeReport(StringBuilder report) throws IOException {
        Path out = java.nio.file.Paths.get("target/dialog-survey-e2e-report.txt");
        if (Files.notExists(out.getParent())) {
            Files.createDirectories(out.getParent());
        }
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
    }

    // ---------- 嵌套类型（置于类末尾以满足 InnerTypeLast；Java 前向引用无需前置声明） ----------

    private static final class Case {
        final String id;
        final String sql;
        final Set<String> expectRules;
        final String desc;

        Case(String id, String sql, String expectRules, String desc) {
            this.id = id;
            this.sql = sql;
            this.expectRules = expectRules.isEmpty()
                    ? Collections.<String>emptySet()
                    : new TreeSet<String>(Arrays.asList(expectRules.split(",")));
            this.desc = desc;
        }
    }
}
