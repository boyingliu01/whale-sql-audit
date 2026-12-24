import com.alibaba.druid.pool.DruidDataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Properties;

/**
 * issue #59 染色开启形态验证探针二：唯一语句数（缓存影响）与吞吐对比。
 *
 * 用同一 PreparedStatement 模板重复执行：标了 marking 时每次下发文本一致
 * （标记内容为固定的 类名#方法名），故唯一语句数 = 模板数，不会「缓存爆炸」。
 */
public class MarkingWorkloadProbe {
    static DruidDataSource ds(boolean marking) throws Exception {
        DruidDataSource d = new DruidDataSource();
        d.setUrl("jdbc:mysql://127.0.0.1:13306/bench");
        d.setUsername("bench"); d.setPassword("bench");
        d.setDriverClassName("com.mysql.cj.jdbc.Driver");
        d.setMaxActive(2); d.setInitialSize(1);
        d.setFilters("whaleAudit");
        Properties p = new Properties();
        p.setProperty("whale.audit.enabled", "true");
        p.setProperty("whale.audit.env", "dev");
        p.setProperty("whale.audit.shadow", "true");
        p.setProperty("whale.audit.dbtype", "mysql");
        p.setProperty("whale.audit.attribution.marking.enabled", String.valueOf(marking));
        p.setProperty("whale.audit.explain.enabled", "false");
        d.setConnectProperties(p);
        return d;
    }
    static long run(DruidDataSource d, int n) throws Exception {
        long t0 = System.nanoTime();
        int ok = 0;
        try (Connection c = d.getConnection();
             PreparedStatement ps = c.prepareStatement(
                 "SELECT id, order_no FROM nfr_orders WHERE id = ?")) {
            for (int i = 0; i < n; i++) {
                ps.setLong(1, (i % 200) + 1);
                try (ResultSet rs = ps.executeQuery()) { while (rs.next()) ok++; }
            }
        }
        long ms = (System.nanoTime() - t0) / 1_000_000;
        System.out.println("mode=" + (d.getConnectProperties().getProperty("whale.audit.attribution.marking.enabled"))
                + " n=" + n + " ok=" + ok + " elapsedMs=" + ms);
        return ms;
    }
    public static void main(String[] a) throws Exception {
        DruidDataSource off = ds(false), on = ds(true);
        off.init(); on.init();
        for (int r = 0; r < 2; r++) { run(off, 1000); run(on, 1000); on.getConnection().close(); }
        off.close(); on.close();
    }
}
