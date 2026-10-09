package io.github.boyingliu01.whaleaudit.gate;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * SPI 注册面回归测试：META-INF/druid-filter.properties 注册的 Filter 全限定类名
 * 必须与重命名后的实际类一致（sprint-20261009-15 AC-3.2）。
 * 该文件是 Druid 按 SPI 加载 Filter 的唯一入口，漏改会编译全绿但运行时找不到 Filter。
 */
class DruidFilterRegistrationTest {

    private static final String EXPECTED_FQN =
            "io.github.boyingliu01.whaleaudit.filter.WhaleAuditFilter";

    private static Path repoRoot() throws IOException {
        Path dir = Paths.get("").toAbsolutePath();
        while (dir != null) {
            if (Files.isDirectory(dir.resolve("whaleaudit-core"))
                    && Files.isDirectory(dir.resolve("whaleaudit-demo"))) {
                return dir;
            }
            dir = dir.getParent();
        }
        throw new IOException("repo root not found");
    }

    @Test
    void druidFilterShortNameRegistersRenamedFilterClass() throws Exception {
        Properties props = new Properties();
        try (InputStream in = getClass().getClassLoader()
                .getResourceAsStream("META-INF/druid-filter.properties")) {
            if (in == null) {
                fail("META-INF/druid-filter.properties not on test classpath; fail-closed");
            }
            props.load(in);
        }
        String registered = props.getProperty("druid.filters.whaleAudit");
        if (registered == null || registered.trim().isEmpty()) {
            fail("druid.filters.whaleAudit missing or blank in META-INF/druid-filter.properties");
        }
        assertEquals(EXPECTED_FQN, registered.trim(),
                "SPI registration must point to the renamed Filter class");
        // 注册的类必须真实可加载（Class.forName 校验，防包名拼写漂移）
        Class.forName(registered.trim());
    }

    @Test
    void versionFileMatchesPomVersionWithFourSegmentConvention() throws IOException {
        Path root = repoRoot();
        String versionFile = new String(
                Files.readAllBytes(root.resolve("VERSION")), StandardCharsets.UTF_8).trim();
        String pom = new String(
                Files.readAllBytes(root.resolve("pom.xml")), StandardCharsets.UTF_8);
        // 锚定 project 自身坐标（whaleaudit-parent 的 <version>），而非 pom 中任意首个三段式版本
        Matcher m = Pattern.compile(
                "<artifactId>whaleaudit-parent</artifactId>\\s*<version>(\\d+\\.\\d+\\.\\d+)</version>")
                .matcher(pom);
        assertTrue(m.find(),
                "no 3-segment <version> anchored to whaleaudit-parent found in root pom; fail-closed");
        String pomVersion = m.group(1);
        assertEquals(pomVersion + ".0", versionFile,
                "VERSION must be the 4-segment form of the pom version (e.g. 0.3.0 <-> 0.3.0.0)");
    }
}
