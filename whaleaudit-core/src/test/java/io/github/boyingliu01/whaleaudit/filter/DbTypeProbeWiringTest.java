package io.github.boyingliu01.whaleaudit.filter;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.alibaba.druid.pool.DruidDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

/**
 * C2 接线测试：DbTypeProbe 在物理建连回调的首连触发（批次 C1 遗留接线）。
 *
 * <p>验证点：
 * <ul>
 *   <li>每数据源仅探测一次（AtomicBoolean 防重入，多条物理连接只探一次）；</li>
 *   <li>探测 SQL 经 InternalSqlMarker 跳过自审计与指标计数（totalEvaluations 不变）；</li>
 *   <li>MISMATCHED → ERROR 日志 + probeMismatch 指标计数（H2 真实产品名 vs 配置 mysql）；</li>
 *   <li>探测绝不影响建连与业务（连接可用）。</li>
 * </ul></p>
 */
class DbTypeProbeWiringTest {

    private final List<DruidDataSource> dataSources = new ArrayList<DruidDataSource>();
    private final List<ListAppender<ILoggingEvent>> appenders = new ArrayList<ListAppender<ILoggingEvent>>();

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
        for (ListAppender<ILoggingEvent> appender : appenders) {
            ((Logger) LoggerFactory.getLogger(WhaleAuditFilter.class)).detachAppender(appender);
        }
        appenders.clear();
    }

    private WhaleAuditFilter newDataSource(String name, int initialSize) throws Exception {
        Properties jdbc = new Properties();
        jdbc.setProperty("whale.audit.dbtype", "mysql"); // H2 实际产品名 "H2" → 必然 MISMATCHED
        jdbc.setProperty("whale.audit.env", "test");
        jdbc.setProperty("whale.audit.shadow", "false");
        jdbc.setProperty("whale.audit.dataSourceId", name);

        DruidDataSource ds = new DruidDataSource();
        dataSources.add(ds);
        ds.setUrl("jdbc:h2:mem:wa_probe_" + name + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        ds.setDriverClassName("org.h2.Driver");
        ds.setUsername("sa");
        ds.setPassword("");
        ds.setConnectProperties(jdbc);
        ds.setFilters("whaleAudit");
        ds.setInitialSize(initialSize);
        ds.init();

        for (com.alibaba.druid.filter.Filter f : ds.getProxyFilters()) {
            if (f instanceof WhaleAuditFilter) {
                return (WhaleAuditFilter) f;
            }
        }
        return fail("whaleAudit filter 未加载");
    }

    private ListAppender<ILoggingEvent> attachFilterLogger() {
        Logger logger = (Logger) LoggerFactory.getLogger(WhaleAuditFilter.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        appenders.add(appender);
        return appender;
    }

    // ---------- 首连触发探测：每数据源仅一次 + MISMATCHED 告警链路 ----------

    @Test
    void probeRunsOncePerDataSourceAndMismatchIsLoggedAndCounted() throws Exception {
        ListAppender<ILoggingEvent> appender = attachFilterLogger();
        WhaleAuditFilter filter = newDataSource("once", 2); // 2 条物理连接，探测只能发生一次

        assertThat(filter.getMetrics().getProbeMismatchCount()).isEqualTo(1L);

        // 归属 MISMATCHED 的 WARN 日志（非 UNKNOWN 的单次 WARN，消息体不同）。
        // 级别为 WARN 而非 ERROR：探测不匹配不影响启动/连接，用 ERROR 会让接入方
        // 误判为故障（见 runDbTypeProbe 的 javadoc）。
        List<ILoggingEvent> warns = new ArrayList<ILoggingEvent>();
        for (ILoggingEvent e : appender.list) {
            if (e.getLevel() == Level.WARN && e.getFormattedMessage().contains("dbType 探测不匹配")) {
                warns.add(e);
            }
        }
        assertThat(warns).hasSize(1);
        assertThat(warns.get(0).getFormattedMessage()).contains("配置 dbType=mysql");
        assertThat(warns.get(0).getFormattedMessage()).contains("H2");
        assertThat(warns.get(0).getFormattedMessage()).contains("不影响启动/连接");

        // 反向断言：此路径不得产出 ERROR 日志（回归防护，防级别被改回去）
        List<ILoggingEvent> errors = new ArrayList<ILoggingEvent>();
        for (ILoggingEvent e : appender.list) {
            if (e.getLevel() == Level.ERROR && e.getFormattedMessage().contains("dbType 探测不匹配")) {
                errors.add(e);
            }
        }
        assertThat(errors).isEmpty();
    }

    // ---------- 探测 SQL 跳过自审计与指标计数 ----------

    @Test
    void probeSqlIsSkippedFromAuditMetrics() throws Exception {
        WhaleAuditFilter filter = newDataSource("skip", 1);

        // 探测内部的 CREATE STATEMENT + 版本查询不应计入评估/解析失败指标
        assertThat(filter.getMetrics().getTotalEvaluations()).isEqualTo(0L);
        assertThat(filter.getMetrics().getParseFailCount()).isEqualTo(0L);
        assertThat(filter.getMetrics().getNegativeCacheHits()).isEqualTo(0L);

        // 业务 SQL 正常计入（探测不影响链路）
        DruidDataSource ds = dataSources.get(0);
        Connection c = ds.getConnection();
        try {
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery("SELECT 1")) { // NOPMD CheckResultSet 块内已调用 next() 并断言
                assertThat(rs.next()).isTrue(); // NOPMD CheckResultSet next() 返回值被断言消费
            }
        } finally {
            c.close();
        }
        assertThat(filter.getMetrics().getTotalEvaluations()).isEqualTo(1L);
    }

    // ---------- 探测不影响建连可用性（fail-open） ----------

    @Test
    void probeDoesNotAffectConnectionUsability() throws Exception {
        WhaleAuditFilter filter = newDataSource("usable", 0); // init 时不建连，首条 getConnection 触发探测
        assertThat(filter.getMetrics().getProbeMismatchCount()).isEqualTo(0L);

        DruidDataSource ds = dataSources.get(0);
        Connection c = ds.getConnection();
        try {
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery("SELECT 1")) { // NOPMD CheckResultSet 块内已调用 next() 并断言
                assertThat(rs.next()).isTrue(); // NOPMD CheckResultSet next() 返回值被断言消费
            }
        } finally {
            c.close();
        }
        // 首连触发探测（H2 vs mysql → MISMATCHED），连接照常可用
        assertThat(filter.getMetrics().getProbeMismatchCount()).isEqualTo(1L);
    }
}
