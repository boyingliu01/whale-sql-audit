package io.github.boyingliu01.whaleaudit.demo;

import com.alibaba.druid.pool.DruidDataSource;
import io.github.boyingliu01.whaleaudit.config.RuleConfigLoader;
import io.github.boyingliu01.whaleaudit.filter.WhaleAuditFilter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import javax.management.MBeanServer;
import javax.management.ObjectName;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;

/**
 * 场景 7：PostgreSQL 方言端到端（规则命中 + 执行计划采样）。
 *
 * <p>场景 1-5 验证的是「组件能力」（告警字段、阻断语义、配置覆盖、治理），
 * 场景 6 验证的是「真实业务 SQL（dialog-survey）在 PG 方言下的链路判定」。
 * 本场景补的是另一块：<b>PostgreSQL 作为一等公民方言的工程闭环</b> ——
 * 方言配置 → 规则命中 → 执行计划采集 → JMX 指标，三段在同一条链路上串起来。</p>
 *
 * <h3>一、为什么自建数据源而不是复用主数据源</h3>
 * <p>主数据源的方言是<b>外部配置覆盖</b>出来的（场景 6 临时切 postgresql 再恢复），
 * 而本场景要断言的是「数据源以 PG 方言<b>启动</b>」这一常态：包括
 * {@code whale.audit.dbtype} 在 Filter 初始化期就生效、以及计划采集的
 * EXPLAIN 前缀按方言选对。自建一个 PG 数据源（{@code ds="demo-pg"}）能让这些断言
 * 与场景 1-5 完全隔离——主数据源的指标、采样状态、规则级别都不受本场景影响，
 * 反过来也一样。</p>
 *
 * <h3>二、为什么不挂 wall</h3>
 * <p>按 §4.1 归属矩阵，「无 WHERE 的 UPDATE/DELETE」由 wall 的
 * {@code deleteWhereNoneCheck} 拥有；挂上 wall 会把 WH001 的样本提前拦掉，
 * 本场景就变成在测 wall 而非测 whaleAudit 的方言判定。wall 的 PG 方言行为
 * 由场景 6 覆盖。</p>
 *
 * <h3>三、计划采样在 H2 上只能证明「诚实失败」</h3>
 * <p>PG 的采集语句是 {@code EXPLAIN (FORMAT JSON) <sql>}，H2 的 PostgreSQL 兼容模式
 * <b>不支持</b>该语法（实测报语法错）。所以本场景断言的不是「采集成功」，而是：
 * 采样确实发生（{@code Sampled > 0}）、方言未被误判（{@code UnsupportedDialect == 0}）、
 * 每次采样都有明确结局（{@code Succeeded + Failed > 0}）、业务 SQL 照常成功（fail-open）。
 * 真实 PostgreSQL 上的成功路径见 {@code docs/验证清单-真实PG-2026-10-31.md}。</p>
 */
@Component
public class PostgresDialectDemoHarness {

    private static final Logger LOG = LoggerFactory.getLogger(PostgresDialectDemoHarness.class);

    /** PG 场景的数据源标识：与主数据源（demo）区分，JMX 按 ds 分组。 */
    private static final String DS_ID_PG = "demo-pg";

    /** 计划采样：同一指纹累计执行次数需超过采样阈值（默认 10），否则永远进不了采样队列。 */
    private static final int PLAN_REPEAT = 15;

    /** 采集是异步旁路：读 JMX 前最多等待的时长（毫秒）。 */
    private static final long PLAN_WAIT_MILLIS = 6000L;

    /** 等待期间的轮询间隔（毫秒）。 */
    private static final long PLAN_POLL_MILLIS = 150L;

    /** 规则命中语料：每条 SQL 对应一条 PG 方言下的规则结论。 */
    private static final List<Case> CASES = buildCases();

    /**
     * 语料构造。
     *
     * <p>SQL 全部是编译期常量，不含任何外部输入：WH004 必须用字面量 LIKE
     * （规则只判字面量模式串，占位符不参与检查），其余用 {@code ?} 绑定，
     * 以覆盖 PreparedStatement 与 Statement 两条 JDBC 路径。</p>
     */
    private static List<Case> buildCases() {
        List<Case> list = new ArrayList<Case>();
        list.add(new Case("pg.wh001.update", "UPDATE orders SET status = 0",
                new Object[0], "WH001", "全表 UPDATE（无 WHERE）"));
        list.add(new Case("pg.wh001.delete", "DELETE FROM orders",
                new Object[0], "WH001", "全表 DELETE（无 WHERE）"));
        list.add(new Case("pg.wh002.star", "SELECT * FROM orders",
                new Object[0], "WH002", "裸 SELECT *"));
        list.add(new Case("pg.wh004.like", "SELECT order_no FROM orders WHERE order_no LIKE '%NO1%'",
                new Object[0], "WH004", "LIKE 前置通配符（字面量）"));
        list.add(new Case("pg.wh005.page", "SELECT order_no FROM orders ORDER BY id LIMIT 20 OFFSET 10001",
                new Object[0], "WH005", "深分页（PG 写法 LIMIT ... OFFSET）"));
        list.add(new Case("pg.wh006.lower", "SELECT order_no FROM orders WHERE LOWER(order_no) = ?",
                new Object[]{"NO1"}, "WH006", "函数包裹 WHERE 列（PreparedStatement）"));
        list.add(new Case("pg.wh007.subquery",
                "SELECT order_no FROM orders WHERE user_id IN (SELECT id FROM users WHERE vip = 1)",
                new Object[0], "WH007", "IN 子查询"));
        list.add(new Case("pg.wh008.or", "SELECT order_no FROM orders WHERE user_id = ? OR status = ?",
                new Object[]{Integer.valueOf(1), Integer.valueOf(1)},
                "WH008", "OR 连接条件（默认 OFF，需显式打开）"));
        list.add(new Case("pg.clean.by-pk", "SELECT order_no FROM orders WHERE id = ?",
                new Object[]{Long.valueOf(1L)}, "", "按主键查询（合规对照，必须零告警）"));
        return list;
    }

    /**
     * 场景主流程：建 PG 数据源 → 断言规则命中 → 断言计划采样 → 落报告。
     *
     * <p>数据源在 finally 里关闭：{@code close()} 会触发 filter 的 {@code destroy()}，
     * 连带注销本场景注册的 JMX MBean，不给同 JVM 里的其它场景留残骸。</p>
     */
    public void runScenario() throws Exception {
        StringBuilder report = buildHeader();
        DruidDataSource ds = createPgDataSource();
        try {
            WhaleAuditFilter pgFilter = DemoHarnessSupport.whaleAuditFilter(ds);
            initSchema(ds);
            assertRuleHits(ds, pgFilter, report);
            assertPlanSampling(ds, report);
            writeReport(report);
            if (LOG.isInfoEnabled()) {
                LOG.info("[demo] PASS | 场景7 PostgreSQL 方言端到端：规则命中与执行计划采样均通过");
            }
        } finally {
            ds.close();
        }
    }

    /** 报告抬头（标题 + 分隔线）。 */
    private static StringBuilder buildHeader() {
        StringBuilder report = new StringBuilder();
        report.append("PostgreSQL 方言端到端验证报告（H2 PG 兼容模式，dbType=postgresql）\n");
        report.append("================================================================\n\n");
        return report;
    }

    // ---------------------------------------------------------------
    // 数据源
    // ---------------------------------------------------------------

    /**
     * 建一个 PostgreSQL 方言的数据源。
     *
     * <p>方言由 {@code whale.audit.dbtype=postgresql} 指定（JDBC 参数级，覆盖 classpath 默认），
     * 采集开关 {@code whale.audit.explain.enabled=true} 打开计划采集。
     * WH008 默认 OFF，这里显式打开——否则语料里那条 OR 条件永远命中不了。</p>
     *
     * @return 已初始化的数据源（调用方负责关闭）
     * @throws SQLException 数据源初始化失败
     */
    private DruidDataSource createPgDataSource() throws SQLException {
        DruidDataSource ds = new DruidDataSource();
        ds.setUrl("jdbc:h2:mem:whaleaudit-demo-pg;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        ds.setDriverClassName("org.h2.Driver");
        ds.setUsername("sa");
        ds.setPassword("");
        ds.setValidationQuery("SELECT 1");
        ds.setFilters("stat,whaleAudit");
        ds.setConnectProperties(pgProperties());
        ds.init();
        return ds;
    }

    /** PG 数据源的审计配置（JDBC 参数级，优先级高于 classpath 默认）。 */
    private static Properties pgProperties() {
        Properties p = new Properties();
        p.setProperty(WhaleAuditFilter.KEY_DATA_SOURCE_ID, DS_ID_PG);
        p.setProperty("whale.audit.env", "dev");
        p.setProperty(RuleConfigLoader.KEY_DB_TYPE, "postgresql");
        p.setProperty("whale.audit.explain.enabled", "true");
        p.setProperty("whale.audit.governance.mode", "baseline");
        p.setProperty("whale.audit.rule.WH008.level", "warn");
        return p;
    }

    /**
     * 建最小 schema：PG 语料用到的两张表。
     *
     * <p>先删后插：内存库在本 JVM 内是常驻的（{@code DB_CLOSE_DELAY=-1}），
     * 而本场景可能被重放多次（CommandLineRunner 跑一遍 + 测试方法再跑一遍），
     * 只建表不清理会在第二次撞主键。</p>
     */
    private static void initSchema(DruidDataSource ds) throws SQLException {
        try (Connection conn = ds.getConnection(); Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS users (id BIGINT PRIMARY KEY, name VARCHAR(64), vip INT)");
            st.execute("CREATE TABLE IF NOT EXISTS orders ("
                    + "id BIGINT PRIMARY KEY, order_no VARCHAR(64), user_id BIGINT, status INT)");
            st.execute("DELETE FROM users");
            st.execute("DELETE FROM orders");
            st.execute("INSERT INTO users VALUES (1, 'u1', 1)");
            st.execute("INSERT INTO orders VALUES (1, 'NO1', 1, 0)");
        }
    }

    // ---------------------------------------------------------------
    // 断言一：规则命中（逐条 SQL 的规则集合）
    // ---------------------------------------------------------------

    /**
     * 逐条重放语料，断言每条 SQL 命中的规则集合与预期<b>完全一致</b>。
     *
     * <p>用指标差量（{@code violationCounts} 的前后差）而不是日志：日志有 5 分钟
     * 限流窗口，重放时同构 SQL 的日志会被吞掉，而指标是硬计数。差量法还天然
     * 区分「多触发」与「漏触发」——两者都是失败。</p>
     *
     * @param ds       PG 数据源
     * @param pgFilter PG 数据源上的 filter
     * @param report   报告累积
     */
    private void assertRuleHits(DruidDataSource ds, WhaleAuditFilter pgFilter, StringBuilder report)
            throws SQLException {
        int matched = 0;
        for (Case c : CASES) {
            Set<String> fired = executeAndCollect(ds, pgFilter, c);
            boolean ok = fired.equals(c.expectRules);
            if (ok) {
                matched++;
            }
            report.append(String.format("[%s] %-16s | fired=%-14s | expect=%-14s | %s%n",
                    ok ? "MATCH" : "MISMATCH", c.id, fired, c.expectRules, c.desc));
            assertThat(fired)
                    .as("场景7 %s：PG 方言下命中的规则集合应与预期一致（%s）", c.id, c.desc)
                    .isEqualTo(c.expectRules);
        }
        report.append(String.format("%n汇总: 总计 %d | 一致 %d | 偏差 %d%n",
                CASES.size(), matched, CASES.size() - matched));
    }

    /** 执行单条语料并用指标差量收集它命中的规则（键格式 {@code ruleId|LEVEL}）。 */
    private Set<String> executeAndCollect(DruidDataSource ds, WhaleAuditFilter pgFilter, Case c)
            throws SQLException {
        Map<String, Long> before = snapshot(pgFilter);
        execute(ds, c);
        Map<String, Long> after = snapshot(pgFilter);
        Set<String> fired = new TreeSet<String>();
        for (Map.Entry<String, Long> e : after.entrySet()) {
            long delta = e.getValue() - before.getOrDefault(e.getKey(), 0L);
            if (delta > 0) {
                fired.add(ruleIdOf(e.getKey()));
            }
        }
        return fired;
    }

    /** 违规计数快照（键为 {@code ruleId|LEVEL}）。 */
    private static Map<String, Long> snapshot(WhaleAuditFilter filter) {
        return new LinkedHashMap<String, Long>(filter.getMetrics().getViolationCounts());
    }

    /** {@code WH002|WARN} → {@code WH002}。 */
    private static String ruleIdOf(String key) {
        int bar = key.indexOf('|');
        return bar < 0 ? key : key.substring(0, bar);
    }

    /**
     * 执行一条语料：含 {@code ?} 走 PreparedStatement，其余走 Statement。
     *
     * <p>两条 JDBC 路径都要覆盖：真实项目里参数化 SQL 占绝大多数，
     * 而 WH006 的函数包裹列判定只在 PreparedStatement 路径上生效过。</p>
     *
     * <p>用 {@code execute()} 而不是 {@code executeQuery()}：语料里既有查询也有
     * 全表 UPDATE/DELETE，后者用 executeQuery 会被驱动拒绝。</p>
     */
    @SuppressFBWarnings(value = {"SQL_INJECTION_JDBC", "SQL_NONCONSTANT_STRING_PASSED_TO_EXECUTE"},
            justification = "demo 语料为预置 SQL 常量，无外部输入")
    private void execute(DruidDataSource ds, Case c) throws SQLException {
        try (Connection conn = ds.getConnection()) {
            if (c.params.length == 0) {
                try (Statement st = conn.createStatement()) {
                    st.execute(c.sql);
                }
                return;
            }
            try (PreparedStatement ps = conn.prepareStatement(c.sql)) {
                bind(ps, c.params);
                ps.execute();
            }
        }
    }

    /** 按参数类型绑定（演示语料只用到字符串与整型）。 */
    private static void bind(PreparedStatement ps, Object[] params) throws SQLException {
        for (int i = 0; i < params.length; i++) {
            Object v = params[i];
            int index = i + 1;
            if (v instanceof Long) {
                ps.setLong(index, ((Long) v).longValue());
            } else if (v instanceof Integer) {
                ps.setInt(index, ((Integer) v).intValue());
            } else {
                ps.setString(index, String.valueOf(v));
            }
        }
    }

    // ---------------------------------------------------------------
    // 断言二：执行计划采样（JMX）
    // ---------------------------------------------------------------

    /**
     * 断言计划采集链路在 PG 方言下真的被触达。
     *
     * <p>三条断言各自守一个失败模式：</p>
     * <ul>
     *   <li>{@code Sampled > 0}：采集链路端到端连通（它曾静默空转，表现就是采样恒 0）；</li>
     *   <li>{@code UnsupportedDialect == 0}：PG 没被误判成「不可采集」——
     *       若方言推导有误，这里会同时出现采样为 0 与不支持计数非 0；</li>
     *   <li>{@code Succeeded + Failed > 0}：每个被采样的请求都有明确结局，
     *       没有「采样了但结果不明」的静默丢失。</li>
     * </ul>
     *
     * <p>业务 SQL 照常执行成功由规则命中断言保证——旁路失败不影响主链路。</p>
     *
     * @param ds     PG 数据源（用于重复执行采样 SQL）
     * @param report 报告累积
     */
    private void assertPlanSampling(DruidDataSource ds, StringBuilder report) throws SQLException {
        Case probe = CASES.get(5);
        for (int i = 0; i < PLAN_REPEAT; i++) {
            execute(ds, probe);
        }
        awaitPlanQuiescence();
        long submitted = planMetric("Submitted");
        long eligible = planMetric("Eligible");
        long sampled = planMetric("Sampled");
        long succeeded = planMetric("Succeeded");
        long failed = planMetric("Failed");
        long unsupported = planMetric("UnsupportedDialect");
        report.append(String.format("%n[计划采集] Submitted=%d Eligible=%d Sampled=%d Succeeded=%d Failed=%d "
                + "UnsupportedDialect=%d%n", submitted, eligible, sampled, succeeded, failed, unsupported));
        report.append("[计划采集] H2 PG 兼容模式不支持 EXPLAIN (FORMAT JSON)："
                + "期望「采样发生 + 失败被诚实计数 + 业务不受影响」\n");
        assertThat(sampled).as("场景7：PG 方言下计划采集应真的发生采样").isGreaterThan(0L);
        assertThat(unsupported).as("场景7：PG 是受支持的采集方言，不应计入不支持").isEqualTo(0L);
        assertThat(succeeded + failed)
                .as("场景7：每个被采样的请求都应有明确结局（成功或失败），不应静默丢失")
                .isGreaterThan(0L);
    }

    /** 等待异步采集收敛：{@code Succeeded + Failed} 连续两次不变即视为收敛。 */
    private void awaitPlanQuiescence() {
        long deadline = System.currentTimeMillis() + PLAN_WAIT_MILLIS;
        long last = -1L;
        while (System.currentTimeMillis() < deadline) {
            long cur = planMetric("Succeeded") + planMetric("Failed");
            if (cur == last && cur > 0L) {
                return;
            }
            last = cur;
            try {
                Thread.sleep(PLAN_POLL_MILLIS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /** 按数据源标识读取计划采集指标（未注册或读不到时返回 -1）。 */
    private static long planMetric(String attr) {
        try {
            MBeanServer srv = ManagementFactory.getPlatformMBeanServer();
            ObjectName target = new ObjectName("whale.audit:type=PlanMetrics,ds=" + ObjectName.quote(DS_ID_PG));
            if (!srv.isRegistered(target)) {
                return -1L;
            }
            Object v = srv.getAttribute(target, attr);
            if (v instanceof Number) {
                return ((Number) v).longValue();
            }
        } catch (Exception e) {
            // MBean 未注册或属性不存在：返回 -1，让断言失败而不是抛异常
        }
        return -1L;
    }

    // ---------------------------------------------------------------
    // 基础设施
    // ---------------------------------------------------------------

    /** 报告落盘（与场景 6 同口径：写到 target 目录）。 */
    private void writeReport(StringBuilder report) throws IOException {
        Path out = java.nio.file.Paths.get("target/postgres-dialect-demo-report.txt");
        if (Files.notExists(out.getParent())) {
            Files.createDirectories(out.getParent());
        }
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
    }

    // ---------- 嵌套类型（置于类末尾以满足 InnerTypeLast） ----------

    /** 语料条目：SQL + 绑定参数 + 期望命中的规则集合。 */
    private static final class Case {
        final String id;
        final String sql;
        final Object[] params;
        final Set<String> expectRules;
        final String desc;

        Case(String id, String sql, Object[] params, String expectRules, String desc) {
            this.id = id;
            this.sql = sql;
            this.params = params;
            this.expectRules = expectRules.isEmpty()
                    ? Collections.<String>emptySet()
                    : new TreeSet<String>(Arrays.asList(expectRules.split(",")));
            this.desc = desc;
        }
    }
}
