package demo;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 验证结果聚合器：把「逐用例结果」收敛为「汇总 + 退出码」。
 *
 * <p><b>为什么抽出来</b>：退出码是本程序作为配套端到端测试的<b>唯一</b>机器可读结论
 * （0 = 全部符合期望，1 = 至少一条不符）。它此前由 {@code VerifyMain} 里的四个静态
 * 计数器直接算出——那些计数器只在 {@code main} 的控制流里被修改，单测无法触碰，
 * 于是「把一条错误期望塞进去、看结论是否翻成 1」这件事无人验证。抽出本类后，
 * {@code VerifyMain} 只负责产生结果，本类负责判定，单测可以直接构造聚合器注入
 * 错误期望（AC-018）。</p>
 *
 * <p><b>计数口径（与既有报告逐字一致，抽出后不得漂移）</b>：
 * <ul>
 *   <li>{@code passed} = <b>放行</b>条数，计的是「SQL 实际执行成功」，<b>不是</b>
 *       「符合期望」——「该阻断却放行」既计入放行、也计入 {@code failed}；</li>
 *   <li>{@code blocked} = 被 whaleAudit 阻断的条数；</li>
 *   <li>{@code unexpected} = 非审计阻断的意外异常条数；</li>
 *   <li>{@code failed} = 与期望不符的条数（误判 + 意外异常 + 断言不通过）。</li>
 * </ul>
 * 「用例总数」= 放行 + 阻断 + 意外异常。断言通过也计入「放行」——这与 0.6.1 的报告
 * 口径一致（旧的 {@code passed++} 同样把断言成功算进放行，故总数里含断言次数）。</p>
 *
 * <p><b>为什么失败要点名用例</b>：退出码只能回答「有没有问题」，回答不了「是哪个」。
 * 失败用例名进 {@link #failedCaseNames()}，让 CI 在红的时候能直接指出是哪条用例、
 * 而不是让人去翻几千行 stdout。</p>
 *
 * <p><b>下界校验（防漏跑假绿）</b>：{@link #expectAtLeast(int)} 给出「用例数」的
 * 下界，{@link #meetsExpectedTotal()} 判定是否达到。漏跑的用例对退出码本隐形，
 * 下界把它变成一条可计数的失败。下界按<b>用例</b>判（{@link #executedCaseCount()}），
 * 不按报告里的「用例总数」判——后者含断言通过数，会给漏跑的用例充数。</p>
 */
final class VerifyAggregator {

    /**
     * 机器可读用例名的字符集约束。
     *
     * <p>PG 模式的 stdout 标记要能被脚本解析（切分用例行、比对汇总行），
     * 因此用例名只允许 ASCII 字母数字与 {@code . _ -}：不含空白、不含分隔符、
     * 不可能被解释成路径或选项。中文名（MySQL 模式沿用的既有人类可读名）不满足
     * 该约束，故只对<b>需要被脚本解析</b>的 PG 用例名强制校验。</p>
     */
    private static final Pattern STABLE_NAME = Pattern.compile("[A-Za-z0-9._-]+");

    /** 放行（SQL 实际执行成功）条数。 */
    private int passed;
    /** 被 whaleAudit 阻断条数。 */
    private int blocked;
    /** 非审计阻断的意外异常条数。 */
    private int unexpected;
    /** 与期望不符的条数。 */
    private int failed;
    /**
     * 已执行的<b>用例</b>条数（放行 + 阻断 + 意外异常，<b>不含断言</b>）。
     *
     * <p>与 {@link #total()} 的区别就在「断言」：断言是「对一批用例的总结」，
     * 不是用例本身。下界按本计数判定，才回答得了「该跑的用例是不是都跑了」。</p>
     */
    private int executedCases;

    /** 不符合期望的用例名（保持发生顺序，便于定位首个失败点）。 */
    private final List<String> failedCases = new ArrayList<String>();

    /** 期望的最少用例数（-1 = 未设下界）。 */
    private int minTotal = -1;

    /**
     * 设定「用例总数」的下界。
     *
     * <p><b>为什么需要下界</b>：退出码只回答「有没有用例不符合期望」，
     * 回答不了「该跑的用例是不是都跑了」。若某条用例因控制流缺陷既没记录结果、
     * 也没抛异常，它对退出码<b>完全隐形</b>——这正是本程序历史上栽过的
     * 「一个场景没跑却打印全部通过」的假绿。下界把「漏跑」变成一条可计数的失败，
     * 让退出码随之翻红。</p>
     *
     * @param minTotal 期望的最少用例数；小于 0 表示不设下界
     */
    void expectAtLeast(int minTotal) {
        this.minTotal = minTotal;
    }

    /**
     * 实际执行的用例数是否达到下界。
     *
     * <p>按<b>用例数</b>判定，不按报告里的「用例总数」判定：报告总数含断言通过数
     * （0.6.1 的既有口径），拿它当下界会让断言给漏跑的用例充数；
     * 断言失败时它又会掉一位，把一次断言失败报成两条失败。</p>
     *
     * @return true=达到（或未设下界）
     */
    boolean meetsExpectedTotal() {
        return minTotal < 0 || executedCases >= minTotal;
    }

    /** 期望的最少用例数（-1 = 未设下界）。 */
    int expectedTotal() {
        return minTotal;
    }

    /**
     * 记录一次「用例总数不足」。
     *
     * <p>与其它失败一样计入 {@code failed} 并进失败清单：漏跑必须让退出码翻红，
     * 否则它就是一条隐形缺陷。</p>
     *
     * @param name 失败项名
     */
    void recordMissingCases(String name) {
        fail(name);
    }

    /**
     * 记录一次「SQL 执行成功（未被审计阻断）」的结果。
     *
     * @param name      用例名
     * @param asExpected 是否符合期望（true = 本就期望放行）
     */
    void recordAllowed(String name, boolean asExpected) {
        passed++;
        executedCases++;
        if (!asExpected) {
            fail(name);
        }
    }

    /**
     * 记录一次「被 whaleAudit 阻断」的结果。
     *
     * @param name      用例名
     * @param asExpected 是否符合期望（true = 本就期望被阻断）
     */
    void recordBlocked(String name, boolean asExpected) {
        blocked++;
        executedCases++;
        if (!asExpected) {
            fail(name);
        }
    }

    /**
     * 记录一次「非审计阻断的意外异常」。
     *
     * @param name 用例名
     */
    void recordUnexpected(String name) {
        unexpected++;
        executedCases++;
        fail(name);
    }

    /**
     * 记录一次整体断言的结果（如「每条规则都命中」「采集链路跑通」）。
     *
     * <p>断言通过计入「放行」（因而也计入「用例总数」）——这是 0.6.1 的既有口径：
     * 旧实现里断言成功同样走 {@code passed++}。断言不通过只计入 {@code failed}，
     * 不计入放行（它没有「执行成功」可言）。</p>
     *
     * @param name 断言名
     * @param ok   断言是否通过
     */
    void recordAssertion(String name, boolean ok) {
        if (ok) {
            passed++;
            return;
        }
        fail(name);
    }

    private void fail(String name) {
        failed++;
        failedCases.add(name);
    }

    /** 放行条数。 */
    int passedCount() {
        return passed;
    }

    /** 阻断条数。 */
    int blockedCount() {
        return blocked;
    }

    /** 意外异常条数。 */
    int unexpectedCount() {
        return unexpected;
    }

    /** 不符合期望的条数。 */
    int failedCount() {
        return failed;
    }

    /** 用例总数（放行 + 阻断 + 意外异常；断言通过计入放行，故含断言次数）。 */
    int total() {
        return passed + blocked + unexpected;
    }

    /**
     * 已执行的用例数（放行 + 阻断 + 意外异常，<b>不含断言</b>）。
     *
     * <p>下界校验看的是本计数：断言是「对一批用例的总结」，不是用例本身。</p>
     */
    int executedCaseCount() {
        return executedCases;
    }

    /**
     * 退出码：0 = 全部符合期望，1 = 至少一条不符。
     *
     * <p>这是本程序唯一的机器可读结论，脚本 / CI 直接看它，不必解析日志。</p>
     */
    int exitCode() {
        return failed == 0 ? 0 : 1;
    }

    /** 不符合期望的用例名（只读快照）。 */
    List<String> failedCaseNames() {
        return Collections.unmodifiableList(new ArrayList<String>(failedCases));
    }

    /** 汇总行（与既有报告逐字一致）。 */
    String summary() {
        return "  用例总数 " + total()
                + "：放行 " + passed + " / 阻断 " + blocked + " / 意外异常 " + unexpected;
    }

    /**
     * 校验用例名可被脚本解析（{@code [A-Za-z0-9._-]+}）。
     *
     * @param name 用例名
     * @throws IllegalArgumentException 名字含空白、非 ASCII 或路径分隔符
     */
    static void requireStableName(String name) {
        if (name == null || !STABLE_NAME.matcher(name).matches()) {
            throw new IllegalArgumentException(
                    "用例名必须匹配 [A-Za-z0-9._-]+（stdout 标记要被脚本解析）: " + name);
        }
    }
}
