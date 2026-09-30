package com.hj.whaleaudit.demo;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.alibaba.druid.pool.DruidDataSource;
import com.hj.whaleaudit.filter.WhaleAuditFilter;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 4 场景可重放演示 harness（设计 §7 断言清单，CI 可跑）。
 *
 * <ul>
 *   <li>场景 1 warn 日志 → 断言 whale.audit.violation 输出含 ruleId/指纹字段；</li>
 *   <li>场景 2 error 阻断 → 断言 SQLException vendorCode=93001 &amp; SQLState=WA001
 *       &amp; 消息含规则 ID（外部配置文件运行期切换 WH001=error + shadow=false）；</li>
 *   <li>场景 3 解析失败放行 → 断言业务正常返回 + whale.audit.parse WARN 限流 1 条；</li>
 *   <li>场景 4 配置外部覆盖 → 断言外部文件覆盖 classpath 默认级别生效（含恢复）。</li>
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

    private final DruidDataSource dataSource;
    private final WhaleAuditFilter filter;
    private final AtomicLong seq = new AtomicLong(System.currentTimeMillis());
    private final AtomicLong tableCounter = new AtomicLong();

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
        if (only.isEmpty() || only.contains("scenario1")) {
            scenario1WarnLogFields();
        }
        if (only.isEmpty() || only.contains("scenario2")) {
            scenario2ErrorBlockVendorCode();
        }
        if (only.isEmpty() || only.contains("scenario3")) {
            scenario3ParseFailFailsOpen();
        }
        if (only.isEmpty() || only.contains("scenario4")) {
            scenario4ExternalOverrideLevel();
        }
    }

    // ---------------------------------------------------------------
    // 场景 1：warn 日志字段完整性（WH002 裸 SELECT *，classpath 默认 warn）
    // ---------------------------------------------------------------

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

    public void scenario2ErrorBlockVendorCode() throws Exception {
        long blockedBefore = filter.getMetrics().getBlockedCount();
        writeExternalConfig("whale.audit.rule.WH001.level=error",
                            "whale.audit.shadow=false");
        try {
            filter.reload(); // 热加载外部覆盖：WH001 warn→error（§4.1：wall owner 的逃生门演示）

            try (Connection conn = dataSource.getConnection(); Statement st = conn.createStatement()) {
                try {
                    st.executeUpdate("DELETE FROM whale_demo_t"); // 无 WHERE
                    throw new AssertionError("场景2：WH001=error + shadow=false 应阻断无 WHERE 的 DELETE");
                } catch (SQLException expected) {
                    // ===== 应用侧示例 catch 块：区分审计阻断与 DB 故障 =====
                    if (!AuditBlockClassifier.isAuditBlock(expected)) {
                        throw new AssertionError("场景2：异常不是审计阻断（非 93001/WA001）: "
                                + expected.getMessage(), expected);
                    }
                    assertThat(expected.getErrorCode()).as("vendorCode").isEqualTo(93001);
                    assertThat(expected.getSQLState()).as("SQLState").isEqualTo("WA001");
                    assertThat(expected.getMessage()).as("消息含规则 ID").contains("WH001");
                    assertThat(expected.getMessage()).as("消息含指纹").contains("fingerprint=");
                    System.out.println("[demo] 场景2 捕获审计阻断（按 vendorCode/SQLState 识别，"
                            + "不走 DB 故障重试/告警链路）: " + firstLine(expected.getMessage()));
                }
            }
            assertThat(filter.getMetrics().getBlockedCount())
                    .as("场景2：blocked 指标 +1")
                    .isEqualTo(blockedBefore + 1);
            pass("场景2 error 阻断：vendorCode=93001 & SQLState=WA001 & 消息含 WH001，blocked 指标同步");
        } finally {
            clearExternalConfig(); // 恢复 classpath 默认（WH001=warn 观测、shadow 出厂默认 true）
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
            sb.append((char) ('a' + (int) (n % 26)));
            n /= 26;
        } while (n > 0);
        return sb.toString();
    }

    private void query(String sql) throws SQLException {
        try (Connection conn = dataSource.getConnection(); Statement st = conn.createStatement()) {
            try (ResultSet rs = st.executeQuery(sql)) {
                while (rs.next()) {
                    // 消费结果
                }
            }
        }
    }

    private int queryScalar(String sql) throws SQLException {
        try (Connection conn = dataSource.getConnection(); Statement st = conn.createStatement()) {
            try (ResultSet rs = st.executeQuery(sql)) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    /** 执行可能失败的 SQL：非审计阻断的异常全部容忍（场景 3 只关心审计器放行） */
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
        Path file = Files.createTempFile("whale-audit-demo-override-", ".properties");
        StringBuilder sb = new StringBuilder();
        for (String line : lines) {
            sb.append(line).append('\n');
        }
        Files.write(file, sb.toString().getBytes(StandardCharsets.UTF_8));
        System.setProperty(com.hj.whaleaudit.config.RuleConfigLoader.SYS_PROP_CONFIG_PATH,
                file.toAbsolutePath().toString());
    }

    private void clearExternalConfig() throws IOException {
        Path file = null;
        String path = System.getProperty(com.hj.whaleaudit.config.RuleConfigLoader.SYS_PROP_CONFIG_PATH);
        if (path != null) {
            file = java.nio.file.Paths.get(path);
        }
        System.clearProperty(com.hj.whaleaudit.config.RuleConfigLoader.SYS_PROP_CONFIG_PATH);
        filter.reload();
        if (file != null) {
            Files.deleteIfExists(file);
        }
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

    private static ILoggingEvent first(List<ILoggingEvent> events, String ruleId) {
        for (ILoggingEvent e : events) {
            if (e.getFormattedMessage().contains("ruleId=" + ruleId)) {
                return e;
            }
        }
        throw new AssertionError("未找到 ruleId=" + ruleId + " 的违规日志: "
                + Arrays.toString(events.toArray()));
    }

    private static void pass(String msg) {
        System.out.println("[demo] PASS | " + msg);
    }

    private static String firstLine(String s) {
        int idx = s.indexOf('\n');
        return idx < 0 ? s : s.substring(0, idx);
    }
}
