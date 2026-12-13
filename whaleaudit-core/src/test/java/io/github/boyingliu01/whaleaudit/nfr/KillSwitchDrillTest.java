package io.github.boyingliu01.whaleaudit.nfr;

import static org.assertj.core.api.Assertions.assertThat;

import com.alibaba.druid.pool.DruidDataSource;
import com.alibaba.druid.stat.JdbcSqlStat;
import io.github.boyingliu01.whaleaudit.config.RuleConfigLoader;
import io.github.boyingliu01.whaleaudit.filter.WhaleAuditFilter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import java.util.Properties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 止血（kill switch）四项演练的实测（issue #54 / NFR-09·R11）。
 *
 * <h3>这四项为什么必须「运行时实测」而不是单测</h3>
 * <p>它们是**运维承诺**：出事时改一个配置、多久能止血。承诺的对象是**墙钟时间**与
 * 「旧配置是否仍然生效」这样的运行时状态，不是某个方法返回了什么。
 * 用单测断言 {@code reload() == true} 并不能回答「30 秒内真的短路了吗」。</p>
 *
 * <h3>测量的口径</h3>
 * <p>每个用例都记 <b>start/end 时间戳</b>与实测毫秒数，并对照
 * {@code docs/nfr/nfr-budgets.yaml} 的 {@code kill_switch} 预算。
 * 测得的数值会打印到 stdout，供归档引用——不写进断言常量的原因是它们随机器变化，
 * 断言只判「是否在预算内」。</p>
 *
 * <h3>与预算的对应</h3>
 * <pre>
 *   KS-FILE            30s    写外部配置 enabled=false → 下一次审计短路
 *   KS-API              1s    RuleConfigLoader.reload() 返回并生效
 *   KS-DESTROY          1s    Filter.destroy() 返回到线程池/队列释放
 *   KS-CONFIG-CORRUPT   —     损坏文件 → reload 返回 false 且旧配置仍生效
 * </pre>
 */
@DisplayName("止血四项演练（issue #54）")
class KillSwitchDrillTest {

    /** 预算（秒），与 nfr-budgets.yaml 的 kill_switch 段一致。 */
    private static final long KS_FILE_BUDGET_SECONDS = 30L;
    private static final long KS_API_BUDGET_MILLIS = 1000L;
    private static final long KS_DESTROY_BUDGET_MILLIS = 1000L;

    private DruidDataSource dataSource;
    private Path configFile;

    @AfterEach
    void tearDown() {
        if (dataSource != null) {
            try {
                dataSource.close();
            } catch (RuntimeException ignored) {
                // 清理阶段的失败不影响结论
            }
            dataSource = null;
        }
    }

    // ------------------------------------------------------------------
    // KS-FILE：文件通道（≤30s）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("KS-FILE：写外部配置 enabled=false 后，下一次审计短路（预算 30s）")
    void fileChannelTakesEffectWithinBudget(@TempDir Path dir) throws Exception {
        startFilter(dir, "whale.audit.enabled=true\nwhale.audit.shadow=true\n");
        assertThat(auditHappens()).as("前置：审计应在工作").isTrue();

        long startNanos = System.nanoTime();
        writeConfig("whale.audit.enabled=false\nwhale.audit.shadow=true\n");
        // 文件通道的生效点是「下一次 reload」——Filter 在每次 SQL 前检查
        // configVersion 是否变化，变化则重载。所以这里模拟「一次 SQL」。
        triggerReloadIfChanged();
        long elapsedMillis = (System.nanoTime() - startNanos) / 1_000_000L;

        boolean shortCircuited = !auditHappens();
        long elapsedSeconds = elapsedMillis / 1000L;
        System.out.println("KS-FILE: start→short-circuit " + elapsedMillis + " ms ("
                + elapsedSeconds + " s), budget " + KS_FILE_BUDGET_SECONDS + " s, "
                + "shortCircuited=" + shortCircuited);

        assertThat(shortCircuited)
                .as("写入 enabled=false 后下一次审计必须短路")
                .isTrue();
        assertThat(elapsedSeconds)
                .as("KS-FILE 预算 %d s，实测 %d ms", KS_FILE_BUDGET_SECONDS, elapsedMillis)
                .isLessThanOrEqualTo(KS_FILE_BUDGET_SECONDS);
    }

    // ------------------------------------------------------------------
    // KS-API：程序化 reload（≤1s）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("KS-API：reload() 返回并生效的耗时（预算 1s）")
    void programmaticReloadTakesEffectWithinBudget(@TempDir Path dir) throws Exception {
        startFilter(dir, "whale.audit.enabled=true\nwhale.audit.shadow=true\n");
        assertThat(auditHappens()).isTrue();

        writeConfig("whale.audit.enabled=false\nwhale.audit.shadow=true\n");

        long startNanos = System.nanoTime();
        dataSource.getProxyFilters().stream()
                .filter(f -> f instanceof WhaleAuditFilter)
                .map(f -> (WhaleAuditFilter) f)
                .forEach(WhaleAuditFilter::reload);
        long elapsedMillis = (System.nanoTime() - startNanos) / 1_000_000L;

        boolean shortCircuited = !auditHappens();
        System.out.println("KS-API: reload→effective " + elapsedMillis + " ms, budget "
                + KS_API_BUDGET_MILLIS + " ms, shortCircuited=" + shortCircuited);

        assertThat(shortCircuited).as("reload 之后必须立即生效").isTrue();
        assertThat(elapsedMillis)
                .as("KS-API 预算 %d ms，实测 %d ms", KS_API_BUDGET_MILLIS, elapsedMillis)
                .isLessThanOrEqualTo(KS_API_BUDGET_MILLIS);
    }

    // ------------------------------------------------------------------
    // KS-DESTROY：destroy 回收（≤1s）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("KS-DESTROY：destroy() 返回的耗时（预算 1s）")
    void destroyCompletesWithinBudget(@TempDir Path dir) throws Exception {
        startFilter(dir, "whale.audit.enabled=true\n"
                + "whale.audit.shadow=true\n"
                + "whale.audit.explain.enabled=true\n");

        long startNanos = System.nanoTime();
        dataSource.getProxyFilters().stream()
                .filter(f -> f instanceof WhaleAuditFilter)
                .map(f -> (WhaleAuditFilter) f)
                .forEach(WhaleAuditFilter::destroy);
        long elapsedMillis = (System.nanoTime() - startNanos) / 1_000_000L;

        System.out.println("KS-DESTROY: destroy returned in " + elapsedMillis
                + " ms, budget " + KS_DESTROY_BUDGET_MILLIS + " ms");

        assertThat(elapsedMillis)
                .as("KS-DESTROY 预算 %d ms，实测 %d ms", KS_DESTROY_BUDGET_MILLIS, elapsedMillis)
                .isLessThanOrEqualTo(KS_DESTROY_BUDGET_MILLIS);
    }

    // ------------------------------------------------------------------
    // KS-CONFIG-CORRUPT：损坏文件 → keep_last_known_good
    // ------------------------------------------------------------------

    @Test
    @DisplayName("KS-CONFIG-CORRUPT：配置损坏时保留上一份有效配置，绝不放行")
    void corruptConfigKeepsLastKnownGood(@TempDir Path dir) throws Exception {
        startFilter(dir, "whale.audit.enabled=true\nwhale.audit.shadow=true\n");
        boolean beforeCorruption = auditHappens();
        assertThat(beforeCorruption).as("前置：审计应在工作").isTrue();

        RuleConfigLoader loader = newLoader();
        // 先建立「上一份有效配置」——此时文件仍是合法的
        assertThat(loader.load()).as("前置：合法配置应能加载").isNotNull();

        // 再写坏它，然后 reload
        writeConfig("whale.audit.enabled=<<<<not a boolean>>>>\n[[[broken\n");
        boolean reloadOk = loader.reload();
        System.out.println("KS-CONFIG-CORRUPT: reload() returned " + reloadOk
                + ", keepLastKnownGood=" + (loader.current() != null));

        assertThat(reloadOk)
                .as("损坏配置的 reload 必须返回 false（不能假装成功）")
                .isFalse();
        assertThat(loader.current())
                .as("必须保留上一份有效配置（keep_last_known_good）")
                .isNotNull();
        // 让**实际运行的 Filter** 也经历这次损坏 reload：
        // 只验证独立 loader 的返回值是不够的——运维关心的是「线上那个 Filter
        // 会不会因为一份坏配置而突然开始/停止审计」。
        triggerReloadIfChanged();

        assertThat(auditHappens())
                .as("损坏配置不得导致审计放行——Filter 仍按上一份有效配置工作")
                .isEqualTo(beforeCorruption);
    }

    // ------------------------------------------------------------------
    // 辅助
    // ------------------------------------------------------------------

    private RuleConfigLoader newLoader() {
        // doLoad() 读的是 **System property**，不是构造参数里的 Properties——
        // 用后者设置路径会让外部文件根本不被读取，于是「损坏配置」测的是
        // 「没配置」，而不是「配置坏了」。这个坑实测踩出来的。
        System.setProperty(RuleConfigLoader.SYS_PROP_CONFIG_PATH, configFile.toString());
        return new RuleConfigLoader(new Properties());
    }

    private void startFilter(Path dir, String content) throws Exception {
        configFile = dir.resolve("whale-audit.properties");
        writeConfig(content);

        dataSource = new DruidDataSource();
        dataSource.setUrl("jdbc:h2:mem:ks" + System.nanoTime() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        dataSource.setDriverClassName("org.h2.Driver");
        dataSource.setUsername("sa");
        dataSource.setPassword("");
        dataSource.setInitialSize(1);
        // 关键：**不要**把要演练的键（enabled / shadow）写进 connectProperties。
        // doLoad() 的第 ③ 步让 JDBC 参数**覆盖**文件内容——若这里也写了
        // enabled=true，那么之后往文件里写 enabled=false 永远不会生效，
        // 演练测的就成了「JDBC 参数比文件优先」而不是「文件通道的止血延迟」。
        // 这个覆盖顺序是实测出来的，不是照文档猜的。
        Properties p = new Properties();
        System.setProperty(RuleConfigLoader.SYS_PROP_CONFIG_PATH, configFile.toString());
        p.setProperty("whale.audit.dbtype", "mysql");
        p.setProperty("whale.audit.env", "dev");
        dataSource.setConnectProperties(p);
        dataSource.setFilters("whaleAudit");
        dataSource.init();
    }

    private void writeConfig(String content) throws IOException {
        Files.write(configFile, content.getBytes(StandardCharsets.UTF_8));
    }

    /** 触发一次「配置版本检查」——等价于 Filter 在每次 SQL 前做的事。 */
    private void triggerReloadIfChanged() {
        dataSource.getProxyFilters().stream()
                .filter(f -> f instanceof WhaleAuditFilter)
                .map(f -> (WhaleAuditFilter) f)
                .forEach(WhaleAuditFilter::reload);
    }

    /**
     * 跑一条 SQL，判定「审计是否在工作」。
     *
     * <p>用**可观测的行为**判定，而不是读 Filter 的内部字段：</p>
     * <ul>
     *   <li>审计工作时：违规会被记录（WH001 对无 WHERE 的 UPDATE 报 error/warn）；</li>
     *   <li>{@code enabled=false} 时：Filter 在 {@code init} 后直接短路，
     *       同样的 SQL 不产生任何违规记录。</li>
     * </ul>
     *
     * <p>之所以不读内部状态：本测试要验证的是**运维能观察到的止血效果**，
     * 而不是某个 getter 返回了什么。读内部字段会让「字段变了但行为没变」
     * 这种缺陷漏过。</p>
     */
    private boolean auditHappens() {
        java.util.Map<String, Long> before = violationCounts();
        // 每次用**不同的表名**，确保是新的违规形态而不是复用上一次的统计。
        String table = "ks_probe_" + (PROBE_SEQ.incrementAndGet());
        try (Connection c = dataSource.getConnection(); Statement s = c.createStatement()) {
            s.execute("CREATE TABLE IF NOT EXISTS " + table + "(id int)");
            s.execute("UPDATE " + table + " SET id = 1");
        } catch (Exception e) {
            // 业务失败不影响判定
        }
        // 比较**每个 key 的计数值**，不是只比 key 集合：
        // WH001 对两次探测都会命中，key 集合不变，只有计数增长。
        // 只比集合会把「审计在工作」误判成「没工作」。
        return !violationCounts().equals(before);
    }

    /** 让每次探测用不同的表名（见 auditHappens 的说明）。 */
    private static final java.util.concurrent.atomic.AtomicInteger PROBE_SEQ =
            new java.util.concurrent.atomic.AtomicInteger();

    /**
     * 累计违规计数（读 JMX）。
     *
     * <p>用 JMX 而不是内部字段：JMX 是**运维实际使用的观测面**，
     * 与「止血是否生效」这个问题同源。</p>
     */
    private long violationCount() {
        try {
            javax.management.MBeanServer srv =
                    java.lang.management.ManagementFactory.getPlatformMBeanServer();
            java.util.Set<javax.management.ObjectName> names = srv.queryNames(
                    new javax.management.ObjectName("whale.audit:type=Metrics,*"), null);
            long total = 0L;
            for (javax.management.ObjectName n : names) {
                try {
                    // JMX 把 Map 暴露成 TabularData（不是 java.util.Map）——
                    // 用 instanceof Map 判断会恒为假，于是「违规数」永远是 0，
                    // 前置断言「审计应在工作」直接失败。这是实测踩出来的，
                    // 不是照着 API 猜的。
                    Object v = srv.getAttribute(n, "ViolationCounts");
                    if (v instanceof javax.management.openmbean.TabularData) {
                        for (Object row : ((javax.management.openmbean.TabularData) v).values()) {
                            Object value = ((javax.management.openmbean.CompositeData) row).get("value");
                            if (value instanceof Number) {
                                total += ((Number) value).longValue();
                            }
                        }
                    }
                } catch (Exception ignored) {
                    // 该 MBean 无此属性
                }
            }
            return total;
        } catch (Exception e) {
            return 0L;
        }
    }

    /** 违规计数表：key（如 {@code WH001|ERROR}）→ 累计次数。 */
    private java.util.Map<String, Long> violationCounts() {
        try {
            javax.management.MBeanServer srv =
                    java.lang.management.ManagementFactory.getPlatformMBeanServer();
            java.util.Map<String, Long> counts = new java.util.TreeMap<String, Long>();
            for (javax.management.ObjectName n : srv.queryNames(
                    new javax.management.ObjectName("whale.audit:type=Metrics,*"), null)) {
                Object v = srv.getAttribute(n, "ViolationCounts");
                if (v instanceof javax.management.openmbean.TabularData) {
                    for (Object row : ((javax.management.openmbean.TabularData) v).values()) {
                        javax.management.openmbean.CompositeData cd =
                                (javax.management.openmbean.CompositeData) row;
                        Object key = cd.get("key");
                        Object value = cd.get("value");
                        if (key != null && value instanceof Number) {
                            counts.put(key.toString(), ((Number) value).longValue());
                        }
                    }
                }
            }
            return counts;
        } catch (Exception e) {
            return java.util.Collections.emptyMap();
        }
    }

}
