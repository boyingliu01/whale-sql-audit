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
import java.sql.ResultSet;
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
 * 每次采样都有明确结局（{@code Succeeded + Failed > 0}）且<b>失败被诚实计数</b>
 * （{@code Failed > 0}）、业务 SQL 照常成功（fail-open）。
 * 该前提依赖具体 H2 版本，因此报告抬头记录 H2 版本号，H2 升级后必须重新标定。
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

    /** 计划采样的探针用例 id：必须是能被重复执行、且不触发规则阻断的只读查询。 */
    private static final String PLAN_PROBE_CASE_ID = "pg.wh006.lower";

    /**
     * 语料构造。
     *
     * <p>SQL 全部是编译期常量，不含任何外部输入：WH004 必须用字面量 LIKE
     * （规则只判字面量模式串，占位符不参与检查），其余用 {@code ?} 绑定，
     * 以覆盖 PreparedStatement 与 Statement 两条 JDBC 路径。</p>
     *
     * <p><b>为什么语料里没有「JOIN 缺 ON」形态的用例</b>：PG 的语法要求显式 JOIN
     * 必须带 {@code ON} 或 {@code USING}，写成 {@code JOIN b}（无 ON）在 PG 上根本
     * 解析不过；而 {@code FROM a, b} 逗号连接与 {@code CROSS JOIN} 都在 WH003 的
     * 结构性豁免清单里。PG 侧真正可检出的形态是<b>恒真连接条件</b>
     * {@code JOIN b ON true}（等价于笛卡尔积）：本语料用它作为 WH003 的 PG 用例。</p>
     */
    private static List<Case> buildCases() {
        List<Case> list = new ArrayList<Case>();
        list.add(new Case("pg.wh001.update", "UPDATE orders SET status = 0",
                new Object[0], "WH001", "全表 UPDATE（无 WHERE）"));
        list.add(new Case("pg.wh001.delete", "DELETE FROM orders",
                new Object[0], "WH001", "全表 DELETE（无 WHERE）"));
        list.add(new Case("pg.wh002.star", "SELECT * FROM orders",
                new Object[0], "WH002", "裸 SELECT *"));
        list.add(new Case("pg.wh003.on-true",
                "SELECT o.order_no FROM orders o JOIN users u ON true",
                new Object[0], "WH003", "恒真连接条件（PG 语法下 JOIN 必有 ON，恒真即缺连接条件）"));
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
        DruidDataSource ds = createPgDataSource();
        try {
            StringBuilder report = buildHeader(h2Version(ds));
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

    /**
     * 报告抬头（标题 + 分隔线）。
     *
     * <p>抬头里带 H2 版本号：本场景的「诚实失败」断言依赖 H2 不支持
     * {@code EXPLAIN (FORMAT JSON)} 这一前提，H2 升级后该前提可能变化，
     * 报告必须能自证是在哪个版本上标定的。</p>
     *
     * @param h2Version H2 版本号（取不到时为 {@code unknown}）
     * @return 报告抬头
     */
    private static StringBuilder buildHeader(String h2Version) {
        StringBuilder report = new StringBuilder();
        report.append("PostgreSQL 方言端到端验证报告（H2 PG 兼容模式，dbType=postgresql）\n");
        report.append("================================================================\n");
        report.append("H2 版本: ").append(h2Version).append('\n');
        report.append('\n');
        return report;
    }

    /**
     * 取 H2 版本号（{@code SELECT H2VERSION()}）。
     *
     * @param ds PG 数据源
     * @return 版本号；取不到时返回 {@code unknown}（不抛异常：报告信息不该让场景失败）
     */
    private static String h2Version(DruidDataSource ds) {
        try (Connection conn = ds.getConnection(); Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT H2VERSION()")) {
            return rs.next() ? rs.getString(1) : "unknown";
        } catch (SQLException e) {
            return "unknown";
        }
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
        // 库名带实例唯一后缀：DB_CLOSE_DELAY=-1 让内存库活到 JVM 结束，
        // 固定库名会让「本 JVM 内的另一个 harness 实例」共享同一个库并互相清表。
        ds.setUrl("jdbc:h2:mem:whaleaudit-demo-pg-" + System.nanoTime()
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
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
     * <p>先删后插：库名带实例唯一后缀，正常情况下每个实例都是全新空库；
     * 但同一实例被重复初始化时（重放），不清理就会撞主键。</p>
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
     *   <li>{@code Failed > 0}：H2 的 PG 兼容模式<b>不支持</b> {@code EXPLAIN (FORMAT JSON)}，
     *       因此每次采样都应「诚实地失败」并计入失败计数。这条断言守的是
     *       <b>fail-open 的诚实性</b>：若 H2 升级后支持了该语法，采集会转而成功，
     *       此时 {@code Failed == 0} 说明本场景的前提（失败被诚实计数）已失效，
     *       必须重新标定，而不是让测试继续「绿」下去。</li>
     * </ul>
     *
     * <p>业务 SQL 照常执行成功由规则命中断言保证——旁路失败不影响主链路。</p>
     *
     * @param ds     PG 数据源（用于重复执行采样 SQL）
     * @param report 报告累积
     */
    private void assertPlanSampling(DruidDataSource ds, StringBuilder report) throws SQLException {
        Case probe = caseById(PLAN_PROBE_CASE_ID);
        // 差量口径：JMX 计数是进程级的，同一 JVM 内别的场景（如场景 6 也切 postgresql）
        // 可能在本场景的窗口内推进同一个计数器。先记基线，断言只看本场景引发的那一段，
        // 否则「Failed > 0」可能被别的场景满足，断言就失去了区分力。
        Map<String, Long> before = planSnapshot();
        for (int i = 0; i < PLAN_REPEAT; i++) {
            execute(ds, probe);
        }
        awaitPlanQuiescence(before);
        Map<String, Long> after = planSnapshot();
        long submitted = delta(before, after, "Submitted");
        long eligible = delta(before, after, "Eligible");
        long sampled = delta(before, after, "Sampled");
        long succeeded = delta(before, after, "Succeeded");
        long failed = delta(before, after, "Failed");
        long unsupported = delta(before, after, "UnsupportedDialect");
        report.append(String.format("%n[计划采集] 本场景增量 Submitted=%d Eligible=%d Sampled=%d Succeeded=%d "
                + "Failed=%d UnsupportedDialect=%d（进程累计 Submitted=%d Sampled=%d Failed=%d）%n",
                submitted, eligible, sampled, succeeded, failed, unsupported,
                after.get("Submitted"), after.get("Sampled"), after.get("Failed")));
        report.append("[计划采集] H2 PG 兼容模式不支持 EXPLAIN (FORMAT JSON)："
                + "期望「采样发生 + 失败被诚实计数 + 业务不受影响」\n");
        assertThat(sampled)
                .as("场景7：PG 方言下计划采集应真的发生采样"
                        + "（-1 表示指标不可读：计划采集侧路未启用或 MBean 未注册；"
                        + "读数为 0 表示采样确实没发生）")
                .isGreaterThan(0L);
        assertThat(unsupported).as("场景7：PG 是受支持的采集方言，不应计入不支持").isEqualTo(0L);
        assertThat(succeeded + failed)
                .as("场景7：每个被采样的请求都应有明确结局（成功或失败），不应静默丢失")
                .isGreaterThan(0L);
        assertThat(failed)
                .as("场景7：H2 不支持 EXPLAIN (FORMAT JSON)，每次采样都应被诚实计为失败"
                        + "（若该断言失败，说明 H2 行为已变，本场景前提需重新标定）")
                .isGreaterThan(0L);
    }

    /** 计划采集计数器快照（未注册或读不到时为 -1）。 */
    private static Map<String, Long> planSnapshot() {
        Map<String, Long> snapshot = new LinkedHashMap<String, Long>();
        for (String attr : new String[]{"Submitted", "Eligible", "Sampled", "Succeeded", "Failed",
                "UnsupportedDialect"}) {
            snapshot.put(attr, planMetric(attr));
        }
        return snapshot;
    }

    /**
     * 计数器增量。
     *
     * <p>任一读数不可用（-1）时返回 -1：采集计数器单调递增，真实增量不可能为负，
     * 因此 -1 只可能表示「读不到」，不会被误当成一个真实增量。</p>
     *
     * @param before 基线快照
     * @param after  当前快照
     * @param attr   计数器名
     * @return 增量；不可比时为 -1
     */
    private static long delta(Map<String, Long> before, Map<String, Long> after, String attr) {
        Long b = before.get(attr);
        Long a = after.get(attr);
        if (b == null || a == null || b < 0L || a < 0L) {
            return -1L;
        }
        return a - b;
    }

    /**
     * 按 id 取语料条目。
     *
     * <p>不用下标定位：{@code buildCases()} 增删条目会让下标静默错位，
     * 探针用例会悄悄换成另一条 SQL。</p>
     *
     * @param id 语料 id
     * @return 对应语料
     * @throws IllegalStateException id 不存在（语料被改坏时立刻暴露，而不是静默换一条）
     */
    private static Case caseById(String id) {
        for (Case c : CASES) {
            if (c.id.equals(id)) {
                return c;
            }
        }
        throw new IllegalStateException("语料中不存在 id=" + id);
    }

    /**
     * 等待异步采集收敛：{@code Succeeded + Failed} 连续两次不变即视为收敛。
     *
     * <p>收敛判据有两条：① 全局计数不再变化；② <b>本场景的增量已经落账</b>
     * （{@code mine > 0}）。只等①是不够的——同一 JVM 内别的场景可能早就把计数推上去了，
     * 那时全局计数「稳定但没动过」，本场景的采样其实还在途。
     * 反过来，②成立说明本场景至少有一次采样有了明确结局。</p>
     *
     * <p>超时（采集恒 0 或迟迟不落账）时打 WARN：否则后续断言失败只会显示
     * 「采样数为 0」，排障者无法区分「采样从未发生」与「等了 6 秒还没发生」。</p>
     *
     * @param before 本场景开始前的计数器基线
     */
    private void awaitPlanQuiescence(Map<String, Long> before) {
        long deadline = System.currentTimeMillis() + PLAN_WAIT_MILLIS;
        long last = -1L;
        while (System.currentTimeMillis() < deadline) {
            Map<String, Long> now = planSnapshot();
            long cur = now.get("Succeeded") + now.get("Failed");
            long mine = delta(before, now, "Succeeded") + delta(before, now, "Failed");
            if (cur == last && mine > 0L) {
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
        if (LOG.isWarnEnabled()) {
            LOG.warn("[demo] 计划采集在 {} ms 内未收敛（Succeeded+Failed={}）："
                    + "可能是采集未发生或迟迟未落账，后续断言若失败请以此为第一排查方向",
                    PLAN_WAIT_MILLIS, planMetric("Succeeded") + planMetric("Failed"));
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
