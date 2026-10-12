package io.github.boyingliu01.whaleaudit.demo;

import com.alibaba.druid.pool.DruidDataSource;
import io.github.boyingliu01.whaleaudit.config.RuleConfigLoader;
import io.github.boyingliu01.whaleaudit.filter.WhaleAuditFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * demo harness 共享支撑：filter 链查找 + 外部配置切换（三级覆盖的中间级）。
 *
 * <p>抽出动机：{@link WhaleAuditDemoHarness}（场景 1-5）与
 * {@link DialogSurveyE2EHarness}（场景 6）都需要「写临时 properties 指向
 * {@link RuleConfigLoader#SYS_PROP_CONFIG_PATH} → filter.reload() 热加载 →
 * 清除恢复」这套外部配置切换，逻辑逐字相同；收敛到此单一实现避免重复代码
 * （jscpd 门禁）。</p>
 *
 * <p>filter 查找在两侧有意保持不同实现（本类 stream / 主 harness 循环）：
 * 主 harness 构造器的 SpotBugs 构造器抛出豁免已登记在 exemptions.yaml，
 * 改动其构造器会使登记失效，故不收敛此处。</p>
 */
final class DemoHarnessSupport {

    private DemoHarnessSupport() {
    }

    /** 从 Druid filter 链中取 whaleAudit filter；缺失即装配错误（fail-fast） */
    static WhaleAuditFilter whaleAuditFilter(DruidDataSource dataSource) {
        return dataSource.getProxyFilters().stream()
                .filter(f -> f instanceof WhaleAuditFilter)
                .map(f -> (WhaleAuditFilter) f)
                .findFirst()
                .orElseThrow(() -> new IllegalStateException(
                        "whaleAudit filter 不在 Druid filter 链中，检查 filters= 配置"));
    }

    /** 写外部配置临时文件并指向系统属性（调用方负责 {@code filter.reload()} 热加载） */
    static void writeConfig(String... lines) throws IOException {
        Path file = Files.createTempFile("whale-audit-demo-override-", ".properties");
        StringBuilder sb = new StringBuilder();
        for (String line : lines) {
            sb.append(line).append('\n');
        }
        Files.write(file, sb.toString().getBytes(StandardCharsets.UTF_8));
        System.setProperty(RuleConfigLoader.SYS_PROP_CONFIG_PATH, file.toAbsolutePath().toString());
    }

    /** 清除外部配置指向并热加载恢复 classpath 默认，删除临时文件 */
    static void clearConfig(WhaleAuditFilter filter) throws IOException {
        Path file = null;
        String path = System.getProperty(RuleConfigLoader.SYS_PROP_CONFIG_PATH);
        if (path != null) {
            file = java.nio.file.Paths.get(path);
        }
        System.clearProperty(RuleConfigLoader.SYS_PROP_CONFIG_PATH);
        filter.reload();
        if (file != null) {
            Files.deleteIfExists(file);
        }
    }
}
