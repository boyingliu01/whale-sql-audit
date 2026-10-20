package io.github.boyingliu01.whaleaudit.filter;

import com.alibaba.druid.pool.DruidDataSource;
import io.github.boyingliu01.whaleaudit.config.RuleConfigLoader;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * fail-open 的<b>端到端</b>验证（R-04）：初始化失败后业务 SQL 必须照常执行。
 *
 * <p>这是 whaleAudit 最核心的安全承诺——审计组件绝不能因为自身配置错误
 * 而打断业务。{@code WhaleAuditFilterLifecycleTest} 只验证"init 不抛异常"，
 * 本类进一步验证"init 失败的连接池仍能正常跑 SQL"，是真正有意义的那一半。</p>
 *
 * <p>触发方式：给外部配置文件写一个非法规则级别，让 {@code RuleConfigLoader} 在
 * 构建阶段抛异常，从而走 {@code WhaleAuditFilter.init} 的 catch 分支。</p>
 */
class WhaleAuditFailOpenIntegrationTest {

    private static final String URL_TMPL = "jdbc:h2:mem:wa_failopen_%s;MODE=MySQL;DB_CLOSE_DELAY=-1";

    @TempDir
    Path tmpDir;

    private final List<DruidDataSource> dataSources = new ArrayList<DruidDataSource>();

    @AfterEach
    void tearDown() {
        for (DruidDataSource ds : dataSources) {
            try {
                ds.close();
            } catch (Exception ignored) {
                // 清理阶段关闭失败不影响测试结论
            }
        }
        dataSources.clear();
        System.clearProperty(RuleConfigLoader.SYS_PROP_CONFIG_PATH);
    }

    private DruidDataSource dataSource(String name, String... configLines) throws Exception {
        File configFile = tmpDir.resolve("failopen-" + name + ".properties").toFile();
        List<String> all = new ArrayList<String>(java.util.Arrays.asList(configLines));
        all.add("");
        Files.write(configFile.toPath(), all, StandardCharsets.UTF_8);
        System.setProperty(RuleConfigLoader.SYS_PROP_CONFIG_PATH, configFile.getAbsolutePath());

        Properties jdbc = new Properties();
        jdbc.setProperty("whale.audit.dbtype", "mysql");
        jdbc.setProperty("whale.audit.env", "test");
        jdbc.setProperty("whale.audit.dataSourceId", name);

        DruidDataSource ds = new DruidDataSource();
        dataSources.add(ds);
        ds.setUrl(String.format(URL_TMPL, name));
        ds.setDriverClassName("org.h2.Driver");
        ds.setUsername("sa");
        ds.setPassword("");
        ds.setConnectProperties(jdbc);
        ds.setFilters("whaleAudit");
        ds.setInitialSize(1);
        ds.init();
        return ds;
    }

    /** 非法规则级别导致初始化失败，但业务 SQL 必须照常执行（fail-open 核心承诺） */
    @Test
    void businessSqlStillWorksWhenConfigIsInvalid() throws Exception {
        // 用 ASCII 非法值：properties 文件默认按 ISO-8859-1 读取，中文会变成乱码，
        // 虽然同样能触发非法枚举，但日志里的错误信息不可读，影响排障体验
        DruidDataSource ds = dataSource("badlevel",
                "whale.audit.rule.WH001.level=NOT_A_VALID_LEVEL");

        Connection conn = ds.getConnection();
        try {
            Statement st = conn.createStatement();
            try {
                st.execute("CREATE TABLE fo (id INT PRIMARY KEY, name VARCHAR(32))");
                st.execute("INSERT INTO fo VALUES (1, 'a')");
                // 这条 SQL 在正常配置下会触发 WH001/WH002 告警（无 WHERE + 裸 *），
                // 但初始化已失败 → filter 处于全放行态，必须不被拦截、也不报错
                ResultSet rs = st.executeQuery("SELECT * FROM fo");
                try {
                    assertThat(rs.next()).as("fail-open 下查询应正常返回数据").isTrue(); // NOPMD CheckResultSet mock 的 ResultSet 无游标语义
                    assertThat(rs.getInt(1)).isEqualTo(1);
                } finally {
                    rs.close();
                }
                // 无 WHERE 的 UPDATE 也必须放行（正常配置下 WH001=error 会阻断）
                st.executeUpdate("UPDATE fo SET name = 'b'");
            } finally {
                st.close();
            }
        } finally {
            conn.close();
        }
    }

    /** 配置文件不存在时也应 fail-open（最常见的使用者错误之一） */
    @Test
    void businessSqlStillWorksWhenConfigFileMissing() throws Exception {
        System.setProperty(RuleConfigLoader.SYS_PROP_CONFIG_PATH,
                tmpDir.resolve("does-not-exist.properties").toAbsolutePath().toString());

        Properties jdbc = new Properties();
        jdbc.setProperty("whale.audit.dbtype", "mysql");
        jdbc.setProperty("whale.audit.env", "test");
        jdbc.setProperty("whale.audit.dataSourceId", "missing");

        DruidDataSource ds = new DruidDataSource();
        dataSources.add(ds);
        ds.setUrl(String.format(URL_TMPL, "missing"));
        ds.setDriverClassName("org.h2.Driver");
        ds.setUsername("sa");
        ds.setPassword("");
        ds.setConnectProperties(jdbc);
        ds.setFilters("whaleAudit");
        ds.setInitialSize(1);
        ds.init();

        Connection conn = ds.getConnection();
        try {
            Statement st = conn.createStatement();
            try {
                st.execute("SELECT 1");
            } finally {
                st.close();
            }
        } finally {
            conn.close();
        }
    }

    /** 初始化成功的连接池也必须能正常关闭（不残留线程导致 JVM 挂起） */
    @Test
    void normalDataSourceClosesCleanly() throws Exception {
        DruidDataSource ds = dataSource("normal", "whale.audit.rule.WH001.level=warn");
        Connection conn = ds.getConnection();
        try {
            Statement st = conn.createStatement();
            try {
                st.execute("SELECT 1");
            } finally {
                st.close();
            }
        } finally {
            conn.close();
        }
        ds.close();
        assertThat(ds.isClosed()).isTrue();
    }
}
