package demo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * AC-018 的机器断言：MySQL 模式 stdout 与已提交基线逐字一致（L-11）。
 *
 * <h3>一、它顶替的人工口径</h3>
 * <p>「e2e MySQL 模式 stdout 逐字不变」此前靠人工 diff 维持：跑两遍、归一化时间戳、
 * 逐行比，确认差异只有版本标识行。人工口径不可重复，且那条豁免没有可执行的检查守着。
 * 本测试把口径固化成一条会红的断言：任何非版本行的差异都会让构建失败。</p>
 *
 * <h3>二、基线怎么更新</h3>
 * <p>确属预期变更（新增用例、改了文案、动了告警格式）时，重新生成基线并把 diff 一起提交，
 * 让「报告变了」成为一次可评审的显式动作：</p>
 * <pre>
 *   mvn -pl e2e-verify test -Dtest=MySqlReportBaselineTest \
 *       -Dwhaleaudit.e2e.baseline.regenerate=e2e-verify/src/test/resources/e2e-mysql-report.baseline.txt
 * </pre>
 *
 * <h3>三、为什么断言不是「自证」</h3>
 * <p>基线文件本身就是归一化的产物，若只做「基线 vs 归一化后的实际输出」这一件事，
 * 归一化逻辑自身的错误两边共享，测试就永远绿。下面的用例因此<b>直接给期望字符串</b>
 * （不是「再归一化一次」得到的），把归一化的行为钉死在字面量上；基线与实际的比对
 * 只负责覆盖真实 stdout 的那一段。</p>
 */
@DisplayName("e2e MySQL 模式 stdout 基线（AC-018 的机器断言）")
class MySqlReportBaselineTest { // NOPMD UseUtilityClass JUnit 测试类须可实例化且非 final，PMD 对测试类固有误报

    /** 版本标识行的固定文案（版本号部分由用例自己填）。 */
    private static final String BANNER_PREFIX = "  whaleAudit 真实场景验证 · 被测版本 ";

    /** 归一化后的版本标识行。 */
    private static final String NORMALIZED_BANNER = "  whaleAudit 真实场景验证 · 被测版本 <VERSION>";

    @Test
    @DisplayName("MySQL 模式 stdout 与已提交基线逐字一致（版本标识行除外）")
    void mysqlReportMatchesBaseline() throws Exception {
        String regenerate = System.getProperty(MySqlReportBaseline.REGENERATE_PROPERTY);
        String current = MySqlReportBaseline.currentReport();

        if (regenerate != null && !regenerate.trim().isEmpty()) {
            assertBaselineRegenerated(Paths.get(regenerate), current);
            return;
        }

        // 基线侧同样走一遍归一化：它顺带校验「版本标识行恰好一次」。
        // 手改基线把 banner 删掉或复制成两行，都必须在这里判失败，
        // 而不是等下一次重新生成基线时才被发现。
        String baseline = MySqlReportBaseline.normalize(MySqlReportBaseline.baseline());
        List<String> diffs = MySqlReportBaseline.differences(baseline, current);
        assertThat(diffs)
                .as("MySQL 模式 stdout 与基线的差异（版本标识行已归一化）。"
                        + "确属预期变更时用 -D%s=<路径> 重新生成基线并提交 diff",
                        MySqlReportBaseline.REGENERATE_PROPERTY)
                .isEmpty();

        // 时间戳必须真的被归一化掉：logback 的 pattern 一旦变了（如带上日期），
        // 归一化会静默失效，基线就会开始逐次假红。
        // 这里断言的是「报告里不再残留任何真实时间戳」这条性质，而不是占位符的拼写——
        // 占位符拼写属于实现细节，把它写进断言会让一次合法的 pattern 微调变成假红。
        assertThat(current)
                .as("归一化后的报告里应含时间戳占位符，说明 logback pattern 未变")
                .contains(MySqlReportBaseline.TIMESTAMP_PLACEHOLDER);
        assertThat(current.replace(MySqlReportBaseline.TIMESTAMP_PLACEHOLDER, ""))
                .as("归一化后不应残留任何未归一化的真实时间戳")
                .doesNotContainPattern("\\d{2}:\\d{2}:\\d{2}\\.\\d{3}");
    }

    /**
     * 「重新生成基线」这条路径必须自证成功。
     *
     * <p>此前该分支写完文件就直接 {@code return}，没有任何断言：路径写错、
     * 权限不足、写到别处，测试照样绿——而基线文件没更新这件事，
     * 要等到下一次有人跑比对时才会暴露。生成路径与比对路径同等重要，
     * 同样要有机器断言守着。</p>
     */
    private static void assertBaselineRegenerated(Path target, String expected) throws Exception {
        Path written = MySqlReportBaseline.writeBaseline(target, expected);
        assertThat(Files.exists(written)).as("重新生成后基线文件必须存在: %s", written).isTrue();
        assertThat(Files.size(written)).as("重新生成的基线不得为空: %s", written).isPositive();
        assertThat(new String(Files.readAllBytes(written), StandardCharsets.UTF_8))
                .as("重新生成的基线必须与本次归一化结果逐字一致: %s", written)
                .isEqualTo(expected);
    }

    @Test
    @DisplayName("版本标识行是唯一豁免：版本号变化不影响归一化结果")
    void versionBannerIsTheOnlyExemption() {
        String a = BANNER_PREFIX + "0.7.0\n";
        String b = BANNER_PREFIX + "0.8.1\n";
        assertThat(MySqlReportBaseline.normalize(a)).isEqualTo(MySqlReportBaseline.normalize(b));
    }

    @Test
    @DisplayName("版本标识行缺失或重复都判失败（豁免范围不得被放宽）")
    void versionBannerMustAppearExactlyOnce() {
        assertThatThrownBy(() -> MySqlReportBaseline.normalize("  没有任何版本标识\n"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("恰好为 1");
        assertThatThrownBy(() -> MySqlReportBaseline.normalize(
                BANNER_PREFIX + "0.7.0\n" + BANNER_PREFIX + "0.7.0\n"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("恰好为 1");
    }

    @Test
    @DisplayName("非版本行的差异不会被归一化掩盖")
    void nonVersionDriftSurvivesNormalization() {
        String expected = BANNER_PREFIX + "0.7.0\n"
                + "  [放行]     WH001 无 WHERE 的 UPDATE           SQL 正常执行\n";
        String actual = BANNER_PREFIX + "0.8.1\n"
                + "  [放行]     WH002 无 WHERE 的 UPDATE           SQL 正常执行\n";
        List<String> diffs = MySqlReportBaseline.differences(
                MySqlReportBaseline.normalize(expected), MySqlReportBaseline.normalize(actual));
        assertThat(diffs).isNotEmpty();
    }

    @Test
    @DisplayName("归一化幂等：再归一化一次结果不变")
    void normalizationIsIdempotent() {
        String[] shapes = {
            BANNER_PREFIX + "0.7.0\n",
            BANNER_PREFIX + "0.7.0",
            BANNER_PREFIX + "0.7.0\r\n",
            BANNER_PREFIX + "0.7.0\r",
            BANNER_PREFIX + "0.7.0\n  12:34:56.789 一行日志\n",
            BANNER_PREFIX + "0.7.0\n  12:34:56.789 一行日志",
        };
        for (String shape : shapes) {
            String once = MySqlReportBaseline.normalize(shape);
            assertThat(MySqlReportBaseline.normalize(once))
                    .as("归一化必须幂等，输入=%s", shape.replace("\r", "\\r").replace("\n", "\\n"))
                    .isEqualTo(once);
        }
    }

    /**
     * 幂等性本身不够：把 {@code \r\n} 折叠成 {@code \n\n} 的归一化也是幂等的，
     * 但它是错的。因此这里把每种行尾形态的<b>具体期望值</b>写死，
     * 让「归一化把行尾改成了什么」有唯一答案。
     */
    @Test
    @DisplayName("行尾归一化的具体结果：CRLF 与孤立 CR 都折成 LF，不多补也不删除")
    void lineEndingsNormalizeToLfExactly() {
        // logback 的 pattern 把时间戳打在行首，故时间戳占位符同样落在行首。
        String logLine = "12:34:56.789 一行日志";

        assertThat(MySqlReportBaseline.normalize(BANNER_PREFIX + "0.7.0\r\n"))
                .as("CRLF 折成单个 LF，末尾换行保留")
                .isEqualTo(NORMALIZED_BANNER + "\n");
        assertThat(MySqlReportBaseline.normalize(BANNER_PREFIX + "0.7.0\r"))
                .as("孤立 CR 折成单个 LF，末尾换行保留")
                .isEqualTo(NORMALIZED_BANNER + "\n");
        assertThat(MySqlReportBaseline.normalize(BANNER_PREFIX + "0.7.0\r\n" + logLine + "\r\n"))
                .as("多行 CRLF 逐行折成 LF，不得多出空行")
                .isEqualTo(NORMALIZED_BANNER + "\n"
                        + MySqlReportBaseline.TIMESTAMP_PLACEHOLDER + "一行日志\n");
        assertThat(MySqlReportBaseline.normalize(BANNER_PREFIX + "0.7.0\r\n" + logLine))
                .as("无末尾换行时不得补换行")
                .isEqualTo(NORMALIZED_BANNER + "\n"
                        + MySqlReportBaseline.TIMESTAMP_PLACEHOLDER + "一行日志");
    }

    /**
     * 时间戳归一化锚定在<b>行首</b>：缩进后的时间戳原样保留。
     *
     * <p>这条行为要钉死，否则两件事说不清：一是「时间戳正则到底匹配什么」，
     * 二是「若 logback 改成缩进输出，归一化会不会静默失效」——
     * 失效时基线比对会逐次假红（响亮地失败），而不是悄悄放过。</p>
     */
    @Test
    @DisplayName("时间戳只归一化行首形态，缩进的时间戳原样保留")
    void timestampNormalizationIsAnchoredAtLineStart() {
        String indented = "  12:34:56.789 一行日志";

        assertThat(MySqlReportBaseline.normalize(BANNER_PREFIX + "0.7.0\n" + indented + "\n"))
                .isEqualTo(NORMALIZED_BANNER + "\n" + indented + "\n");
    }

    @Test
    @DisplayName("末尾换行按原样保留：不多补也不删除")
    void trailingNewlineIsPreserved() {
        assertThat(MySqlReportBaseline.normalize(BANNER_PREFIX + "0.7.0\n"))
                .isEqualTo(NORMALIZED_BANNER + "\n");
        assertThat(MySqlReportBaseline.normalize(BANNER_PREFIX + "0.7.0"))
                .isEqualTo(NORMALIZED_BANNER);
    }

    @Test
    @DisplayName("豁免只认 banner 的固定文案：形似版本号的行不被豁免")
    void versionBannerExemptionIsNarrow() {
        String decoy = "  伪造 被测版本 1.0 尾巴";
        String normalized = MySqlReportBaseline.normalize(BANNER_PREFIX + "0.7.0\n" + decoy + "\n");
        assertThat(normalized)
                .as("非 banner 形态的行不得被替换成版本占位符")
                .isEqualTo(NORMALIZED_BANNER + "\n" + decoy + "\n");
    }

    @Test
    @DisplayName("基线侧同样校验版本标识行命中数")
    void baselineSideIsValidatedToo() {
        assertThatThrownBy(() -> MySqlReportBaseline.normalize("  基线里没有版本标识\n"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("恰好为 1");
    }

    @Test
    @DisplayName("子进程退出码非 0 时判失败，不进入比对")
    void nonZeroExitCodeIsRejected() {
        MySqlReportBaseline.RunResult failed = new MySqlReportBaseline.RunResult(1, "  忽略我\n", "boom");
        assertThatThrownBy(() -> MySqlReportBaseline.reportOf(failed))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("退出码非 0")
                .hasMessageContaining("stderr 已落盘");
    }

    /**
     * stderr 不进异常消息（HC-4）。
     *
     * <p>子进程失败时 H2 之类驱动会把出错的那条 SQL 打进 stderr。把它原样拼进
     * 异常消息，就等于把它抄进了构建日志——HC-4 要求证据/日志不得含 SQL 文本。
     * 因此消息里只说「已落盘到哪」，原文留在构建产物目录里。</p>
     */
    @Test
    @DisplayName("stderr 原文不进异常消息（HC-4：日志不得含 SQL 文本）")
    void stderrTextIsNotInlinedIntoTheFailureMessage() {
        String sqlBearing = "org.h2.jdbc.JdbcSQLSyntaxErrorException: Syntax error in SQL statement "
                + "\"UPDATE orders SET amount = 1\"";
        MySqlReportBaseline.RunResult failed =
                new MySqlReportBaseline.RunResult(1, "  忽略我\n", sqlBearing);

        assertThatThrownBy(() -> MySqlReportBaseline.reportOf(failed))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageNotContaining("UPDATE orders SET amount = 1")
                .hasMessageContaining("stderr 已落盘");
    }

    /**
     * 报告必须逐次可复现，否则基线比对会随机假红。
     *
     * <p>基线里含 JMX 计数（Submitted / Sampled / CacheHits 等）。这些值若是
     * 随环境波动的，AC-018 的逐字比对就会时而红时而绿——「假红」比「漏检」更致命，
     * 因为它会让人习惯性忽略这条断言。本用例在同一 JVM 内连跑两次程序，
     * 直接把「两次逐字一致」钉成机器事实，而不是靠人观察几次没漂就下结论。</p>
     */
    @Test
    @DisplayName("同一 JVM 内连跑两次，归一化后的报告逐字一致（动态计数不得漂移）")
    void reportIsDeterministicAcrossRuns() throws Exception {
        String first = MySqlReportBaseline.currentReport();
        String second = MySqlReportBaseline.currentReport();

        assertThat(MySqlReportBaseline.differences(first, second))
                .as("两次运行的归一化报告必须逐字一致；不一致说明报告里存在随环境波动的值，"
                        + "AC-018 的逐字比对会随机假红")
                .isEmpty();
    }

    @Test
    @DisplayName("仓库根判定要求两个模块目录各带 pom.xml（同名空目录不算）")
    void repoRootRequiresRealModules() throws Exception {
        Path root = Files.createTempDirectory("repo-root-probe");
        Path fake = root.resolve("fake");
        Files.createDirectories(fake.resolve("e2e-verify"));
        Files.createDirectories(fake.resolve("whaleaudit-core"));
        assertThat(MySqlReportBaseline.looksLikeRepoRoot(fake))
                .as("只有同名空目录时不得判为仓库根")
                .isFalse();

        Files.write(fake.resolve("e2e-verify").resolve("pom.xml"), "<project/>".getBytes(StandardCharsets.UTF_8));
        Files.write(fake.resolve("whaleaudit-core").resolve("pom.xml"), "<project/>".getBytes(StandardCharsets.UTF_8));
        assertThat(MySqlReportBaseline.looksLikeRepoRoot(fake))
                .as("两个目录各带 pom.xml 时才算仓库根")
                .isTrue();
    }

    @Test
    @DisplayName("待归一化文本为 null 时判失败，不裸奔成 NPE")
    void nullInputIsRejected() {
        assertThatThrownBy(() -> MySqlReportBaseline.normalize(null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("null");
    }

    @Test
    @DisplayName("差异超过展示上限时说明还剩多少处（展示数不等于总数）")
    void diffOverflowIsAnnounced() {
        StringBuilder expected = new StringBuilder(BANNER_PREFIX + "0.7.0\n");
        StringBuilder actual = new StringBuilder(BANNER_PREFIX + "0.7.0\n");
        for (int i = 0; i < 20; i++) {
            expected.append("  第").append(i).append("行\n");
            actual.append("  第").append(i).append("行（已被改动）\n");
        }

        List<String> diffs = MySqlReportBaseline.differences(
                MySqlReportBaseline.normalize(expected.toString()),
                MySqlReportBaseline.normalize(actual.toString()));

        assertThat(diffs).isNotEmpty();
        assertThat(String.join("\n", diffs))
                .as("展示条数少于实际差异数时，必须说明省略了多少处")
                .contains("其余");
    }
}
