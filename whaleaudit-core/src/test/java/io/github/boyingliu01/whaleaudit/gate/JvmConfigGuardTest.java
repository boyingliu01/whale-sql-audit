package io.github.boyingliu01.whaleaudit.gate;

// @no-test-required: 本文件自身即测试，无需配套测试类
import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * {@code .mvn/jvm.config} 的形态守卫。
 *
 * <p><b>它拦的是什么</b>：Maven 的两个启动器（{@code bin/mvn} 与 {@code bin/mvn.cmd}）
 * 都把 {@code jvm.config} <b>逐行原样</b>当成 JVM 参数，<b>不解析注释</b>。
 * 于是 {@code #} 开头的那一行会成为 JVM 的第一个非选项参数，被当作主类名：</p>
 *
 * <pre>
 *   错误: 找不到或无法加载主类 #
 *   原因: java.lang.ClassNotFoundException: #
 * </pre>
 *
 * <p>后果不是「构建失败」，而是 <b>Maven 根本起不来</b>——{@code mvn -v} 同样失败。
 * 本仓库在 2026-11-02 的提交 {@code 0f13a9f} 中引入过带注释的 {@code jvm.config}，
 * 造成 {@code mvn} 全面不可用，直到同日的修复提交才恢复。</p>
 *
 * <p><b>为什么守卫仍要有「纯逻辑」这一层</b>：注释存在时 {@code mvn} 自身就起不来，
 * 因此「读真实文件」那条断言<b>永远跑不到</b>——它只在 IDE 跑测试（不经 Maven 启动器）
 * 或 CI 换用别的启动器时才有机会执行。把判定逻辑抽成可单测的纯函数，
 * 才能保证「注释会被判红」这件事在任何执行路径下都被验证过，
 * 而不是只在 Maven 恰好还能启动的那条路径上成立。</p>
 *
 * <p>说明文字<b>不</b>写在本文件里——{@code jvm.config} 里不能有注释（那正是本用例守的东西）。
 * 说明放在 {@code .mvn/README.md}。</p>
 */
@DisplayName("Maven jvm.config 形态守卫（只含 JVM 参数，不得有注释行）")
class JvmConfigGuardTest {

    /** {@code jvm.config} 在仓库根下的相对路径。 */
    private static final String CONFIG_RELATIVE = ".mvn/jvm.config";

    /** 构造期编码固定所必需的属性名。 */
    private static final String[] REQUIRED_ENCODING_PROPERTIES = {
            "-Dfile.encoding=UTF-8",
            "-Dsun.stdout.encoding=UTF-8",
            "-Dsun.stderr.encoding=UTF-8"
    };

    /**
     * 找出配置里<b>不是 JVM 参数</b>的行。
     *
     * <p>判定口径：非空行必须以 {@code -} 开头。空白行放行（文件末尾的换行会留一行空串），
     * 其余一律判违规——包括 {@code #} 注释行与任何自然语言说明。</p>
     *
     * @param lines 配置的各行
     * @return 违规行的描述（形如「第 N 行: 内容」）；无违规时为空列表
     */
    static List<String> offendingLines(List<String> lines) {
        List<String> offenders = new ArrayList<String>();
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i).trim();
            if (line.isEmpty()) {
                continue;
            }
            if (!line.startsWith("-")) {
                offenders.add("第 " + (i + 1) + " 行: " + line);
            }
        }
        return offenders;
    }

    @Test
    @DisplayName("注释行会被判为违规（判定逻辑本身可单测，不依赖 Maven 启动器）")
    void commentLineIsRejected() {
        List<String> withComment = Arrays.asList(
                "# 构建期编码固定为 UTF-8。",
                "-Dfile.encoding=UTF-8",
                "-Dsun.stdout.encoding=UTF-8");

        assertThat(offendingLines(withComment))
                .as("# 开头的注释行必须被判为违规（Maven 启动器不解析注释，"
                        + "它会被当作主类名，导致 mvn 全面不可用）")
                .hasSize(1)
                .anyMatch(line -> line.contains("第 1 行"));

        assertThat(offendingLines(Arrays.asList(
                "-Dfile.encoding=UTF-8",
                "",
                "-Dsun.stdout.encoding=UTF-8")))
                .as("纯参数行与空行不得被判为违规")
                .isEmpty();
    }

    @Test
    @DisplayName("每一非空行都必须是 JVM 参数（注释行会让 mvn 完全起不来）")
    void everyNonBlankLineIsAJvmOption() throws IOException {
        assertThat(offendingLines(readConfigLines()))
                .as(".mvn/jvm.config 的每一非空行都必须以 '-' 开头（JVM 参数形态）。"
                        + "Maven 的启动器不解析注释：'#' 开头的行会被当作主类名，"
                        + "导致 'mvn' 全面不可用（找不到或无法加载主类 #）。"
                        + "说明文字请写到 .mvn/README.md")
                .isEmpty();
    }

    @Test
    @DisplayName("构造期编码固定所需的属性不得被删掉")
    void requiredEncodingPropertiesArePresent() throws IOException {
        String content = String.join("\n", readConfigLines());

        for (String property : REQUIRED_ENCODING_PROPERTIES) {
            assertThat(content)
                    .as(".mvn/jvm.config 必须包含 %s（删掉它会让中文模块名在控制台输出成非法 UTF-8 字节）",
                            property)
                    .contains(property);
        }
    }

    /**
     * 读出 {@code jvm.config} 的各行。
     *
     * <p>找不到文件时<b>直接失败</b>，不回退成「空配置通过」：文件缺失本身就是要拦的状态
     * （构建期编码会随环境漂移），而且「读不到就当没问题」正是这类守卫最典型的假绿。</p>
     */
    private static List<String> readConfigLines() throws IOException {
        Path config = resolveRepoRoot().resolve(Paths.get(CONFIG_RELATIVE));
        assertThat(Files.isRegularFile(config))
                .as(".mvn/jvm.config 必须存在（构建期编码固定依赖它）: %s", config)
                .isTrue();
        return Files.readAllLines(config, StandardCharsets.UTF_8);
    }

    /** 向上找出同时含 {@code whaleaudit-core} 与 {@code whaleaudit-demo} 的仓库根。 */
    private static Path resolveRepoRoot() {
        Path start = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        Path dir = start;
        while (dir != null) {
            if (Files.isDirectory(dir.resolve("whaleaudit-core"))
                    && Files.isDirectory(dir.resolve("whaleaudit-demo"))) {
                return dir;
            }
            dir = dir.getParent();
        }
        throw new AssertionError("repo-root 解析失败：自 " + start
                + " 向上未找到同时含 whaleaudit-core 与 whaleaudit-demo 的祖先目录");
    }
}
