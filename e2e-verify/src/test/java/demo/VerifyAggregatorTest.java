package demo;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 聚合器单测（AC-018）：注入错误期望 → failed=1、退出码 1 并点名用例。
 *
 * <p>为什么必须有这条单测：退出码是本验证程序唯一的机器可读结论，但它此前由
 * {@code VerifyMain} 里的静态计数器算出——只在 {@code main} 的控制流里被修改，
 * 单测无法触碰。「把结果塞进去、看结论对不对」这件事若没有单测兜底，就只剩
 * 「跑一遍看输出」这种人眼验证；而本程序历史上恰恰栽在过「放行=通过」的假阳性上
 * （规则一次没命中，用例却全绿）。</p>
 *
 * <p>断言口径与既有报告逐字一致（{@code 用例总数 = 放行 + 阻断 + 意外异常}，
 * 断言类用例不计入总数），避免抽出聚合器后报告口径漂移。</p>
 */
class VerifyAggregatorTest {

    @Test
    void allExpectedYieldsZeroExitCode() {
        VerifyAggregator agg = new VerifyAggregator();
        agg.recordAllowed("pg.clean.select-by-pk", true);
        agg.recordBlocked("pg.wh001.delete-no-where", true);
        agg.recordAssertion("pg.rules.all-fired", true);

        assertThat(agg.failedCount()).isZero();
        assertThat(agg.exitCode()).isZero();
        assertThat(agg.failedCaseNames()).isEmpty();
    }

    @Test
    void wrongExpectationBecomesFailureAndNamesTheCase() {
        VerifyAggregator agg = new VerifyAggregator();
        agg.recordAllowed("pg.wh001.delete-no-where", false);

        assertThat(agg.failedCount()).isEqualTo(1);
        assertThat(agg.exitCode()).isEqualTo(1);
        assertThat(agg.failedCaseNames()).containsExactly("pg.wh001.delete-no-where");
    }

    @Test
    void wrongBlockExpectationIsAlsoFailure() {
        VerifyAggregator agg = new VerifyAggregator();
        agg.recordBlocked("pg.clean.select-by-pk", false);

        assertThat(agg.failedCount()).isEqualTo(1);
        assertThat(agg.exitCode()).isEqualTo(1);
        assertThat(agg.failedCaseNames()).containsExactly("pg.clean.select-by-pk");
    }

    @Test
    void unexpectedExceptionIsFailure() {
        VerifyAggregator agg = new VerifyAggregator();
        agg.recordUnexpected("pg.wh007.in-subquery");

        assertThat(agg.failedCount()).isEqualTo(1);
        assertThat(agg.exitCode()).isEqualTo(1);
        assertThat(agg.unexpectedCount()).isEqualTo(1);
        assertThat(agg.failedCaseNames()).containsExactly("pg.wh007.in-subquery");
    }

    @Test
    void failedAssertionIsFailureButNotCountedInTotal() {
        VerifyAggregator agg = new VerifyAggregator();
        agg.recordAllowed("pg.clean.select-by-pk", true);
        agg.recordAssertion("pg.plan.pipeline", false);

        assertThat(agg.failedCount()).isEqualTo(1);
        assertThat(agg.exitCode()).isEqualTo(1);
        assertThat(agg.total()).isEqualTo(1);
        assertThat(agg.failedCaseNames()).containsExactly("pg.plan.pipeline");
    }

    @Test
    void summaryLineKeepsLegacyFormat() {
        VerifyAggregator agg = new VerifyAggregator();
        agg.recordAllowed("a", true);
        agg.recordAllowed("b", true);
        agg.recordBlocked("c", true);

        assertThat(agg.total()).isEqualTo(3);
        assertThat(agg.passedCount()).isEqualTo(2);
        assertThat(agg.blockedCount()).isEqualTo(1);
        assertThat(agg.unexpectedCount()).isZero();
        assertThat(agg.summary()).isEqualTo("  用例总数 3：放行 2 / 阻断 1 / 意外异常 0");
    }

    /** 机器可读用例名只允许 ASCII 字母数字与 {@code . _ -}：stdout 标记要能被脚本解析。 */
    @Test
    void stableNameAcceptsAsciiIdentifier() {
        VerifyAggregator.requireStableName("pg.wh005.deep-pagination");
        VerifyAggregator.requireStableName("a.b_c-1");
    }

    @Test
    void stableNameRejectsNonAscii() {
        assertThatThrownBy(() -> VerifyAggregator.requireStableName("WH001 无 WHERE 的 DELETE"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("WH001 无 WHERE 的 DELETE");
    }

    @Test
    void stableNameRejectsEmptyAndPathLikeNames() {
        assertThatThrownBy(() -> VerifyAggregator.requireStableName(""))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> VerifyAggregator.requireStableName("../../etc/passwd"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    /**
     * 漏跑的用例必须让退出码翻红。
     *
     * <p>没有下界时，「某条用例既没记录结果也没抛异常」对退出码完全隐形 ——
     * 正是本程序历史上栽过的假绿形态。下界把漏跑变成一条可计数的失败。</p>
     */
    @Test
    void missingCasesBelowLowerBoundBecomeFailure() {
        VerifyAggregator agg = new VerifyAggregator();
        agg.expectAtLeast(3);
        agg.recordAllowed("pg.clean.select-by-pk", true);
        agg.recordAllowed("pg.clean.update-by-pk", true);

        assertThat(agg.expectedTotal()).isEqualTo(3);
        assertThat(agg.meetsExpectedTotal()).isFalse();

        agg.recordMissingCases("用例总数不足");

        assertThat(agg.failedCount()).isEqualTo(1);
        assertThat(agg.exitCode()).isEqualTo(1);
        assertThat(agg.failedCaseNames()).containsExactly("用例总数不足");
    }

    @Test
    void reachingLowerBoundKeepsZeroExitCode() {
        VerifyAggregator agg = new VerifyAggregator();
        agg.expectAtLeast(2);
        agg.recordAllowed("a", true);
        agg.recordBlocked("b", true);

        assertThat(agg.meetsExpectedTotal()).isTrue();
        assertThat(agg.failedCount()).isZero();
        assertThat(agg.exitCode()).isZero();
    }

    @Test
    void withoutLowerBoundAnyTotalIsAccepted() {
        VerifyAggregator agg = new VerifyAggregator();

        assertThat(agg.expectedTotal()).isEqualTo(-1);
        assertThat(agg.meetsExpectedTotal()).isTrue();
    }
}
