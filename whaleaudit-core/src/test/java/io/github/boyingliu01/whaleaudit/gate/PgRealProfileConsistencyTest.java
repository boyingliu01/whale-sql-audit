package io.github.boyingliu01.whaleaudit.gate;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * {@code pg-real} profile 的构建配置守卫（AC-026）。
 *
 * <p>守的是一条<b>写错了也不会报错</b>的约定：</p>
 * <ul>
 *   <li>「默认 mvn verify 不依赖任何外部 PostgreSQL」——若有人把 PG 驱动挪进模块的正式
 *       {@code <dependencies>}，默认构建就会多拉一个依赖（离线仓库里没有就直接构建失败），
 *       而所有测试仍然全绿，因为驱动到位与否跟断言无关。</li>
 *   <li>「驱动只在 test scope」——若 scope 写成 {@code compile}，PG 驱动会进运行时产物，
 *       让「零额外运行时依赖」这条产品承诺失效；这一点在任何测试里都不会暴露。</li>
 *   <li>「profile 默认不激活」——若有人加了 {@code <activeByDefault>true</activeByDefault>}，
 *       默认构建就偷偷带上 PG 依赖树，同样不会有任何红灯。</li>
 * </ul>
 *
 * <p>因此这里直接读 pom 文本做断言：契约写在构建文件里，就由构建文件自己作证。</p>
 */
@DisplayName("pg-real profile 构建配置守卫（默认不激活 / 驱动 test scope）")
class PgRealProfileConsistencyTest {

    private static final String ROOT_POM = "pom.xml";
    private static final String CORE_POM = "whaleaudit-core/pom.xml";
    private static final String SMOKE_TEST =
            "whaleaudit-core/src/test/java/io/github/boyingliu01/whaleaudit/explain/PostgresRealSmokeTest.java";

    /** profile 块（profile 之间不嵌套，取最外层即可）。 */
    private static final Pattern PROFILE_BLOCK =
            Pattern.compile("<profile>(.*?)</profile>", Pattern.DOTALL);

    /** 连接串环境变量名：代码与 pom 注释必须一致，否则使用者照 pom 抄会踩空。 */
    private static final String URL_ENV = "WHALEAUDIT_PG_URL";

    @Test
    @DisplayName("pg-real profile 存在、默认不激活、驱动为 test scope")
    void pgRealProfileIsInactiveByDefaultAndTestScoped() throws IOException {
        Path repoRoot = resolveRepoRoot();
        String corePom = read(repoRoot.resolve(CORE_POM));

        String profile = findProfile(corePom, "pg-real");
        assertThat(profile)
                .as("whaleaudit-core/pom.xml 必须存在 id 为 pg-real 的 profile（AC-026 的真实库冒烟入口）")
                .isNotNull();

        assertThat(profile)
                .as("pg-real profile 不得带 <activation>：一旦 activeByDefault，"
                        + "默认 mvn verify 就会拉进 PG 驱动，破坏「默认构建不依赖外部 PG」")
                .doesNotContain("<activation>");

        assertThat(profile)
                .as("pg-real profile 必须声明 PostgreSQL 驱动")
                .contains("<artifactId>postgresql</artifactId>");
        assertThat(profile)
                .as("PostgreSQL 驱动必须是 test scope（不得进运行时产物）")
                .contains("<scope>test</scope>");

        assertThat(firstBlock(corePom, "<dependencies>", "</dependencies>"))
                .as("PostgreSQL 驱动不得出现在模块的正式 <dependencies> 里（只能在 pg-real profile 内）")
                .doesNotContain("postgresql");

        assertThat(corePom)
                .as("pg-real profile 的用法注释必须写明连接串环境变量 %s（使用者照注释抄）", URL_ENV)
                .contains(URL_ENV);

        assertThat(read(repoRoot.resolve(SMOKE_TEST)))
                .as("冒烟类与 pom 注释必须用同一个环境变量名 %s（名字写错时使用者照注释设了也不生效）", URL_ENV)
                .contains(URL_ENV);
    }

    @Test
    @DisplayName("驱动版本由父 pom 统一管理，模块 pom 不写死版本号")
    void driverVersionIsCentrallyManaged() throws IOException {
        Path repoRoot = resolveRepoRoot();
        String rootPom = read(repoRoot.resolve(ROOT_POM));

        assertThat(rootPom)
                .as("父 pom 必须集中声明 PostgreSQL 驱动版本属性")
                .contains("<postgresql.version>");
        assertThat(rootPom)
                .as("父 pom 必须在 dependencyManagement 中以 ${postgresql.version} 引用驱动版本，"
                        + "模块 pom 不重复写版本号")
                .containsPattern(Pattern.compile(
                        "<groupId>org\\.postgresql</groupId>\\s*<artifactId>postgresql</artifactId>"
                                + "\\s*<version>\\$\\{postgresql\\.version\\}</version>"));
    }

    // ------------------------------------------------------------------
    // 辅助
    // ------------------------------------------------------------------

    /** 取出 id 匹配的 profile 块；找不到返回 null。 */
    private static String findProfile(String pom, String profileId) {
        Matcher m = PROFILE_BLOCK.matcher(pom);
        while (m.find()) {
            if (m.group(1).contains("<id>" + profileId + "</id>")) {
                return m.group(1);
            }
        }
        return null;
    }

    /** 取第一个标签块的内容（模块 pom 里第一个 {@code <dependencies>} 就是正式依赖表）。 */
    private static String firstBlock(String pom, String openTag, String closeTag) {
        int start = pom.indexOf(openTag);
        if (start < 0) {
            return "";
        }
        int end = pom.indexOf(closeTag, start);
        if (end < 0) {
            return "";
        }
        return pom.substring(start + openTag.length(), end);
    }

    private static String read(Path path) throws IOException {
        return new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
    }

    /** 自当前工作目录向上找仓库根（同时含 whaleaudit-core 与 whaleaudit-demo）。 */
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
