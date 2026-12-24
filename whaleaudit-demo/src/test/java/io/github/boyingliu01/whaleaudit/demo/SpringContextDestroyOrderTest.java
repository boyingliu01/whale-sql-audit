package io.github.boyingliu01.whaleaudit.demo;

import com.alibaba.druid.pool.DruidDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import javax.management.MBeanServer;
import javax.management.ObjectName;
import java.lang.management.ManagementFactory;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * issue #58 判据 4：Spring 上下文下的销毁顺序。
 *
 * <p>容器关闭时应为 0 线程 / 0 MBean / 0 残留连接。用真实 Spring 上下文
 * （DemoDataSourceConfig 的 @Bean(destroyMethod=close) + whaleAudit filter）验证：
 * close() 先把 DataSource 关闭（其内部会调用 filter.destroy），上下文销毁后
 * whale 线程与 MBean 不应残留。该测试不跑 demo 场景（禁用 CommandLineRunner）。</p>
 */
class SpringContextDestroyOrderTest {

    private static final String DS_ID = "spring-lifecycle-test";

    @Test
    void contextCloseReleasesThreadsBeansAndConnections() throws Exception {
        ConfigurableApplicationContext ctx = new SpringApplicationBuilder(DemoDataSourceConfig.class)
                .web(WebApplicationType.NONE)
                .run(
                        "--spring.datasource.url=jdbc:h2:mem:whaleaudit-springlife;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
                        "--spring.datasource.driver-class-name=org.h2.Driver",
                        "--spring.datasource.username=sa",
                        "--spring.datasource.password=",
                        "--spring.main.web-application-type=none",
                        "--spring.main.banner-mode=off",
                        "--whale.audit.data-source-id=" + DS_ID,
                        "--whale.audit.env=test",
                        "--whale.audit.governance.mode=baseline");

        DruidDataSource ds = ctx.getBean(DruidDataSource.class);
        // 同一 JVM 里其他 Spring 测试上下文可能仍持有各自的 filter（共享测试进程），
        // 因此以「关闭本上下文前后」的差值判定，而不是绝对 0。
        long threadsBeforeClose = whaleThreads();
        long beansBeforeClose = whaleBeans(DS_ID);
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS t_spring (id INT PRIMARY KEY)");
            st.execute("INSERT INTO t_spring VALUES (1)");
        }
        // 上下文内 whale 线程与 MBean 应存在
        assertThat(threadsBeforeClose).as("上下文运行期 whale 线程").isGreaterThan(0L);
        assertThat(beansBeforeClose).as("上下文运行期 whale MBean").isGreaterThan(0L);

        // 关闭上下文：先销毁 DataSource（其 close 触发 filter.destroy）→ 回收线程/MBean
        ctx.close();

        // 只轮询「本 ds（DS_ID）」的 MBean 消失（其他上下文的 MBean/线程可能仍在同 JVM）
        long deadline = System.currentTimeMillis() + 10000L;
        long beans = whaleBeans(DS_ID);
        while (beans != 0L && System.currentTimeMillis() < deadline) {
            Thread.sleep(50L);
            beans = whaleBeans(DS_ID);
        }
        assertThat(beans).as("上下文关闭后残留的本 ds MBean").isEqualTo(0L);
        assertThat(whaleThreads()).as("上下文关闭后 whale 线程数（不高于关闭前）")
                .isLessThanOrEqualTo(threadsBeforeClose);
        // 连接池关闭：activeCount 归零
        assertThat(ds.getActiveCount()).as("残留连接").isEqualTo(0);
    }

    private static long whaleThreads() {
        long count = 0L;
        for (Thread t : Thread.getAllStackTraces().keySet()) {
            String n = t.getName();
            if (n != null && n.startsWith("whale-audit")) {
                count++;
            }
        }
        return count;
    }

    private static long whaleBeans(String dsId) throws Exception {
        MBeanServer mbs = ManagementFactory.getPlatformMBeanServer();
        Set<ObjectName> names = mbs.queryNames(new ObjectName("whale.audit:*"), null);
        long c = 0L;
        for (ObjectName n : names) {
            if (n.toString().contains("spring-lifecycle-test")) {
                c++;
            }
        }
        return c;
    }
}
