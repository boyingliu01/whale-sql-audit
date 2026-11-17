package io.github.boyingliu01.whaleaudit.gate;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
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

    /** ID 字面量：行首锚 + 可选 public/private/protected + static final String ID = "WHxxx";（量词被固定关键字分隔，沿用 gate 包 \s 惯用写法）。 */
    private static final Pattern ID_LITERAL = Pattern.compile(
            "(?m)^\\s*(?:(?:public|private|protected)\\s+)?static\\s+final\\s+String\\s+ID\\s*=\\s*\"(WH[0-9]{3})\"\\s*;");

    /** asList 元素全形态：仅允许「裸无参构造」，整段 matches 校验（链式包装/静态工厂一律拒绝）。 */
    private static final Pattern AST_ELEMENT = Pattern.compile(
            "new[ \t]+(Whale[0-9]{3}[A-Za-z0-9]*)[ \t]*\\([ \t]*\\)");

    private static final String AST_START_ANCHOR = "Arrays.<WhaleRule>asList(";
    private static final String AST_STOP_ANCHOR = "));";

    /** static 块内默认级别登记：m.put("WHxxx", ViolationLevel.CONST);（REDOS-safe，量词被固定 token 分隔）。 */
    private static final Pattern PUT_ENTRY = Pattern.compile(
            "m\\.put\\(\\s*\"(WH[0-9]{3})\"\\s*,\\s*ViolationLevel\\.([A-Z]+)\\s*\\)");

    /** 计划级 RULE_ID 字面量：与 ID_LITERAL 同形态，仅常量名换为 RULE_ID（AC-03.3）。 */
    private static final Pattern PLAN_RULE_ID_LITERAL = Pattern.compile(
            "(?m)^\\s*(?:(?:public|private|protected)\\s+)?static\\s+final\\s+String\\s+RULE_ID\\s*=\\s*\"(WH[0-9]{3})\"\\s*;");

    /** 行内 {@code String RULE_ID} 词形；是否算「字段声明」由 {@link #isPlanRuleIdDeclLine(String)} 按行首 token 判定。 */
    private static final Pattern PLAN_RULE_ID_WORD = Pattern.compile("String\\s+RULE_ID\\b");

    private static final String DEFAULT_LEVELS_FIELD = "DEFAULT_RULE_LEVELS";
    private static final String STATIC_BLOCK_ANCHOR = "static {";

    /** 规范化后列1 ID 形态校验（AC-04.2）。 */
    private static final Pattern WH_ID = Pattern.compile("WH[0-9]{3}");

    /** 规范化后列3 级别白名单（AC-04.3）；未知 token fail-closed。 */
    private static final Set<String> KNOWN_LEVELS =
            new TreeSet<>(Arrays.asList("error", "warn", "off", "info"));

    private RuleInventoryParser() {
    }

    /** 照 MetricsDocConsistencyTest 范本：自 user.dir 向上找同含 core+demo 的祖先（每测试自带一份约定）。 */
    static Path resolveRepoRoot() {
        return resolveRepoRootFrom(Paths.get(System.getProperty("user.dir")));
    }

    /** 起点可注入（便于合成负例验证 fail-closed 分支）：向上未找到同含 core+demo 的祖先即点名起点失败。 */
    static Path resolveRepoRootFrom(Path startDir) {
        Path start = startDir.toAbsolutePath();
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
        List<Path> entries;
        try (Stream<Path> list = Files.list(rulesDir)) {
            entries = list.sorted().collect(Collectors.toList());
        }
        assertFlatPackage(entries, rulesDir, "rules");
        int javaCount = 0;
        Set<String> ids = new TreeSet<>();
        for (Path f : entries) {
            if (!f.toString().endsWith(".java")) {
                continue;
            }
            javaCount++;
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
        if (javaCount == 0) {
            throw new AssertionError("rules 目录 " + rulesDir + " 下 0 个 .java（fail-closed，扫描契约破坏?）");
        }
        if (ids.isEmpty()) {
            throw new AssertionError("磁盘实现侧 0 个规则 ID（fail-closed，命名契约 Whale[0-9]{3}* 或实现谓词失效?）");
        }
        return ids;
    }

    /**
     * 目录扫描假定扁平包（只覆盖直接子 .java）：出现子目录即 fail-closed。
     * 静默跳过子目录会让子包内的规则实现/计划级身份漏计，跨产物集合看起来「恰好自洽」而全绿。
     */
    private static void assertFlatPackage(List<Path> entries, Path dir, String label) {
        for (Path entry : entries) {
            if (Files.isDirectory(entry)) {
                throw new AssertionError(label + " 目录 " + dir + " 含子目录 " + entry.getFileName()
                        + "（扫描只覆盖直接子 .java，子包内规则会被静默漏扫，fail-closed 人工核对包结构）");
            }
        }
    }

    /** 谓词③④：类声明非 abstract 且 implements WhaleRule 或 extends AbstractDmlRule（类头可跨行，先遮蔽注释/字面量花括号）。 */
    private static boolean isRuleImplementation(String src, String className) {
        String code = maskBracesAndComments(src);
        Matcher m = Pattern.compile("\\bclass[ \t]+" + Pattern.quote(className) + "\\b").matcher(code);
        if (!m.find()) {
            throw new AssertionError(className + ": 找不到类声明（提取契约失效，fail-closed）");
        }
        int classIdx = m.start();
        if (m.find()) {
            throw new AssertionError(className + ": 同名 class 声明 >1 处（类头归属歧义，fail-closed 人工修复）");
        }
        String header = classHeader(code, classIdx, className).replaceAll("\\s+", " ");
        String modifiers = header.substring(0, header.indexOf("class "));
        if (modifiers.contains("abstract")) {
            return false;
        }
        return header.contains("implements WhaleRule") || header.contains("extends AbstractDmlRule");
    }

    /** 类头＝从所属语句起点（前一个 {@code ; } { } 之后）到 class 名之后第一个 '{'（不含）；'{@code '{' 缺失 fail-closed。 */
    private static String classHeader(String code, int classIdx, String className) {
        int brace = code.indexOf('{', classIdx);
        if (brace < 0) {
            throw new AssertionError(className + ": 类声明后未找到 '{'（类头截取失效，fail-closed）");
        }
        int start = Math.max(Math.max(code.lastIndexOf(';', classIdx), code.lastIndexOf('}', classIdx)),
                code.lastIndexOf('{', classIdx)) + 1;
        return code.substring(start, brace);
    }

    /**
     * AST 注册表侧（REQ-02，Fork 1=B 文本机制）：WhaleRules.DEFAULT_RULES 的 asList 块内
     * 无参构造类名 → 读该类 ID 字面量归约（与磁盘侧同一 ID 归约，AC-02.2/02.8 语义等价）。
     * 逐元素整段校验「裸无参构造」：元素被链式/工厂包装时命中数与注册数会脱节（静默漏计），一律 fail-closed。
     */
    static Set<String> extractAstRuleIds(String whaleRulesSource, Path rulesDir) throws IOException {
        int startAnchorCount = countOccurrences(whaleRulesSource, AST_START_ANCHOR);
        if (startAnchorCount != 1) {
            throw new AssertionError("WhaleRules: DEFAULT_RULES 列表起锚 '" + AST_START_ANCHOR + "' 须恰 1 处，实为 "
                    + startAnchorCount + " 处（多列表块归属歧义，fail-closed 人工修复）");
        }
        int start = whaleRulesSource.indexOf(AST_START_ANCHOR);
        int blockStart = start + AST_START_ANCHOR.length();
        int end = whaleRulesSource.indexOf(AST_STOP_ANCHOR, blockStart);
        if (end < 0) {
            throw new AssertionError("WhaleRules: asList 列表未闭合（止锚 '" + AST_STOP_ANCHOR + "' 缺失，fail-closed）");
        }
        String block = whaleRulesSource.substring(blockStart, end);
        assertAsListBlockUnambiguous(block);
        if (countRegex(AST_ELEMENT, block) == 0) {
            throw new AssertionError("WhaleRules: asList 块无参构造 0 命中（fail-closed，提取契约破坏?）");
        }
        Set<String> ids = new TreeSet<>();
        for (String element : block.split(",", -1)) {
            String trimmed = element.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            Matcher m = AST_ELEMENT.matcher(trimmed);
            if (!m.matches()) {
                throw new AssertionError("WhaleRules: asList 元素非『裸无参构造』形态: " + trimmed
                        + "（链式包装/静态工厂会让注册数与命中数脱节，fail-closed 人工修复解析器）");
            }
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
        return ids;
    }

    /** asList 块内歧义 fail-closed（AC-02.8）：注释 / 嵌套 asList / 嵌套括号 → 结构歧义，人工修复解析器。 */
    private static void assertAsListBlockUnambiguous(String block) {
        if (block.contains("//") || block.contains("/*")) {
            throw new AssertionError("WhaleRules: asList 块含注释，结构歧义（fail-closed，人工修复解析器）");
        }
        if (block.contains("asList(")) {
            throw new AssertionError("WhaleRules: asList 块含嵌套 asList，结构歧义（fail-closed，人工修复解析器）");
        }
        if (block.contains("))")) {
            throw new AssertionError("WhaleRules: asList 块含嵌套括号，首个 '));' 非真列表尾（提前截断歧义，"
                    + "fail-closed，人工修复解析器）");
        }
    }

    /**
     * ID 字面量提取（AC-02.2）：恰 1 处 {@code [public] static final String ID = "WHxxx";} → group(1)；
     * 0 处 / &gt;1 处 / 非字面量初始化器 → fail-closed 点名 className。匹配前先剥注释，
     * 故注释内伪声明（含顶格块注释）不取，字符串与代码保留原文。
     */
    static String extractIdLiteral(String classSource, String className) {
        Matcher m = ID_LITERAL.matcher(stripComments(classSource));
        if (!m.find()) {
            throw new AssertionError(className + ": 找不到 ID 字面量常量（命名契约或提取契约失效，fail-closed）");
        }
        String id = m.group(1);
        if (m.find()) {
            throw new AssertionError(className + ": ID 常量重复声明（>1 处，fail-closed）");
        }
        return id;
    }

    // ------------------------------------------------------------------
    // REQ-03：默认级别侧 + 计划级侧
    // ------------------------------------------------------------------

    /**
     * 默认级别侧（REQ-03，AC-03.6）：从 RuleConfigLoader 源文本提取 ID → ViolationLevel 常量名。
     * 锚＝独占行字段声明 {@code ... DEFAULT_RULE_LEVELS;} → 紧邻唯一 static 块（括号计数定位）→ 块内 m.put
     * → 块后 {@code DEFAULT_RULE_LEVELS = Collections.unmodifiableMap} 赋值锚。各失效分支 fail-closed。
     * 全程在遮蔽后的等长文本上定位：注释与字面量里的花括号不参与括号计数，伪 m.put 不被提取（否则取错块＝假绿）。
     */
    static Map<String, String> extractDefaultRuleLevels(String src) {
        String code = maskBracesAndComments(src);
        int declStart = findFieldDeclStart(code, DEFAULT_LEVELS_FIELD);
        if (declStart < 0) {
            throw new AssertionError("DEFAULT_RULE_LEVELS 字段声明锚误定位（须独占行字段声明，注释/引用/赋值不计，fail-closed）");
        }
        int declLineEnd = endOfLine(code, declStart);
        if (countOccurrences(code, STATIC_BLOCK_ANCHOR) != 1) {
            throw new AssertionError("DEFAULT_RULE_LEVELS static 块定位歧义（全文 static 块须恰 1 处，fail-closed 人工修复）");
        }
        int staticStart = code.indexOf(STATIC_BLOCK_ANCHOR, declLineEnd);
        if (staticStart < 0) {
            throw new AssertionError("DEFAULT_RULE_LEVELS static 块定位歧义（声明锚之后未找到 static 块，fail-closed）");
        }
        if (!code.substring(declLineEnd, staticStart).trim().isEmpty()) {
            throw new AssertionError("DEFAULT_RULE_LEVELS 块前新增代码（声明与 static 块之间仅允许空白/注释，fail-closed）");
        }
        int braceIdx = staticStart + STATIC_BLOCK_ANCHOR.length() - 1;
        int blockEnd = findBlockEnd(code, braceIdx);
        if (blockEnd < 0) {
            throw new AssertionError("DEFAULT_RULE_LEVELS static 块未闭合（括号计数失败，fail-closed）");
        }
        String block = code.substring(braceIdx + 1, blockEnd);
        if (!block.contains(DEFAULT_LEVELS_FIELD + " = Collections.unmodifiableMap")) {
            throw new AssertionError("DEFAULT_RULE_LEVELS 赋值锚缺失（static 块末须含 unmodifiableMap 赋值，fail-closed）");
        }
        return parsePutEntries(block);
    }

    /** static 块内 m.put 解析：键数与字面量命中数不符 / 重复键 / 0 条 → fail-closed。返回 ID → 级别常量名。 */
    private static Map<String, String> parsePutEntries(String block) {
        int putCount = countOccurrences(block, "m.put(");
        Map<String, String> levels = new TreeMap<>();
        Matcher m = PUT_ENTRY.matcher(block);
        while (m.find()) {
            if (levels.put(m.group(1), m.group(2)) != null) {
                throw new AssertionError("DEFAULT_RULE_LEVELS 重复键: " + m.group(1) + "（同一 ID 两次 m.put，fail-closed）");
            }
        }
        if (levels.size() != putCount) {
            throw new AssertionError("DEFAULT_RULE_LEVELS 结构歧义（m.put 行数 " + putCount + " ≠ 字面量命中数 "
                    + levels.size() + "，存在非字面量键/值，fail-closed）");
        }
        if (levels.isEmpty()) {
            throw new AssertionError("DEFAULT_RULE_LEVELS static 块 0 条 m.put（fail-closed，级别提取契约破坏?）");
        }
        return levels;
    }

    /**
     * 计划级侧（REQ-03，AC-03.3）：枚举 explain 包全部 *.java，取每个 {@code static final String RULE_ID = "WHxxx";}
     * 字面量常量（含同文件多常量/嵌套类）。声明存在但非字面量 / 0 个 ID → fail-closed。不硬编码 WH009。
     */
    static Set<String> extractPlanRuleIds(Path explainDir) throws IOException {
        if (!Files.isDirectory(explainDir)) {
            throw new AssertionError("explain 目录不存在或不是目录: " + explainDir + "（fail-closed，不跳过）");
        }
        List<Path> entries;
        try (Stream<Path> list = Files.list(explainDir)) {
            entries = list.sorted().collect(Collectors.toList());
        }
        assertFlatPackage(entries, explainDir, "explain");
        int javaCount = 0;
        Set<String> ids = new TreeSet<>();
        for (Path f : entries) {
            if (!f.toString().endsWith(".java")) {
                continue;
            }
            javaCount++;
            String src = stripComments(readText(f));
            String className = f.getFileName().toString();
            int literalCount = countRegexLiteral(src);
            Matcher lit = PLAN_RULE_ID_LITERAL.matcher(src);
            while (lit.find()) {
                if (!ids.add(lit.group(1))) {
                    throw new AssertionError("计划级 RULE_ID 重复: " + lit.group(1) + "（类 " + className + "，fail-closed）");
                }
            }
            int decls = countPlanRuleIdDecls(src);
            if (decls > literalCount) {
                throw new AssertionError(className + ": RULE_ID 非字面量，改契约（存在 String RULE_ID 声明但无 WHxxx 字面量，fail-closed）");
            }
        }
        if (javaCount == 0) {
            throw new AssertionError("explain 目录 " + explainDir + " 下 0 个 .java（fail-closed）");
        }
        if (ids.isEmpty()) {
            throw new AssertionError("计划级侧 0 个 RULE_ID（explain 包，fail-closed，E7 契约失效?）");
        }
        return ids;
    }

    /** 同文本内 PLAN_RULE_ID_LITERAL 字面量命中数（每次新建 matcher，避免游标复用）。 */
    private static int countRegexLiteral(String src) {
        return countRegex(PLAN_RULE_ID_LITERAL, src);
    }

    /**
     * 声明计数：只认「修饰符序列（必含 static）+ String RULE_ID」的行首字段形态。
     * 方法形参/局部变量/字符串里的同名伪形不计——否则合法文件会被判成「非字面量」（走查 FC-MAJ-02）。
     * 行首 token 校验用 split 实现，避免把连续空白量词堆进正则触发 REDOS 告警。
     */
    private static int countPlanRuleIdDecls(String src) {
        int count = 0;
        for (String line : src.split("\n", -1)) {
            if (isPlanRuleIdDeclLine(line)) {
                count++;
            }
        }
        return count;
    }

    private static boolean isPlanRuleIdDeclLine(String line) {
        String trimmed = line.trim();
        Matcher word = PLAN_RULE_ID_WORD.matcher(trimmed);
        if (!word.find()) {
            return false;
        }
        String prefix = trimmed.substring(0, word.start()).trim();
        if (prefix.isEmpty()) {
            return false;
        }
        for (String token : prefix.split("[ \t]+")) {
            if (!"public".equals(token) && !"private".equals(token) && !"protected".equals(token)
                    && !"final".equals(token) && !"static".equals(token)) {
                return false;
            }
        }
        return prefix.contains("static");
    }

    // ------------------------------------------------------------------
    // REQ-04：共享规范化 + 文档表侧
    // ------------------------------------------------------------------

    /**
     * 规范化 ID（REQ-04/05/06 共享）：去 markdown 强调反引号/星号 → 去成对括号（含内容）
     * → trim → 取首 token。括号内容整体丢弃（如「WH009（计划级）」→ WH009）。
     */
    static String normalizeId(String raw) {
        String s = raw.replace("`", "").replace("*", "");
        s = stripParenthetical(s);
        return firstToken(s.trim());
    }

    /** 规范化级别（REQ-04/05/06 共享）：与 normalizeId 同源清洗后小写（ERROR/off → error/off）。 */
    static String normalizeLevel(String raw) {
        return normalizeId(raw).toLowerCase(Locale.ROOT);
    }

    /**
     * 文档规则表侧（REQ-04）：锚点恰 1 处（否则 fail-closed 点名 label+anchor）→ 锚后区域逐行，
     * 首个非表格行截断；跳过分隔行与表头行；数据行 3 列，列1 规范化后须 WH[0-9]{3}，
     * 列3 规范化后须 ∈ KNOWN_LEVELS；重复 ID / 0 数据行 fail-closed。返回 ID → 规范化级别。
     */
    static Map<String, String> extractDocTable(String docText, String anchor, String label) {
        int anchorCount = countOccurrences(docText, anchor);
        if (anchorCount != 1) {
            throw new AssertionError(label + ": 内容锚须恰 1 处，实为 " + anchorCount + "（锚 \"" + anchor
                    + "\"，fail-closed）");
        }
        String region = docText.substring(docText.indexOf(anchor) + anchor.length());
        Map<String, String> result = new TreeMap<>();
        boolean started = false;
        for (String line : region.split("\n", -1)) {
            String trimmed = line.trim();
            if (!trimmed.startsWith("|")) {
                if (started) {
                    break;
                }
                continue;
            }
            started = true;
            if (isSeparatorRow(trimmed) || isHeaderRow(trimmed)) {
                continue;
            }
            String[] idLevel = parseDataRow(trimmed, label);
            if (result.put(idLevel[0], idLevel[1]) != null) {
                throw new AssertionError(label + ": 文档表重复 ID: " + idLevel[0] + "（fail-closed）");
            }
        }
        if (result.isEmpty()) {
            throw new AssertionError(label + ": 文档表 0 数据行（锚 \"" + anchor + "\" 后无 ID 表体，fail-closed）");
        }
        return result;
    }

    /** 数据行解析：列数≠3 / 列1 非 WH id / 列3 未知级别 token 均 fail-closed 点名 label+原始行。 */
    private static String[] parseDataRow(String line, String label) {
        String[] cols = dataColumns(line);
        if (cols == null) {
            throw new AssertionError(label + ": 文档表数据行列数≠3（行 \"" + line + "\"，fail-closed）");
        }
        String id = normalizeId(cols[0]);
        if (!WH_ID.matcher(id).matches()) {
            throw new AssertionError(label + ": 文档表非 ID 数据行列1 \"" + cols[0] + "\"（规范化后 " + id
                    + " 不符 WH[0-9]{3}，fail-closed）");
        }
        String level = normalizeLevel(cols[2]);
        if (!KNOWN_LEVELS.contains(level)) {
            throw new AssertionError(label + ": 文档表列3 未知 token \"" + cols[2] + "\"（规范化后 " + level
                    + " ∉ " + KNOWN_LEVELS + "，fail-closed）");
        }
        return new String[] {id, level};
    }

    /** 表格行拆 3 列（去首尾竖线后 split）；列数≠3 返回 null 交调用方 fail-closed。 */
    private static String[] dataColumns(String line) {
        String body = line;
        if (body.startsWith("|")) {
            body = body.substring(1);
        }
        if (body.endsWith("|")) {
            body = body.substring(0, body.length() - 1);
        }
        String[] cols = body.split("\\|", -1);
        if (cols.length != 3) {
            return null;
        }
        for (int i = 0; i < cols.length; i++) {
            cols[i] = cols[i].trim();
        }
        return cols;
    }

    /** markdown 分隔行：仅由 -、:、|、空白构成且至少含一个 -。 */
    private static boolean isSeparatorRow(String line) {
        boolean hasDash = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '-') {
                hasDash = true;
            } else if (c != ':' && c != '|' && !Character.isWhitespace(c)) {
                return false;
            }
        }
        return hasDash;
    }

    /** 表头行：3 列且列1 规范化后为「规则」。 */
    private static boolean isHeaderRow(String line) {
        String[] cols = dataColumns(line);
        return cols != null && "规则".equals(normalizeId(cols[0]));
    }

    /** 迭代删除最内层之外的成对括号及其内容；未闭合括号保留原文（下游 ID/级别校验会 fail-closed）。 */
    private static String stripParenthetical(String s) {
        String out = s;
        while (true) {
            int open = earliestIndex(out, 0, '（', '(');
            if (open < 0) {
                return out;
            }
            int close = earliestIndex(out, open + 1, '）', ')');
            if (close < 0) {
                return out;
            }
            out = out.substring(0, open) + out.substring(close + 1);
        }
    }

    /** 自 from 起 a、b 两字符的更早出现下标；均无返回 -1。 */
    private static int earliestIndex(String s, int from, char a, char b) {
        int ia = s.indexOf(a, from);
        int ib = s.indexOf(b, from);
        if (ia < 0) {
            return ib;
        }
        if (ib < 0) {
            return ia;
        }
        return Math.min(ia, ib);
    }

    /** 首个空白前的 token；无空白返回整串。 */
    private static String firstToken(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (Character.isWhitespace(s.charAt(i))) {
                return s.substring(0, i);
            }
        }
        return s;
    }

    // ------------------------------------------------------------------
    // REQ-05：README 侧 / REQ-06：配置示例侧
    // ------------------------------------------------------------------

    /** README 散文条数短语（AC-05.1）：阿拉伯数字+空格+条规则；中文数字/「每条规则」不命中。 */
    private static final Pattern README_COUNT = Pattern.compile("([0-9]+) 条规则");

    private static final String MVP_SENTENCE_ANCHOR = "MVP 规则默认级别：";
    private static final String RULE_STEM = "whale.audit.rule";
    private static final String RULE_KEY_CANONICAL = "whale.audit.rule.";
    private static final String FIX_KEY_VALUE = "修复：改为 键=值，等号两侧无空格/无引号/无续行";

    /**
     * README 条数（REQ-05，AC-05.1）：全文匹配 {@code ([0-9]+) 条规则}，恰 1 处才解析；
     * 0 或 &gt;1 fail-closed 列出所有起始下标 + 代码块提示（不排除代码块/注释＝安全口径）。
     */
    static int extractReadmeRuleCount(String readmeText) {
        Matcher m = README_COUNT.matcher(readmeText);
        String digits = null;
        int hits = 0;
        StringBuilder positions = new StringBuilder();
        while (m.find()) {
            hits++;
            positions.append(m.start()).append(' ');
            if (digits == null) {
                digits = m.group(1);
            }
        }
        if (hits != 1) {
            throw new AssertionError("README: 条数短语须保持恰一处「[0-9]+ 条规则」，实为 " + hits
                    + " 处（起始下标 " + positions.toString().trim() + "；命中若位于代码块内同样计入，fail-closed）");
        }
        return Integer.parseInt(digits);
    }

    /**
     * README「MVP 规则默认级别」句（REQ-05，AC-05.2）：句锚恰 1 处 → 锚后至首个 {@code 。} 止；
     * 句号前遇换行（跨行折行）fail-closed；按 {@code 、} split，每元素剥括注后须 {@code WH[0-9]{3}=<level>}。
     */
    static Map<String, String> extractReadmeMvpLevels(String readmeText) {
        int anchorCount = countOccurrences(readmeText, MVP_SENTENCE_ANCHOR);
        if (anchorCount != 1) {
            throw new AssertionError("README: 句锚「" + MVP_SENTENCE_ANCHOR + "」须恰 1 处，实为 " + anchorCount
                    + " 处（fail-closed）");
        }
        int start = readmeText.indexOf(MVP_SENTENCE_ANCHOR) + MVP_SENTENCE_ANCHOR.length();
        int stop = readmeText.indexOf('。', start);
        if (stop < 0) {
            throw new AssertionError("README: MVP 句缺中文句末句号「。」（锚后须单行成句并以「。」收束；"
                    + "改用英文句号或整句缺失均视为契约破坏，fail-closed）");
        }
        int newline = readmeText.indexOf('\n', start);
        if (newline >= 0 && newline < stop) {
            throw new AssertionError("README: MVP 句须单行不折行（句号之前遇到换行，fail-closed）");
        }
        Map<String, String> levels = new TreeMap<>();
        for (String element : readmeText.substring(start, stop).split("、", -1)) {
            putMvpEntry(levels, element);
        }
        if (levels.isEmpty()) {
            throw new AssertionError("README: MVP 句 0 元素（锚与句号之间无 WH[0-9]{3}=级别 条目，fail-closed）");
        }
        return levels;
    }

    /** MVP 句单元素：去 markdown 强调与括注后须 ID=级别；空元素跳过，未知级别/重复 ID fail-closed。 */
    private static void putMvpEntry(Map<String, String> levels, String element) {
        String cleaned = stripParenthetical(element.replace("`", "").replace("*", "")).trim();
        if (cleaned.isEmpty()) {
            return;
        }
        int eq = cleaned.indexOf('=');
        if (eq < 0) {
            throw new AssertionError("README: MVP 句元素须形如 WH[0-9]{3}=<level>，实为 \"" + element
                    + "\"（fail-closed）");
        }
        String id = normalizeId(cleaned.substring(0, eq));
        if (!WH_ID.matcher(id).matches()) {
            throw new AssertionError("README: MVP 句元素 ID 不符 WH[0-9]{3}: \"" + element + "\"（规范化后 " + id + "）");
        }
        String level = normalizeLevel(cleaned.substring(eq + 1));
        if (!KNOWN_LEVELS.contains(level)) {
            throw new AssertionError("README: MVP 句级别未知 token \"" + element + "\"（规范化后 " + level + " ∉ "
                    + KNOWN_LEVELS + "，fail-closed）");
        }
        if (levels.put(id, level) != null) {
            throw new AssertionError("README: MVP 句重复 ID: " + id + "（fail-closed）");
        }
    }

    /**
     * 配置示例规则 ID（REQ-06，AC-06.1/06.2/06.5）：逐行剥行首注释标记后须含词干 {@code whale.audit.rule}；
     * 只对键位置含 WH[0-9]{3} 的行施 canonical；该份 0 ID fail-closed 点名 label。
     */
    static Set<String> extractPropertiesRuleIds(String propsText, String label) {
        Set<String> ids = new TreeSet<>();
        for (String rawLine : propsText.split("\n", -1)) {
            String line = stripCommentMarker(rawLine.replace("\r", "").trim());
            if (line.contains(RULE_STEM)) {
                addRuleKeyId(ids, line, label);
            }
        }
        if (ids.isEmpty()) {
            throw new AssertionError(label + ": 0 个规则 ID（未找到 " + RULE_KEY_CANONICAL
                    + "WHxxx.<property>=值 示例行，fail-closed）");
        }
        return ids;
    }

    /** 行首注释标记逐层剥离（Java Properties 的 {@code #}、{@code ##} 与 {@code !} 均与生效行同形提取，E11 形态不对称）。 */
    private static String stripCommentMarker(String line) {
        String out = line;
        while (out.startsWith("#") || out.startsWith("!")) {
            out = out.substring(1).trim();
        }
        return out;
    }

    /** 键值切分后只对键含 WH[0-9]{3} 的行施 canonical；含词干的散文注释（无 {@code =} 或键无 ID）忽略。 */
    private static void addRuleKeyId(Set<String> ids, String line, String label) {
        int eq = line.indexOf('=');
        String key = eq < 0 ? null : line.substring(0, eq).trim();
        if (key == null || !WH_ID.matcher(key).find()) {
            return;
        }
        assertCanonicalKey(key, label);
        assertCanonicalValue(line, eq, label);
        ids.add(ruleIdOfKey(key));
    }

    /** 键侧 canonical：单数前缀 + WH[0-9]{3} + "." + 非空 property（复数 rules. 必被拒）。 */
    private static void assertCanonicalKey(String key, String label) {
        if (!key.startsWith(RULE_KEY_CANONICAL)) {
            throw new AssertionError(label + ": 键前缀不符（须单数 " + RULE_KEY_CANONICAL + "，实为 \"" + key
                    + "\"）；" + FIX_KEY_VALUE);
        }
        String rest = key.substring(RULE_KEY_CANONICAL.length());
        int dot = rest.indexOf('.');
        if (dot <= 0 || dot == rest.length() - 1) {
            throw new AssertionError(label + ": 键结构不符（须 " + RULE_KEY_CANONICAL + "ID.property，ID 后须有 .property，"
                    + "实为 \"" + rest + "\"）；" + FIX_KEY_VALUE);
        }
        if (!WH_ID.matcher(rest.substring(0, dot)).matches()) {
            throw new AssertionError(label + ": 键 ID 不符 WH[0-9]{3}: \"" + rest.substring(0, dot) + "\"");
        }
    }

    /** 值侧 canonical：恰一个 {@code =} 且两侧无空白、键值无引号、无续行、值去空白非空。 */
    private static void assertCanonicalValue(String line, int eq, String label) {
        boolean spaced = eq == 0 || eq == line.length() - 1
                || Character.isWhitespace(line.charAt(eq - 1)) || Character.isWhitespace(line.charAt(eq + 1));
        if (line.indexOf('=', eq + 1) >= 0 || spaced) {
            throw new AssertionError(label + ": 等号两侧无空格且须恰一个等号（行 \"" + line + "\"）；" + FIX_KEY_VALUE);
        }
        if (line.indexOf('"') >= 0 || line.indexOf('\'') >= 0) {
            throw new AssertionError(label + ": 键值无引号（行 \"" + line + "\"）；" + FIX_KEY_VALUE);
        }
        if (line.endsWith("\\")) {
            throw new AssertionError(label + ": 键值无续行（行 \"" + line + "\" 以反斜杠结尾）；" + FIX_KEY_VALUE);
        }
        if (line.substring(eq + 1).trim().isEmpty()) {
            throw new AssertionError(label + ": 值不得为空（行 \"" + line + "\"）；" + FIX_KEY_VALUE);
        }
    }

    /** 已 canonical 的键取 ID 段（前缀之后、首个 {@code .} 之前）。 */
    private static String ruleIdOfKey(String key) {
        String rest = key.substring(RULE_KEY_CANONICAL.length());
        return rest.substring(0, rest.indexOf('.'));
    }

    // ------------------------------------------------------------------
    // 共享文本辅助（indexOf/substring，禁回溯正则）
    // ------------------------------------------------------------------

    /** name 首次出现在「独占行字段声明」的行首下标；该行 trim 后以 name+";" 结尾且非注释行；否则顺延找下一处；无命中返回 -1。 */
    private static int findFieldDeclStart(String src, String name) {
        int searchFrom = 0;
        while (true) {
            int hit = src.indexOf(name, searchFrom);
            if (hit < 0) {
                return -1;
            }
            int lineStart = src.lastIndexOf('\n', hit) + 1;
            int lineEnd = endOfLine(src, hit);
            String trimmed = src.substring(lineStart, lineEnd).trim();
            boolean isFieldDecl = trimmed.endsWith(name + ";")
                    && !trimmed.startsWith("//") && !trimmed.startsWith("*") && !trimmed.startsWith("/*");
            if (isFieldDecl) {
                return lineStart;
            }
            searchFrom = hit + name.length();
        }
    }

    /** idx 所在行的行尾下标（指向 '\n' 或文末）。 */
    private static int endOfLine(String src, int idx) {
        int nl = src.indexOf('\n', idx);
        return nl < 0 ? src.length() : nl;
    }

    /** 从 openBraceIdx（指向 '{'）括号计数找匹配 '}' 下标；不平衡返回 -1。 */
    private static int findBlockEnd(String src, int openBraceIdx) {
        int depth = 0;
        for (int i = openBraceIdx; i < src.length(); i++) {
            char c = src.charAt(i);
            if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0) {
                    return i;
                }
            }
        }
        return -1;
    }

    /**
     * 索引保形遮蔽：注释体整段、以及字符串/字符字面量内部的花括号替换为空格（换行与长度不变）。
     * 只遮蔽花括号而保留字面量其余内容，是因为 m.put 的键本身就在字面量里，不能被抹平。
     */
    static String maskBracesAndComments(String src) {
        StringBuilder out = new StringBuilder(src);
        int i = 0;
        int n = src.length();
        while (i < n) {
            if (src.startsWith("//", i)) {
                i = blankRange(out, i, skipLineComment(src, i));
            } else if (src.startsWith("/*", i)) {
                i = blankRange(out, i, skipBlockComment(src, i));
            } else if (src.charAt(i) == '"' || src.charAt(i) == '\'') {
                i = maskBracesInLiteral(out, i);
            } else {
                i++;
            }
        }
        return out.toString();
    }

    /** 遮蔽一个字面量内部的花括号，正确处理反斜杠转义；返回闭引号之后的下标。 */
    private static int maskBracesInLiteral(StringBuilder out, int openQuote) {
        char quote = out.charAt(openQuote);
        int i = openQuote + 1;
        while (i < out.length()) {
            char c = out.charAt(i);
            if (c == '\\') {
                i += 2;
            } else if (c == quote) {
                return i + 1;
            } else {
                if (c == '{' || c == '}') {
                    out.setCharAt(i, ' ');
                }
                i++;
            }
        }
        return i;
    }

    /** [from, to) 内非换行字符置为空格，返回 to（保持下标与行号对齐）。 */
    private static int blankRange(StringBuilder out, int from, int to) {
        for (int i = from; i < to; i++) {
            if (out.charAt(i) != '\n') {
                out.setCharAt(i, ' ');
            }
        }
        return to;
    }

    /**
     * 去注释（// 行注释、/* 块注释）后的文本，用于「声明与 static 块之间仅空白/注释」校验。
     * 字面量感知的必要性：源码里的 {@code "http://x"} 或 {@code "a/*b"} 含注释起始标记，若不按字面量整体
     * 保留就会把其后的真实 ID 声明一并吞掉（假红），或恰好吞掉重复声明（假绿）。
     */
    private static String stripComments(String text) {
        StringBuilder out = new StringBuilder();
        int i = 0;
        int n = text.length();
        while (i < n) {
            char c = text.charAt(i);
            if (c == '"' || c == '\'') {
                i = copyLiteral(out, text, i);
            } else if (text.startsWith("//", i)) {
                i = skipLineComment(text, i);
            } else if (text.startsWith("/*", i)) {
                i = skipBlockComment(text, i);
            } else {
                out.append(c);
                i++;
            }
        }
        return out.toString();
    }

    /** 原样拷贝一段字符串/字符字面量（含首尾引号与转义对）；未闭合则拷到文本末尾。返回下一位置。 */
    private static int copyLiteral(StringBuilder out, String text, int openQuote) {
        char quote = text.charAt(openQuote);
        out.append(quote);
        int i = openQuote + 1;
        while (i < text.length()) {
            char c = text.charAt(i);
            out.append(c);
            i++;
            if (c == '\\' && i < text.length()) {
                out.append(text.charAt(i));
                i++;
            } else if (c == quote) {
                return i;
            }
        }
        return i;
    }

    /** 返回行注释结束处（换行符位置，保留换行）。 */
    private static int skipLineComment(String text, int start) {
        int nl = text.indexOf('\n', start);
        return nl < 0 ? text.length() : nl;
    }

    /** 返回块注释结束处的下一位置（跳过闭合星斜）。 */
    private static int skipBlockComment(String text, int start) {
        int close = text.indexOf("*/", start + 2);
        return close < 0 ? text.length() : close + 2;
    }

    private static int countOccurrences(String src, String sub) {
        int count = 0;
        int idx = 0;
        while ((idx = src.indexOf(sub, idx)) >= 0) {
            count++;
            idx += sub.length();
        }
        return count;
    }

    private static int countRegex(Pattern p, String src) {
        Matcher m = p.matcher(src);
        int count = 0;
        while (m.find()) {
            count++;
        }
        return count;
    }
}
