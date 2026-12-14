package demo;

// @no-test-required: 本文件自身即测试，无需配套测试类
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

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

    /**
     * 时间戳占位符 —— <b>独立字面量</b>，不复用被测类里的那份。
     *
     * <p>占位符的拼写是实现细节，但它一旦被改动，基线文件里所有归一化过的行都要跟着变；
     * 若断言直接拿被测类的常量当期望值，占位符被改动时断言会<b>跟着漂移</b>而不会红，
     * 钉住的只是「归一化自洽」，不是「归一化结果等于某个独立事实」。</p>
     */
    private static final String EXPECTED_TIMESTAMP_PLACEHOLDER = "HH:mm:ss.SSS ";

    /** 正文的规则观测行：条数 + 规则 ID 清单。 */
    private static final Pattern OBSERVED_RULES = Pattern.compile("已观测到 (\\d+) 条规则：([A-Z0-9 ]+)$");

    /** 汇总行的规则条数。 */
    private static final Pattern SUMMARY_RULE_COUNT = Pattern.compile("^\\s*- (\\d+) 条规则全部命中");

    /**
     * MySQL 模式期望命中的规则 ID —— <b>独立字面量</b>，不复用 demo 里的那份。
     *
     * <p>报告里「已观测到 8 条规则：WH001 … WH008」这行的条数与清单都由 demo 的
     * {@code MYSQL_EXPECTED_RULES} 派生。若断言也拿 demo 的常量当期望，那么
     * 「demo 少写一条规则」与「断言也跟着少一条」会<b>同时</b>发生：报告自洽、
     * 基线同步更新后逐字比对也过，三处断言全绿——它证明的只是「demo 与断言一致」，
     * 不是「MySQL 规则集合没变过」。把 8 个 ID 写死成字面量，demo 改了集合而这里
     * 没改，断言立刻红，且红的原因是「规则集合被改动过」，方向明确。</p>
     *
     * <p><b>不含 WH009</b>：它要靠真实 MySQL 的执行计划判定，而 demo 跑在
     * H2(MODE=MySQL) 上，给不出「是不是全表扫」的结论。</p>
     */
    private static final String[] EXPECTED_MYSQL_RULE_IDS = {
        "WH001", "WH002", "WH003", "WH004", "WH005", "WH006", "WH007", "WH008"};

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
        String baseline = ReportText.normalize(MySqlReportBaseline.baseline());
        List<String> diffs = MySqlReportBaseline.differences(baseline, current);
        assertThat(diffs)
                .as("MySQL 模式 stdout 与基线的差异（版本标识行已归一化）。"
                        + "确属预期变更时用 -D%s=<路径> 重新生成基线并提交 diff",
                        MySqlReportBaseline.REGENERATE_PROPERTY)
                .isEmpty();

        // 四个采样计数按等价比对（见 MySqlReportBaseline 类注释 §4），
        // 但关系与零值项必须成立，不能因为「允许漂移」就把漏斗一起放过。
        MySqlReportBaseline.assertPlanFunnelConsistent(current);

        // 时间戳必须真的被归一化掉：logback 的 pattern 一旦变了（如带上日期），
        // 归一化会静默失效，基线就会开始逐次假红。
        // 这里断言的是「报告里不再残留任何真实时间戳」这条性质，而不是占位符的拼写——
        // 占位符拼写属于实现细节，把它写进断言会让一次合法的 pattern 微调变成假红。
        assertThat(current)
                .as("归一化后的报告里应含时间戳占位符，说明 logback pattern 未变")
                .contains(EXPECTED_TIMESTAMP_PLACEHOLDER);
        assertThat(current.replace(EXPECTED_TIMESTAMP_PLACEHOLDER, ""))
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
        Path written = ReportFiles.writeBaseline(target, expected);
        assertThat(Files.exists(written)).as("重新生成后基线文件必须存在: %s", written).isTrue();
        assertThat(Files.size(written)).as("重新生成的基线不得为空: %s", written).isPositive();
        assertThat(new String(Files.readAllBytes(written), StandardCharsets.UTF_8))
                .as("重新生成的基线必须与本次归一化结果逐字一致: %s", written)
                .isEqualTo(expected);
    }

    /**
     * 汇总行的规则条数必须与正文观测到的条数、列出的规则 ID 个数三者一致，
     * 且列出的规则 ID 必须等于<b>独立字面量</b> {@link #EXPECTED_MYSQL_RULE_IDS}。
     *
     * <p><b>它拦的是什么</b>：同一份报告里，正文写「已观测到 8 条规则：WH001…WH008」，
     * 汇总写「9 条规则全部命中」。两个数字各写各的时，报告自己跟自己打架——
     * 读者会以为第 9 条规则也验证过了（仓库 issue #24）。基线比对只能发现
     * 「报告变了」，发现不了「报告内部自相矛盾」：矛盾的报告照样能通过逐字比对。</p>
     *
     * <p>因此这条断言不看基线、不看历史，只看<b>本次报告内部三处数字是否自洽</b>，
     * 再看规则 ID 清单是否等于写死的期望集合。任何一处把条数改成别的值，另外两处就会对不上；
     * demo 的规则集合若被改动而这份字面量没跟着改，ID 清单这条会先红。</p>
     */
    @Test
    @DisplayName("汇总条数 = 正文观测条数 = 列出的规则 ID 个数，且规则 ID 等于独立字面量")
    void summaryRuleCountMatchesObservedRuleCount() throws Exception {
        String report = MySqlReportBaseline.currentReport();

        Integer observedCount = null;
        List<String> listedIds = null;
        Integer summaryCount = null;
        for (String line : report.split("\n", -1)) {
            Matcher observed = OBSERVED_RULES.matcher(line);
            if (observed.find()) {
                observedCount = Integer.valueOf(observed.group(1));
                listedIds = Arrays.asList(observed.group(2).trim().split("\\s+"));
            }
            Matcher summary = SUMMARY_RULE_COUNT.matcher(line);
            if (summary.find()) {
                summaryCount = Integer.valueOf(summary.group(1));
            }
        }

        assertThat(observedCount).as("报告正文应给出「已观测到 N 条规则」").isNotNull();
        assertThat(listedIds).as("报告正文应列出规则 ID 清单").isNotNull();
        assertThat(summaryCount).as("报告汇总应给出规则条数").isNotNull();
        assertThat(listedIds)
                .as("正文列出的规则 ID 个数必须等于它自己声称的条数")
                .hasSize(observedCount);
        assertThat(summaryCount)
                .as("汇总的规则条数必须等于正文观测到的条数")
                .isEqualTo(observedCount);
        // issue #27：失败消息要能区分两种成因，否则排障者还得再读一遍 diff。
        //
        //   1. 合法变更未同步——人改了 demo 的 MYSQL_EXPECTED_RULES，忘了改这里的锚点；
        //   2. 意外漂移——demo 里某条规则悄悄失效了，报告少列了一条。
        //
        // 判据：把「报告实际列出的」与「锚点期望的」做差集——
        // 报告少了的，是规则失效（方向：查规则）；报告多出来的，是集合扩张（方向：查锚点）。
        List<String> missing = new ArrayList<String>(Arrays.asList(EXPECTED_MYSQL_RULE_IDS));
        missing.removeAll(listedIds);
        List<String> unexpected = new ArrayList<String>(listedIds);
        unexpected.removeAll(Arrays.asList(EXPECTED_MYSQL_RULE_IDS));

        // listedIds 在循环里被重新赋值，不是 effectively final，不能直接进 lambda——
        // 取一份副本给它。
        final List<String> actualIds = listedIds;
        assertThat(actualIds)
                .as(() -> diagnoseRuleSetDrift(missing, unexpected, actualIds))
                .containsExactlyInAnyOrder(EXPECTED_MYSQL_RULE_IDS);
    }


    @Test
    @DisplayName("★ 诊断区分「报告少了规则」（指向规则失效）与「报告多了规则」（指向集合扩张）")
    void diagnosisDistinguishesMissingFromUnexpected() {
        // issue #27 要求补的第二侧：「锚点改、demo 不改」时断言应红，
        // 且失败消息要能指出该往哪个方向查。
        List<String> expected = Arrays.asList("WH001", "WH002", "WH003");
        List<String> missingCase = Arrays.asList("WH001", "WH002");
        List<String> extraCase = Arrays.asList("WH001", "WH002", "WH003", "WH010");

        List<String> missing = new ArrayList<String>(expected);
        missing.removeAll(missingCase);
        List<String> unexpected = new ArrayList<String>(missingCase);
        unexpected.removeAll(expected);

        String msgMissing = diagnoseRuleSetDrift(missing, unexpected, missingCase);
        assertThat(msgMissing)
                .as("报告少了 WH003 时，消息应指向「规则没有产出」，并给出缺的是哪条")
                .contains("报告少了").contains("WH003").contains("规则是否失效")
                .doesNotContain("报告多了");

        List<String> missing2 = new ArrayList<String>(expected);
        missing2.removeAll(extraCase);
        List<String> unexpected2 = new ArrayList<String>(extraCase);
        unexpected2.removeAll(expected);

        String msgExtra = diagnoseRuleSetDrift(missing2, unexpected2, extraCase);
        assertThat(msgExtra)
                .as("报告多了 WH010 时，消息应指向「集合扩张」，并给出多的是哪条")
                .contains("报告多了").contains("WH010").contains("集合扩张")
                .doesNotContain("报告少了");
    }

    @Test
    @DisplayName("★ 诊断消息同时给出锚点与报告两侧的实际取值")
    void diagnosisShowsBothSides() {
        List<String> listed = Arrays.asList("WH001", "WH009");
        List<String> expected = Arrays.asList(EXPECTED_MYSQL_RULE_IDS);
        List<String> missing = new ArrayList<String>(expected);
        missing.removeAll(listed);
        List<String> unexpected = new ArrayList<String>(listed);
        unexpected.removeAll(expected);

        String msg = diagnoseRuleSetDrift(missing, unexpected, listed);
        assertThat(msg)
                .as("排障者不该为了知道「锚点是什么」再打开一次文件")
                .contains("锚点期望").contains("报告实际")
                .contains("WH001");
    }

    /**
     * 把「规则集合对不上」拆成两种可执行的方向（issue #27）。
     *
     * <p>两条不同路径产生同一个空断言，是本文件反复出现的问题形态；
     * 消息里直接给出「少了哪几条 / 多了哪几条」以及各自该去查什么，
     * 排障者不必再读一遍 diff 才能判断是哪种。</p>
     */
    private static String diagnoseRuleSetDrift(List<String> missing, List<String> unexpected,
            List<String> listedIds) {
        StringBuilder sb = new StringBuilder("报告列出的规则 ID 与独立字面量锚点不一致。\n");
        sb.append("  锚点期望: ").append(Arrays.toString(EXPECTED_MYSQL_RULE_IDS)).append('\n');
        sb.append("  报告实际: ").append(listedIds).append('\n');
        if (!missing.isEmpty()) {
            sb.append("  报告少了: ").append(missing)
                    .append("\n    → 方向一：这些规则本轮没有产出。先查规则是否失效/被关闭；\n")
                    .append("      确认是预期内的移除，再同步更新本锚点与 demo 的 MYSQL_EXPECTED_RULES。\n");
        }
        if (!unexpected.isEmpty()) {
            sb.append("  报告多了: ").append(unexpected)
                    .append("\n    → 方向二：规则集合扩张了。若确有新增规则，\n")
                    .append("      请同步更新本锚点与 demo 的 MYSQL_EXPECTED_RULES。\n");
        }
        return sb.toString();
    }

    /**
     * 基线文件带 UTF-8 BOM 时必须能正常比对。
     *
     * <p>Windows 上的编辑器保存文本文件时可能带上 BOM。不剥它的话，BOM 会让首行的
     * 版本标识行匹配不上，失败信息变成「版本标识行命中数必须恰好为 1（实际 0）」——
     * 把一个字符的事故说成「banner 被删或改名」，排查方向完全跑偏。</p>
     */
    @Test
    @DisplayName("基线带 UTF-8 BOM 时剥掉它，不影响版本标识行的识别")
    void bomIsStrippedFromBaseline() {
        String withBom = String.valueOf((char) 0xFEFF) + BANNER_PREFIX + "0.7.0\n";

        assertThat(ReportText.stripBom(withBom))
                .as("BOM 必须被剥掉")
                .isEqualTo(BANNER_PREFIX + "0.7.0\n");
        assertThat(ReportText.normalize(ReportText.stripBom(withBom)))
                .as("剥掉 BOM 后版本标识行必须仍被识别（否则会误报 banner 缺失）")
                .isEqualTo(NORMALIZED_BANNER + "\n");
        assertThat(ReportText.stripBom("无 BOM"))
                .as("没有 BOM 时不得改动文本")
                .isEqualTo("无 BOM");
        assertThat(ReportText.stripBom(null))
                .as("null 输入不得裸奔成 NPE")
                .isNull();
    }

    @Test
    @DisplayName("版本标识行是唯一豁免：版本号变化不影响归一化结果")
    void versionBannerIsTheOnlyExemption() {
        String a = BANNER_PREFIX + "0.7.0\n";
        String b = BANNER_PREFIX + "0.8.1\n";
        assertThat(ReportText.normalize(a)).isEqualTo(ReportText.normalize(b));
    }

    @Test
    @DisplayName("版本标识行缺失或重复都判失败（豁免范围不得被放宽）")
    void versionBannerMustAppearExactlyOnce() {
        assertThatThrownBy(() -> ReportText.normalize("  没有任何版本标识\n"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("恰好为 1");
        assertThatThrownBy(() -> ReportText.normalize(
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
                ReportText.normalize(expected), ReportText.normalize(actual));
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
            String once = ReportText.normalize(shape);
            assertThat(ReportText.normalize(once))
                    .as("归一化必须幂等，输入=%s", shape.replace("\r", "\\r").replace("\n", "\\n"))
                    .isEqualTo(once);
        }
    }

    /**
     * 幂等性还不够：真正要守住的是「<b>已经是归一化产物的文本</b>再归一化一次，
     * 逐字不变」。
     *
     * <p>为什么这两件事不是同一条：上面那条 {@code normalizationIsIdempotent}
     * 断言的是 {@code normalize(normalize(x)) == normalize(x)}——形式上的幂等。
     * 而生产里被反复归一化的是<b>基线文件本身</b>，它已经是归一化产物，
     * 里面装的是 {@code <VERSION>} 占位符而不是具体版本号。
     * 「占位符形态的版本标识行」走的是 {@code VERSION_BANNER} 正则的另一个匹配形状，
     * 上面那条断言<b>从未碰过它</b>。
     *
     * <p>这个缺口是实的：字节数口径标准要求复核者对同一份产物重复测量，
     * 若占位符形态下归一化不是恒等（例如占位符被二次替换成别的形态），
     * 那么「基线文件逐字相同」这条结论在占位符行上就不成立，
     * 而复核者只会看到「差了几字节」而查不出原因。</p>
     */
    @Test
    @DisplayName("已归一化的文本（含 <VERSION> 占位符）再归一化逐字不变")
    void alreadyNormalizedTextIsUnchangedByNormalize() {
        String[] alreadyNormalized = {
            NORMALIZED_BANNER + "\n",
            NORMALIZED_BANNER,
            NORMALIZED_BANNER + "\n" + EXPECTED_TIMESTAMP_PLACEHOLDER + "一行日志\n",
            NORMALIZED_BANNER + "\n" + EXPECTED_TIMESTAMP_PLACEHOLDER + "一行日志",
            NORMALIZED_BANNER + "\n  缩进行\n" + EXPECTED_TIMESTAMP_PLACEHOLDER + "一行日志\n",
        };
        for (String text : alreadyNormalized) {
            assertThat(ReportText.normalize(text))
                    .as("已归一化文本必须原样通过归一化，输入=%s",
                            text.replace("\r", "\\r").replace("\n", "\\n"))
                    .isEqualTo(text);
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

        assertThat(ReportText.normalize(BANNER_PREFIX + "0.7.0\r\n"))
                .as("CRLF 折成单个 LF，末尾换行保留")
                .isEqualTo(NORMALIZED_BANNER + "\n");
        assertThat(ReportText.normalize(BANNER_PREFIX + "0.7.0\r"))
                .as("孤立 CR 折成单个 LF，末尾换行保留")
                .isEqualTo(NORMALIZED_BANNER + "\n");
        assertThat(ReportText.normalize(BANNER_PREFIX + "0.7.0\r\n" + logLine + "\r\n"))
                .as("多行 CRLF 逐行折成 LF，不得多出空行")
                .isEqualTo(NORMALIZED_BANNER + "\n"
                        + EXPECTED_TIMESTAMP_PLACEHOLDER + "一行日志\n");
        assertThat(ReportText.normalize(BANNER_PREFIX + "0.7.0\r\n" + logLine))
                .as("无末尾换行时不得补换行")
                .isEqualTo(NORMALIZED_BANNER + "\n"
                        + EXPECTED_TIMESTAMP_PLACEHOLDER + "一行日志");
    }

    /**
     * 被测类里的时间戳占位符必须等于本测试写死的字面量。
     *
     * <p>这条把「期望值」与「实现值」显式对齐：上面的归一化断言用字面量当期望，
     * 若实现的占位符被改掉，字面量不会跟着变，归一化结果就不再等于期望——
     * 但那时红的是「归一化结果不对」，排查方向会指向归一化逻辑。
     * 这条断言把漂移直接指向「占位符被改了」，两种失败各有各的排查方向。</p>
     */
    @Test
    @DisplayName("时间戳占位符的实现值等于本测试的独立字面量")
    void timestampPlaceholderMatchesIndependentLiteral() {
        assertThat(ReportText.TIMESTAMP_PLACEHOLDER)
                .as("被测类的时间戳占位符被改动时，先由这条断言报出来")
                .isEqualTo(EXPECTED_TIMESTAMP_PLACEHOLDER);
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

        assertThat(ReportText.normalize(BANNER_PREFIX + "0.7.0\n" + indented + "\n"))
                .isEqualTo(NORMALIZED_BANNER + "\n" + indented + "\n");
    }

    @Test
    @DisplayName("末尾换行按原样保留：不多补也不删除")
    void trailingNewlineIsPreserved() {
        assertThat(ReportText.normalize(BANNER_PREFIX + "0.7.0\n"))
                .isEqualTo(NORMALIZED_BANNER + "\n");
        assertThat(ReportText.normalize(BANNER_PREFIX + "0.7.0"))
                .isEqualTo(NORMALIZED_BANNER);
    }

    @Test
    @DisplayName("豁免只认 banner 的固定文案：形似版本号的行不被豁免")
    void versionBannerExemptionIsNarrow() {
        String decoy = "  伪造 被测版本 1.0 尾巴";
        String normalized = ReportText.normalize(BANNER_PREFIX + "0.7.0\n" + decoy + "\n");
        assertThat(normalized)
                .as("非 banner 形态的行不得被替换成版本占位符")
                .isEqualTo(NORMALIZED_BANNER + "\n" + decoy + "\n");
    }

    @Test
    @DisplayName("基线侧同样校验版本标识行命中数")
    void baselineSideIsValidatedToo() {
        assertThatThrownBy(() -> ReportText.normalize("  基线里没有版本标识\n"))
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
     * <p>基线里含 JMX 计数。四个采样计数（Eligible / Sampled / CacheHits / CacheMisses）
     * 的取值时刻是采样线程处理请求时，会随队列滞后漂移，因此按等价比较；
     * 其余计数与全部正文仍要求逐字一致。本用例连跑两次程序，把「两次一致」
     * 钉成机器事实，而不是靠人观察几次没漂就下结论。</p>
     *
     * <h3>覆盖的到底是什么</h3>
     * <p>每次 {@code currentReport()} 都会<b>另起一个子进程 JVM</b>（本程序结尾会
     * {@code System.exit}，不能在本进程里跑），所以这条用例比看上去更强：
     * 它比的是<b>两个独立 JVM</b> 的输出。此前用例名写成「同一 JVM 内连跑两次」，
     * 与事实不符——正是这句失真让技术席判成「只覆盖同进程、跨 JVM 无断言」，
     * 属于描述失真而非覆盖不足，此处一并更正。</p>
     *
     * <h3>为什么计数器不会漂移</h3>
     * <p>报告里的 JMX 计数由 demo 的<b>固定数据集</b>决定：200 行 users + 500 行
     * orders 的插入，加上一组固定条数的查询，合计恒定。它不依赖机器、时钟或
     * 类加载顺序，因此跨机器也成立——但这是<b>构造性</b>结论（来自数据集固定），
     * 不是这条用例单独证明出来的。这条用例守的是另一半：防止将来有人把随环境
     * 波动的值写进报告（例如耗时、内存、线程号），那种值会让逐字比对随机假红。</p>
     */
    /**
     * 报告里**天生随环境波动**的字段（issue #76）。
     *
     * <h3>为什么需要这份清单</h3>
     * <p>本用例要防的是「报告里混入了随机值」（时间戳、线程号、内存地址那类）——
     * 它们会让 AC-018 的逐字比对随机假红，且没有任何信息价值。</p>
     *
     * <p>但并非所有波动都是缺陷。下面这些是**真实的运行时量**，报告如实反映了它们：</p>
     *
     * <ul>
     *   <li><b>RateLimited</b>：限流按<b>秒</b>计（{@code explain.rate-limit}）。
     *       机器负载高时同一批 SQL 在单位时间内完成得少，被限流的自然多。
     *       两次运行不同不是 bug，是限流在正常工作。</li>
     *   <li><b>Failed+Dropped+RateLimited 合计</b>：由上一条派生。</li>
     * </ul>
     *
     * <p>把这些**显式列出来**，比「放宽整行」或「调大限流让问题消失」都更诚实：
     * 它是一份契约——「以下字段允许波动，其余字段仍然逐字比对」。
     * 下次若有人往报告里加了新的波动值，本用例照样会红。</p>
     *
     * <h3>为什么不在 differences() 里做</h3>
     * <p>{@code differences()} 还被「基线 vs 当前」的逐字比对使用（AC-018），
     * 那处必须严格——放宽它会削弱真正的回归守卫。波动白名单只适用于
     * **运行对运行**的确定性检查这一处。</p>
     */
    private static final String[][] ENVIRONMENT_VOLATILE_PATTERNS = {
            // {正则, 占位符, 理由（用于失败时的提示，不参与替换）}
            {"RateLimited\\s+\\d+", "RateLimited <N>", "限流按秒计，负载相关"},
            {"Failed\\+Dropped\\+RateLimited=\\d+", "Failed+Dropped+RateLimited=<N>", "同上，派生自限流计数"},
    };

    @Test
    @DisplayName("两次独立子进程运行的归一化报告逐字一致（动态计数不得漂移）")
    void reportIsDeterministicAcrossRuns() throws Exception {
        String first = MySqlReportBaseline.currentReport();
        String second = MySqlReportBaseline.currentReport();

        assertThat(MySqlReportBaseline.differences(
                maskVolatile(first), maskVolatile(second)))
                .as("两次运行的归一化报告必须逐字一致（已屏蔽环境波动字段：%s）；"
                                + "不一致说明报告里存在**新的**随环境波动的值，"
                                + "AC-018 的逐字比对会随机假红。"
                                + "若确认新值也是真实的运行时量，请把它加进 ENVIRONMENT_VOLATILE_PATTERNS 并写明理由。",
                        describedVolatileFields())
                .isEmpty();
    }

    /** 把 {@link #ENVIRONMENT_VOLATILE_PATTERNS} 命中的内容替换为占位符。 */
    private static String maskVolatile(String report) {
        String masked = report;
        for (String[] pattern : ENVIRONMENT_VOLATILE_PATTERNS) {
            masked = masked.replaceAll(pattern[0], java.util.regex.Matcher.quoteReplacement(pattern[1]));
        }
        return masked;
    }

    /** 白名单的可读描述，用于断言消息（让读者知道哪些字段被豁免了）。 */
    private static String describedVolatileFields() {
        StringBuilder sb = new StringBuilder();
        for (String[] pattern : ENVIRONMENT_VOLATILE_PATTERNS) {
            if (sb.length() > 0) {
                sb.append("；");
            }
            sb.append(pattern[2]);
        }
        return sb.toString();
    }

    @Test
    @DisplayName("issue #76：屏蔽清单只作用于该屏蔽的字段，不误伤其它计数")
    void volatileMaskingIsNarrow() {
        String report = "    Failed               0\n"
                + "    RateLimited          4\n"
                + "  [注意] Failed+Dropped+RateLimited=4（正常路径应为 0）\n"
                + "    Submitted            717\n"
                + "    Sampled              6\n";
        String masked = maskVolatile(report);

        assertThat(masked)
                .as("限流计数被屏蔽")
                .contains("RateLimited <N>")
                .contains("Failed+Dropped+RateLimited=<N>");
        assertThat(masked)
                .as("非波动计数字段必须原样保留，否则等于放宽整份报告")
                .contains("    Failed               0")
                .contains("    Submitted            717")
                .contains("    Sampled              6");
        assertThat(masked)
                .as("屏蔽必须幂等：同一份报告屏蔽两次结果不变")
                .isEqualTo(maskVolatile(masked));
    }

    @Test
    @DisplayName("仓库根判定要求两个模块目录各带 pom.xml（同名空目录不算）")
    void repoRootRequiresRealModules(@TempDir Path tempDir) throws Exception {
        Path root = tempDir.resolve("repo-root-probe");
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
        assertThatThrownBy(() -> ReportText.normalize(null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("null");
    }

    @Test
    @DisplayName("差异超过展示上限时说明还剩多少处（展示数不等于总数）")
    void diffOverflowIsAnnounced() {
        String[] reports = reportsDifferingInTwentyLines();

        List<String> diffs = MySqlReportBaseline.differences(
                ReportText.normalize(reports[0]),
                ReportText.normalize(reports[1]));

        assertThat(diffs).isNotEmpty();
        assertThat(String.join("\n", diffs))
                .as("展示条数少于实际差异数时，必须说明省略了多少处")
                .contains("其余");
    }

    /**
     * 省略说明必须排在<b>最后</b>。
     *
     * <p>它是「后面还有多少」的注脚，不是差异本身。排在它前面的话，读者先看到
     * 一句省略说明、再看到一条行数摘要，两条都不是差异本身，读起来像出了两处问题。</p>
     */
    @Test
    @DisplayName("省略说明排在差异清单最后（它是注脚，不是差异）")
    void omissionNoticeComesLast() {
        String[] reports = reportsDifferingInTwentyLines();
        // 实际比基线多一行：同时触发「行数不同」与「其余 N 处已省略」两条摘要。
        String actual = reports[1] + "  多出来的一行\n";

        List<String> diffs = MySqlReportBaseline.differences(
                ReportText.normalize(reports[0]),
                ReportText.normalize(actual));

        int omission = indexOfContaining(diffs, "其余");
        int lineCount = indexOfContaining(diffs, "行数不同");
        assertThat(omission).as("省略说明必须存在").isGreaterThanOrEqualTo(0);
        assertThat(lineCount).as("行数摘要必须存在").isGreaterThanOrEqualTo(0);
        assertThat(omission)
                .as("省略说明是注脚，必须排在行数摘要之后（即清单末尾）")
                .isGreaterThan(lineCount);
        assertThat(omission).as("省略说明必须是最后一条").isEqualTo(diffs.size() - 1);
    }

    /** 找到第一条包含指定文案的条目下标；找不到返回 -1。 */
    private static int indexOfContaining(List<String> diffs, String needle) {
        for (int i = 0; i < diffs.size(); i++) {
            if (diffs.get(i) != null && diffs.get(i).contains(needle)) {
                return i;
            }
        }
        return -1;
    }

    /**
     * 造两份「有 20 行逐行不同」的报告文本，返回 {@code {expected, actual}}。
     *
     * <p>两条用例（差异溢出、省略顺序）都要这同一份夹具：前者要触发展示上限，
     * 后者要在同样的差异之上再加一行「实际多出来的一行」。夹具共用一份，
     * 免得两处的行数悄悄漂移成两个值。</p>
     */
    private static String[] reportsDifferingInTwentyLines() {
        StringBuilder expected = new StringBuilder(BANNER_PREFIX + "0.7.0\n");
        StringBuilder actual = new StringBuilder(BANNER_PREFIX + "0.7.0\n");
        for (int i = 0; i < 20; i++) {
            expected.append("  第").append(i).append("行\n");
            actual.append("  第").append(i).append("行（已被改动）\n");
        }
        return new String[]{expected.toString(), actual.toString()};
    }

    /**
     * 旁路关流线程必须有<b>硬上限</b>。
     *
     * <p>为什么这条不是可有可无：{@code close()} 在 JDK 进程流上可能<b>永久阻塞</b>
     * （实测事实，见被测类的说明）。一次阻塞就留下一条永不退出的线程，
     * 而那条线程还持有对应的流。没有上限时，滞留的线程与流随关流次数线性增长，
     * 没有上界——最坏情况是「每次关流都永久卡住」，资源占用无界。</p>
     *
     * <p>用<b>小额度的配额</b>驱动，因此这条断言是确定性的：超出额度的那次请求
     * 被同步拒绝，连线程都不会创建；不依赖任何线程调度上的运气。</p>
     */
    @Test
    @DisplayName("旁路关流线程有硬上限：超出额度的关流不再创建线程")
    void asyncCloserThreadsAreCapped() throws Exception {
        MySqlReportBaseline.CloserBudget budget = new MySqlReportBaseline.CloserBudget(2);
        CloseTrackingStream first = new CloseTrackingStream(); // NOPMD CloseResource 关流由被测方法的旁路关流线程负责
        CloseTrackingStream second = new CloseTrackingStream(); // NOPMD CloseResource 关流由被测方法的旁路关流线程负责
        CloseTrackingStream third = new CloseTrackingStream(); // NOPMD CloseResource 被故意不关，用于断言「额度用尽即不关流」

        MySqlReportBaseline.closeAsync(first, budget);
        MySqlReportBaseline.closeAsync(second, budget);
        MySqlReportBaseline.closeAsync(third, budget);

        assertThat(first.awaitClosed(2000L)).as("额度内的第一次关流必须被执行").isTrue();
        assertThat(second.awaitClosed(2000L)).as("额度内的第二次关流必须被执行").isTrue();
        assertThat(third.isCloseCalled())
                .as("超出额度的关流不得再创建线程（被拒绝时那个流不会被关闭）")
                .isFalse();
        assertThat(budget.created()).as("放行的线程数不得超过额度").isEqualTo(2);
        assertThat(budget.refused()).as("被拒绝的请求必须被计数，否则上限会变成静默截断").isEqualTo(1);

        assertThat(MySqlReportBaseline.asyncCloserBudget().limit())
                .as("生产配额的上限必须覆盖一次运行的最坏关流次数（stdout/stderr 各一次）")
                .isGreaterThanOrEqualTo(2);
    }

    /**
     * 读失败必须以<b>读失败</b>的名义报出来，不能伪装成「报告变了」。
     *
     * <p>此前读取线程把失败原因写进 stdout 缓冲，那句文本会一路流进基线比对，
     * 于是一次 I/O 故障被报成一条内容差异——方向反了，排查会被带偏。</p>
     */
    @Test
    @DisplayName("读失败判失败，且不与「报告变了」混淆")
    void readFailureIsRejectedAsReadFailure() {
        AtomicReference<String> failure = new AtomicReference<String>();
        MySqlReportBaseline.assertNoReadFailure(failure);

        failure.set("java.io.IOException: Stream closed");
        assertThatThrownBy(() -> MySqlReportBaseline.assertNoReadFailure(failure))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("读取失败")
                .hasMessageContaining("Stream closed")
                .hasMessageNotContaining("报告变了");
    }

    /**
     * 超时失败理由的文本必须逐字固定。
     *
     * <p>为什么值得单独钉：失败理由里带着三样只有失败时才看得到的事实——
     * 超时秒数、仍在运行的读取线程名、旁路关流的配额用量。
     * 它们此前是一段内联拼接，只能靠「真的跑一次超时」才能观察到；
     * 而超时路径在正常 CI 里从不发生，于是这三种组合<b>从未被验证过</b>。</p>
     *
     * <p>断言写成<b>完整字面量</b>而不是「包含某几个词」：
     * 「包含」口径挡不住「少写一个括号」「把两个短句的顺序调换」这类改动，
     * 而这些恰恰是排查者照着失败理由去核对现场时会踩的坑。</p>
     *
     * <p>硬上限「8」写成独立字面量，不复用被测类的常量：
     * 常量被改动时断言会跟着漂移而不会红，钉住的只是「文本自洽」，不是「文本等于某个事实」。</p>
     */
    @Test
    @DisplayName("超时失败理由逐字固定（含读取线程与关流配额用量）")
    void timeoutReasonTextIsFixed() {
        assertThat(MySqlReportBaseline.timeoutMessage(30, "", 0, 0))
                .as("没有存活的读取线程、也没有配额拒绝时的理由")
                .isEqualTo("e2e MySQL 模式在 30 秒内未结束，已强制终止");

        assertThat(MySqlReportBaseline.timeoutMessage(30, "stdout", 0, 0))
                .as("有存活的读取线程时，理由必须点名到它")
                .isEqualTo("e2e MySQL 模式在 30 秒内未结束，已强制终止"
                        + "（输出读取线程仍未停止：stdout；读取线程是守护线程，不会阻止 JVM 退出）");

        assertThat(MySqlReportBaseline.timeoutMessage(30, "stdout、stderr", 3, 1))
                .as("关流配额被拒时，理由必须带上用量，否则上限就成了隐性截断")
                .isEqualTo("e2e MySQL 模式在 30 秒内未结束，已强制终止"
                        + "（输出读取线程仍未停止：stdout、stderr；读取线程是守护线程，不会阻止 JVM 退出）"
                        + "；旁路关流线程已达硬上限 8（进程累计创建 3 个），1 次关流请求被拒绝");
    }

    /**
     * 关流配额用量的说明：没被拒绝时必须是空串。
     *
     * <p>空串这条也要钉：一旦它在「没拒绝」时也拼出一段文字，
     * 每一条失败理由后面都会挂着一句与本次失败无关的话，排查者得先把它剥掉才知道要查什么。</p>
     */
    @Test
    @DisplayName("关流配额用量说明：没被拒绝时为空串")
    void cappedNoteIsEmptyWhenNothingWasRefused() {
        assertThat(MySqlReportBaseline.cappedNote(8, 0))
                .as("没有被拒绝的关流请求时，不应附加任何说明")
                .isEmpty();
        assertThat(MySqlReportBaseline.cappedNote(3, 1))
                .as("被拒绝过就必须把用量说清楚")
                .isEqualTo("；旁路关流线程已达硬上限 8（进程累计创建 3 个），1 次关流请求被拒绝");
    }

    /**
     * 采样计数按等价比较：取值可漂，但标签与其余计数仍须逐字一致。
     *
     * <p>场景来自 2026-11-02 的发布流水线：同一份代码在 CI 上 Eligible/Sampled=8、
     * 本地=6。若继续逐字比对，AC-018 会随机器假红。</p>
     */
    @Test
    @DisplayName("四个采样计数按等价比较，其余计数仍逐字比较")
    void timingDependentCountersCompareByEquivalence() {
        assertThat(MySqlReportBaseline.differences(funnelReport(6, 6, 5), funnelReport(8, 8, 7)))
                .as("同标签、仅取值不同：视为等价")
                .isEmpty();
        assertThat(MySqlReportBaseline.differences(
                funnelReport(6, 6, 5), funnelReport(6, 6, 5).replace(
                        "      Succeeded            1", "      Succeeded            2")))
                .as("非豁免计数仍必须逐字一致")
                .isNotEmpty();
    }

    /** 漏斗关系被破坏时必须报出具体项，不能因为计数可漂就整体放过。 */
    @Test
    @DisplayName("采样漏斗不变量：顺序破坏时报出 Sampled 相关项")
    void funnelInvariantRejectsBrokenOrder() {
        assertThatThrownBy(
                () -> MySqlReportBaseline.assertPlanFunnelConsistent(funnelReport(6, 8, 5)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Submitted ≥ Eligible ≥ Sampled ≥ Succeeded");
        assertThatCode(() -> MySqlReportBaseline.assertPlanFunnelConsistent(funnelReport(8, 8, 7)))
                .doesNotThrowAnyException();
    }

    /** 等价比较只覆盖四个调度相关计数，其余计数改一个数字就必须失败。 */
    @Test
    @DisplayName("Submitted/Failed 等非豁免计数仍逐字比较")
    void nonTimingCountersStayVerbatim() {
        String base = funnelReport(6, 6, 5);
        assertThat(MySqlReportBaseline.differences(
                base, base.replace("Submitted            717", "Submitted            718")))
                .as("Submitted 不随调度漂移，改值必须判差异")
                .isNotEmpty();
        assertThat(MySqlReportBaseline.differences(
                base, base.replace("Failed               0", "Failed               1")))
                .as("Failed 不随调度漂移，改值必须判差异")
                .isNotEmpty();
    }

    /**
     * 多块报告不得静默只校验最后一块。
     *
     * <p>解析器按标签写入 Map，遇到第二块会覆盖第一块。若不显式拒绝，
     * 多 DataSource 报告里第一块的漏斗断裂就永远看不见。</p>
     */
    @Test
    @DisplayName("出现重复计数块时判失败，不静默覆盖")
    void duplicateCounterBlocksAreRejected() {
        String twoBlocks = funnelReport(6, 6, 5) + funnelReport(6, 6, 5);
        assertThatThrownBy(() -> MySqlReportBaseline.assertPlanFunnelConsistent(twoBlocks))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("多个采样漏斗计数块");
    }

    /** 缓存拆分与汇总行是漏斗的两处独立证据，任一处不一致都必须失败。 */
    @Test
    @DisplayName("缓存拆分破坏、汇总行与计数块不一致时判失败")
    void funnelInvariantRejectsBrokenSplitsAndInlineMismatch() {
        String base = funnelReport(6, 6, 5);
        assertThatThrownBy(() -> MySqlReportBaseline.assertPlanFunnelConsistent(
                base.replace("CacheMisses          1", "CacheMisses          2")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("缓存拆分");

        assertThatThrownBy(() -> MySqlReportBaseline.assertPlanFunnelConsistent(
                base.replace("Eligible=6, Sampled=6", "Eligible=6, Sampled=5")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("汇总行");
    }

    /**
     * RateLimited 允许在「运行对运行」比对中漂移（逐字比对不认它），
     * 但**逻辑上的硬约束仍然在**：漏斗自洽断言要求它为 0，非 0 必须失败。
     *
     * <p>这条测试守着两者的分工，防止有人读到这里只看到「RateLimited 被豁免」
     * 就以为它彻底失去约束——那会让"限流异常升高"从回归守卫里消失。
     * 重新生成基线时也要经过 {@code assertPlanFunnelConsistent}，
     * 所以一次异常高的限流不可能被"更新基线"悄悄吞掉。</p>
     */
    @Test
    @DisplayName("RateLimited 非 0 时漏斗断言必须失败，即使它在等价比对里被放过")
    void rateLimitedStaysBoundedByFunnelInvariant() {
        String inflated = funnelReport(6, 6, 5).replace(
                "      RateLimited          0", "      RateLimited          9");
        assertThatThrownBy(() -> MySqlReportBaseline.assertPlanFunnelConsistent(inflated))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("RateLimited 必须为 0");

        // 同一守卫必须对**任何**零值项生效，而不是只对 RateLimited 特判——
        // 否则「RateLimited 有约束」只是巧合，换一个字段就失去保护。
        String dropped = funnelReport(6, 6, 5).replace(
                "      Dropped              0", "      Dropped              3");
        assertThatThrownBy(() -> MySqlReportBaseline.assertPlanFunnelConsistent(dropped))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Dropped 必须为 0");
    }

    /** 构造只含采样漏斗的合成报告（计数单位与真实报告一致）。 */
    private static String funnelReport(long eligible, long sampled, long cacheHits) {
        return "    type=PlanMetrics,ds=\"verify-app\"\n"
                + "      Submitted            717\n"
                + "      Eligible             " + eligible + "\n"
                + "      Sampled              " + sampled + "\n"
                + "      Succeeded            1\n"
                + "      CacheHits            " + cacheHits + "\n"
                + "      CacheMisses          " + (sampled - cacheHits) + "\n"
                + "      Failed               0\n"
                + "      Dropped              0\n"
                + "      RateLimited          0\n"
                + "      UnsupportedDialect   0\n"
                + "      SqlUnavailable       0\n"
                + "  [通过]     执行计划采集链路                         Submitted=717, Eligible="
                + eligible + ", Sampled=" + sampled + ", Succeeded=1\n";
    }

    /** 记录 {@code close()} 是否被调用、并可等待它发生的流。 */
    private static final class CloseTrackingStream extends InputStream {

        /** close() 被调用时计数归零的闸门。 */
        private final CountDownLatch closed = new CountDownLatch(1);

        /** close() 是否已被调用的标志。 */
        private final AtomicBoolean closeCalled = new AtomicBoolean();

        @Override
        public int read() {
            return -1;
        }

        @Override
        public void close() {
            closeCalled.set(true);
            closed.countDown();
        }

        /**
         * 等待 close() 被调用。
         *
         * @param millis 时限（毫秒）
         * @return 是否在时限内等到
         * @throws InterruptedException 被中断
         */
        boolean awaitClosed(long millis) throws InterruptedException {
            return closed.await(millis, TimeUnit.MILLISECONDS);
        }

        /** @return close() 是否已被调用 */
        boolean isCloseCalled() {
            return closeCalled.get();
        }
    }
}
