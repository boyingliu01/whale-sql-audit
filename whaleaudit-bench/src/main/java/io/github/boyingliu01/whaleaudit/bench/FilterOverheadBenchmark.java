package io.github.boyingliu01.whaleaudit.bench;

import com.alibaba.druid.pool.DruidDataSource;
import io.github.boyingliu01.whaleaudit.config.RuleConfigLoader;
import io.github.boyingliu01.whaleaudit.filter.WhaleAuditFilter;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;
import java.util.concurrent.TimeUnit;

/**
 * 真实 Druid + H2 链路上的每语句开销（四个状态对照）。
 *
 * <p>四个参数：</p>
 * <ul>
 *   <li>{@code baseline}：不挂 Filter，性能下限；</li>
 *   <li>{@code disabled}：挂了 Filter 但 {@code whale.audit.enabled=false}，L1 残值；</li>
 *   <li>{@code prod-shadow}：挂了 Filter，{@code env=prod} 且不显式配置 shadow
 *       （出厂默认 shadow=true，G1 在 prod 下也强制为 true）。这是「误发布到生产」的兜底场景；
 *       注意显式写 {@code shadow=false} 会被 G1 fail-fast 拒绝启动，不是同一个场景；</li>
 *   <li>{@code dev}：{@code env=dev}、{@code shadow=false}，允许阻断的研发态。</li>
 * </ul>
 *
 * <p><b>怎么读结果</b>：H2 本身有毫秒/微秒级成本，绝对值没有意义；
 * 有意义的是「同一方法下 filter 组减去 baseline」的差值。差值包含审计的解析/指纹/规则/缓存
 * 全部开销，也包含 Filter 转调本身。差值除以总耗时即 L2-TPS-DROP 的微基准参考。</p>
 *
 * <p>装配后会断言 Filter 初始化成功：初始化失败时组件走 fail-open，每语句只记一条
 * WARN，测出来的会是「故障兜底路径」而不是正常审计路径，这种数据必须直接作废。</p>
 *
 * <p>查询语句刻意选择无违规形态（无 SELECT *、无 JOIN、无 LIKE、无 IN、无函数），
 * 避免违规日志与阻断干扰测量；阻断能力由功能测试覆盖。</p>
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(1)
@State(Scope.Benchmark)
public class FilterOverheadBenchmark {

    private static final String SQL = "SELECT id FROM t WHERE id = 1";

    @Param({"baseline", "disabled", "prod-shadow", "dev"})
    public String mode;

    private DruidDataSource dataSource;
    private WhaleAuditFilter auditFilter;
    private Connection connection;
    private Statement statement;

    @Setup(Level.Trial)
    public void setup() throws Exception {
        dataSource = new DruidDataSource();
        dataSource.setUrl("jdbc:h2:mem:wa_bench_" + mode + "_" + System.nanoTime()
                + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        dataSource.setDriverClassName("org.h2.Driver");
        dataSource.setUsername("sa");
        dataSource.setPassword("");
        dataSource.setInitialSize(1);
        dataSource.setMinIdle(1);
        dataSource.setMaxActive(4);

        if (!"baseline".equals(mode)) {
            Properties params = new Properties();
            params.setProperty(RuleConfigLoader.KEY_DB_TYPE, "mysql");
            params.setProperty(RuleConfigLoader.KEY_ENV, "dev".equals(mode) ? "dev" : "prod");
            params.setProperty(RuleConfigLoader.KEY_ENABLED, "disabled".equals(mode) ? "false" : "true");
            if ("dev".equals(mode)) {
                // prod 下显式 false 会被 G1 拒绝启动，因此只允许在 dev 显式关闭 shadow
                params.setProperty(RuleConfigLoader.KEY_SHADOW, "false");
            }
            params.setProperty("whale.audit.dataSourceId", "bench-" + mode + "-" + System.nanoTime());
            dataSource.setConnectProperties(params);
            auditFilter = new WhaleAuditFilter();
            dataSource.getProxyFilters().add(auditFilter);
        }

        dataSource.init();
        if (auditFilter != null && auditFilter.getMetrics() == null) {
            throw new IllegalStateException("whaleAudit 初始化失败（fail-open），本次基准数据不可用: mode=" + mode);
        }
        try (Connection c = dataSource.getConnection(); Statement s = c.createStatement()) {
            s.execute("CREATE TABLE t (id INT PRIMARY KEY, name VARCHAR(32))");
            s.execute("INSERT INTO t (id, name) VALUES (1, 'alice')");
        }
        connection = dataSource.getConnection();
        statement = connection.createStatement();
    }

    @TearDown(Level.Trial)
    public void tearDown() {
        closeQuietly(statement);
        closeQuietly(connection);
        if (dataSource != null) {
            dataSource.close();
        }
    }

    /** 复用 Statement，逐次下发 SQL：每次都会经过 Filter 的 statement_executeQuery 审计入口。 */
    @Benchmark
    public int executeQuery() throws SQLException {
        try (ResultSet rs = statement.executeQuery(SQL)) {
            if (!rs.next()) {
                throw new IllegalStateException("benchmark table is empty");
            }
            return rs.getInt(1);
        }
    }

    /** ORM 常见形态：每次查询新建 PreparedStatement；审计发生在 connection_prepareStatement。 */
    @Benchmark
    public void prepareStatement() throws SQLException {
        // 只测创建/关闭，不执行；try-with-resources 保证关闭语义与 ORM 一致
        try (PreparedStatement ignored = connection.prepareStatement(SQL)) {
            // 空体：PreparedStatement 的创建与关闭本身就是被测行为
        }
    }

    private static void closeQuietly(AutoCloseable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (Exception ignored) {
            // 基准清理失败不影响测量结论
        }
    }
}
