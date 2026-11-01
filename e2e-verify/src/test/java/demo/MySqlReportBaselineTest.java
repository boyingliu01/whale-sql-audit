package demo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
            MySqlReportBaseline.writeBaseline(Paths.get(regenerate), current);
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

        // 时间戳占位符必须真的出现：logback 的 pattern 一旦变了（如带上日期），
        // 归一化会静默失效，基线就会开始逐次假红。
        assertThat(current)
                .as("归一化后的报告里应含时间戳占位符，说明 logback pattern 未变")
                .contains("HH:mm:ss.SSS ");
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
                .hasMessageContaining("boom");
    }
}
