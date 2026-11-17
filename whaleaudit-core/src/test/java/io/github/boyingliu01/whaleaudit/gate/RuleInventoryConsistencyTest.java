package io.github.boyingliu01.whaleaudit.gate;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 规则清单跨产物一致性门禁（M0-lite D2，REQ-M0L-02–06）。
 *
 * <p><b>为什么需要这个测试</b>：8 条规则时「磁盘实现 ↔ WhaleRules.defaults() ↔
 * RuleConfigLoader.DEFAULT_RULE_LEVELS ↔ 文档规则表 ↔ README ↔ properties 示例」
 * 人盯得住；扩到 33 条时必然出现「写了没注册」（死代码）、「注册了没默认级别」、
 * 「实现了文档没有」（用户看不见）。本测试照 {@link MetricsDocConsistencyTest}
 * 的「纯文本提取 + 双向 removeAll + resolveRepoRoot」范式，把六处产物钉死同源。</p>
 *
 * <p><b>两个刻意不对称</b>：① defaults()=WH001–WH008（8 条 AST 规则），
 * DEFAULT_RULE_LEVELS=WH001–WH009（9 条）；WH009 是 explain 层计划级规则，
 * 守 DD-1（rules 层纯 AST 零 DB 依赖）刻意不进 defaults()。② rules 包内
 * RuleSupport/AstWalker/DispatchRegistry/AbstractDmlRule/RuleAuditHook/WhaleRules
 * 是基础设施类，只有 {@code Whale[0-9]{3}*} 才是规则实现。</p>
 *
 * <p>全部解析在 {@link RuleInventoryParser} 的 package-private static 提取器内，
 * 经 String/Path 注入缝喂合成文本/目录做负例，零主源码 import（保 E14），
 * 不把违规代码写进仓库或真实扫描路径。</p>
 */
class RuleInventoryConsistencyTest {

    private static final String RULES_DIR_RELATIVE =
            "whaleaudit-core/src/main/java/io/github/boyingliu01/whaleaudit/rules";
    private static final String WHALE_RULES_RELATIVE = RULES_DIR_RELATIVE + "/WhaleRules.java";
    private static final String EXPLAIN_DIR_RELATIVE =
            "whaleaudit-core/src/main/java/io/github/boyingliu01/whaleaudit/explain";
    private static final String RULE_CONFIG_LOADER_RELATIVE =
            "whaleaudit-core/src/main/java/io/github/boyingliu01/whaleaudit/config/RuleConfigLoader.java";
    private static final String MANUAL_DOC_RELATIVE = "docs/whaleaudit-使用手册.md";
    private static final String TRIAL_DOC_RELATIVE = "docs/试用指引-产品线-2026-10-25.md";
    private static final String MANUAL_ANCHOR = "### 4.5 规则清单";
    private static final String TRIAL_ANCHOR = "| 规则 | 检查什么 | 默认级别 |";
    private static final String README_RELATIVE = "README.md";
    private static final String CORE_PROPS_RELATIVE = "whaleaudit-core/src/main/resources/whale-audit.properties";
    private static final String DEMO_PROPS_RELATIVE = "whaleaudit-demo/src/main/resources/whale-audit.properties";
    private static final String MVP_ANCHOR = "MVP 规则默认级别：";

    /**
     * @test REQ-M0L-02
     * @covers AC-M0L-02-1
     * @covers AC-M0L-02-2
     * @covers AC-M0L-02-3
     * @covers AC-M0L-02-4
     * @covers AC-M0L-02-6
     * @covers AC-M0L-02-7
     * @intent 磁盘 WhaleRule 实现 ID 集合与 WhaleRules.defaults() 注册 ID 集合双向全等，堵写了没注册/注册了无实现
     */
    @Test
    @DisplayName("REQ-M0L-02 磁盘实现⇄AST 注册表双向全等")
    void m0lReq02DiskMatchesAstRegistry() throws IOException {
        Path repoRoot = RuleInventoryParser.resolveRepoRoot();
        Path rulesDir = repoRoot.resolve(RULES_DIR_RELATIVE);
        Set<String> disk = RuleInventoryParser.extractDiskRuleIds(rulesDir);
        Set<String> ast = RuleInventoryParser.extractAstRuleIds(
                RuleInventoryParser.readText(repoRoot.resolve(WHALE_RULES_RELATIVE)), rulesDir);
        alignDiskAst(disk, ast);
    }

    /**
     * @test REQ-M0L-02
     * @covers AC-M0L-02-1
     * @covers AC-M0L-02-2
     * @covers AC-M0L-02-3
     * @covers AC-M0L-02-5
     * @covers AC-M0L-02-8
     * @intent 合成负例证明门禁真能抓：未注册实现/基础设施排除/ID 字面量契约/asList 锚歧义/0 ID 各 fail-closed
     */
    @Test
    @DisplayName("REQ-M0L-02 合成负例：未注册实现与解析契约 fail-closed")
    void m0lReq02UnregisteredImplIsRejected(@TempDir Path tempDir) throws IOException {
        // ① 未注册实现：disk 含 WH099，ast 不含 → 双向对齐报「实现了未注册」
        Path rules1 = newRulesDir(tempDir, "rules1");
        writeRule(rules1, "Whale001NoWhereUpdateDelete.java",
                implSource("Whale001NoWhereUpdateDelete", "WH001", false));
        writeRule(rules1, "Whale099Fake.java", implSource("Whale099Fake", "WH099", false));
        Set<String> disk1 = RuleInventoryParser.extractDiskRuleIds(rules1);
        Set<String> ast1 = RuleInventoryParser.extractAstRuleIds(
                astSource("Whale001NoWhereUpdateDelete"), rules1);
        assertThatThrownBy(() -> alignDiskAst(disk1, ast1))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("实现了未注册")
                .hasMessageContaining("WH099");

        // ② 基础设施 + 抽象类排除：RuleSupport（非 Whale[0-9]{3} 名）/ Whale099Abstract（abstract）不计入
        Path rules2 = newRulesDir(tempDir, "rules2");
        writeRule(rules2, "Whale001NoWhereUpdateDelete.java",
                implSource("Whale001NoWhereUpdateDelete", "WH001", false));
        writeRule(rules2, "RuleSupport.java", "public final class RuleSupport {}\n");
        writeRule(rules2, "Whale099Abstract.java", implSource("Whale099Abstract", "WH099", true));
        assertThat(RuleInventoryParser.extractDiskRuleIds(rules2)).containsExactly("WH001");

        // ③ ID 字面量契约：缺失 / 重复 / 非字面量初始化器 / 注释伪声明 各 fail-closed
        assertThatThrownBy(() -> RuleInventoryParser.extractIdLiteral(
                "public class Whale099Fake implements WhaleRule {}", "Whale099Fake"))
                .isInstanceOf(AssertionError.class).hasMessageContaining("找不到 ID 字面量");
        String doubleId = implSource("Whale099Fake", "WH099", false)
                + "    public static final String ID = \"WH098\";\n";
        assertThatThrownBy(() -> RuleInventoryParser.extractIdLiteral(doubleId, "Whale099Fake"))
                .isInstanceOf(AssertionError.class).hasMessageContaining("重复声明");
        assertThatThrownBy(() -> RuleInventoryParser.extractIdLiteral(
                "public class Whale099Fake {\n    public static final String ID = PREFIX + \"099\";\n}",
                "Whale099Fake"))
                .isInstanceOf(AssertionError.class).hasMessageContaining("找不到 ID 字面量");
        assertThatThrownBy(() -> RuleInventoryParser.extractIdLiteral(
                "/**\n * public static final String ID = \"WH099\";\n */\npublic class Whale099Fake {}",
                "Whale099Fake"))
                .isInstanceOf(AssertionError.class).hasMessageContaining("找不到 ID 字面量");
        assertThatThrownBy(() -> RuleInventoryParser.extractIdLiteral(
                "/*\npublic static final String ID = \"WH099\";\n*/\npublic class Whale099Fake {}",
                "Whale099Fake"))
                .isInstanceOf(AssertionError.class).hasMessageContaining("找不到 ID 字面量");

        // ⑤ 多行类声明（implements 换行）：不识别会把未注册实现静默漏掉（假绿），换行的 abstract 仍须排除
        Path rules3 = newRulesDir(tempDir, "rules3");
        writeRule(rules3, "Whale001NoWhereUpdateDelete.java",
                implSource("Whale001NoWhereUpdateDelete", "WH001", false));
        writeRule(rules3, "Whale099Wrapped.java",
                "public class Whale099Wrapped\n        implements WhaleRule {\n"
                        + "    public static final String ID = \"WH099\";\n}\n");
        writeRule(rules3, "Whale098WrappedAbstract.java",
                "public abstract class Whale098WrappedAbstract\n        implements WhaleRule {\n"
                        + "    public static final String ID = \"WH098\";\n}\n");
        Set<String> disk3 = RuleInventoryParser.extractDiskRuleIds(rules3);
        assertThat(disk3).containsExactly("WH001", "WH099");
        assertThatThrownBy(() -> alignDiskAst(disk3,
                RuleInventoryParser.extractAstRuleIds(astSource("Whale001NoWhereUpdateDelete"), rules3)))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("实现了未注册")
                .hasMessageContaining("WH099");

        // ④ asList 块歧义：含注释 / 嵌套 asList / 0 无参构造
        assertThatThrownBy(() -> RuleInventoryParser.extractAstRuleIds(
                "Arrays.<WhaleRule>asList(\n    new Whale001NoWhereUpdateDelete(), // x\n"
                        + "    new Whale002BareSelectStar()));", rules1))
                .isInstanceOf(AssertionError.class).hasMessageContaining("含注释");
        assertThatThrownBy(() -> RuleInventoryParser.extractAstRuleIds(
                "Arrays.<WhaleRule>asList(\n    new Whale001NoWhereUpdateDelete(),\n"
                        + "    helper.asList(x));", rules1))
                .isInstanceOf(AssertionError.class).hasMessageContaining("嵌套 asList");
        assertThatThrownBy(() -> RuleInventoryParser.extractAstRuleIds(
                "Arrays.<WhaleRule>asList(\n    factory.create()));", rules1))
                .isInstanceOf(AssertionError.class).hasMessageContaining("0 命中");

        // ⑤ ast 起锚 / 止锚缺失
        assertThatThrownBy(() -> RuleInventoryParser.extractAstRuleIds(
                "Collections.unmodifiableList(list(new Whale001NoWhereUpdateDelete()));", rules1))
                .isInstanceOf(AssertionError.class).hasMessageContaining("起锚");
        assertThatThrownBy(() -> RuleInventoryParser.extractAstRuleIds(
                "Arrays.<WhaleRule>asList(\n    new Whale001NoWhereUpdateDelete()", rules1))
                .isInstanceOf(AssertionError.class).hasMessageContaining("未闭合");
        // AC-02.8：多 ));/嵌套括号歧义 与 起锚 >1 处 均 fail-closed，不提前截断、不静默取首个块
        assertThatThrownBy(() -> RuleInventoryParser.extractAstRuleIds(
                "Arrays.<WhaleRule>asList(\n    new Whale001NoWhereUpdateDelete(),\n"
                        + "    named(new Whale002BareSelectStar())),\n    new Whale003());", rules1))
                .isInstanceOf(AssertionError.class).hasMessageContaining("嵌套括号");
        assertThatThrownBy(() -> RuleInventoryParser.extractAstRuleIds(
                "Arrays.<WhaleRule>asList(\n    new Whale001NoWhereUpdateDelete());\n"
                        + "Arrays.<WhaleRule>asList(\n    new Whale002BareSelectStar());", rules1))
                .isInstanceOf(AssertionError.class).hasMessageContaining("起锚");

        // ⑥ 0 ID fail-closed：空目录 / 仅基础设施 / ast 空块
        Path empty = newRulesDir(tempDir, "empty");
        assertThatThrownBy(() -> RuleInventoryParser.extractDiskRuleIds(empty))
                .isInstanceOf(AssertionError.class).hasMessageContaining("0 个");
        Path infraOnly = newRulesDir(tempDir, "infraOnly");
        writeRule(infraOnly, "RuleSupport.java", "public final class RuleSupport {}\n");
        assertThatThrownBy(() -> RuleInventoryParser.extractDiskRuleIds(infraOnly))
                .isInstanceOf(AssertionError.class).hasMessageContaining("0 个规则 ID");
        assertThatThrownBy(() -> RuleInventoryParser.extractAstRuleIds(
                "Arrays.<WhaleRule>asList());", rules1))
                .isInstanceOf(AssertionError.class).hasMessageContaining("0 命中");
    }

    /**
     * @test REQ-M0L-03
     * @covers AC-M0L-03-1
     * @covers AC-M0L-03-3
     * @covers AC-M0L-03-4
     * @covers AC-M0L-03-6
     * @covers AC-M0L-03-7
     * @intent 默认级别 keyspace == AST∪计划级、AST 与计划级互斥（守 DD-1）、级别两侧同规范化——身份分离三断言全绿
     */
    @Test
    @DisplayName("REQ-M0L-03 AST 与计划级身份分离 + 默认级别一致")
    void m0lReq03AstPlanIdentitySeparation() throws IOException {
        Path repoRoot = RuleInventoryParser.resolveRepoRoot();
        Set<String> ast = RuleInventoryParser.extractAstRuleIds(
                RuleInventoryParser.readText(repoRoot.resolve(WHALE_RULES_RELATIVE)),
                repoRoot.resolve(RULES_DIR_RELATIVE));
        Set<String> plan = RuleInventoryParser.extractPlanRuleIds(repoRoot.resolve(EXPLAIN_DIR_RELATIVE));
        Map<String, String> levels = RuleInventoryParser.extractDefaultRuleLevels(
                RuleInventoryParser.readText(repoRoot.resolve(RULE_CONFIG_LOADER_RELATIVE)));
        assertIdentitySeparation(ast, plan, levels.keySet());
        // 级别侧基数随 ast∪plan 动态成立（AC-03.1 刻意不对称 8 vs 9 由 A2/A3 保证，不硬编码条数）
        assertThat(levels).hasSize(ast.size() + plan.size());
    }

    /**
     * @test REQ-M0L-03
     * @covers AC-M0L-03-1
     * @covers AC-M0L-03-2
     * @covers AC-M0L-03-4
     * @covers AC-M0L-03-5
     * @covers AC-M0L-03-6
     * @intent 合成负例证明身份分离门禁非空转：计划级混入 AST/删一 AST ID/static 块歧义/块前插码/末行锚缺失/重复键/0 put/非字面量键值/plan 非字面量/0 plan 各 fail-closed
     */
    @Test
    @DisplayName("REQ-M0L-03 合成负例：身份分离违规与解析契约 fail-closed")
    void m0lReq03PlanIdInAstIsRejected(@TempDir Path tempDir) throws IOException {
        // 身份分离逻辑：① 计划级混入 AST ② 默认级别删一个 AST ID
        Set<String> ast = new TreeSet<>(Arrays.asList("WH001", "WH002", "WH003"));
        Set<String> plan = new TreeSet<>(Arrays.asList("WH009"));
        Map<String, String> goodLevels = new java.util.LinkedHashMap<>();
        goodLevels.put("WH001", "ERROR");
        goodLevels.put("WH002", "WARN");
        goodLevels.put("WH003", "ERROR");
        goodLevels.put("WH009", "OFF");
        Set<String> astPolluted = new TreeSet<>(ast);
        astPolluted.add("WH009");
        assertThatThrownBy(() -> assertIdentitySeparation(astPolluted, plan, goodLevels.keySet()))
                .isInstanceOf(AssertionError.class).hasMessageContaining("计划级 ID 混入 AST");
        Map<String, String> levelsMissing = new java.util.LinkedHashMap<>(goodLevels);
        levelsMissing.remove("WH002");
        assertThatThrownBy(() -> assertIdentitySeparation(ast, plan, levelsMissing.keySet()))
                .isInstanceOf(AssertionError.class).hasMessageContaining("默认级别缺失规则 ID");

        // 默认级别侧解析契约（AC-03.6，§8 分支 G1–G6）
        assertThatThrownBy(() -> RuleInventoryParser.extractDefaultRuleLevels(
                VALID_LEVELS_SRC + "\n    static {\n        int z = 0;\n    }\n"))
                .isInstanceOf(AssertionError.class).hasMessageContaining("static 块定位歧义");
        assertThatThrownBy(() -> RuleInventoryParser.extractDefaultRuleLevels(
                "    static { }\n" + VALID_LEVELS_SRC))
                .isInstanceOf(AssertionError.class).hasMessageContaining("static 块定位歧义");
        assertThatThrownBy(() -> RuleInventoryParser.extractDefaultRuleLevels(VALID_LEVELS_SRC
                .replace("DEFAULT_RULE_LEVELS;\n\n    static {",
                        "DEFAULT_RULE_LEVELS;\n        int x = 1;\n    static {")))
                .isInstanceOf(AssertionError.class).hasMessageContaining("块前新增代码");
        assertThatThrownBy(() -> RuleInventoryParser.extractDefaultRuleLevels(VALID_LEVELS_SRC
                .replace("        DEFAULT_RULE_LEVELS = Collections.unmodifiableMap(m);\n", "")))
                .isInstanceOf(AssertionError.class).hasMessageContaining("赋值锚缺失");
        assertThatThrownBy(() -> RuleInventoryParser.extractDefaultRuleLevels(VALID_LEVELS_SRC
                .replace("        m.put(\"WH002\"", "        m.put(\"WH001\", ViolationLevel.WARN);\n"
                        + "        m.put(\"WH002\"")))
                .isInstanceOf(AssertionError.class).hasMessageContaining("重复键");
        assertThatThrownBy(() -> RuleInventoryParser.extractDefaultRuleLevels(VALID_LEVELS_SRC
                .replace("        m.put(\"WH001\", ViolationLevel.ERROR);\n"
                        + "        m.put(\"WH002\", ViolationLevel.WARN);\n", "")))
                .isInstanceOf(AssertionError.class).hasMessageContaining("0 条");
        assertThatThrownBy(() -> RuleInventoryParser.extractDefaultRuleLevels(VALID_LEVELS_SRC
                .replace("        m.put(\"WH002\", ViolationLevel.WARN);\n",
                        "        m.put(PREFIX, ViolationLevel.WARN);\n")))
                .isInstanceOf(AssertionError.class).hasMessageContaining("结构歧义");

        // 注释与字符串字面量里的花括号/伪 m.put 不得参与块定位与提取（否则取错块＝假绿，或误判重复键＝假红）
        Map<String, String> noisy = RuleInventoryParser.extractDefaultRuleLevels(
                VALID_LEVELS_SRC.replace("        m.put(\"WH001\", ViolationLevel.ERROR);\n",
                          "        // 历史口径曾写：m.put(\"WH001\", ViolationLevel.OFF);\n"
                        + "        String brace = \"}\";\n"
                        + "        m.put(\"WH001\", ViolationLevel.ERROR);\n"));
        assertThat(noisy.keySet()).containsExactly("WH001", "WH002");
        // 键集合相等不足以证明取到的是生效行：注释里的 OFF 若覆盖生效行会得到同样的键集，级别值必须逐条核（走查 FC-M2）。
        assertThat(noisy.get("WH001")).isEqualTo("ERROR");
        assertThat(noisy.get("WH002")).isEqualTo("WARN");

        // 计划级侧解析契约（AC-03.3/03.5，§8 分支 G12）
        Path explain = tempDir.resolve("explain");
        Files.createDirectories(explain);
        Files.write(explain.resolve("PlanFoo.java"),
                ("package x;\npublic final class PlanFoo {\n"
                        + "    public static final String RULE_ID = PREFIX + \"009\";\n}\n")
                        .getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> RuleInventoryParser.extractPlanRuleIds(explain))
                .isInstanceOf(AssertionError.class).hasMessageContaining("非字面量");
        Path commentedExplain = tempDir.resolve("explain-commented");
        Files.createDirectories(commentedExplain);
        Files.write(commentedExplain.resolve("PlanBaz.java"),
                ("package x;\npublic final class PlanBaz {\n"
                        + "    // public static final String RULE_ID = OLD;\n"
                        + "    public static final String RULE_ID = \"WH009\";\n}\n")
                        .getBytes(StandardCharsets.UTF_8));
        assertThat(RuleInventoryParser.extractPlanRuleIds(commentedExplain)).containsExactly("WH009");
        Path emptyExplain = tempDir.resolve("explain-empty");
        Files.createDirectories(emptyExplain);
        Files.write(emptyExplain.resolve("PlanBar.java"),
                "package x;\npublic final class PlanBar {\n    public static final int COUNT = 1;\n}\n"
                        .getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> RuleInventoryParser.extractPlanRuleIds(emptyExplain))
                .isInstanceOf(AssertionError.class).hasMessageContaining("0 个");
    }

    /** 合法的最小 DEFAULT_RULE_LEVELS 代码片段（合成负例基准，经 replace 制造各失效分支）。 */
    private static final String VALID_LEVELS_SRC =
            "    private static final Map<String, ViolationLevel> DEFAULT_RULE_LEVELS;\n"
            + "\n"
            + "    static {\n"
            + "        Map<String, ViolationLevel> m = new LinkedHashMap<String, ViolationLevel>();\n"
            + "        m.put(\"WH001\", ViolationLevel.ERROR);\n"
            + "        m.put(\"WH002\", ViolationLevel.WARN);\n"
            + "        DEFAULT_RULE_LEVELS = Collections.unmodifiableMap(m);\n"
            + "    }\n";

    // ------------------------------------------------------------------
    // REQ-04：文档规则表 ⇄ 代码双向对齐 + 逐 ID 级别一致
    // ------------------------------------------------------------------

    /**
     * @test REQ-M0L-04
     * @covers AC-M0L-04-1
     * @covers AC-M0L-04-4
     * @covers AC-M0L-04-7
     * @intent 使用手册 §4.5 与试用指引两张规则表的 ID 集合 == 代码 ast∪plan 双向全等，逐 ID 归一化级别 == 代码级别
     */
    @Test
    @DisplayName("REQ-M0L-04 文档规则表双向对齐 + 逐 ID 级别一致")
    void m0lReq04DocTablesMatchCode() throws IOException {
        Path repoRoot = RuleInventoryParser.resolveRepoRoot();
        Set<String> ast = RuleInventoryParser.extractAstRuleIds(
                RuleInventoryParser.readText(repoRoot.resolve(WHALE_RULES_RELATIVE)),
                repoRoot.resolve(RULES_DIR_RELATIVE));
        Set<String> plan = RuleInventoryParser.extractPlanRuleIds(repoRoot.resolve(EXPLAIN_DIR_RELATIVE));
        Map<String, String> levels = RuleInventoryParser.extractDefaultRuleLevels(
                RuleInventoryParser.readText(repoRoot.resolve(RULE_CONFIG_LOADER_RELATIVE)));
        Set<String> ruleIds = new TreeSet<>(ast);
        ruleIds.addAll(plan);
        Map<String, String> docManual = RuleInventoryParser.extractDocTable(
                RuleInventoryParser.readText(repoRoot.resolve(MANUAL_DOC_RELATIVE)), MANUAL_ANCHOR, "使用手册");
        Map<String, String> docTrial = RuleInventoryParser.extractDocTable(
                RuleInventoryParser.readText(repoRoot.resolve(TRIAL_DOC_RELATIVE)), TRIAL_ANCHOR, "试用指引");
        assertDocMatchesCode(docManual, ruleIds, levels, "使用手册");
        assertDocMatchesCode(docTrial, ruleIds, levels, "试用指引");
    }

    /**
     * @test REQ-M0L-04
     * @covers AC-M0L-04-1
     * @covers AC-M0L-04-2
     * @covers AC-M0L-04-3
     * @covers AC-M0L-04-5
     * @covers AC-M0L-04-6
     * @covers AC-M0L-04-7
     * @intent 合成负例：文档删行/加不存在 ID/未知 token/重复 ID/错误级别/嵌套括注/列数≠3/0 行/锚 0 或>1 各报红或 fail-closed
     */
    @Test
    @DisplayName("REQ-M0L-04 合成负例：文档表漂移与结构契约 fail-closed")
    void m0lReq04DocTableDriftIsRejected() {
        Set<String> ruleIds = new TreeSet<>(Arrays.asList("WH001", "WH002", "WH009"));
        Map<String, String> levels = new java.util.LinkedHashMap<>();
        levels.put("WH001", "ERROR");
        levels.put("WH002", "WARN");
        levels.put("WH009", "OFF");

        Map<String, String> docOk = new java.util.LinkedHashMap<>();
        docOk.put("WH001", "error");
        docOk.put("WH002", "warn");
        docOk.put("WH009", "off");
        assertDocMatchesCode(docOk, ruleIds, levels, "合成");

        // ① 文档删一行（代码有文档无）→ 双向报红
        Map<String, String> docMissing = new java.util.LinkedHashMap<>(docOk);
        docMissing.remove("WH001");
        assertThatThrownBy(() -> assertDocMatchesCode(docMissing, ruleIds, levels, "使用手册"))
                .isInstanceOf(AssertionError.class).hasMessageContaining("代码有/文档无");
        // ② 文档加不存在 ID → 双向报红
        Map<String, String> docExtra = new java.util.LinkedHashMap<>(docOk);
        docExtra.put("WH999", "warn");
        assertThatThrownBy(() -> assertDocMatchesCode(docExtra, ruleIds, levels, "试用指引"))
                .isInstanceOf(AssertionError.class).hasMessageContaining("文档有/代码无");
        // ⑤ 合法但错误级别（doc WH001=warn vs code error）→ 逐 ID 级别报红
        Map<String, String> docWrongLevel = new java.util.LinkedHashMap<>(docOk);
        docWrongLevel.put("WH001", "warn");
        assertThatThrownBy(() -> assertDocMatchesCode(docWrongLevel, ruleIds, levels, "使用手册"))
                .isInstanceOf(AssertionError.class).hasMessageContaining("级别不一致");

        // ③ 未知 token / ④ 重复 ID / ⑥ 嵌套括注 / ⑦ 列数≠3 / 0 行 / 锚 0 或>1 → extractDocTable fail-closed
        assertThatThrownBy(() -> RuleInventoryParser.extractDocTable(
                docTable("| WH001 | d | fatal |"), MANUAL_ANCHOR, "使用手册"))
                .isInstanceOf(AssertionError.class).hasMessageContaining("未知 token");
        assertThatThrownBy(() -> RuleInventoryParser.extractDocTable(
                docTable("| WH001 | d | error |", "| WH001 | d | warn |"), MANUAL_ANCHOR, "使用手册"))
                .isInstanceOf(AssertionError.class).hasMessageContaining("重复 ID");
        assertThatThrownBy(() -> RuleInventoryParser.extractDocTable(
                docTable("| WH001 | d | **off（默认（不报））** |"), MANUAL_ANCHOR, "合成"))
                .isInstanceOf(AssertionError.class).hasMessageContaining("未知 token");
        assertThatThrownBy(() -> RuleInventoryParser.extractDocTable(
                docTable("| WH001 | d |"), MANUAL_ANCHOR, "使用手册"))
                .isInstanceOf(AssertionError.class).hasMessageContaining("列数");
        assertThatThrownBy(() -> RuleInventoryParser.extractDocTable(
                docTable(), MANUAL_ANCHOR, "使用手册"))
                .isInstanceOf(AssertionError.class).hasMessageContaining("0 数据行");
        assertThatThrownBy(() -> RuleInventoryParser.extractDocTable(
                "| 规则 | 检查内容 | 默认级别 |\n|---|---|---|\n| WH001 | d | error |\n",
                MANUAL_ANCHOR, "使用手册"))
                .isInstanceOf(AssertionError.class).hasMessageContaining("恰 1 处");
        assertThatThrownBy(() -> RuleInventoryParser.extractDocTable(
                MANUAL_ANCHOR + "\n" + docTable("| WH001 | d | error |"),
                MANUAL_ANCHOR, "使用手册"))
                .isInstanceOf(AssertionError.class).hasMessageContaining("恰 1 处");
    }

    /** 合成合法文档表：使用手册锚 + 表头 + 分隔行 + 给定数据行（负例基准，永不落地仓库）。 */
    private static String docTable(String... dataRows) {
        StringBuilder sb = new StringBuilder(MANUAL_ANCHOR).append("\n\n")
                .append("| 规则 | 检查内容 | 默认级别 |\n|---|---|---|\n");
        for (String row : dataRows) {
            sb.append(row).append('\n');
        }
        return sb.append("\n> 尾注\n").toString();
    }

    // ------------------------------------------------------------------
    // REQ-05：README 条数 ⇄ 代码规则数 + MVP 级别句 ⇄ 代码级别
    // ------------------------------------------------------------------

    /**
     * @test REQ-M0L-05
     * @covers AC-M0L-05-1
     * @covers AC-M0L-05-2
     * @covers AC-M0L-05-3
     * @intent README「N 条规则」条数 == DEFAULT_RULE_LEVELS size，「MVP 规则默认级别」句 ID→级别映射与代码归一后全等
     */
    @Test
    @DisplayName("REQ-M0L-05 README 条数与 MVP 级别句与代码全等")
    void m0lReq05ReadmeCountAndMvpLevels() throws IOException {
        Path repoRoot = RuleInventoryParser.resolveRepoRoot();
        Set<String> ast = RuleInventoryParser.extractAstRuleIds(
                RuleInventoryParser.readText(repoRoot.resolve(WHALE_RULES_RELATIVE)),
                repoRoot.resolve(RULES_DIR_RELATIVE));
        Set<String> plan = RuleInventoryParser.extractPlanRuleIds(repoRoot.resolve(EXPLAIN_DIR_RELATIVE));
        Map<String, String> levels = RuleInventoryParser.extractDefaultRuleLevels(
                RuleInventoryParser.readText(repoRoot.resolve(RULE_CONFIG_LOADER_RELATIVE)));
        String readme = RuleInventoryParser.readText(repoRoot.resolve(README_RELATIVE));
        assertReadmeMatchesCode(RuleInventoryParser.extractReadmeRuleCount(readme),
                RuleInventoryParser.extractReadmeMvpLevels(readme), levels, ast, plan);
    }

    /**
     * @test REQ-M0L-05
     * @covers AC-M0L-05-4
     * @intent 合成 README 注入缝：条数短语 0/＞1 处、MVP 锚缺失、跨行折行、未知级别、重复 ID、0 元素、
     *         非法 ID、删条目/改级别/改条数漂移一律 fail-closed
     */
    @Test
    @DisplayName("REQ-M0L-05 合成负例：README 条数与 MVP 句漂移 fail-closed")
    void m0lReq05ReadmeDriftIsRejected() {
        String ok = "# 标题\n- **9 条规则**：无 WHERE 的 UPDATE\n\n"
                + "MVP 规则默认级别：WH001=error（归属矩阵下 demo 降 warn 观测）、WH002=warn、WH008=off。\n";
        assertThat(RuleInventoryParser.extractReadmeRuleCount(ok)).isEqualTo(9);
        assertThat(RuleInventoryParser.extractReadmeMvpLevels(ok))
                .hasSize(3)
                .containsEntry("WH001", "error")
                .containsEntry("WH008", "off");
        assertThatThrownBy(() -> RuleInventoryParser.extractReadmeRuleCount("# 标题\n八条规则全零命中。\n"))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("恰一处").hasMessageContaining("代码块");
        assertThatThrownBy(() -> RuleInventoryParser.extractReadmeRuleCount(ok + "\n另有 3 条规则\n"))
                .isInstanceOf(AssertionError.class).hasMessageContaining("2 处");
        assertThatThrownBy(() -> RuleInventoryParser.extractReadmeMvpLevels("# 标题\n没有那句\n"))
                .isInstanceOf(AssertionError.class).hasMessageContaining(MVP_ANCHOR);
        assertThatThrownBy(() -> RuleInventoryParser.extractReadmeMvpLevels(
                MVP_ANCHOR + "WH001=error、WH002=warn、\n"))
                .isInstanceOf(AssertionError.class).hasMessageContaining("句号");
        assertThatThrownBy(() -> RuleInventoryParser.extractReadmeMvpLevels(
                ok + "\n" + MVP_ANCHOR + "WH003=error。\n"))
                .isInstanceOf(AssertionError.class).hasMessageContaining("恰 1 处");
        assertThatThrownBy(() -> RuleInventoryParser.extractReadmeMvpLevels(
                MVP_ANCHOR + "WH001=error、\nWH002=warn。\n"))
                .isInstanceOf(AssertionError.class).hasMessageContaining("单行");
        assertThatThrownBy(() -> RuleInventoryParser.extractReadmeMvpLevels(
                MVP_ANCHOR + "WH001=fatal。\n"))
                .isInstanceOf(AssertionError.class).hasMessageContaining("未知");
        assertThatThrownBy(() -> RuleInventoryParser.extractReadmeMvpLevels(
                MVP_ANCHOR + "WH001=error、WH001=warn。\n"))
                .isInstanceOf(AssertionError.class).hasMessageContaining("重复");
        assertThatThrownBy(() -> RuleInventoryParser.extractReadmeMvpLevels(MVP_ANCHOR + "。\n"))
                .isInstanceOf(AssertionError.class).hasMessageContaining("0 元素");
        assertThatThrownBy(() -> RuleInventoryParser.extractReadmeMvpLevels(
                MVP_ANCHOR + "WH01=error。\n"))
                .isInstanceOf(AssertionError.class).hasMessageContaining("WH[0-9]{3}");
        assertThatThrownBy(() -> RuleInventoryParser.extractReadmeMvpLevels(
                MVP_ANCHOR + "WH001 error。\n"))
                .isInstanceOf(AssertionError.class).hasMessageContaining("WH[0-9]{3}=");

        Map<String, String> code = new TreeMap<>();
        code.put("WH001", "ERROR");
        code.put("WH002", "WARN");
        code.put("WH008", "OFF");
        Set<String> ast = new TreeSet<>(Arrays.asList("WH001", "WH002"));
        Set<String> plan = new TreeSet<>(Arrays.asList("WH008"));
        assertReadmeMatchesCode(3, RuleInventoryParser.extractReadmeMvpLevels(ok), code, ast, plan);
        assertThatThrownBy(() -> assertReadmeMatchesCode(3, RuleInventoryParser.extractReadmeMvpLevels(
                MVP_ANCHOR + "WH001=error、WH002=warn。\n"), code, ast, plan))
                .isInstanceOf(AssertionError.class).hasMessageContaining("README 缺 ID");
        assertThatThrownBy(() -> assertReadmeMatchesCode(3, RuleInventoryParser.extractReadmeMvpLevels(
                MVP_ANCHOR + "WH001=warn、WH002=warn、WH008=off。\n"), code, ast, plan))
                .isInstanceOf(AssertionError.class).hasMessageContaining("级别不一致");
        assertThatThrownBy(() -> assertReadmeMatchesCode(8, RuleInventoryParser.extractReadmeMvpLevels(ok),
                code, ast, plan))
                .isInstanceOf(AssertionError.class).hasMessageContaining("条数不一致");
        assertThatThrownBy(() -> assertReadmeMatchesCode(3, RuleInventoryParser.extractReadmeMvpLevels(
                MVP_ANCHOR + "WH001=error、WH002=warn、WH008=off、WH009=off。\n"), code, ast, plan))
                .isInstanceOf(AssertionError.class).hasMessageContaining("README 多 ID");
    }

    // ------------------------------------------------------------------
    // REQ-06：core/demo 配置示例规则 ID 合法性 + 键结构 canonical
    // ------------------------------------------------------------------

    /**
     * @test REQ-M0L-06
     * @covers AC-M0L-06-1
     * @covers AC-M0L-06-2
     * @covers AC-M0L-06-3
     * @intent 两份 whale-audit.properties（core 全注释 / demo 全生效）示例 ID 均 ⊆ ast∪plan，逐份非空
     */
    @Test
    @DisplayName("REQ-M0L-06 配置示例规则 ID 合法且键结构 canonical")
    void m0lReq06PropertiesExampleIdsLegal() throws IOException {
        Path repoRoot = RuleInventoryParser.resolveRepoRoot();
        Set<String> ast = RuleInventoryParser.extractAstRuleIds(
                RuleInventoryParser.readText(repoRoot.resolve(WHALE_RULES_RELATIVE)),
                repoRoot.resolve(RULES_DIR_RELATIVE));
        Set<String> plan = RuleInventoryParser.extractPlanRuleIds(repoRoot.resolve(EXPLAIN_DIR_RELATIVE));
        Set<String> known = new TreeSet<>(ast);
        known.addAll(plan);
        Set<String> core = RuleInventoryParser.extractPropertiesRuleIds(
                RuleInventoryParser.readText(repoRoot.resolve(CORE_PROPS_RELATIVE)), "core 示例");
        Set<String> demo = RuleInventoryParser.extractPropertiesRuleIds(
                RuleInventoryParser.readText(repoRoot.resolve(DEMO_PROPS_RELATIVE)), "demo 示例");
        assertPropertiesLegal(core, known, "core 示例");
        assertPropertiesLegal(demo, known, "demo 示例");
    }

    /**
     * @test REQ-M0L-06
     * @covers AC-M0L-06-4
     * @covers AC-M0L-06-5
     * @covers AC-M0L-06-6
     * @intent 合成 properties 注入缝：复数前缀、等号两侧空格、缺 property 尾部、多等号、引号、续行、
     *         某份 0 ID、散文 WHxxx 不误报、未登记 ID 报红
     */
    @Test
    @DisplayName("REQ-M0L-06 合成负例：配置示例 near-miss 键结构 fail-closed")
    void m0lReq06PropertiesNearMissIsRejected() {
        String ok = "# 规则级配置示例：\n# whale.audit.rule.WH001.level=error\n"
                + "whale.audit.rule.WH008.level=off\n";
        assertThat(RuleInventoryParser.extractPropertiesRuleIds(ok, "合成")).containsExactly("WH001", "WH008");
        assertThatThrownBy(() -> RuleInventoryParser.extractPropertiesRuleIds(
                "whale.audit.rules.WH001.level=warn\n", "合成"))
                        .isInstanceOf(AssertionError.class).hasMessageContaining("前缀不符");
        assertThatThrownBy(() -> RuleInventoryParser.extractPropertiesRuleIds(
                "whale.audit.rule.WH001.level = warn\n", "合成"))
                        .isInstanceOf(AssertionError.class).hasMessageContaining("等号两侧无空格");
        assertThatThrownBy(() -> RuleInventoryParser.extractPropertiesRuleIds(
                "whale.audit.rule.WH001=warn\n", "合成"))
                        .isInstanceOf(AssertionError.class).hasMessageContaining("结构不符");
        assertThatThrownBy(() -> RuleInventoryParser.extractPropertiesRuleIds(
                "whale.audit.rule.WH001.level=a=b\n", "合成"))
                        .isInstanceOf(AssertionError.class).hasMessageContaining("等号两侧无空格");
        assertThatThrownBy(() -> RuleInventoryParser.extractPropertiesRuleIds(
                "whale.audit.rule.WH001.level=\"warn\"\n", "合成"))
                        .isInstanceOf(AssertionError.class).hasMessageContaining("无引号");
        assertThatThrownBy(() -> RuleInventoryParser.extractPropertiesRuleIds(
                "whale.audit.rule.WH001.level=warn \\\n", "合成"))
                        .isInstanceOf(AssertionError.class).hasMessageContaining("无续行");
        assertThatThrownBy(() -> RuleInventoryParser.extractPropertiesRuleIds(
                "# 说明：本文件覆盖 WH001 至 WH009\n", "合成"))
                        .isInstanceOf(AssertionError.class).hasMessageContaining("0 个规则 ID");
        assertThat(RuleInventoryParser.extractPropertiesRuleIds(
                "whale.audit.rule.WH001.level=error\n# 散文里提到 WH012 但无键值\n", "合成"))
                        .containsExactly("WH001");
        assertThat(RuleInventoryParser.extractPropertiesRuleIds(
                "## whale.audit.rule.WH001.level=error\n", "合成")).containsExactly("WH001");
        Set<String> known = new TreeSet<>(Arrays.asList("WH001", "WH008"));
        assertPropertiesLegal(known, known, "合成");
        assertThatThrownBy(() -> assertPropertiesLegal(
                RuleInventoryParser.extractPropertiesRuleIds("whale.audit.rule.WH999.level=warn\n", "合成"),
                known, "合成"))
                        .isInstanceOf(AssertionError.class).hasMessageContaining("未登记 ID");
    }

    // ------------------------------------------------------------------
    // 代码走查 Round 1 加固：词法感知 / 目录扁平 / ! 注释 / 裸构造元素 / 无初始化器 / 两侧归一化
    // ------------------------------------------------------------------

    /**
     * @test REQ-M0L-02
     * @covers AC-M0L-02-1
     * @covers AC-M0L-02-2
     * @covers AC-M0L-02-8
     * @intent 字符串字面量里的 /* 不是注释起点（旧剥注释会吞掉其后的真实 ID 声明＝假红）；
     *         asList 元素被链式包装时构造名命中不代表元素形态合法，须 fail-closed 而非静默计入注册表；
     *         rules/explain 出现子目录时不得静默只扫直接子文件
     */
    @Test
    @DisplayName("REQ-M0L-02 合成负例：字面量内注释标记/链式构造元素/子目录 fail-closed")
    void m0lReq02LexicalAndShapeNegatives(@TempDir Path tempDir) throws IOException {
        Path rules = newRulesDir(tempDir, "rules-lex");
        writeRule(rules, "Whale001NoWhereUpdateDelete.java",
                implSource("Whale001NoWhereUpdateDelete", "WH001", false));

        String regexLiteral = "public class Whale099Lex {\n"
                + "    private static final String RE = \"a/*not-a-comment\";\n"
                + "    public static final String ID = \"WH099\";\n}\n";
        assertThat(RuleInventoryParser.extractIdLiteral(regexLiteral, "Whale099Lex")).isEqualTo("WH099");
        String lineCommentInString = "public class Whale098Lex {\n"
                + "    private static final String URL = \"http://x\";\n"
                + "    public static final String ID = \"WH098\";\n}\n";
        assertThat(RuleInventoryParser.extractIdLiteral(lineCommentInString, "Whale098Lex")).isEqualTo("WH098");

        assertThatThrownBy(() -> RuleInventoryParser.extractAstRuleIds(
                "Arrays.<WhaleRule>asList(\n    new Whale001NoWhereUpdateDelete().withLevel(ViolationLevel.OFF));",
                rules))
                .isInstanceOf(AssertionError.class).hasMessageContaining("裸无参构造");

        Files.createDirectories(rules.resolve("v2"));
        assertThatThrownBy(() -> RuleInventoryParser.extractDiskRuleIds(rules))
                .isInstanceOf(AssertionError.class).hasMessageContaining("子目录");

        Path explain = tempDir.resolve("explain-lex");
        Files.createDirectories(explain);
        Files.write(explain.resolve("PlanOk.java"),
                "public class PlanOk {\n    public static final String RULE_ID = \"WH009\";\n}\n"
                        .getBytes(StandardCharsets.UTF_8));
        assertThat(RuleInventoryParser.extractPlanRuleIds(explain)).containsExactly("WH009");
        Files.createDirectories(explain.resolve("v2"));
        assertThatThrownBy(() -> RuleInventoryParser.extractPlanRuleIds(explain))
                .isInstanceOf(AssertionError.class).hasMessageContaining("子目录");
    }

    /**
     * @test REQ-M0L-03
     * @covers AC-M0L-03-3
     * @intent 计划级只声明 {@code String RULE_ID;} 而在静态块里赋值：声明计数须含无初始化器形态，
     *         同目录另有字面量文件也不得掩盖它（否则该规则身份被静默漏计）
     */
    @Test
    @DisplayName("REQ-M0L-03 合成负例：RULE_ID 无初始化器 fail-closed")
    void m0lReq03RuleIdWithoutInitializerIsRejected(@TempDir Path tempDir) throws IOException {
        Path explain = tempDir.resolve("explain-lazy");
        Files.createDirectories(explain);
        Files.write(explain.resolve("PlanOk.java"),
                "public class PlanOk {\n    public static final String RULE_ID = \"WH009\";\n}\n"
                        .getBytes(StandardCharsets.UTF_8));
        Files.write(explain.resolve("PlanLazy.java"),
                "public class PlanLazy {\n    static final String RULE_ID;\n}\n"
                        .getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> RuleInventoryParser.extractPlanRuleIds(explain))
                .isInstanceOf(AssertionError.class).hasMessageContaining("非字面量");
    }

    /**
     * @test REQ-M0L-03
     * @covers AC-M0L-03-3
     * @intent 声明探测必须锚行首静态字段：方法形参/局部变量/字符串里的同名 {@code String RULE_ID} 词形
     *         不得计入声明数，否则合法文件会被判成「非字面量」（走查 FC-MAJ-02 的假红回归）
     */
    @Test
    @DisplayName("REQ-M0L-03 合成负例：非静态字段位置的 RULE_ID 词形不参与声明计数")
    void m0lReq03RuleIdWordFormOutsideStaticFieldIsIgnored(@TempDir Path tempDir) throws IOException {
        Path explain = tempDir.resolve("explain-wordform");
        Files.createDirectories(explain);
        Files.write(explain.resolve("PlanWordForm.java"),
                ("public class PlanWordForm {\n"
                        + "    public static final String RULE_ID = \"WH009\";\n"
                        + "    private void check(String RULE_ID) { }\n"
                        + "    private String local() {\n"
                        + "        String RULE_ID = \"WH777\";\n"
                        + "        return RULE_ID;\n"
                        + "    }\n"
                        + "    private String text() { return \"String RULE_ID\"; }\n"
                        + "}\n").getBytes(StandardCharsets.UTF_8));
        assertThat(RuleInventoryParser.extractPlanRuleIds(explain)).containsExactly("WH009");
    }

    /**
     * @test REQ-M0L-03
     * @covers AC-M0L-03-3
     * @intent 修饰符集合必须与声明探测一致：private/protected static final 也是合法字面量形态，
     *         不得因正则只认 public 而误判「非字面量」（走查 FC-MAJ-01）
     */
    @Test
    @DisplayName("REQ-M0L-03 私有/受保护修饰符的计划级 RULE_ID 字面量照常提取")
    void m0lReq03PrivateAndProtectedRuleIdLiteralsAreExtracted(@TempDir Path tempDir) throws IOException {
        Path explain = tempDir.resolve("explain-mods");
        Files.createDirectories(explain);
        Files.write(explain.resolve("PlanPriv.java"),
                "class PlanPriv {\n    private static final String RULE_ID = \"WH009\";\n}\n"
                        .getBytes(StandardCharsets.UTF_8));
        Files.write(explain.resolve("PlanProt.java"),
                "class PlanProt {\n    protected static final String RULE_ID = \"WH010\";\n}\n"
                        .getBytes(StandardCharsets.UTF_8));
        assertThat(RuleInventoryParser.extractPlanRuleIds(explain)).containsExactly("WH009", "WH010");
    }

    /**
     * @test REQ-M0L-03
     * @covers AC-M0L-03-3
     * @intent 契约形态是 static final：非 final 的静态 RULE_ID（运行期赋值）必须 fail-closed，
     *         不得因探测只认字面量而静默漏掉违约形态（走查 FC-MAJ-02）
     */
    @Test
    @DisplayName("REQ-M0L-03 合成负例：非 final 静态 RULE_ID 仍判非字面量")
    void m0lReq03NonFinalStaticRuleIdIsRejected(@TempDir Path tempDir) throws IOException {
        Path explain = tempDir.resolve("explain-nonfinal");
        Files.createDirectories(explain);
        Files.write(explain.resolve("PlanMutable.java"),
                "class PlanMutable {\n    static String RULE_ID = System.getProperty(\"x\");\n}\n"
                        .getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> RuleInventoryParser.extractPlanRuleIds(explain))
                .isInstanceOf(AssertionError.class).hasMessageContaining("非字面量");
    }

    /**
     * @test REQ-M0L-06
     * @covers AC-M0L-06-1
     * @intent Java Properties 的两种注释标记（{@code #} 与 {@code !}）都必须与生效行同形提取，
     *         {@code !} 不得留在键里被误判成「前缀不符」而让示例静默脱离校验
     */
    @Test
    @DisplayName("REQ-M0L-06 合成负例：! 注释标记与 # 同形提取")
    void m0lReq06BangCommentMarkerIsExtracted() {
        assertThat(RuleInventoryParser.extractPropertiesRuleIds(
                "!whale.audit.rule.WH001.level=error\n! whale.audit.rule.WH002.level=warn\n", "合成"))
                        .containsExactlyInAnyOrder("WH001", "WH002");
    }

    /**
     * @test REQ-M0L-04
     * @covers AC-M0L-03-7
     * @covers AC-M0L-04-7
     * @intent 级别比较两侧均须归一化（文档侧写大写 ERROR 与代码枚举名同源时应判等），
     *         不得隐含任一侧已 canonical；代码侧缺该 ID 级别须给 AssertionError 而非 NPE
     */
    @Test
    @DisplayName("REQ-M0L-04 级别比较两侧归一化 + 代码侧缺级别 fail-closed")
    void m0lReq04LevelComparisonNormalizesBothSides() {
        Map<String, String> levels = new TreeMap<>();
        levels.put("WH001", "ERROR");
        Map<String, String> docUpper = new TreeMap<>();
        docUpper.put("WH001", "ERROR");
        assertDocMatchesCode(docUpper, new TreeSet<>(Arrays.asList("WH001")), levels, "使用手册");
        Map<String, String> docOnly = new TreeMap<>();
        docOnly.put("WH002", "warn");
        assertThatThrownBy(() -> assertDocMatchesCode(docOnly, new TreeSet<>(Arrays.asList("WH002")),
                new TreeMap<String, String>(), "合成"))
                .isInstanceOf(AssertionError.class).hasMessageContaining("代码侧缺级别");
        // 大小写交叉必须归一：文档侧大写 vs 代码侧小写（走查 arch MA-02 / MN-03）。
        Map<String, String> docCross = new TreeMap<>();
        docCross.put("WH001", "ERROR");
        Map<String, String> codeLower = new TreeMap<>();
        codeLower.put("WH001", "error");
        assertDocMatchesCode(docCross, new TreeSet<>(Arrays.asList("WH001")), codeLower, "交叉大小写");
        Map<String, String> readmeUpper = new TreeMap<>();
        readmeUpper.put("WH001", "ERROR");
        Map<String, String> emptyLevels = new TreeMap<>();
        emptyLevels.put("WH001", "ERROR");
        assertReadmeMatchesCode(1, readmeUpper, emptyLevels,
                new TreeSet<>(Arrays.asList("WH001")), new TreeSet<String>());
    }

    /**
     * @test REQ-M0L-02
     * @covers AC-M0L-02-5
     * @intent 仓库根解析是全部活体断言的隐式夹具：起点不在同含 core+demo 的祖先链上时必须
     *         fail-closed 点名搜索起点，不得以 IOException 或空集合形式降级
     */
    @Test
    @DisplayName("REQ-M0L-02 活体夹具：repo-root 解析失败 fail-closed 点名起点")
    void repoRootResolutionFailsClosed(@TempDir Path tempDir) {
        assertThatThrownBy(() -> RuleInventoryParser.resolveRepoRootFrom(tempDir))
                .isInstanceOf(AssertionError.class).hasMessageContaining("repo-root 解析失败");
    }

    // ------------------------------------------------------------------
    // 编排辅助（断言矩阵 A1/A2/A3；解析全在 RuleInventoryParser）
    // ------------------------------------------------------------------

    /** A8 readmeCount==levels.size() + A9 readmeMvp 映射与代码归一后全等（双向）+ MVP 句 ID 须已登记。 */
    private static void assertReadmeMatchesCode(int readmeCount, Map<String, String> readmeMvp,
            Map<String, String> levels, Set<String> ast, Set<String> plan) {
        if (readmeCount != levels.size()) {
            throw new AssertionError("README 条数不一致：README 写 " + readmeCount + " 条，代码 DEFAULT_RULE_LEVELS 登记 "
                    + levels.size() + " 条（改 README「[0-9]+ 条规则」或补级别登记）");
        }
        Set<String> known = new TreeSet<>(ast);
        known.addAll(plan);
        Set<String> missing = new TreeSet<>(levels.keySet());
        missing.removeAll(readmeMvp.keySet());
        if (!missing.isEmpty()) {
            throw new AssertionError("README 缺 ID：MVP 句未列出代码已登记规则 " + missing + "（补该句条目）");
        }
        Set<String> extra = new TreeSet<>(readmeMvp.keySet());
        extra.removeAll(levels.keySet());
        if (!extra.isEmpty()) {
            throw new AssertionError("README 多 ID：MVP 句列出未登记规则 " + extra + "（删该条目或先登记级别）");
        }
        for (Map.Entry<String, String> entry : readmeMvp.entrySet()) {
            if (!known.contains(entry.getKey())) {
                throw new AssertionError("README MVP 句 ID 不在 AST∪计划级登记内: " + entry.getKey());
            }
            String rawLevel = levels.get(entry.getKey());
            if (rawLevel == null) {
                throw new AssertionError("README 代码侧缺级别：" + entry.getKey()
                        + " 不在 DEFAULT_RULE_LEVELS 内（fail-closed，不以 NPE 形式降级）");
            }
            String codeLevel = RuleInventoryParser.normalizeLevel(rawLevel);
            if (!codeLevel.equals(RuleInventoryParser.normalizeLevel(entry.getValue()))) {
                throw new AssertionError("README 级别不一致：" + entry.getKey() + " README=" + entry.getValue()
                        + "，代码=" + codeLevel + "（归一后比较，改其中一处）");
            }
        }
    }

    /** A10 单向子集：示例 ID ⊆ ast∪plan（示例非清单，不要求覆盖全部），逐份非空由提取器保证。 */
    private static void assertPropertiesLegal(Set<String> ids, Set<String> known, String label) {
        Set<String> extra = new TreeSet<>(ids);
        extra.removeAll(known);
        if (!extra.isEmpty()) {
            throw new AssertionError(label + "：示例引用未登记 ID " + extra
                    + "（配置示例只应引用 AST∪计划级已登记规则）");
        }
    }

    /** A2 levels.keySet()==ast∪plan（双向）+ A3 ast∩plan==∅（守 DD-1），各 isNotEmpty；偏差单条 AssertionError 点名。 */
    private static void assertIdentitySeparation(Set<String> ast, Set<String> plan, Set<String> levelIds) {
        assertThat(ast).as("AST 侧 ID 不得为空").isNotEmpty();
        assertThat(plan).as("计划级 ID 不得为空（E7 今 1 处 WH009）").isNotEmpty();
        Set<String> overlap = new TreeSet<>(ast);
        overlap.retainAll(plan);
        if (!overlap.isEmpty()) {
            throw new AssertionError("计划级 ID 混入 AST 注册表（违反 DD-1：rules 层须纯 AST 零 DB）: " + overlap
                    + "\n维护口径：计划级规则（如 WH009）只能经 PlanRuleEvaluator 登记，禁止进 WhaleRules.defaults()。");
        }
        Set<String> union = new TreeSet<>(ast);
        union.addAll(plan);
        Set<String> levelOnly = new TreeSet<>(levelIds);
        levelOnly.removeAll(union);
        Set<String> ruleOnly = new TreeSet<>(union);
        ruleOnly.removeAll(levelIds);
        if (!levelOnly.isEmpty() || !ruleOnly.isEmpty()) {
            throw new AssertionError("默认级别 keyspace 与 规则身份(ast∪plan) 不同源（双向 fail-closed）。\n"
                    + "默认级别缺失规则 ID（补进 DEFAULT_RULE_LEVELS）: " + ruleOnly + "\n"
                    + "默认级别多出未登记规则 ID（规则已删/改名，须同步级别）: " + levelOnly + "\n"
                    + "维护口径：新增规则须同时登记默认级别（levels.keySet()==ast∪plan，本测试强制）。");
        }
    }

    // ------------------------------------------------------------------
    // 编排辅助（断言矩阵 A4/A6/A7；解析全在 RuleInventoryParser）
    // ------------------------------------------------------------------

    /** A4 doc.keySet()==ast∪plan（双向）+ A6/A7 逐 ID 归一化级别==代码级别；偏差单条 AssertionError 点名 label+ID。 */
    private static void assertDocMatchesCode(Map<String, String> doc, Set<String> ruleIds,
                                             Map<String, String> levels, String label) {
        assertThat(doc).as(label + " 文档表 ID 不得为空").isNotEmpty();
        Set<String> docOnly = new TreeSet<>(doc.keySet());
        docOnly.removeAll(ruleIds);
        Set<String> codeOnly = new TreeSet<>(ruleIds);
        codeOnly.removeAll(doc.keySet());
        if (!docOnly.isEmpty() || !codeOnly.isEmpty()) {
            throw new AssertionError(label + " 文档表 ID 集合与代码侧(ast∪plan)不同源（双向 fail-closed）。\n"
                    + "文档有/代码无（文档臆造或代码未登记，须对齐）: " + docOnly + "\n"
                    + "代码有/文档无（补文档行）: " + codeOnly + "\n"
                    + "维护口径：新增/删除规则须同步两份文档规则表（本测试强制）。");
        }
        for (Map.Entry<String, String> e : doc.entrySet()) {
            String id = e.getKey();
            String rawLevel = levels.get(id);
            if (rawLevel == null) {
                throw new AssertionError(label + " 代码侧缺级别：文档表 ID " + id
                        + " 不在 DEFAULT_RULE_LEVELS 内（fail-closed，不以 NPE 形式降级）");
            }
            String codeLevel = RuleInventoryParser.normalizeLevel(rawLevel);
            if (!RuleInventoryParser.normalizeLevel(e.getValue()).equals(codeLevel)) {
                throw new AssertionError(label + " 级别不一致：ID " + id
                        + " 文档=" + e.getValue() + " 代码=" + codeLevel
                        + "\n维护口径：文档默认级别须与 DEFAULT_RULE_LEVELS 一致（归一化后逐 ID 全等，本测试强制）。");
            }
        }
    }

    // ------------------------------------------------------------------
    // 编排辅助（断言矩阵 A1；解析全在 RuleInventoryParser）
    // ------------------------------------------------------------------

    /** A1：disk ⟷ ast 双向全等，各 isNotEmpty，单条 AssertionError 点名两类偏差 + 维护指引。 */
    private static void alignDiskAst(Set<String> disk, Set<String> ast) {
        assertThat(disk).as("磁盘实现侧 ID 不得为空（扫描契约破坏?）").isNotEmpty();
        assertThat(ast).as("AST 注册表侧 ID 不得为空（asList 锚缺失?）").isNotEmpty();
        Set<String> implNotRegistered = new TreeSet<>(disk);
        implNotRegistered.removeAll(ast);
        Set<String> registeredNoImpl = new TreeSet<>(ast);
        registeredNoImpl.removeAll(disk);
        if (!implNotRegistered.isEmpty() || !registeredNoImpl.isEmpty()) {
            throw new AssertionError("磁盘实现与 AST 注册表不同源（双向 fail-closed）。\n"
                    + "实现了未注册（补进 WhaleRules.DEFAULT_RULES 或删除死代码）: " + implNotRegistered + "\n"
                    + "注册了无实现（补实现类或从 DEFAULT_RULES 移除）: " + registeredNoImpl + "\n"
                    + "维护口径：新增 WhaleRule 实现必须同步注册进 WhaleRules.defaults()（本测试强制）。");
        }
    }

    private static Path newRulesDir(Path tempDir, String name) throws IOException {
        Path dir = tempDir.resolve(name);
        Files.createDirectories(dir);
        return dir;
    }

    private static void writeRule(Path dir, String fileName, String content) throws IOException {
        Files.write(dir.resolve(fileName), content.getBytes(StandardCharsets.UTF_8));
    }

    /** 合成一个规则实现类源文本（abstract 可控），仅用于注入缝负例，永不编译/落地仓库。 */
    private static String implSource(String className, String id, boolean abstractClass) {
        return "public " + (abstractClass ? "abstract " : "") + "class " + className
                + " implements WhaleRule {\n"
                + "    public static final String ID = \"" + id + "\";\n"
                + "}\n";
    }

    /** 合成 WhaleRules.DEFAULT_RULES 的 asList 块文本（无参构造），止锚 )); 与真实形态一致。 */
    private static String astSource(String... classNames) {
        StringBuilder sb = new StringBuilder("Collections.unmodifiableList(Arrays.<WhaleRule>asList(\n");
        for (int i = 0; i < classNames.length; i++) {
            sb.append("    new ").append(classNames[i]).append("()");
            sb.append(i < classNames.length - 1 ? ",\n" : "));");
        }
        return sb.toString();
    }
}
