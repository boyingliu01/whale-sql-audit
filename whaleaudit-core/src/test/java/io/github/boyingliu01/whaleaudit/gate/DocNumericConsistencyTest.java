package io.github.boyingliu01.whaleaudit.gate;

/*
 * ═══════════════════════════════════════════════════════════════════════════
 * 【文档⇄代码同源守卫：活文档中的数字】
 *
 * 守的是两类「文档里写死、代码里有权威值」的数字。它们的共同点是：
 * **写错时没有任何运行时报错**，只有使用者照着抄之后才在别处失败。
 *
 * 一、覆盖率阈值
 *   README 的「测试与构建」一节把 jacoco 阈值写成百分比，权威来源是 pom.xml 的
 *   coverage.line.minimum / coverage.branch.minimum。这是本仓库反复出现过的腐化：
 *   0.4.3.0 把阈值从 0.85/0.70 上调到 0.91/0.81 时，README 仍写着旧的 85%/70%，
 *   而这份 README 正是接入方判断「我的改动会不会挂」的依据。阈值写小了，
 *   接入方以为覆盖 86% 就够，本地过、CI 红，排查方向会跑到"环境差异"上去；
 *   写大了，人为一个本不必达到的数字去补假测试。
 *
 * 二、项目版本号
 *   使用者会**直接复制** README / 使用手册里的依赖坐标与 jar 路径。版本写错时
 *   报错是 `Could not resolve` / `No such file`，而那时人已经在自己项目里排查了。
 *   注意 VERSION 是四段式（0.4.3.0）、pom 与 jar 名是三段式（0.4.3），
 *   这个差异本身也曾让 README 里的 `$(cat VERSION).jar` 拼出不存在的文件名。
 *
 * 提取契约（破坏即 fail-closed，错误信息会指明要同步哪一处）：
 *   - pom 属性：<coverage.line.minimum> / <coverage.branch.minimum>，形如 0.91；
 *   - README：含「覆盖率门禁」的那一行，形如
 *     `core：行 ≥91% / 分支 ≥81%；demo：行 ≥80% / 分支 ≥60%`；
 *   - VERSION：四段式，裁前三段作为三段式版本号。
 * ═══════════════════════════════════════════════════════════════════════════
 */

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

// sprint-20261112-52 REQ-006 / AC-006-01 / AC-006-05：本守卫强制活文档版本号⇄VERSION 一致
// （AC-006-05 的「DocNumericConsistency 通过」项）与覆盖率阈值⇄pom 一致（AC-006-01 文档同源项）。
@DisplayName("活文档数字⇄代码同源守卫（覆盖率阈值 / 项目版本号）")
class DocNumericConsistencyTest {

    private static final String ROOT_POM = "pom.xml";
    private static final String DEMO_POM = "whaleaudit-demo/pom.xml";
    private static final String README = "README.md";

    private static final Pattern POM_LINE =
            Pattern.compile("<coverage\\.line\\.minimum>\\s*([0-9.]+)\\s*</coverage\\.line\\.minimum>");
    private static final Pattern POM_BRANCH =
            Pattern.compile("<coverage\\.branch\\.minimum>\\s*([0-9.]+)\\s*</coverage\\.branch\\.minimum>");

    /**
     * 文档侧解析：锚定「覆盖率门禁」那一行，再按模块抓 `行 ≥NN% / 分支 ≥NN%`。
     *
     * <p>不用哨兵区间，是因为这一行本身已经是唯一且语义明确的锚点；
     * 加哨兵会让注释块显得比它守护的内容更重。但锚点缺失必须 fail-closed——
     * 否则有人改写这句话，守卫会静默失去对象。</p>
     */
    private static final Pattern DOC_THRESHOLDS = Pattern.compile(
            "(core|demo)：行\\s*≥\\s*([0-9.]+)%\\s*/\\s*分支\\s*≥\\s*([0-9.]+)%");

    /**
     * 活文档里出现的三段式版本号（如 {@code <version>0.4.3</version>}、
     * {@code whaleaudit-core-0.4.3.jar}、{@code whaleaudit-core:0.4.3}）。
     *
     * <p>为什么单独守这个：使用者会**直接复制**依赖坐标与 jar 路径，
     * 版本写错时没有任何运行时报错——只有 {@code Could not resolve} 或
     * {@code No such file}，而那时人已经在自己项目里排查了。</p>
     */
    private static final Pattern VERSION_TRIPLE =
            Pattern.compile("(?<![0-9.])([0-9]+\\.[0-9]+\\.[0-9]+)(?![0-9.])");

    /** 允许出现在文档中、但**不是**当前版本号的三段式数字（如第三方依赖版本）。 */
    private static final java.util.Set<String> ALLOWED_NOT_PROJECT_VERSION =
            new java.util.HashSet<String>();

    static {
        // Druid / SLF4J / commons-lang3 / Spring Boot / MariaDB / MySQL 等依赖版本，
        // 以及"0.4.3.0 → 0.4.3"这类解释性文字里出现的数字。
        // 注意：三段的依赖版本才需登记；四段式的 VERSION 由下面的正则边界自然排除。
        ALLOWED_NOT_PROJECT_VERSION.add("1.2.25");   // Druid
        ALLOWED_NOT_PROJECT_VERSION.add("1.7.36");   // SLF4J
        ALLOWED_NOT_PROJECT_VERSION.add("3.12.0");   // commons-lang3
        ALLOWED_NOT_PROJECT_VERSION.add("2.7.18");   // Spring Boot
        ALLOWED_NOT_PROJECT_VERSION.add("0.8.12");   // JaCoCo（README 记录其在非 ASCII 路径下的静默失败行为）
        ALLOWED_NOT_PROJECT_VERSION.add("0.3.4");    // 历史版本引用（"关闭 corroborate 后与 v0.3.4 一致"）
        ALLOWED_NOT_PROJECT_VERSION.add("0.1.0");    // 历史版本引用
        ALLOWED_NOT_PROJECT_VERSION.add("0.4.0");    // 历史版本引用（"0.4 新增能力"）
        ALLOWED_NOT_PROJECT_VERSION.add("0.4.1");    // 历史版本引用
        ALLOWED_NOT_PROJECT_VERSION.add("0.4.2");    // 历史版本引用
        ALLOWED_NOT_PROJECT_VERSION.add("0.3.1");    // 历史版本引用
        ALLOWED_NOT_PROJECT_VERSION.add("0.3.3");    // 历史版本引用
        ALLOWED_NOT_PROJECT_VERSION.add("0.8.2");    // 历史版本引用（Phase B 测量版本，0.8.3.0 归档）
        ALLOWED_NOT_PROJECT_VERSION.add("0.8.3");    // 历史版本引用（Phase B 汇总复现测试随 0.8.3 归档）
        // 「从 0.2.x 升级到 0.3.0（BREAKING：包名/坐标中性化）」——升级说明里的目的版本
        ALLOWED_NOT_PROJECT_VERSION.add("0.3.0");
    }

    @Test
    @DisplayName("活文档里的项目版本号与 VERSION 一致（错版本号会被直接复制）")
    void liveDocVersionsMatchVersionFile() throws IOException {
        Path repoRoot = resolveRepoRoot();
        String version = readVersionTriple(repoRoot);

        for (String docName : new String[]{"README.md", "docs/whaleaudit-使用手册.md", "CONTRIBUTING.md"}) {
            Path doc = repoRoot.resolve(docName);
            if (!Files.isRegularFile(doc)) {
                continue;
            }
            String text = new String(Files.readAllBytes(doc), StandardCharsets.UTF_8);
            Matcher m = VERSION_TRIPLE.matcher(text);
            java.util.Set<String> stale = new java.util.TreeSet<String>();
            while (m.find()) {
                String found = m.group(1);
                if (found.equals(version) || ALLOWED_NOT_PROJECT_VERSION.contains(found)) {
                    continue;
                }
                // 只关心"看起来像本项目版本"的：0.x.y 且第一段为 0
                if (found.startsWith("0.")) {
                    stale.add(found);
                }
            }
            assertThat(stale)
                    .as("%s 里出现与本项目当前版本（%s）不一致的 0.x.y 版本号：%s。"
                            + "升级版本时必须同步活文档中的依赖坐标与 jar 路径；"
                            + "若该数字是历史引用或第三方依赖，请登记到 ALLOWED_NOT_PROJECT_VERSION。",
                            docName, version, stale)
                    .isEmpty();
        }
    }

    /** 读 VERSION 文件并裁成 pom 的三段式（VERSION 恒为四段且末段为 .0）。 */
    private static String readVersionTriple(Path repoRoot) throws IOException {
        String raw = new String(Files.readAllBytes(repoRoot.resolve("VERSION")), StandardCharsets.UTF_8).trim();
        String[] parts = raw.split("\\.");
        if (parts.length != 4) {
            throw new AssertionError("VERSION 应为四段式 X.Y.Z.0，实际: " + raw
                    + "（本守卫按此契约裁剪三段式，形态变化请同步）");
        }
        return parts[0] + "." + parts[1] + "." + parts[2];
    }

    @Test
    @DisplayName("README 声明的覆盖率阈值与 pom.xml 一致（四个数字逐一比对）")
    void readmeThresholdsMatchPom() throws IOException {
        Path repoRoot = resolveRepoRoot();

        BigDecimal coreLine = readPomMinimum(repoRoot.resolve(ROOT_POM), POM_LINE, "line");
        BigDecimal coreBranch = readPomMinimum(repoRoot.resolve(ROOT_POM), POM_BRANCH, "branch");
        BigDecimal demoLine = readPomMinimum(repoRoot.resolve(DEMO_POM), POM_LINE, "line");
        BigDecimal demoBranch = readPomMinimum(repoRoot.resolve(DEMO_POM), POM_BRANCH, "branch");

        String docLine = findThresholdLine(repoRoot.resolve(README));

        BigDecimal docCoreLine = null;
        BigDecimal docCoreBranch = null;
        BigDecimal docDemoLine = null;
        BigDecimal docDemoBranch = null;

        Matcher m = DOC_THRESHOLDS.matcher(docLine);
        while (m.find()) {
            String module = m.group(1);
            BigDecimal linePct = new BigDecimal(m.group(2));
            BigDecimal branchPct = new BigDecimal(m.group(3));
            if ("core".equals(module)) {
                docCoreLine = linePct;
                docCoreBranch = branchPct;
            } else {
                docDemoLine = linePct;
                docDemoBranch = branchPct;
            }
        }

        assertThat(docCoreLine)
                .as("README 覆盖率门禁行里找不到 core 的阈值（改写文案后请同步本守卫的解析契约）："
                        + " " + docLine)
                .isNotNull();
        assertThat(docDemoLine)
                .as("README 覆盖率门禁行里找不到 demo 的阈值：" + " " + docLine)
                .isNotNull();

        // pom 是 0.91 形式，README 是 91 形式：统一换算成百分数再比
        assertThreshold("core 行覆盖", docCoreLine, coreLine);
        assertThreshold("core 分支覆盖", docCoreBranch, coreBranch);
        assertThreshold("demo 行覆盖", docDemoLine, demoLine);
        assertThreshold("demo 分支覆盖", docDemoBranch, demoBranch);
    }

    private static void assertThreshold(String what, BigDecimal docPct, BigDecimal pomRatio) {
        BigDecimal pomPct = pomRatio.movePointRight(2);
        assertThat(docPct.compareTo(pomPct))
                .as("%s：README 写 %s%%，pom.xml 是 %s（即 %s%%）。"
                        + "改 pom 阈值时必须同步 README「测试与构建」一节，反之亦然。",
                        what, docPct, pomRatio, pomPct.stripTrailingZeros().toPlainString())
                .isEqualTo(0);
    }

    private static BigDecimal readPomMinimum(Path pom, Pattern pattern, String kind) throws IOException {
        String src = new String(Files.readAllBytes(pom), StandardCharsets.UTF_8);
        Matcher m = pattern.matcher(src);
        if (!m.find()) {
            throw new AssertionError(pom + " 中找不到 coverage." + kind
                    + ".minimum 属性（属性改名后请同步本守卫的提取契约，fail-closed）");
        }
        return new BigDecimal(m.group(1));
    }

    /** 取 README 中含「覆盖率门禁」的那一行；找不到 fail-closed。 */
    private static String findThresholdLine(Path readme) throws IOException {
        String doc = new String(Files.readAllBytes(readme), StandardCharsets.UTF_8);
        for (String line : doc.split("\\R")) {
            if (line.contains("覆盖率门禁")) {
                return line;
            }
        }
        throw new AssertionError("README.md 中找不到含「覆盖率门禁」的行"
                + "（改写该小节后请同步本守卫，否则阈值守卫会静默失去对象）");
    }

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
