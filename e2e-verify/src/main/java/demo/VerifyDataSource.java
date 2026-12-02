package demo;

import com.alibaba.druid.pool.DruidDataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import javax.sql.DataSource;

/**
 * e2e 验证用的数据源构造（H2 内存库 + whaleAudit filter）。
 *
 * <p>2026-12-02 从 {@code VerifyMain} 抽出（原文件超过 1150 行上限）。
 * 每个阶段独立的内存库，避免上一阶段的表结构/数据影响下一阶段。</p>
 */
final class VerifyDataSource {

    /** 造数规模：users 200 行、orders 500 行（外键 user_id 落在 users 范围内）。 */
    private static final int USERS_ROWS = 200;
    private static final int ORDERS_ROWS = 500;

    private VerifyDataSource() {
    }

    /** 标准输出（与 VerifyMain/JmxReport 同一反射约定）。 */
    private static void out(String line) {
        try {
            ((java.io.PrintStream) System.class.getField("out").get(null)).println(line);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("无法取得标准输出流", e);
        }
    }

    static DruidDataSource mysql(String mode, String waiverLedgerPath) throws SQLException {
        DruidDataSource ds = new DruidDataSource();
        // 每个阶段独立的内存库，避免上一阶段的表结构/数据影响下一阶段
        ds.setUrl("jdbc:h2:mem:verify-" + mode + "-" + System.nanoTime()
                + ";DB_CLOSE_DELAY=-1;MODE=MySQL");
        ds.setUsername("sa");
        ds.setPassword("");
        ds.setDriverClassName("org.h2.Driver");
        ds.setInitialSize(1);
        ds.setValidationQuery("SELECT 1");
        ds.setMaxActive(5);

        ds.setFilters("whaleAudit");
        ds.setConnectProperties(VerifyConfig.auditProperties(mode, waiverLedgerPath));
        ds.init();

        out("  [数据源] H2 in-memory（MODE=MySQL）· filters=whaleAudit · mode=" + mode);
        return ds;
    }

    /** PG 版数据源：URL 走 MODE=PostgreSQL，审计侧 {@code whale.audit.dbtype=postgresql}。 */
    static DruidDataSource postgresql(String mode) throws SQLException {
        DruidDataSource ds = new DruidDataSource();
        ds.setUrl("jdbc:h2:mem:verify-pg-" + mode + "-" + System.nanoTime()
                + ";DB_CLOSE_DELAY=-1;MODE=PostgreSQL");
        ds.setUsername("sa");
        ds.setPassword("");
        ds.setDriverClassName("org.h2.Driver");
        ds.setInitialSize(1);
        ds.setValidationQuery("SELECT 1");
        ds.setMaxActive(5);

        ds.setFilters("whaleAudit");
        ds.setConnectProperties(VerifyConfig.pgAuditProperties(mode));
        ds.init();

        out("  [数据源] H2 in-memory（MODE=PostgreSQL）· filters=whaleAudit · mode=" + mode);
        return ds;
    }

    /** 审计侧配置。真实项目里这些从 application.properties 透传。 */
    static void prepareSchema(DataSource ds) throws SQLException {
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("CREATE TABLE users (id BIGINT PRIMARY KEY, name VARCHAR(64), vip INT)");
            st.execute("CREATE TABLE orders ("
                    + "id BIGINT PRIMARY KEY, order_no VARCHAR(64), user_id BIGINT, "
                    + "status INT, created_at TIMESTAMP)");
            for (int i = 1; i <= USERS_ROWS; i++) {
                st.execute("INSERT INTO users VALUES (" + i + ", 'user" + i + "', " + (i % 2) + ")");
            }
            for (int i = 1; i <= ORDERS_ROWS; i++) {
                st.execute("INSERT INTO orders VALUES (" + i + ", 'NO" + i + "', " + (i % USERS_ROWS + 1)
                        + ", " + (i % 3) + ", TIMESTAMP '2026-01-0" + (i % 9 + 1) + " 10:00:00')");
            }
        }
        out("  [表结构] users(200 行) / orders(500 行)");
        out("");
    }
}
