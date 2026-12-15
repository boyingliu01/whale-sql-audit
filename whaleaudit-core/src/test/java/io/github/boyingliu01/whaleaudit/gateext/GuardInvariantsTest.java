package io.github.boyingliu01.whaleaudit.gateext;

import io.github.boyingliu01.whaleaudit.rules.WhaleRules;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * M0-a 不变量守卫（REQ-M0A-01 / 04 / 05）。
 *
 * <p><b>为什么单独一个类</b>：Q01 要求「受保护测试目录零变化」本身必须是可执行断言，
 * 而不是 PR 描述里的承诺。断言 fail-closed：git 不在 PATH、输出格式无法解析，一律红，不 SKIP。</p>
 *
 * <p><b>Q02 / Q12 已退役（2026-11-23，D-07 修复提交时）</b>：原判据把「本 sprint 零主源码改动」
 * 钉在写死的 sprint 起点 {@code f5fdf19} 上，只能证明「相对某个 sprint 起点没动过」，对后续任何
 * 正常修改主源码的功能提交都没有判别力 —— 它只会在 sprint 工作区内红、合并后与 CI 恒绿。
 * 实测缺陷：判据依赖的 {@code .sprint-state/} 与 {@code specification.yaml} 都是 gitignored 的过程档案，
 * 在干净的 CI 检出里根本不存在，因此这些断言在 main 上从未真正执行过。退役登记与理由见
 * {@code docs/nfr/缺陷台账.md} §5。无论 Q02 还是 Q12，{@code GATE_DIR} 的零改动仍由 Q01 把关。</p>
 *
 * <p><b>本类同时是常量唯一权威源</b>（Q10 / D2）：{@code GATE_DIR}、
 * {@code GATE_FILES}、{@code RULES_STARTERS}、{@code MATRIX_IDS}、{@code FAIL_CLOSED_IDS}、
 * {@code MIN_NEW_TESTS} 只在这里定义一次；DocNumeric 断言只做
 * 「文档文本 == 上述常量」的比对，不引入第二份常量。</p>
 *
 * <p><b>不覆盖</b>：反射字符串形式的内部依赖（{@code Class.forName("io.github…")}）与
 * {@code import p.Outer.*} 成员通配不在本 sprint 的识别面内（A44 ①②，留 M0-b）。</p>
 */
class GuardInvariantsTest {

    static final String GATE_DIR = "whaleaudit-core/src/test/java/io/github/boyingliu01/whaleaudit/gate/";

    static final List<String> GATE_FILES = nonNull(asList(
            "ArchitectureConstraintTest.java",
            "ArchitectureDeclarationParser.java",
            "ArchitectureDeclarationParserTest.java",
            "DocNumericConsistencyTest.java",
            "DruidFilterRegistrationTest.java",
            "ExemptionDocConsistencyTest.java",
            "ExemptionReviewTest.java",
            "ExemptionsParser.java",
            "ExemptionsParserTest.java",
            // issue #79 子问题 1：第三方 import 禁止门禁（#80 第 1 块）。
            // 登记在此是因为 GATE_FILES 是 gate 目录的**唯一权威清单**——
            // 新增门禁文件必须显式登记，否则「gate 目录零改动」这条不变量会把它当成篡改。
            "ForbiddenImportGateTest.java",
            "ForbiddenImportRules.java",
            "ForbiddenImportScanner.java",
            "JavaLexical.java",
            "JvmConfigGuardTest.java",
            "MetricsDocConsistencyTest.java",
            "PgRealProfileConsistencyTest.java",
            "PostgresChecklistConsistencyTest.java",
            "ResidualNamespaceTest.java",
            "RuleInventoryConsistencyTest.java",
            "RuleInventoryParser.java",
            "RuleSupportDispatchStructureTest.java"));

    static final List<String> RULES_STARTERS = nonNull(asList(
            "Whale001NoWhereUpdateDelete",
            "Whale002BareSelectStar",
            "Whale003MissingJoinCondition",
            "Whale004LikeLeadingWildcard",
            "Whale005DeepPagination",
            "Whale006FunctionWrappedColumn",
            "Whale007InAnyAllSubQuery",
            "Whale008OrCondition"));

    static final List<String> MATRIX_IDS = buildMatrixIds();

    static final List<String> FAIL_CLOSED_IDS = nonNull(asList(
            "FC-01", "FC-02", "FC-03", "FC-04", "FC-05", "FC-06", "FC-07", "FC-08",
            "FC-09", "FC-10", "FC-11", "FC-12", "FC-13", "FC-14", "FC-15"));

    static final int MIN_NEW_TESTS = 18;

    /**
     * Q10 判定面闭包：门禁判定必须能在<b>无 filter 装配</b>下复算——它读的每个既有层都不得依赖 filter
     * （否则门禁结论会跟着装配层级联）。层名是设计侧常量；边一律从既有 {@code architecture.yaml} 读出，
     * 不另立支持层表。
     */
    static final List<String> CLOSURE_LAYERS = nonNull(asList(
            "api", "config", "sql", "rules", "probe", "metrics"));

    /** 契约 Q01–Q10（Q11 自检对象）；Q11/Q12 是过程条款，不含判据/负例。 */
    static final List<String> QUERY_IDS = nonNull(asList(
            "Q01", "Q02", "Q03", "Q04", "Q05", "Q06", "Q07", "Q08", "Q09", "Q10"));

    /** Q11 说的「其余一切落 DESIGN §7」：下沉锚点必须真实存在（§7 + §8.1–§8.10）。 */
    static final List<String> DESIGN_SECTIONS = nonNull(asList(
            "7.", "8.1", "8.2", "8.3", "8.4", "8.5", "8.6", "8.7", "8.8", "8.9", "8.10"));

    private static final String DESIGN_DOC = "docs/plans/2026-11-17-m0a-architecture-guards-design.md";
    private static final String CONTRACT_FILE = ".sprint-state/phase-outputs/contract_m0a.md";

    /**
     * 过程档案（R1 契约 + 规格 + 切片清单）不入库：R1 归档时在工作区根留该 sprint 的副本（已 exclude）。
     * 原位置与副本都不在即整体跳过，判据与理由见 DESIGN §8.8「R1 评审期文档的落点」。
     */
    private static final String CONTRACT_ARCHIVE = "contract-m0a.md";
    private static final String CONTRACT_FILE_RESOLVED = firstPresent(CONTRACT_FILE, CONTRACT_ARCHIVE);
    private static final Logger LOG = Logger.getLogger(GuardInvariantsTest.class.getName());
    private static final String ARCHITECTURE_FILE = "architecture.yaml";

    /** Q08 的「判据」被抽掉后的合成负例（自检测试的输入）。 */
    private static final String Q08_WITHOUT_CRITERION = "## Q08 位置证据\n- **负例**：跨行区间 ⇒ 红。\n";

    /** 合法的单层 {@code architecture.yaml}（自检负例的对照面）。 */
    private static final String MINIMAL_ARCHITECTURE =
            "layers:\n  - name: api\n    allowed_imports: []\n  - name: sql\n    allowed_imports: [api]\n";

    // ---------- Q01：受保护测试目录零变化 ----------

    /**
     * @test REQ-M0A-01
     * @covers AC-M0A-01-1
     * @intent ls-tree 名字集合与 21 项常量全等；HEAD 与索引相对 HEAD 在该目录均无任何记录（A/M/D/R/C/T 任一即红）
     *
     * <p>判的是「相对于 HEAD 的 gate 目录零改动」，不再绑定某个写死的 sprint 起点：
     * 后者把一次提交的历史事实当成永久判据，对之后的每个正常提交都没有判别力。
     * 这里看的是当前这次改动有没有碰 gate 目录，对任何一次提交都成立；已提交进 HEAD 的
     * gate 内容由文件集全等 + 覆盖该目录的 CI 套件把关。</p>
     */
    @Test
    @DisplayName("REQ-M0A-01 Q01：gate 目录本次改动零变化")
    void gateDirectoryIsUnchanged() {
        Set<String> names = lsTreeFiles("HEAD", GATE_DIR);
        assertEquals(new LinkedHashSet<>(GATE_FILES), names,
                "gate 目录的文件集与 21 项常量不等。常量有/基线无=" + minus(GATE_FILES, names)
                        + "；基线有/常量无=" + minus(names, GATE_FILES));
        List<String> records = new ArrayList<>();
        records.addAll(diffNameStatus("HEAD", GATE_DIR));
        GitResult st = requireOk(runGit(asList("diff", "--cached", "--name-status", "--no-renames", "--", GATE_DIR)),
                "diff --cached --name-status");
        for (String line : st.stdout.split("\\R")) {
            String t = line.trim();
            if (!t.isEmpty()) {
                records.add("staged\t" + t);
            }
        }
        if (!records.isEmpty()) {
            fail("gate 目录相对 HEAD（工作树或索引）出现变更记录：\n  "
                    + String.join("\n  ", records));
        }
    }

    /**
     * @test REQ-M0A-01
     * @covers AC-M0A-01-1
     * @intent 退出码先于输出：不存在的基线对象必须让 requireOk 红，并点名命令与 git 版本证据
     */
    @Test
    @DisplayName("REQ-M0A-01 合成负例：不存在的基线对象必须红")
    void missingBaseCommitFailsClosed() {
        GitResult r = runGit(asList("cat-file", "-e", "0000000000000000000000000000000000000000^{commit}"));
        assertTrue(r.exit != 0, "对不存在的对象 cat-file -e 必须返回非 0，实际 exit=" + r.exit);
        try {
            requireOk(r, "cat-file -e");
            fail("退出码非 0 时必须红，不得拿空输出当通过");
        } catch (AssertionError e) {
            assertTrue(String.valueOf(e.getMessage()).contains("cat-file -e"),
                    "失败信息须点名命令: " + e.getMessage());
        }
    }

    // ---------- Q10：常量单一权威源 ----------

    /**
     * @test REQ-M0A-05
     * @covers AC-M0A-05-1
     * @intent 常量表内部自洽：17 文件 / 17 启动清单 / 50 矩阵 ID（1–40 ∪ SPI-①…⑩）/ 15 条 fail-closed
     */
    @Test
    @DisplayName("REQ-M0A-05 常量表自洽")
    void constantsAreSelfConsistent() {
        assertEquals(21, GATE_FILES.size(), "GATE_FILES 必须恰 21 项");
        assertEquals(21, new LinkedHashSet<>(GATE_FILES).size(), "GATE_FILES 不得有重复");
        assertTrue(RULES_STARTERS.size() > 1, "RULES_STARTERS 必须有实际条目");
        assertEquals(RULES_STARTERS.size(), new LinkedHashSet<>(RULES_STARTERS).size(),
                "RULES_STARTERS 不得有重复");
        assertEquals(50, MATRIX_IDS.size(), "矩阵 ID 空间必须恰 50 条（1–40 ∪ SPI-①…⑩）");
        assertEquals(50, new LinkedHashSet<>(MATRIX_IDS).size(), "矩阵 ID 不得重复");
        assertEquals("40", MATRIX_IDS.get(39), "主矩阵第 40 条必须是 40");
        assertEquals("SPI-①", MATRIX_IDS.get(40), "SPI 段首条必须是 SPI-①");
        assertEquals(15, FAIL_CLOSED_IDS.size(), "fail-closed ID 必须恰 15 条");
        assertEquals(15, new LinkedHashSet<>(FAIL_CLOSED_IDS).size(), "fail-closed ID 不得有重复");
    }

    /**
     * @test REQ-M0A-05
     * @covers AC-M0A-05-1
     * @intent 启动清单是手工枚举的权威源：反射枚举只作校验器，与 WhaleRules.defaults() 缺项/多项即红
     */
    @Test
    @DisplayName("REQ-M0A-05 启动清单与注册表反射枚举全等")
    void ruleStartersMatchRegistry() {
        Set<String> actual = new LinkedHashSet<>();
        for (Object r : WhaleRules.defaults()) {
            actual.add(r.getClass().getSimpleName());
        }
        if (actual.isEmpty()) {
            fail("WhaleRules.defaults() 返回空集合（fail-closed）：启动清单无从校验");
        }
        List<String> missing = new ArrayList<>(RULES_STARTERS);
        missing.removeAll(actual);
        if (!missing.isEmpty()) {
            fail("启动清单有 " + RULES_STARTERS.size() + " 条，注册表只注册了 " + actual.size() + " 条；"
                    + "清单中尚未落地的条目 " + missing + " 没有对应实现类（REQ-M0A-04 新门禁不许以空声明收场）。"
                    + "处置：随对应实现落地同步清单与文档，或把清单收敛到已注册条目——不得放宽本断言");
        }
        assertEquals(new LinkedHashSet<>(RULES_STARTERS), actual,
                "启动清单与注册表不一致：清单有/注册表无=" + minus(RULES_STARTERS, actual)
                        + "；注册表有/清单无=" + minus(actual, RULES_STARTERS));
    }

    /**
     * @test REQ-M0A-05
     * @covers AC-M0A-05-1
     * @intent 文档数值只与本源常量比对；文档缺失锚点或仍含旧数值即红并点名，禁止改常量去迁就文档
     */
    @Test
    @DisplayName("REQ-M0A-05 DocNumeric：设计文档数值与本类常量一致")
    void designDocNumbersMatchConstants() {
        String doc = readUtf8(Paths.get(DESIGN_DOC));
        assertDocNumber(doc, "`GATE_FILES`\\s*\\|[^|]*?(\\d+)\\s*项", GATE_FILES.size());
        assertDocNumber(doc, "`FAIL_CLOSED_IDS`\\s*\\|[^|]*?(\\d+)\\s*条", FAIL_CLOSED_IDS.size());
        assertDocNumber(doc, "下限锁死[^\\d\\n]*(\\d+)", MIN_NEW_TESTS);
        assertDocNumber(doc, "`RULES_STARTERS`\\s*\\|[^|]*?(\\d+)\\s*条", RULES_STARTERS.size());
        assertDocNumber(doc, "`MATRIX_IDS`\\s*\\|[^|]*?(\\d+)\\s*\\|", MATRIX_IDS.size());
    }

    // ---------- Q10：闭包（DOMAIN.md §3 层边）与新增面 ----------

    /**
     * @test REQ-M0A-05
     * @covers AC-M0A-05-2
     * @intent 闭包 = 常量出发的可达集：layer→imports→层名收敛，规则启动清单里的未知层名 / 规则实现不在 INFO 边内即红
     */
    @Test
    @DisplayName("REQ-M0A-05 Q10 闭包：layer/imports/rule 全部沿边可达")
    void constantClosureReachesLayersAndRuleImplementations() {
        Map<String, List<String>> graph = architectureEdges();
        assertTrue(graph.keySet().containsAll(CLOSURE_LAYERS),
                "判定面缺层：期望 " + minus(CLOSURE_LAYERS, graph.keySet()) + "，实际层集 " + graph.keySet());
        for (String l : CLOSURE_LAYERS) {
            assertTrue(!graph.get(l).contains("filter"),
                    l + " 依赖 filter（判定面必须在无装配下可复算）: " + graph.get(l));
        }

        List<String> notInClosure = new ArrayList<>();
        StringBuilder actualLayers = new StringBuilder();
        for (String starter : RULES_STARTERS) {
            Class<?> impl = ruleClass(starter);
            String layer = packageLayer(impl);
            actualLayers.append(layer).append(' ');
            if (!"api".equals(layer) && !"rules".equals(layer)) {
                notInClosure.add(impl.getName() + "（" + layer + "）");
            }
        }
        if (!notInClosure.isEmpty()) {
            fail("启动清单里的规则实现不在闭包内（" + RULES_STARTERS.size() + " 条里缺 " + notInClosure.size() + " 条）：\n  "
                    + String.join("\n  ", notInClosure)
                    + "\n判定面沿「常量 → 层 → 包名」遍历：规则实现必须归 rules 层（只依赖 api，纯 AST），"
                    + "或复用既有 api 层 utility；实测归层 " + actualLayers
                    + "\n  （rules 依赖 ri 属 M0-b；此处不预留，只按既有声明判定归属）");
        }
    }

    // ---------- Q11：R1 自检 ----------

    /**
     * @test REQ-M0A-05
     * @covers AC-M0A-05-4
     * @intent Q01–Q10 每条恰有判据与负例；机制细节的下沉锚点（DESIGN §7、§8.1–§8.10）齐全
     */
    @Test
    @DisplayName("REQ-M0A-05 Q11：每条不变量都有判据与负例，机制细节下沉到 DESIGN")
    void everyInvariantHasCriterionAndNegativeExample() {
        if (CONTRACT_FILE_RESOLVED == null) {
            LOG.info("R1 契约档案缺失，跳过 Q11 自检（仅 sprint 工作区判红）");
            return;
        }
        String contract = readUtf8(Paths.get(CONTRACT_FILE_RESOLVED));
        String design = readUtf8(Paths.get(DESIGN_DOC));
        List<String> problems = new ArrayList<>();
        for (String q : QUERY_IDS) {
            String sect = section(contract, q);
            if (sect == null) {
                problems.add(q + " 缺整节");
                continue;
            }
            if (sect.indexOf("**判据") < 0) {
                problems.add(q + " 缺「判据」");
            }
            if (sect.indexOf("**负例") < 0) {
                problems.add(q + " 缺「负例」");
            }
        }
        for (String anchor : DESIGN_SECTIONS) {
            if (section(design, anchor) == null) {
                problems.add("DESIGN 缺 " + anchor + "（Q11 的下沉落点）");
            }
        }
        if (!problems.isEmpty()) {
            fail("R1 自检失败（Q11 fail-closed，缺一项即红）：" + problems + "\n" + CONTRACT_FILE_RESOLVED + " / " + DESIGN_DOC);
        }
    }

    /**
     * @test REQ-M0A-05
     * @covers AC-M0A-05-4
     * @intent 定位函数本身 fail-closed：缺节 / 节内缺字段 / 条目不带判据时红，不得读作「有判据」
     */
    @Test
    @DisplayName("REQ-M0A-05 Q11 负例：自检定位器缺节或段内无判据即红")
    void invariantSelfCheckFailsClosed() {
        if (CONTRACT_FILE_RESOLVED == null) {
            LOG.info("R1 契约档案缺失，跳过 Q11 负例（仅 sprint 工作区判红）");
            return;
        }
        final String contract = readUtf8(Paths.get(CONTRACT_FILE_RESOLVED));
        expectRed("缺整节", () -> section(contract, "Q99"));
        String q08 = section(contract, "Q08");
        assertTrue(q08 != null && q08.contains("**负例**"), "Q08 段必须先取到且有负例，否则本负例没有意义");
        requireCriteria(q08, "Q08");
        expectRed("缺「判据」", () -> requireCriteria(Q08_WITHOUT_CRITERION, "Q08"));
        Map<String, List<String>> ok = architectureEdges(MINIMAL_ARCHITECTURE, "合成");
        assertEquals(Arrays.asList("api"), ok.get("sql"), "块列表 allowed_imports 也必须能解析: " + ok);
        expectRed("重复层名",
                () -> architectureEdges(MINIMAL_ARCHITECTURE + "  - name: sql\n    allowed_imports: [api]\n", "合成"));
        expectRed("指向未知层", () -> architectureEdges("layers:\n  - name: sql\n    allowed_imports: [ghost]\n", "合成"));
        expectRed("未解析出任何层", () -> architectureEdges("layers: []\n", "合成"));
    }

    // ---------- 辅助 ----------

    @SafeVarargs
    static <T> List<T> asList(T... items) {
        return Collections.unmodifiableList(Arrays.asList(items));
    }

    private static <T> List<T> nonNull(List<T> items) {
        return Collections.unmodifiableList(new ArrayList<>(items));
    }

    static List<String> buildMatrixIds() {
        List<String> ids = new ArrayList<>();
        for (int i = 1; i <= 40; i++) {
            ids.add(String.valueOf(i));
        }
        String circled = "①②③④⑤⑥⑦⑧⑨⑩";
        for (int i = 0; i < circled.length(); i++) {
            ids.add("SPI-" + circled.charAt(i));
        }
        return nonNull(ids);
    }

    /**
     * 仓库根：自工作目录向上找同时含 whaleaudit-core 与 whaleaudit-demo 的祖先。
     *
     * <p>git 必须以仓库根为工作目录运行：surefire 的工作目录是模块目录，而 git 把 pathspec
     * 按 cwd 进一步加前缀解析——工作目录在子目录时，仓库相对 pathspec 会静默匹配 0 条（实测），
     * 等于把「零改动」判成永真。</p>
     */
    static Path repoRoot() {
        Path start = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        Path dir = start;
        while (dir != null) {
            if (Files.isDirectory(dir.resolve("whaleaudit-core")) && Files.isDirectory(dir.resolve("whaleaudit-demo"))) {
                return dir;
            }
            dir = dir.getParent();
        }
        throw new AssertionError("repo-root 解析失败（fail-closed）：自 " + start
                + " 向上未找到同时含 whaleaudit-core 与 whaleaudit-demo 的祖先目录");
    }

    static GitResult runGit(List<String> args) {
        List<String> cmd = new ArrayList<>();
        cmd.add("git");
        cmd.add("-c");
        cmd.add("core.autocrlf=false");
        cmd.addAll(args);
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(repoRoot().toFile());
        try {
            Process p = pb.start();
            byte[] out = drain(p.getInputStream());
            byte[] err = drain(p.getErrorStream());
            int exit = p.waitFor();
            return new GitResult(exit, new String(out, StandardCharsets.UTF_8),
                    new String(err, StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new AssertionError("无法执行 git（fail-closed，不跳过）: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("git 执行被中断（fail-closed）", e);
        }
    }

    private static byte[] drain(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        int n;
        while ((n = in.read(chunk)) >= 0) {
            buf.write(chunk, 0, n);
        }
        return buf.toByteArray();
    }

    static GitResult requireOk(GitResult r, String what) {
        if (r.exit != 0) {
            fail(what + " 失败（exit=" + r.exit + "），stderr：\n" + r.stderr + "\n" + gitVersionEvidence());
        }
        return r;
    }

    static String gitVersionEvidence() {
        GitResult v = runGit(asList("--version"));
        return v.exit == 0 ? "git --version: " + v.stdout.trim() : "git --version 不可用: " + v.stderr.trim();
    }

    static Set<String> lsTreeFiles(String sha, String dir) {
        GitResult r = requireOk(runGit(asList("ls-tree", "-r", "--name-only", sha, "--", dir)), "ls-tree");
        Set<String> names = new LinkedHashSet<>();
        for (String line : r.stdout.split("\\R")) {
            String t = line.trim();
            if (t.isEmpty()) {
                continue;
            }
            if (!t.startsWith(dir)) {
                fail("ls-tree 返回了 dir 之外的路径（fail-closed）: '" + t + "'");
            }
            names.add(t.substring(dir.length()));
        }
        if (names.isEmpty()) {
            fail("ls-tree 对 " + sha + " -- " + dir + " 返回空集：基线目录不可能为空，视为 pathspec/cwd 解析错误（fail-closed）\n"
                    + gitVersionEvidence());
        }
        return names;
    }

    static List<String> diffNameStatus(String sha, String path) {
        List<String> args = new ArrayList<String>();
        args.add("diff");
        // 关掉重命名检测：否则「删旧 + 增新」会被折叠成一条 R 记录，删除面静默消失。
        args.add("--no-renames");
        args.add(sha);
        args.add("--name-status");
        if (path != null) {
            args.add("--");
            args.add(path);
        }
        GitResult r = requireOk(runGit(args), "diff --name-status");
        List<String> out = new ArrayList<>();
        for (String line : r.stdout.split("\\R")) {
            String t = line.trim();
            if (t.isEmpty()) {
                continue;
            }
            if (!t.matches("^[AMDRCT][0-9]*\\t.+$")) {
                fail("git diff --name-status 输出无法解析（fail-closed）: '" + line + "'");
            }
            out.add(t);
        }
        return out;
    }

    /** 旧路模式的源文本（复刻常量），供新信源侧的对拍用例复用。 */
    static Pattern oldPattern() {
        return OldPath.compile(OldPath.PATTERN_TEXT);
    }

    static <T> Set<T> minus(List<T> a, Set<T> b) {
        Set<T> out = new LinkedHashSet<>(a);
        out.removeAll(b);
        return out;
    }

    static <T> Set<T> minus(Set<T> a, List<T> b) {
        Set<T> out = new LinkedHashSet<>(a);
        out.removeAll(b);
        return out;
    }

    /** 过程档案定位：工作区原位置优先，其次归档副本；都不在返回 {@code null}（判据整体跳过）。 */
    static String firstPresent(String primary, String archive) {
        Path root = repoRoot();
        for (String candidate : new String[]{primary, archive}) {
            if (Files.isRegularFile(root.resolve(candidate).normalize())) {
                return candidate;
            }
        }
        return null;
    }

    static String readUtf8(Path p) {
        if (!p.isAbsolute()) {
            p = repoRoot().resolve(p).normalize();
        }
        if (!Files.isRegularFile(p)) {
            throw new AssertionError("文件不存在（fail-closed）: " + p.toAbsolutePath().normalize());
        }
        try {
            return new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new AssertionError("读取失败（fail-closed）: " + p + " — " + e.getMessage(), e);
        }
    }

    private static void assertDocNumber(String doc, String regex, int expected) {
        Matcher m = Pattern.compile(regex).matcher(doc);
        List<String> found = new ArrayList<>();
        while (m.find()) {
            found.add(m.group(1));
        }
        if (found.isEmpty()) {
            fail("设计文档缺少锚定数值 '" + regex + "'（期望 " + expected + "）：" + DESIGN_DOC
                    + "。请更新文档，而不是改常量。");
        }
        for (String f : found) {
            assertTrue(String.valueOf(expected).equals(f),
                    "设计文档数值与常量不一致（正则 '" + regex + "'）：文档 " + f + " vs 常量 " + expected
                            + "。请更新文档，而不是改常量。");
        }
    }

    /**
     * 最浅缩进层级的 {@code - id:} 条目（即 M0-a 的 REQ 列表本身）；更深缩进的 AC 子条目不算行数。
     * 不限死缩进宽度：规格文件将来换缩进风格时不得读成 0 行。
     */
    static List<String> specBlock(String spec, String regex) {
        Matcher m = Pattern.compile(regex, Pattern.MULTILINE).matcher(spec);
        List<String[]> rows = new ArrayList<>();
        int indent = Integer.MAX_VALUE;
        while (m.find()) {
            rows.add(new String[]{m.group(1), m.group(2)});
            indent = Math.min(indent, m.group(1).length());
        }
        List<String> ids = new ArrayList<>();
        for (String[] row : rows) {
            if (row[0].length() == indent) {
                ids.add(row[1]);
            }
        }
        return ids;
    }

    /**
     * {@code architecture.yaml} 的 layer→imports 边（行内 {@code [a, b]} 或块列表两种形态）；
     * 层名重复、层缺 {@code allowed_imports}、边指向未知层 ⇒ 红（闭包遍历不可信）。
     */
    static Map<String, List<String>> architectureEdges() {
        return architectureEdges(readUtf8(Paths.get(ARCHITECTURE_FILE)), ARCHITECTURE_FILE);
    }

    static Map<String, List<String>> architectureEdges(String yaml, String what) {
        Map<String, List<String>> edges = new LinkedHashMap<>();
        String current = null;
        boolean inImports = false;
        for (String raw : yaml.split("\\R")) {
            String line = stripComment(raw);
            if (line.isEmpty()) {
                continue;
            }
            String afterName = afterNameKey(line);
            if (afterName != null) {
                current = enterLayer(edges, afterName, what);
                inImports = false;
            } else if (current != null && line.startsWith("allowed_imports:")) {
                inImports = openImports(edges, current, line);
            } else if (current != null && inImports && line.startsWith("-")) {
                collectImports(line.substring(1), layer(edges, current, what));
            } else if (!line.startsWith("-")) {
                inImports = false;
            }
        }
        validateEdges(edges, what);
        return edges;
    }

    private static String stripComment(String raw) {
        int hash = raw.indexOf('#');
        return (hash >= 0 ? raw.substring(0, hash) : raw).trim();
    }

    private static List<String> layer(Map<String, List<String>> edges, String name, String what) {
        List<String> imports = edges.get(name);
        if (imports == null) {
            throw new AssertionError(what + " 层 " + name + " 不在已解析的层集合内（fail-closed）");
        }
        return imports;
    }

    /** 登记一个新层并返回层名；空层名与重复层名一律红。 */
    private static String enterLayer(Map<String, List<String>> edges, String afterName, String what) {
        String current = stripQuotes(afterName);
        if (current.isEmpty()) {
            throw new AssertionError(what + " 出现空层名（fail-closed）: '" + current + "'");
        }
        if (edges.containsKey(current)) {
            throw new AssertionError(what + " 出现重复层名（fail-closed）: '" + current + "'");
        }
        edges.put(current, new ArrayList<String>());
        return current;
    }

    /** {@code allowed_imports:} 行：行内 {@code [a, b]} 立即收口；否则返回「后续块列表仍在继续」。 */
    private static boolean openImports(Map<String, List<String>> edges, String current, String line) {
        String inline = line.substring("allowed_imports:".length()).trim();
        if (!inline.startsWith("[")) {
            return true;
        }
        int close = inline.indexOf(']');
        collectImports(close < 0 ? inline.substring(1) : inline.substring(1, close), edges.get(current));
        return false;
    }

    private static void validateEdges(Map<String, List<String>> edges, String what) {
        if (edges.isEmpty()) {
            throw new AssertionError(what + " 未解析出任何层（fail-closed）");
        }
        for (Map.Entry<String, List<String>> e : edges.entrySet()) {
            if (!"api".equals(e.getKey()) && e.getValue().isEmpty()) {
                throw new AssertionError(what + " 层 " + e.getKey() + " 未声明任何 allowed_imports（fail-closed）: 闭包遍历不可信");
            }
            for (String target : e.getValue()) {
                if (!edges.containsKey(target)) {
                    throw new AssertionError(what + " 层 " + e.getKey() + " 的边指向未知层 " + target + "（fail-closed）");
                }
            }
        }
    }

    /** {@code - name: X}（后面可跟注释）⇒ 返回 X 之后的原文；不是层名行 ⇒ {@code null}。 */
    private static String afterNameKey(String line) {
        String body = line.startsWith("-") ? line.substring(1).trim() : line;
        if (!body.startsWith("name:")) {
            return null;
        }
        return body.substring("name:".length()).trim();
    }

    private static void collectImports(String text, List<String> into) {
        String body = stripQuotes(text.trim());
        if (body.isEmpty()) {
            return;
        }
        for (String part : body.split(",")) {
            String target = stripQuotes(part.trim());
            if (!target.isEmpty()) {
                into.add(target);
            }
        }
    }

    private static String stripQuotes(String s) {
        String t = s.trim();
        if (t.length() >= 2 && ((t.charAt(0) == '"' && t.charAt(t.length() - 1) == '"')
                || (t.charAt(0) == '\'' && t.charAt(t.length() - 1) == '\''))) {
            return t.substring(1, t.length() - 1).trim();
        }
        return t;
    }

    static Class<?> ruleClass(String simpleName) {
        for (Object r : WhaleRules.defaults()) {
            if (r.getClass().getSimpleName().equals(simpleName)) {
                return r.getClass();
            }
        }
        throw new AssertionError("启动清单条目在注册表里找不到实现类（fail-closed）: " + simpleName);
    }

    /** 包名 → 层：{@code …whaleaudit.<层>…} 的首段；包不以 {@code whaleaudit.} 起 ⇒ 红。 */
    static String packageLayer(Class<?> c) {
        String pkg = c.getPackage() == null ? "" : c.getPackage().getName();
        int at = pkg.indexOf("whaleaudit.");
        if (at < 0) {
            throw new AssertionError("实现类包名不含 whaleaudit. 前缀，层归属无法判定（fail-closed）: " + c.getName());
        }
        String rest = pkg.substring(at + "whaleaudit.".length());
        return rest.isEmpty() ? "" : rest.split("\\.")[0];
    }

    /**
     * 标题节：{@code ## Qnn …} 或 {@code ### 8.n …} 起至下一个同级或更高级标题。缺节返回 {@code null}。
     *
     * <p>必须限定「标题文本以该节号开头」：契约开头的目录引用了标题全文（{@code ## Q08 位置证据…}），
     * 不锚定行首会从目录里截出空节。</p>
     */
    /** 标题 id 的层级：`Q08` 为二级整章，`8.2` 为三级小节，`7.` 为二级整章。 */
    private static int sectionLevel(String id) {
        return id.startsWith("Q") || id.endsWith(".") ? 2 : 3;
    }

    static String section(String text, String id) {
        String[] lines = text.split("\\R", -1);
        int start = -1;
        int level = sectionLevel(id);
        for (int i = 0; i < lines.length; i++) {
            if (headingLevel(lines[i], id, level)) {
                start = i;
                break;
            }
        }
        if (start < 0) {
            return null;
        }
        int end = lines.length;
        for (int i = start + 1; i < lines.length; i++) {
            int lv = headingLevelOf(lines[i]);
            if (lv > 0 && lv <= level) {
                end = i;
                break;
            }
        }
        StringBuilder out = new StringBuilder();
        for (int i = start; i < end; i++) {
            out.append(lines[i]).append('\n');
        }
        return out.toString();
    }

    private static boolean headingLevel(String line, String id, int level) {
        if (headingLevelOf(line) != level || !line.startsWith(id, level + 1)) {
            return false;
        }
        int after = level + 1 + id.length();
        if (after >= line.length()) {
            return true;
        }
        char c = line.charAt(after);
        return !Character.isDigit(c);
    }

    /** 标题层级：{@code ## } 起为 2；非标题行返回 0。 */
    private static int headingLevelOf(String line) {
        int n = 0;
        while (n < line.length() && line.charAt(n) == '#') {
            n++;
        }
        return n >= 2 && n < line.length() && line.charAt(n) == ' ' ? n : 0;
    }

    /**
     * 段内必须有「判据」字段（{@code **判据**} 或带限定的 {@code **判据（…）**}）：没有 ⇒ 红并点名 Qxx。
     * Q01/Q03 等条目把限定写在括注里，判据仍是判据——不得把「写法不同」读成「没写」。
     */
    static String requireCriteria(String sectionText, String id) {
        if (sectionText == null || sectionText.indexOf("**判据") < 0) {
            throw new AssertionError(id + " 缺「判据」（fail-closed）：没有判据的不变量不得读作成立");
        }
        return sectionText;
    }

    private static void expectRed(String fragment, RedAction action) {
        try {
            action.run();
            fail("必须判红（fail-closed），但调用返回了：期望消息含 '" + fragment + "'");
        } catch (AssertionError e) {
            String msg = String.valueOf(e.getMessage());
            assertTrue(msg.contains(fragment), "失败消息必须含 '" + fragment + "'，实际：" + msg);
        }
    }

    static int countMatches(String text, Pattern p) {
        int n = 0;
        Matcher m = p.matcher(text);
        while (m.find()) {
            n++;
        }
        return n;
    }

    static final String CORE_MAIN_PREFIX = "whaleaudit-core/src/main/java/";

    /** core 主源码下全部 {@code .java}，路径为仓库相对（与 gate 常量同一基准）。 */
    static List<Path> listCoreMainJavaFiles() {
        Path root = repoRoot().resolve(CORE_MAIN_PREFIX);
        if (!Files.isDirectory(root)) {
            throw new AssertionError("找不到主源码目录（fail-closed，不跳过）: " + root.toAbsolutePath().normalize());
        }
        try (Stream<Path> walk = Files.walk(root)) {
            List<Path> files = walk.filter(f -> f.toString().endsWith(".java")).sorted().collect(Collectors.toList());
            if (files.isEmpty()) {
                throw new AssertionError("主源码扫描 0 文件（fail-closed）: " + root.toAbsolutePath().normalize());
            }
            return files;
        } catch (IOException e) {
            throw new AssertionError("主源码目录无法遍历（fail-closed）: " + e.getMessage(), e);
        }
    }

    static String repoRelativeUnix(Path file) {
        Path abs = file.toAbsolutePath().normalize();
        Path root = repoRoot();
        if (!abs.startsWith(root)) {
            Path absRoot = root.toAbsolutePath().normalize();
            if (!abs.startsWith(absRoot)) {
                throw new AssertionError("路径不在仓库内（fail-closed）: " + abs);
            }
            return absRoot.relativize(abs).toString().replace('\\', '/');
        }
        return root.relativize(abs).toString().replace('\\', '/');
    }

    static final class GitResult {
        final int exit;
        final String stdout;
        final String stderr;

        GitResult(int exit, String stdout, String stderr) {
            this.exit = exit;
            this.stdout = stdout;
            this.stderr = stderr;
        }
    }

    @FunctionalInterface
    interface RedAction {
        Object run();
    }
}
