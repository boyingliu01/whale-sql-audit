package io.github.boyingliu01.whaleaudit.gate;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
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