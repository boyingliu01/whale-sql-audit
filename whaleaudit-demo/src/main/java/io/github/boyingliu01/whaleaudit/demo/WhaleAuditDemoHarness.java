package io.github.boyingliu01.whaleaudit.demo;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.alibaba.druid.pool.DruidDataSource;
import io.github.boyingliu01.whaleaudit.api.RuleGovernance;
import io.github.boyingliu01.whaleaudit.api.ViolationLevel;
import io.github.boyingliu01.whaleaudit.filter.WhaleAuditFilter;
import io.github.boyingliu01.whaleaudit.governance.GovernanceController;
import io.github.boyingliu01.whaleaudit.governance.RuleGovernanceStatus;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 5 场景可重放演示 harness（设计 §7 断言清单，CI 可跑）。
 *
 * <ul>
 *   <li>场景 1 warn 日志 → 断言 whale.audit.violation 输出含 ruleId/指纹字段；</li>
 *   <li>场景 2 error 阻断 → 断言 SQLException vendorCode=93001 &amp; SQLState=WA001
 *       &amp; 消息含规则 ID（外部配置文件运行期切换 WH001=error + shadow=false）；</li>
 *   <li>场景 3 解析失败放行 → 断言业务正常返回 + whale.audit.parse WARN 限流 1 条；</li>
 *   <li>场景 4 配置外部覆盖 → 断言外部文件覆盖 classpath 默认级别生效（含恢复）；</li>
 *   <li>场景 5 分阶段治理端到端 → 先告警（baseline 封顶 ERROR→WARN 不阻断）→
 *       按类型归并（rollup + 基线增量）→ 运行期逐类型提升 enforced（真实阻断）→
 *       回退 baseline（恢复告警态），全程经 GovernanceController 热操作。</li>
 * </ul>
 *
 * <p><b>可重放</b>：每个场景独立 attach/detach 日志 appender、独立恢复配置状态；
 * 违规日志按模板指纹限流（5 分钟窗口）且指纹参数化会掩码字面量，故 SELECT * 类
 * 样本使用每次调用唯一的表名（临时建表）保证指纹唯一，重放不受限流窗口影响；
 * 解析失败样本按原始 SQL 哈希限流，追加唯一序号即可。断言失败抛 AssertionError →
 * Spring Boot 进程退出码非 0。</p>
 */
@Component
public class WhaleAuditDemoHarness {
    /** 字母表大小：把序号映射成 a–z 的短后缀（如 a、b、…、z、aa）。 */
    private static final int ALPHABET_SIZE = 26;


    /**
     * 全部合法场景名（命令行参数白名单，含由 {@link DialogSurveyE2EHarness} 承载的场景 6
     * 与由 {@link PostgresDialectDemoHarness} 承载的场景 7）。
     *
     * <p>启动参数校验以此为准：未知场景名必须 fail-fast，不得静默跳过——否则拼错参数
     * 会「一个场景都没跑却打印全部通过」，比直接报错危险得多。</p>
     */
    static final List<String> KNOWN_SCENARIOS = Arrays.asList(
            "scenario1", "scenario2", "scenario3", "scenario4", "scenario5", "scenario6", "scenario7");

    // 文件内已 import ch.qos.logback.classic.Logger（日志 appender 场景用），SLF4J Logger 用全限定名区分
    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(WhaleAuditDemoHarness.class);

    private final DruidDataSource dataSource;
    private final WhaleAuditFilter filter;
    private final AtomicLong seq = new AtomicLong(System.currentTimeMillis());
    private final AtomicLong tableCounter = new AtomicLong();

    /** 构造期校验 fail-fast：filter 缺失时抛异常属于演示 harness 的合法快速失败路径 */
    @SuppressFBWarnings(value = "CT_CONSTRUCTOR_THROW",
            justification = "构造期校验，快速失败")
    public WhaleAuditDemoHarness(DruidDataSource dataSource) {
        this.dataSource = dataSource;
        WhaleAuditFilter f = null;
        for (com.alibaba.druid.filter.Filter x : dataSource.getProxyFilters()) {
            if (x instanceof WhaleAuditFilter) {
                f = (WhaleAuditFilter) x;
                break;
            }
        }
        if (f == null) {
            throw new IllegalStateException("whaleAudit filter 不在 Druid filter 链中，检查 filters= 配置");
        }
        this.filter = f;
    }

    /** 全部场景（可传子集如 ["scenario2"] 选择性重放） */
    public void runAll(List<String> only) throws Exception {
        initSchema();
        if (shouldRun(only, "scenario1")) {
            scenario1WarnLogFields();
        }
        if (shouldRun(only, "scenario2")) {
            scenario2ErrorBlockVendorCode();
        }
        if (shouldRun(only, "scenario3")) {
            scenario3ParseFailFailsOpen();
        }
        if (shouldRun(only, "scenario4")) {
            scenario4ExternalOverrideLevel();
        }
        if (shouldRun(only, "scenario5")) {
            scenario5GovernanceRollout();
        }
    }

    /** 场景分派判断：未指定子集时全部重放 */
    private static boolean shouldRun(List<String> only, String scenario) {
        return only.isEmpty() || only.contains(scenario);
    }

    // ---------------------------------------------------------------
    // 场景 1：warn 日志字段完整性（WH002 裸 SELECT *，classpath 默认 warn）
    // ---------------------------------------------------------------

    @SuppressFBWarnings(value = {"SQL_INJECTION_JDBC", "SQL_NONCONSTANT_STRING_PASSED_TO_EXECUTE"}, justification = "demo 语料为预置 SQL 常量，无外部输入；固定 SQL 串常量，无外部输入")
    public void scenario1WarnLogFields() throws Exception {
        ListAppender<ILoggingEvent> appender = attach("whale.audit.violation");
        try {
            String table = uniqueTable("s1");
            String sql = "SELECT * FROM " + table + " WHERE id = 1";
            query(sql); // 放行执行（warn 只记日志不阻断）

            assertThat(appender.list).as("场景1：whale.audit.violation 应有 WH002 违规日志").isNotEmpty();
            ILoggingEvent event = first(appender.list, "WH002");
            assertThat(event.getLevel()).isEqualTo(Level.WARN);
            String msg = event.getFormattedMessage();
            assertThat(msg).as("ruleId 字段").contains("ruleId=WH002");
            assertThat(msg).as("level 字段").contains("level=WARN");
            assertThat(msg).as("指纹字段（filter 层补齐）").contains("fingerprint=\"");
            assertThat(msg).doesNotContain("fingerprint=\"null\"");
            assertThat(msg).as("指纹为参数化输出").contains("SELECT");
            pass("场景1 warn 日志：ruleId/level/参数化指纹字段完整，SQL 未被阻断");
        } finally {
            detach(appender, "whale.audit.violation");
        }
    }

    // ---------------------------------------------------------------
    // 场景 2：error 阻断（外部配置运行期切换 WH001=error + shadow=false）
    // ---------------------------------------------------------------

    @SuppressFBWarnings(value = "CRLF_INJECTION_LOGS", justification = "CRLF_INJECTION_LOGS 日志实参为内部状态/配置值/异常消息，非外部不可信输入，无日志注入面")
    public void scenario2ErrorBlockVendorCode() throws Exception {
        long blockedBefore = filter.getMetrics().getBlockedCount();
        writeExternalConfig("whale.audit.rule.WH001.level=error",
                            "whale.audit.shadow=false");
        try {
            filter.reload(); // 热加载外部覆盖：WH001 warn→error（§4.1：wall owner 的逃生门演示）
            assertBlockedByAudit();
            assertThat(filter.getMetrics().getBlockedCount())
                    .as("场景2：blocked 指标 +1")
                    .isEqualTo(blockedBefore + 1);
            pass("场景2 error 阻断：vendorCode=93001 & SQLState=WA001 & 消息含 WH001，blocked 指标同步");
        } finally {
            clearExternalConfig(); // 恢复 classpath 默认（WH001=warn 观测、shadow 出厂默认 true）
        }
    }

    /**
     * 期望被审计阻断：执行无 WHERE 的 DELETE，把抛出的 {@link SQLException} 当作
     * <b>「应用侧示例 catch 块」</b>逐项校验。
     *
     * <p>这段代码是给使用者抄的范本，所以它必须同时演示两件事：</p>
     * <ol>
     *   <li>如何用 {@link AuditBlockClassifier#isAuditBlock} 把「审计阻断」与真实 DB 故障
     *       区分开 —— 前者不该进入重试/告警链路，后者必须；</li>
     *   <li>阻断异常的三个可编程识别点：{@code vendorCode=93001}、{@code SQLState=WA001}、
     *       消息里的规则 ID 与指纹。</li>
     * </ol>
     *
     * <p>为什么结构是「执行后立刻抛 AssertionError」：如果 DELETE 居然成功了，
     * 说明阻断没生效，必须失败。{@code AssertionError} 不会被下面的
     * {@code catch (SQLException)} 误吞 —— 两者类型不相交
     * （注意这是与 {@code Error} 基类捕获的关键区别，不要改成 {@code catch (Throwable)}）。</p>
     */
    private void assertBlockedByAudit() throws SQLException {
        try (Connection conn = dataSource.getConnection(); Statement st = conn.createStatement()) {
            try {
                st.executeUpdate("DELETE FROM whale_demo_t"); // 无 WHERE
                throw new AssertionError("场景2：WH001=error + shadow=false 应阻断无 WHERE 的 DELETE");
            } catch (SQLException expected) {
                verifyAuditBlock(expected);
            }
        }
    }

    /** 阻断异常的三项识别点校验 + 日志留痕。 */
    private void verifyAuditBlock(SQLException expected) {
        if (!AuditBlockClassifier.isAuditBlock(expected)) {
            throw new AssertionError("场景2：异常不是审计阻断（非 93001/WA001）: "
                    + expected.getMessage(), expected);
        }
        assertThat(expected.getErrorCode()).as("vendorCode").isEqualTo(WhaleAuditFilter.BLOCK_VENDOR_CODE);
        assertThat(expected.getSQLState()).as("SQLState").isEqualTo("WA001");
        assertThat(expected.getMessage()).as("消息含规则 ID").contains("WH001");
        assertThat(expected.getMessage()).as("消息含指纹").contains("fingerprint=");
        if (LOG.isInfoEnabled()) {
            LOG.info("[demo] 场景2 捕获审计阻断（按 vendorCode/SQLState 识别，不走 DB 故障重试/告警链路）: {}",
                    firstLine(expected.getMessage()));
        }
    }

    // ---------------------------------------------------------------
    // 场景 3：解析失败 fail-open 放行 + whale.audit.parse WARN 限流 1 条
    // ---------------------------------------------------------------

    public void scenario3ParseFailFailsOpen() throws Exception {
        ListAppender<ILoggingEvent> appender = attach("whale.audit.parse");
        try {
            // 唯一序号保证负缓存/限流键每次重放都是新的
            String sql = "BEGIN whaleaudit_parsefail_" + seq.incrementAndGet() + "(1); END;";

            // 第一次：解析失败 → 放行（交给下游；H2/wall 报的非审计异常可接受）
            executeTolerant(sql);
            assertThat(appender.list).as("场景3：whale.audit.parse 首报 1 条").hasSize(1);
            assertThat(appender.list.get(0).getLevel()).isEqualTo(Level.WARN);
            assertThat(appender.list.get(0).getFormattedMessage()).contains("parse-fail");

            // 第二次同 SQL：负缓存命中，不再解析；限流窗口内日志仍只 1 条
            executeTolerant(sql);
            assertThat(appender.list).as("场景3：同模板 5 分钟窗口限流 1 条").hasSize(1);

            // 业务正常返回（fail-open：审计器自身语义异常不影响业务）
            assertThat(queryScalar("SELECT 1")).isEqualTo(1);
            pass("场景3 解析失败放行：业务正常返回，whale.audit.parse WARN 限流 1 条（含负缓存命中）");
        } finally {
            detach(appender, "whale.audit.parse");
        }
    }

    // ---------------------------------------------------------------
    // 场景 4：配置外部覆盖（外部文件覆盖 classpath 默认级别，含恢复验证）
    // ---------------------------------------------------------------

    @SuppressFBWarnings(value = {"SQL_INJECTION_JDBC", "SQL_NONCONSTANT_STRING_PASSED_TO_EXECUTE"}, justification = "demo 语料为预置 SQL 常量，无外部输入；固定 SQL 串常量，无外部输入")
    public void scenario4ExternalOverrideLevel() throws Exception {
        ListAppender<ILoggingEvent> appender = attach("whale.audit.violation");
        try {
            // 基线：classpath 默认 WH002=warn 生效（唯一表名 → 唯一指纹，不受限流影响）
            query("SELECT * FROM " + uniqueTable("s4a") + " WHERE id = 1");
            assertThat(appender.list).as("场景4：classpath 默认 WH002=warn").hasSize(1);

            // 外部文件覆盖为 off + 热加载
            writeExternalConfig("whale.audit.rule.WH002.level=off");
            filter.reload();
            query("SELECT * FROM " + uniqueTable("s4b") + " WHERE id = 1");
            assertThat(appender.list).as("场景4：外部覆盖 off 后无新违规日志").hasSize(1);

            // 恢复后再查：warn 重新生效（证明是配置驱动而非缓存残留）
            clearExternalConfig();
            query("SELECT * FROM " + uniqueTable("s4c") + " WHERE id = 1");
            assertThat(appender.list).as("场景4：恢复后 WH002=warn 重新生效").hasSize(2);
            pass("场景4 配置外部覆盖：外部文件覆盖 classpath 默认级别生效，恢复后失效");
        } finally {
            clearExternalConfig();
            detach(appender, "whale.audit.violation");
        }
    }

    // ---------------------------------------------------------------
    // 场景 5：分阶段治理端到端（先告警 → 归并 → 逐类型提升阻断 → 回退）
    // ---------------------------------------------------------------

    @SuppressFBWarnings(value = "CRLF_INJECTION_LOGS", justification = "CRLF_INJECTION_LOGS 日志实参为内部状态/配置值/异常消息，非外部不可信输入，无日志注入面")
    public void scenario5GovernanceRollout() throws Exception {
        GovernanceController gc = filter.getGovernanceController();
        assertThat(gc).as("场景5：治理控制器应已随 filter 初始化").isNotNull();
        long blockedBefore = filter.getMetrics().getBlockedCount();

        // 外部配置：治理 baseline + WH001=error + shadow=false（治理封顶使 ERROR→WARN 先告警）
        writeExternalConfig("whale.audit.governance.mode=baseline",
                            "whale.audit.rule.WH001.level=error",
                            "whale.audit.shadow=false");
        try {
            filter.reload();
            long warnBefore = warnCount("WH001");
            step1WarnOnly(gc, blockedBefore, warnBefore);
            step2RollupByType(gc);
            long blockedAfterEnforce = step4Enforce(gc, blockedBefore);
            stepRestoreBaseline(gc, blockedAfterEnforce, warnBefore);
        } finally {
            // 恢复 classpath 默认（mode=off 治理关闭，行为与 v0.1 一致）
            clearExternalConfig();
        }
    }

    /**
     * 第①步：<b>先告警</b>——baseline 模式把 ERROR 封顶为 WARN，error 规则不阻断。
     *
     * <p>这一步是整个治理功能的行为基线：若封顶失效，DELETE 会被直接阻断，
     * 业务在「只想观察」的阶段就被打断。</p>
     */
    private void step1WarnOnly(GovernanceController gc, long blockedBefore, long warnBefore) throws Exception {
        executeDelete(); // 不抛异常
        assertThat(filter.getMetrics().getBlockedCount())
                .as("场景5①：baseline 先告警不阻断").isEqualTo(blockedBefore);
        assertThat(warnCount("WH001")).as("场景5①：封顶后计 WH001|WARN").isEqualTo(warnBefore + 1);
        RuleGovernanceStatus s1 = gc.getRollup().getStatus("WH001");
        assertThat(s1.getGovernancePhase()).as("阶段").isEqualTo(RuleGovernance.BASELINE.name());
        assertThat(s1.getConfiguredLevel()).as("配置级别").isEqualTo(ViolationLevel.ERROR);
        assertThat(s1.getEffectiveLevel()).as("有效级别（封顶）").isEqualTo(ViolationLevel.WARN);
        pass("场景5① 先告警：WH001 配置 ERROR 被治理封顶为 WARN，DELETE 未阻断，按 WARN 计数");
    }

    /**
     * 第②步：<b>按类型归并</b>——拍基线后增量如实反映新增。
     *
     * <p>「cleared」的语义是「基线后没有新增」，不是「计数归零」；这里正反两面都断言，
     * 是因为只测「有新增 → 未清零」会漏掉「基线一拍就清零」这种误实现。</p>
     */
    private void step2RollupByType(GovernanceController gc) throws Exception {
        gc.captureBaseline();
        RuleGovernanceStatus s2 = gc.getRollup().getStatus("WH001");
        assertThat(s2.getIncrementSinceBaseline()).as("基线后增量为 0").isEqualTo(0L);
        assertThat(s2.getCleared()).as("基线后已清零").isTrue();
        executeDelete();
        RuleGovernanceStatus s3 = gc.getRollup().getStatus("WH001");
        assertThat(s3.getCurrentWarn()).as("归并总数").isEqualTo(s2.getCurrentWarn() + 1);
        assertThat(s3.getIncrementSinceBaseline()).as("基线后新增 1 条 → 增量 1").isEqualTo(1L);
        assertThat(s3.getCleared()).as("有新增 → 未清零").isFalse();
        if (LOG.isInfoEnabled()) {
            LOG.info("[demo] 场景5② 治理 rollup 报告:\n{}", gc.getGovernanceRollupReport());
        }
        pass("场景5② 按类型归并：rollup 总数/基线增量/cleared 判定符合预期");
    }

    /**
     * 第④步：<b>按类型打开阻断</b>——运行期提升 enforced（热生效）。
     *
     * <p>这里刻意的「先执行再抛 AssertionError」结构：若 DELETE 没有被阻断，
     * 说明治理提升没生效，必须报错。注意 {@code AssertionError} 在 try 块内抛出，
     * 它不会被下面的 {@code catch (SQLException)} 误吞 —— 两者类型不相交。</p>
     *
     * @return 提升后的阻断计数（供后续步骤断言「不再增长」）
     */
    private long step4Enforce(GovernanceController gc, long blockedBefore) throws Exception {
        gc.setRuleGovernance("WH001", "enforced");
        assertThat(gc.getRuleGovernance("WH001")).isEqualTo("enforced");
        try (Connection conn = dataSource.getConnection(); Statement st = conn.createStatement()) {
            try {
                st.executeUpdate("DELETE FROM whale_demo_t");
                throw new AssertionError("场景5④：提升 enforced 后应真实阻断无 WHERE 的 DELETE");
            } catch (SQLException expected) {
                if (!AuditBlockClassifier.isAuditBlock(expected)) {
                    throw new AssertionError("场景5④：异常不是审计阻断（非 93001/WA001）: "
                            + expected.getMessage(), expected);
                }
                assertThat(expected.getErrorCode()).as("vendorCode").isEqualTo(WhaleAuditFilter.BLOCK_VENDOR_CODE);
                assertThat(expected.getSQLState()).as("SQLState").isEqualTo("WA001");
                assertThat(expected.getMessage()).as("消息含规则 ID").contains("WH001");
            }
        }
        long blockedAfter = blockedBefore + 1;
        assertThat(filter.getMetrics().getBlockedCount())
                .as("场景5④：blocked 指标 +1").isEqualTo(blockedAfter);
        pass("场景5④ 打开阻断：WH001 运行期提升 enforced，DELETE 被真实阻断（93001/WA001）");
        return blockedAfter;
    }

    /**
     * 回退通道：enforced → baseline 恢复告警态（S3，无需重启）。
     *
     * <p>回退能力是治理能被采纳的前提——运维必须相信「打开阻断」是可逆的，
     * 否则没人敢在真实库上提升任何规则。</p>
     */
    private void stepRestoreBaseline(GovernanceController gc, long blockedAfterEnforce, long warnBefore)
            throws Exception {
        gc.setRuleGovernance("WH001", "baseline");
        executeDelete(); // 不再阻断
        assertThat(filter.getMetrics().getBlockedCount())
                .as("场景5回退：阻断数不再增长").isEqualTo(blockedAfterEnforce);
        assertThat(warnCount("WH001")).as("回退后继续 WARN 计数").isGreaterThan(warnBefore + 1);
        pass("场景5Ⓡ 回退：enforced → baseline 热操作恢复告警态，业务恢复放行");
    }

    /** 执行一条「无 WHERE 的 DELETE」探针（WH001 的触发形态）。 */
    private void executeDelete() throws SQLException {
        try (Connection conn = dataSource.getConnection(); Statement st = conn.createStatement()) {
            st.executeUpdate("DELETE FROM whale_demo_t");
        }
    }

    private long warnCount(String ruleId) {
        Long v = filter.getMetrics().getViolationCounts().get(ruleId + "|WARN");
        return v == null ? 0L : v;
    }

    // ---------------------------------------------------------------
    // harness 基础设施
    // ---------------------------------------------------------------

    private void initSchema() throws SQLException {
        try (Connection conn = dataSource.getConnection(); Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS whale_demo_t "
                    + "(id INT PRIMARY KEY, name VARCHAR(32))");
        }
    }

    /**
     * 唯一临时表名 + 建表。指纹参数化会掩码字面量（重放同构 SQL 会被日志限流窗口
     * 抑制），用唯一表名让参数化指纹每次重放都不同；表名必须纯字母——
     * Druid 参数化会把标识符中数字起的尾部一并掩码（数字表名会跨重放归一成同一指纹）。
     */
    @SuppressFBWarnings(value = {"SQL_INJECTION_JDBC", "SQL_NONCONSTANT_STRING_PASSED_TO_EXECUTE"}, justification = "demo 语料为预置 SQL 常量，无外部输入；固定 SQL 串常量，无外部输入")
    private String uniqueTable(String tag) throws SQLException {
        String table = "wa_demo_" + tag + "_" + lettersOnly(tableCounter.getAndIncrement());
        try (Connection conn = dataSource.getConnection(); Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE " + table + " (id INT PRIMARY KEY, name VARCHAR(32))");
        }
        return table;
    }

    /** 计数器 → 纯字母串（26 进制小写），保证表名不含数字 */
    private static String lettersOnly(long n) {
        StringBuilder sb = new StringBuilder();
        do {
            sb.append((char) ('a' + (int) (n % ALPHABET_SIZE)));
            n /= ALPHABET_SIZE;
        } while (n > 0);
        return sb.toString();
    }

    @SuppressFBWarnings(value = "SQL_INJECTION_JDBC", justification = "demo 语料为预置 SQL 常量，无外部输入")
    private void query(String sql) throws SQLException {
        try (Connection conn = dataSource.getConnection(); Statement st = conn.createStatement()) {
            try (ResultSet rs = st.executeQuery(sql)) {
                // 逐行消费结果，确保查询真实执行（避免空循环体）
                int consumed = 0;
                while (rs.next()) {
                    consumed++;
                }
                LOG.debug("[demo] query 消费结果行数: {}", consumed);
            }
        }
    }

    @SuppressFBWarnings(value = "SQL_INJECTION_JDBC", justification = "demo 语料为预置 SQL 常量，无外部输入")
    private int queryScalar(String sql) throws SQLException {
        try (Connection conn = dataSource.getConnection(); Statement st = conn.createStatement()) {
            try (ResultSet rs = st.executeQuery(sql)) {
                // 先检查游标推进成功再取值，避免无结果行时返回错误数据
                if (!rs.next()) {
                    throw new SQLException("查询无结果行: " + sql);
                }
                return rs.getInt(1);
            }
        }
    }

    /** 执行可能失败的 SQL：非审计阻断的异常全部容忍（场景 3 只关心审计器放行） */
    @SuppressFBWarnings(value = "SQL_INJECTION_JDBC", justification = "demo 语料为预置 SQL 常量，无外部输入")
    private void executeTolerant(String sql) {
        try (Connection conn = dataSource.getConnection(); Statement st = conn.createStatement()) {
            st.execute(sql);
        } catch (SQLException e) {
            if (AuditBlockClassifier.isAuditBlock(e)) {
                throw new AssertionError("审计器不应阻断解析失败 SQL（fail-open）", e);
            }
            // H2 语法错 / wall 方言限制等：均证明审计器已放行
        }
    }

    private void writeExternalConfig(String... lines) throws IOException {
        DemoHarnessSupport.writeConfig(lines);
    }

    private void clearExternalConfig() throws IOException {
        DemoHarnessSupport.clearConfig(filter);
    }

    private static ListAppender<ILoggingEvent> attach(String loggerName) {
        Logger logger = (Logger) LoggerFactory.getLogger(loggerName);
        ListAppender<ILoggingEvent> appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        return appender;
    }

    private static void detach(ListAppender<ILoggingEvent> appender, String loggerName) {
        ((Logger) LoggerFactory.getLogger(loggerName)).detachAppender(appender);
    }

    @SuppressFBWarnings(value = "CRLF_INJECTION_LOGS", justification = "CRLF_INJECTION_LOGS 日志实参为内部状态/配置值/异常消息，非外部不可信输入，无日志注入面")
    private static ILoggingEvent first(List<ILoggingEvent> events, String ruleId) {
        for (ILoggingEvent e : events) {
            if (e.getFormattedMessage().contains("ruleId=" + ruleId)) {
                return e;
            }
        }
        throw new AssertionError("未找到 ruleId=" + ruleId + " 的违规日志: "
                + Arrays.toString(events.toArray()));
    }

    @SuppressFBWarnings(value = "CRLF_INJECTION_LOGS", justification = "CRLF_INJECTION_LOGS 日志实参为内部状态/配置值/异常消息，非外部不可信输入，无日志注入面")
    private static void pass(String msg) {
        LOG.info("[demo] PASS | {}", msg);
    }

    private static String firstLine(String s) {
        int idx = s.indexOf('\n');
        return idx < 0 ? s : s.substring(0, idx);
    }
}
