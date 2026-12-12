import com.alibaba.druid.DbType;
import com.alibaba.druid.pool.DruidDataSource;
import io.github.boyingliu01.whaleaudit.config.*;
import io.github.boyingliu01.whaleaudit.filter.WhaleAuditFilter;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Properties;

/** D-07 端到端：真实库上执行超长 OR 链，观察审计是否被内部异常打断。 */
public class D07E2E {
    public static void main(String[] args) throws Exception {
        String kind = args[0];
        String url = kind.equals("mysql")
            ? "jdbc:mysql://127.0.0.1:13306/bench?useSSL=false&allowPublicKeyRetrieval=true&characterEncoding=utf8"
            : "jdbc:postgresql://127.0.0.1:15432/bench";
        String drv = kind.equals("mysql") ? "com.mysql.cj.jdbc.Driver" : "org.postgresql.Driver";
        DbType db = kind.equals("mysql") ? DbType.mysql : DbType.postgresql;

        DruidDataSource ds = new DruidDataSource();
        ds.setUrl(url); ds.setDriverClassName(drv);
        ds.setUsername("bench"); ds.setPassword("bench");
        ds.setInitialSize(1); ds.setMaxActive(4);
        ds.setFilters("whaleAudit");
        Properties p = new Properties();
        p.setProperty("whale.audit.enabled", "true");
        p.setProperty("whale.audit.dbtype", kind);
        p.setProperty("whale.audit.env", "dev");
        p.setProperty("whale.audit.shadow", "true");
        p.setProperty("whale.audit.governance.mode", "baseline");
        p.setProperty("whale.audit.rule.WH001.level", "warn");
        p.setProperty("whale.audit.rule.WH001.enabled", "true");
        ds.setConnectProperties(p);
        ds.init();

        StringBuilder sb = new StringBuilder("SELECT count(*) FROM t_d07 WHERE 1=1");
        for (int i = 0; i < 20000; i++) sb.append(" OR id=").append(i);
        String sql = sb.toString();

        long t0 = System.nanoTime();
        boolean businessOk = false;
        try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
            s.execute("CREATE TABLE IF NOT EXISTS t_d07(id int)");
            try (java.sql.ResultSet rs = s.executeQuery(sql)) { rs.next(); businessOk = true; }
        } catch (Exception e) {
            System.out.println("  业务异常: " + e.getClass().getSimpleName() + ": " + e.getMessage());
        }
        long ms = (System.nanoTime() - t0) / 1_000_000;

        long internalErr = -1, oversizeSkip = -1;
        try {
            Object m = ds.getDataSourceStat();
            javax.management.MBeanServer srv = java.lang.management.ManagementFactory.getPlatformMBeanServer();
            java.util.Set<javax.management.ObjectName> names = srv.queryNames(
                new javax.management.ObjectName("whale.audit:type=Metrics,*"), null);
            for (javax.management.ObjectName n : names) {
                try { internalErr = ((Number) srv.getAttribute(n, "InternalErrorCount")).longValue(); } catch (Exception ignore) {}
                try { oversizeSkip = ((Number) srv.getAttribute(n, "OversizeSkipCount")).longValue(); } catch (Exception ignore) {}
            }
        } catch (Exception e) { System.out.println("  JMX 读取失败: " + e); }

        System.out.println("  bytes=" + sql.length() + " businessOk=" + businessOk
            + " elapsedMs=" + ms + " internalErrors=" + internalErr + " oversizeSkip=" + oversizeSkip);
        ds.close();
    }
}
