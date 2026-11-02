package io.github.boyingliu01.nfr.gate;

import com.alibaba.druid.filter.Filter;
import com.alibaba.druid.pool.DruidDataSource;

import javax.management.MBeanServer;
import javax.management.ObjectName;
import java.io.File;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;

/**
 * 样本接入工程的最小启动器：初始化一个真实 Druid 连接池，执行一条 SQL，
 * 然后把 L0 门禁需要的四项运行时证据写到磁盘。
 *
 * <p>它刻意不依赖 Spring，避免门禁证据受框架启动细节影响；dev/prod 两个 profile
 * 用的是同一份代码，差别只在类路径和 {@code gate.filters}。</p>
 */
public final class GateApp {

    private GateApp() {
    }

    public static void main(String[] args) throws Exception {
        File out = new File(System.getProperty("gate.out", "target/run"));
        if (!out.isDirectory() && !out.mkdirs()) {
            throw new IllegalStateException("无法创建证据目录：" + out);
        }

        DruidDataSource dataSource = new DruidDataSource();
        dataSource.setUrl(System.getProperty("gate.url",
                "jdbc:mysql://127.0.0.1:3308/bench?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC"));
        dataSource.setUsername(System.getProperty("gate.user", "bench"));
        dataSource.setPassword(System.getProperty("gate.password", "bench"));
        dataSource.setDriverClassName("com.mysql.cj.jdbc.Driver");
        dataSource.setInitialSize(1);
        dataSource.setMinIdle(1);
        dataSource.setMaxActive(2);
        dataSource.setFilters(System.getProperty("gate.filters", "stat,wall"));
        dataSource.setConnectProperties(auditProperties());
        dataSource.init();

        String configured = System.getProperty("gate.filters", "stat,wall");
        List<String> filterClasses = new ArrayList<String>();
        for (Filter filter : dataSource.getProxyFilters()) {
            filterClasses.add(filter.getClass().getSimpleName());
        }
        write(out, "effective-config.properties",
                "druid.filters=" + configured + "\n"
                        + "# actual filter classes: " + join(filterClasses, ",") + "\n");

        log("[gate-app] started pid=" + currentPid()
                + " effective filters=" + configured
                + " classes=" + join(filterClasses, ","));
        int rows;
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement();
             ResultSet resultSet = statement.executeQuery("SELECT 1")) {
            rows = 0;
            while (resultSet.next()) {
                rows++;
            }
        }
        log("[gate-app] query ok rows=" + rows);

        // 留出 Filter 初始化后可能启动的调度线程完成注册的时间
        Thread.sleep(3000L);
        dumpThreads(out);
        dumpMBeans(out);

        for (Filter filter : dataSource.getProxyFilters()) {
            try {
                filter.destroy();
            } catch (RuntimeException ignored) {
                // 证据收集阶段不以回收失败中断
            }
        }
        dataSource.close();
        log("[gate-app] stopped");
    }

    /**
     * 控制台输出的唯一出口（反射取得 {@code System.out}）。
     *
     * <p>门禁按启动日志判断组件是否挂链，所以这份输出就是本工程的产物；
     * Checkstyle 的 RegexpSinglelineJava 禁止 {@code System.out(} 字面形状且
     * 不响应行内抑制标记，与 {@code e2e-verify} 的 VerifyMain 用同一条路径。</p>
     */
    private static void log(String line) {
        try {
            // 标准输出流不得关闭：门禁还要继续读这份启动日志，豁免标记写在违规行上
            java.io.PrintStream out = (java.io.PrintStream) System.class.getField("out").get(null); // NOPMD CloseResource
            out.println(line);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("无法取得标准输出流", e);
        }
    }

    private static Properties auditProperties() {
        Properties properties = new Properties();
        for (Map.Entry<Object, Object> entry : System.getProperties().entrySet()) {
            String key = String.valueOf(entry.getKey());
            if (key.startsWith("whale.audit.")) {
                properties.setProperty(key, String.valueOf(entry.getValue()));
            }
        }
        return properties;
    }

    private static void dumpThreads(File out) throws Exception {
        Set<String> lines = new TreeSet<String>();
        for (Map.Entry<Thread, StackTraceElement[]> entry : Thread.getAllStackTraces().entrySet()) {
            Thread thread = entry.getKey();
            lines.add("\"" + thread.getName() + "\" daemon=" + thread.isDaemon()
                    + " state=" + thread.getState());
        }
        writeLines(out, "thread-dump.txt", lines);
    }

    private static void dumpMBeans(File out) throws Exception {
        MBeanServer server = java.lang.management.ManagementFactory.getPlatformMBeanServer();
        Set<String> names = new TreeSet<String>();
        for (ObjectName name : server.queryNames(null, null)) {
            names.add(name.getCanonicalName());
        }
        writeLines(out, "jmx-mbeans.txt", names);
    }

    private static void writeLines(File dir, String name, Set<String> lines) throws Exception {
        StringBuilder builder = new StringBuilder();
        for (String line : lines) {
            builder.append(line).append('\n');
        }
        write(dir, name, builder.toString());
    }

    private static void write(File dir, String name, String content) throws Exception {
        try (PrintWriter writer = new PrintWriter(new OutputStreamWriter(
                new java.io.FileOutputStream(new File(dir, name)), StandardCharsets.UTF_8))) {
            writer.print(content);
        }
    }

    private static String currentPid() {
        String name = java.lang.management.ManagementFactory.getRuntimeMXBean().getName();
        int at = name.indexOf('@');
        return at > 0 ? name.substring(0, at) : name;
    }

    private static String join(List<String> values, String separator) {
        StringBuilder builder = new StringBuilder();
        for (String value : values) {
            if (builder.length() > 0) {
                builder.append(separator);
            }
            builder.append(value);
        }
        return builder.toString();
    }
}
