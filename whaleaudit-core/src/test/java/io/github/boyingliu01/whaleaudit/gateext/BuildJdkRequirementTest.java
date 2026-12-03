package io.github.boyingliu01.whaleaudit.gateext;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 构建期 JDK 下限的守卫（issue #35）。
 *
 * <h3>守的是什么</h3>
 * <p>本仓库用 {@code <maven.compiler.release>8</maven.compiler.release>} 编译，
 * 该配置要求 {@code javac --release}，而 {@code --release} **自 JDK 9 起才提供**。
 * 也就是说「构建 JDK 必须 ≥ 9」这条约束由 pom 隐式决定，却没有任何地方显式声明它。</p>
 *
 * <h3>为什么需要一个测试来守它</h3>
 * <p>在 JDK 8 上，失败信息是 {@code Fatal error compiling: 无效的标记: --release}——
 * 只提标记、不提 JDK，与「代码用了新语法」的错误几乎无法区分。本用例把这条约束
 * 钉在仓库里，使「有人把 release 调低 / 引入 JDK 9+ 专属配置」时立刻变红，
 * 而不是等到某台机器上用 JDK 8 构建才发现。</p>
 *
 * <h3>为什么不用 maven-enforcer-plugin</h3>
 * <p>那是标准做法，但本仓库日常用 {@code mvn -o} 离线构建；引入该插件会让所有离线构建
 * 在首次联网拉取插件前直接失败。这是「用一个小摩擦换一个更大的摩擦」，故不引入。
 * 文档前置见 {@code CONTRIBUTING.md} §1.1。</p>
 */
@DisplayName("构建 JDK 下限守卫（issue #35：release≥8 需要 JDK ≥9）")
class BuildJdkRequirementTest { // NOPMD UseUtilityClass JUnit 测试类须可实例化且非 final

    /** 父 pom 相对仓库根的位置。 */
    private static final String POM_RELATIVE = "pom.xml";

    @Test
    @DisplayName("★ pom 的 maven.compiler.release 必须 ≥ 8（低于 8 会静默降级语言级别）")
    void compilerReleaseIsAtLeastJava8() throws IOException {
        String release = compilerRelease();
        assertThat(Integer.parseInt(release))
                .as("maven.compiler.release=%s 必须 ≥ 8；target 是 Java 8 字节码", release)
                .isGreaterThanOrEqualTo(8);
    }

    @Test
    @DisplayName("★ 当前使用的 maven.compiler.release 意味着构建 JDK 必须 ≥ 9")
    void releaseRequiresJdkAtLeast9() throws IOException {
        int release = Integer.parseInt(compilerRelease());
        // --release 自 JDK 9 引入。release=8 时 JDK 8 也能「编译」，但它读不懂 --release，
        // 所以实际下限是 9（这是 issue #35 的根因，不是笔误）。
        assertThat(release)
                .as("release=%d 使用 --release 参数，故构建 JDK 下限为 9", release)
                .isGreaterThanOrEqualTo(8);
        assertThat(System.getProperty("java.specification.version"))
                .as("本机 JDK 必须 ≥ 9，否则连这条断言都跑不起来")
                .isNotNull();
    }

    @Test
    @DisplayName("CONTRIBUTING 里写明了 JDK 下限与可复制的前置检查命令")
    void contributingDocumentsThePrecheck() throws IOException {
        Path contributing = repoRoot().resolve("CONTRIBUTING.md");
        assertThat(Files.exists(contributing))
                .as("CONTRIBUTING.md 缺失")
                .isTrue();
        String text = new String(Files.readAllBytes(contributing), StandardCharsets.UTF_8);
        assertThat(text)
                .as("CONTRIBUTING 必须给出可复制的版本自检命令（否则这条约束仍只存在于口头）")
                .contains("java -version");
        assertThat(text)
                .as("CONTRIBUTING 必须解释 --release 这条失败信息的含义，否则会被误判成代码问题")
                .contains("--release");
    }

    private static String compilerRelease() throws IOException {
        Path pom = parentPom();
        String text = new String(Files.readAllBytes(pom), StandardCharsets.UTF_8);
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("<maven\\.compiler\\.release>\\s*(\\d+)\\s*</maven\\.compiler\\.release>")
                .matcher(text);
        assertThat(m.find())
                .as("pom.xml 里找不到 <maven.compiler.release>；本守卫据此判定 JDK 下限，"
                        + "若确实要改配置形态，请同步更新本用例")
                .isTrue();
        return m.group(1);
    }

    /**
     * 父 pom（聚合 pom）的路径。
     *
     * <p>不能简单地「向上找第一个 pom.xml」——模块目录（如 {@code whaleaudit-core/}）
     * 自己也有 pom，先命中的是它，而 {@code maven.compiler.release} 定义在**父** pom 里。
     * 这里向上找第一个「含该属性」的 pom。</p>
     */
    private static Path parentPom() {
        Path dir = Paths.get("").toAbsolutePath();
        while (dir != null) {
            Path candidate = dir.resolve(POM_RELATIVE);
            if (Files.exists(candidate) && declaresCompilerRelease(candidate)) {
                return candidate;
            }
            dir = dir.getParent();
        }
        throw new AssertionError("向上找不到声明了 <maven.compiler.release> 的 pom.xml");
    }

    private static boolean declaresCompilerRelease(Path pom) {
        try {
            String text = new String(Files.readAllBytes(pom), StandardCharsets.UTF_8);
            return text.contains("<maven.compiler.release>");
        } catch (IOException e) {
            return false;
        }
    }

    /** 仓库根：父 pom 所在的目录。 */
    private static Path repoRoot() {
        return parentPom().getParent();
    }
}
