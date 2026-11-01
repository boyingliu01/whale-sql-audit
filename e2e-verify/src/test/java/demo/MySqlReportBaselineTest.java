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
 */
@DisplayName("e2e MySQL 模式 stdout 基线（AC-018 的机器断言）")
class MySqlReportBaselineTest { // NOPMD UseUtilityClass JUnit 测试类须可实例化且非 final，PMD 对测试类固有误报

    @Test
    @DisplayName("MySQL 模式 stdout 与已提交基线逐字一致（版本标识行除外）")
    void mysqlReportMatchesBaseline() throws Exception {
        String regenerate = System.getProperty(MySqlReportBaseline.REGENERATE_PROPERTY);
        String current = MySqlReportBaseline.currentReport();

        if (regenerate != null && !regenerate.trim().isEmpty()) {
            MySqlReportBaseline.writeBaseline(Paths.get(regenerate), current);
            return;
        }

        String baseline = MySqlReportBaseline.baseline();
        List<String> diffs = MySqlReportBaseline.differences(baseline, current);
        assertThat(diffs)
                .as("MySQL 模式 stdout 与基线的差异（版本标识行已归一化）。"
                        + "确属预期变更时用 -D%s=<路径> 重新生成基线并提交 diff",
                        MySqlReportBaseline.REGENERATE_PROPERTY)
                .isEmpty();
    }

    @Test
    @DisplayName("版本标识行是唯一豁免：版本号变化不影响归一化结果")
    void versionBannerIsTheOnlyExemption() {
        String a = "  whaleAudit 真实场景验证 · 被测版本 0.7.0\n";
        String b = "  whaleAudit 真实场景验证 · 被测版本 0.8.1\n";
        assertThat(MySqlReportBaseline.normalize(a)).isEqualTo(MySqlReportBaseline.normalize(b));
    }

    @Test
    @DisplayName("版本标识行缺失或重复都判失败（豁免范围不得被放宽）")
    void versionBannerMustAppearExactlyOnce() {
        assertThatThrownBy(() -> MySqlReportBaseline.normalize("  没有任何版本标识\n"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("恰好为 1");
        assertThatThrownBy(() -> MySqlReportBaseline.normalize(
                "  whaleAudit 真实场景验证 · 被测版本 0.7.0\n"
                        + "  whaleAudit 真实场景验证 · 被测版本 0.7.0\n"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("恰好为 1");
    }

    @Test
    @DisplayName("非版本行的差异不会被归一化掩盖")
    void nonVersionDriftSurvivesNormalization() {
        String expected = "  whaleAudit 真实场景验证 · 被测版本 0.7.0\n"
                + "  [放行]     WH001 无 WHERE 的 UPDATE           SQL 正常执行\n";
        String actual = "  whaleAudit 真实场景验证 · 被测版本 0.8.1\n"
                + "  [放行]     WH002 无 WHERE 的 UPDATE           SQL 正常执行\n";
        List<String> diffs = MySqlReportBaseline.differences(
                MySqlReportBaseline.normalize(expected), MySqlReportBaseline.normalize(actual));
        assertThat(diffs).isNotEmpty();
    }
}
