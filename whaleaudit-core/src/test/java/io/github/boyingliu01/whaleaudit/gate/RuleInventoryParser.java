package io.github.boyingliu01.whaleaudit.gate;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 规则清单跨产物一致性提取器（M0-lite D2，REQ-M0L-02–06）。
 *
 * <p>全部 package-private static，每个提取器接受 {@code String}（源文本）或 {@code Path}
 * 入参——这就是 AC-02.5 的注入缝：负例经此缝喂合成文本/目录，不读固定磁盘路径、
 * 不暴露生产内部状态。零主源码 import（Fork 1=B 纯文本，保 E14）。</p>
 *
 * <p>fail-closed：0 文件/0 ID、锚点 0 或 &gt;1 处、结构歧义、非字面量初始化器一律抛
 * {@link AssertionError} 不跳过；失败信息带类别标签 + 点名文件/锚点 + 修复动作。
 * 禁 REDOS：定位优先 indexOf/substring/split，正则不含嵌套/重叠量词。</p>
 */
final class RuleInventoryParser {

    /** 实现谓词②：文件名 Whale[0-9]{3}*（编号无关，覆盖 WH001–WH999，扩 WH033 不误伤）。 */
    private static final Pattern IMPL_NAME = Pattern.compile("Whale[0-9]{3}[A-Za-z0-9]*\\.java");

    /** ID 字面量：行首锚 + 可选 public + static final String ID = "WHxxx";（量词被固定关键字分隔，沿用 gate 包 \s 惯用写法）。 */
    private static final Pattern ID_LITERAL = Pattern.compile(
            "(?m)^\\s*(?:public\\s+)?static\\s+final\\s+String\\s+ID\\s*=\\s*\"(WH[0-9]{3})\"\\s*;");

    /** asList 块内无参构造：new Whale00X()（REDOS-safe，量词均被固定字符分隔）。 */
    private static final Pattern NEW_RULE = Pattern.compile(
            "new[ \t]+(Whale[0-9]{3}[A-Za-z0-9]*)[ \t]*\\([ \t]*\\)");

    private static final String AST_START_ANCHOR = "Arrays.<WhaleRule>asList(";
    private static final String AST_STOP_ANCHOR = "));";

    private RuleInventoryParser() {
    }

    /** 照 MetricsDocConsistencyTest 范本：自 user.dir 向上找同含 core+demo 的祖先（每测试自带一份约定）。 */
    static Path resolveRepoRoot() {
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

    static String readText(Path file) throws IOException {
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }

    /**
     * 磁盘实现侧（REQ-02）：rules 包内满足四条件谓词的 WhaleRule 实现 ID 集合。
     * 谓词＝① rules 包（直接子文件）② 文件名 Whale[0-9]{3}* ③ 非 abstract ④ implements WhaleRule / extends AbstractDmlRule。
     */
    static Set<String> extractDiskRuleIds(Path rulesDir) throws IOException {
        if (!Files.isDirectory(rulesDir)) {
            throw new AssertionError("rules 目录不存在或不是目录: " + rulesDir + "（fail-closed，不跳过）");
        }
        List<Path> files;
        try (Stream<Path> list = Files.list(rulesDir)) {
            files = list.filter(f -> f.toString().endsWith(".java")).sorted().collect(Collectors.toList());
        }
        if (files.isEmpty()) {
            throw new AssertionError("rules 目录 " + rulesDir + " 下 0 个 .java（fail-closed，扫描契约破坏?）");
        }
        Set<String> ids = new TreeSet<>();
        for (Path f : files) {
            String fileName = f.getFileName().toString();
            if (!IMPL_NAME.matcher(fileName).matches()) {
                continue;
            }
            String className = fileName.substring(0, fileName.length() - ".java".length());
            String src = readText(f);
            if (!isRuleImplementation(src, className)) {
                continue;
            }
            String id = extractIdLiteral(src, className);
            if (!ids.add(id)) {
                throw new AssertionError("磁盘规则 ID 重复: " + id + "（类 " + className + "，fail-closed）");
            }
        }
        if (ids.isEmpty()) {
            throw new AssertionError("磁盘实现侧 0 个规则 ID（fail-closed，命名契约 Whale[0-9]{3}* 或实现谓词失效?）");
        }
        return ids;
    }

    /** 谓词③④：类声明非 abstract 且 implements WhaleRule 或 extends AbstractDmlRule（行文本定位，禁 REDOS）。 */
    private static boolean isRuleImplementation(String src, String className) {
        Pattern decl = Pattern.compile(
                "(?m)^[^\\n]*\\bclass[ \\t]+" + Pattern.quote(className) + "\\b[^\\n]*");
        Matcher m = decl.matcher(src);
        if (!m.find()) {
            throw new AssertionError(className + ": 找不到类声明（提取契约失效，fail-closed）");
        }
        String line = m.group();
        String modifiers = line.substring(0, line.indexOf("class "));
        if (modifiers.contains("abstract")) {
            return false;
        }
        return line.contains("implements WhaleRule") || line.contains("extends AbstractDmlRule");
    }

    /**
     * AST 注册表侧（REQ-02，Fork 1=B 文本机制）：WhaleRules.DEFAULT_RULES 的 asList 块内
     * 无参构造类名 → 读该类 ID 字面量归约（与磁盘侧同一 ID 归约，AC-02.2/02.8 语义等价）。
     */
    static Set<String> extractAstRuleIds(String whaleRulesSource, Path rulesDir) throws IOException {
        int start = whaleRulesSource.indexOf(AST_START_ANCHOR);
        if (start < 0) {
            throw new AssertionError("WhaleRules: DEFAULT_RULES 列表起锚 '" + AST_START_ANCHOR
                    + "' 缺失（重构后同步提取契约，fail-closed）");
        }
        int blockStart = start + AST_START_ANCHOR.length();
        int end = whaleRulesSource.indexOf(AST_STOP_ANCHOR, blockStart);
        if (end < 0) {
            throw new AssertionError("WhaleRules: asList 列表未闭合（止锚 '" + AST_STOP_ANCHOR + "' 缺失，fail-closed）");
        }
        String block = whaleRulesSource.substring(blockStart, end);
        assertAsListBlockUnambiguous(block);
        Set<String> ids = new TreeSet<>();
        Matcher m = NEW_RULE.matcher(block);
        while (m.find()) {
            String className = m.group(1);
            Path classFile = rulesDir.resolve(className + ".java");
            if (!Files.isRegularFile(classFile)) {
                throw new AssertionError("AST 注册类 " + className + " 在磁盘无对应文件（注册了无实现，fail-closed）");
            }
            String id = extractIdLiteral(readText(classFile), className);
            if (!ids.add(id)) {
                throw new AssertionError("AST 注册 ID 重复: " + id + "（类 " + className + "，fail-closed）");
            }
        }
        if (ids.isEmpty()) {
            throw new AssertionError("WhaleRules: asList 块无参构造 0 命中（fail-closed，提取契约破坏?）");
        }
        return ids;
    }

    /** asList 块内歧义 fail-closed（AC-02.8）：注释 / 嵌套 asList → 结构歧义，人工修复解析器。 */
    private static void assertAsListBlockUnambiguous(String block) {
        if (block.contains("//") || block.contains("/*")) {
            throw new AssertionError("WhaleRules: asList 块含注释，结构歧义（fail-closed，人工修复解析器）");
        }
        if (block.contains("asList(")) {
            throw new AssertionError("WhaleRules: asList 块含嵌套 asList，结构歧义（fail-closed，人工修复解析器）");
        }
    }

    /**
     * ID 字面量提取（AC-02.2）：恰 1 处 {@code [public] static final String ID = "WHxxx";} → group(1)；
     * 0 处 / &gt;1 处 / 非字面量初始化器 → fail-closed 点名 className。注释/字符串伪声明因行首锚 + 字面量尾部不命中。
     */
    static String extractIdLiteral(String classSource, String className) {
        Matcher m = ID_LITERAL.matcher(classSource);
        if (!m.find()) {
            throw new AssertionError(className + ": 找不到 ID 字面量常量（命名契约或提取契约失效，fail-closed）");
        }
        String id = m.group(1);
        if (m.find()) {
            throw new AssertionError(className + ": ID 常量重复声明（>1 处，fail-closed）");
        }
        return id;
    }
}