package io.github.boyingliu01.whaleaudit.demo;

import com.alibaba.druid.DbType;
import com.alibaba.druid.filter.Filter;
import com.alibaba.druid.pool.DruidDataSource;
import com.alibaba.druid.wall.WallFilter;
import io.github.boyingliu01.whaleaudit.filter.WhaleAuditFilter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

import java.sql.SQLException;
import java.util.Properties;

/**
 * Druid 数据源装配：filters= 短名链序 + whaleAudit JDBC 参数注入。
 *
 * <p>链序与归属矩阵结论的完整注释见 application.yml；这里只做装配。</p>
 */
@Configuration
public class DemoDataSourceConfig {

    @Bean(destroyMethod = "close")
    public DruidDataSource dataSource(Environment env) throws SQLException {
        DruidDataSource ds = new DruidDataSource();
        ds.setUrl(env.getProperty("spring.datasource.url"));
        ds.setDriverClassName(env.getProperty("spring.datasource.driver-class-name"));
        ds.setUsername(env.getProperty("spring.datasource.username", "sa"));
        ds.setPassword(env.getProperty("spring.datasource.password", ""));
        ds.setValidationQuery("SELECT 1");

        // §6 推荐链序：stat,whaleAudit,wall（whaleAudit 在 wall 前，wall 阻断的 SQL 也先被审计观测）
        ds.setFilters(env.getProperty("druid.filters", "stat,whaleAudit,wall"));

        // 场景 1-5 语料为无引号标准 SQL，wall 方言对齐 mysql 即可；
        // 场景 6（dialog-survey PG 方言语料）运行期临时切 postgresql 后恢复
        //（mysql 方言下 "AuditLog" 是字符串字面量，wall 会误判）
        for (Filter f : ds.getProxyFilters()) {
            if (f instanceof WallFilter) {
                ((WallFilter) f).setDbType(DbType.mysql);
            }
        }

        // whaleAudit 配置经 JDBC connectProperties 注入（三级覆盖中优先级最高）
        Properties whaleProps = new Properties();
        whaleProps.setProperty(WhaleAuditFilter.KEY_DATA_SOURCE_ID,
                env.getProperty("whale.audit.data-source-id", "demo"));
        // env=dev：error 级规则可真实阻断（env=prod 强制 shadow=true，G1 fail-closed）
        whaleProps.setProperty("whale.audit.env", env.getProperty("whale.audit.env", "dev"));
        // shadow 不注入 → 出厂默认 true（观测先行）
        ds.setConnectProperties(whaleProps);

        ds.init();
        return ds;
    }
}
