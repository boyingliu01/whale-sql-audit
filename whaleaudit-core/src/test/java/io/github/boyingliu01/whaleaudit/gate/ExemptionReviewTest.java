package io.github.boyingliu01.whaleaudit.gate;

import io.github.boyingliu01.whaleaudit.gate.ExemptionsParser.Exemption;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;

/**
 * 豁免复核元测试（REQ-2 / AC-2.2 ~ AC-2.5，跨模块门禁，仅测试源码）。
 *
 * <p>双向核对 exemptions.yaml 与全仓 .java 源码中的静态检查豁免标记：</p>
 * <ul>
 *   <li>穷尽标记集三类：① 注释 NOPMD（rule = 其后首个 token，缺 token 即失败）；
 *       ② @SuppressFBWarnings（rule = value 提取，覆盖简式 / FQN 前缀 / 跨行三形态）；
 *       ③ {@code -@cs[...]}（rule = 中括号内容）</li>
 *   <li>集外疑似形态（@SuppressWarnings / CHECKSTYLE OFF 两式）→ 失败并提示扩展标记集
 *       （fail-closed 防漏报扩展点）；残余未知风险由 reviewBy 年度复核兜底</li>
 *   <li>匹配键 file+rule，同键按出现次数核对，双向校验含孤儿条目</li>
 *   <li>fail-closed：清单缺失 / 解析失败 / repo-root 解析失败 / 工作树与索引不一致均测试失败</li>
 *   <li>reviewBy==today 通过、today-1 失败（时钟以参数注入，便于测试）</li>
 * </ul>
 *
 * <p>自指排除：扫描集显式排除本测试源文件与 ExemptionsParserTest（两者包含标记字面量
 * 供断言/fixture 使用，非真实豁免），排除集与 status 检查共用。</p>
 */
@SuppressFBWarnings(value = "REDOS", justification = "固定模式无嵌套量词，匹配可信源码文本，无非线性回溯风险")
class ExemptionReviewTest {

    // ---------- 自指排除清单（含本测试自身；路径为仓库根相对、正斜杠） ----------

    private static final List<String> SELF_EXCLUDED = Arrays.asList(
            "whaleaudit-core/src/test/java/io/github/boyingliu01/whaleaudit/gate/ExemptionReviewTest.java",
            "whaleaudit-core/src/test/java/io/github/boyingliu01/whaleaudit/gate/ExemptionsParserTest.java");

    private static final String REGISTRY_RELATIVE =
            "whaleaudit-core/src/test/resources/exemptions.yaml";

    // ---------- 标记集正则（AC-2.2，穷尽三类 + EXTRA_SUSPECT 黑名单） ----------

    /** NOPMD：rule = 其后首个 token；group(1)==null 表示缺 token（失败）。前置 lookbehind 防误匹配词中 NOPMD。 */
    private static final Pattern NOPMD_WITH_RULE = Pattern.compile("(?<![A-Za-z0-9_$])NOPMD(?:\\s+([A-Za-z][A-Za-z0-9_]*))?");

    private static final Pattern SFB_ANNOTATION = Pattern.compile("@(?:(?:[A-Za-z0-9_]+\\.)*)SuppressFBWarnings\\b");

    /**
     * 整个注解（含括号实参）：先切出每个注解的实参文本，再逐个提取规则名。
     *
     * <p>支持单值与数组两种语法：{@code @SuppressFBWarnings("A")}、{@code @SuppressFBWarnings(value = "A")}、
     * {@code @SuppressFBWarnings(value = {"A", "B"})}。数组形态是 SpotBugs 注解的官方写法，
     * 当同一方法需要抑制多条规则时它是唯一合法表达（该注解不可重复），因此必须被登记机制识别，
     * 否则这类压制点会静默逃过双向核对。FQN 前缀与跨行（{@code \s} 含换行）均覆盖。</p>
     */
    private static final Pattern SFB_ANNOTATION_WITH_ARGS = Pattern.compile(
            "@(?:(?:[A-Za-z0-9_]+\\.)*)SuppressFBWarnings\\s*\\(([^)]*)\\)", Pattern.DOTALL);

    /**
     * 从注解实参中切出 value 部分：以第一个 {@code justification} 为界截断。
     *
     * <p>只保留 value 部分，避免把 {@code justification = "..."} 里的自然语言误当成规则名。
     * {@code justification} 恒位于 value 之后（SpotBugs 注解无位置约束时的约定写法）。</p>
     */
    private static final Pattern JUSTIFICATION_CUT = Pattern.compile("\\bjustification\\b");

    /** value 中的单个规则名（引号内的标识符） */
    private static final Pattern SFB_RULE_NAME = Pattern.compile("\"([A-Za-z0-9_.]+)\"");

    private static final Pattern CS_OCCURRENCE = Pattern.compile("-@cs\\[");
    private static final Pattern CS_VALUE = Pattern.compile("-@cs\\[([A-Za-z0-9_]+)\\]");

    /** 集外疑似形态黑名单：出现即失败，提示扩展标记集。附可操作的分流指引。 */
    private static final Object[][] EXTRA_SUSPECT = {
            {"@SuppressWarnings\\b",
                    "本仓 XP-Gate Java 门禁经 p3c-pmd 运行 PMD 6，默认启用 @SuppressWarnings 抑制识别，"
                    + "其出现可能掩盖未登记的静态检查豁免。"
                    + "处理：① 改用已登记的三类标记（NOPMD/@SuppressFBWarnings/-@cs）或消除告警根源；"
                    + "② 确属 javac 编译告警用途且无法避免时，登记到 ALLOWED_SUSPECT_LINES（附理由与复核时间）。"},
            {"CHECKSTYLE\\s*:\\s*OFF",
                    "CHECKSTYLE:OFF 是无差别抑制指令，请移除；确需按规则抑制请改用登记的 -@cs[Rule] 形态。"},
            {"CHECKSTYLE\\s*\\.\\s*OFF",
                    "CHECKSTYLE.OFF 是无差别抑制指令，请移除；确需按规则抑制请改用登记的 -@cs[Rule] 形态。"}
    };

    /**
     * EXTRA_SUSPECT 的显式登记槽（路径 ② 的落点）：
     * 键 = 相对路径(正斜杠) + "#" + 命中行 trim 后全文。整行精确匹配防止挪用；
     * 每条登记必须在 exemptions.yaml 无关、独立于豁免清单，行内注释附理由与复核时间，
     * 并在 code review 中单独说明。移除源码用法后应同步删除登记。
     */
    private static final java.util.Set<String> ALLOWED_SUSPECT_LINES =
            new java.util.HashSet<>(Arrays.asList(
                    // 唯一存量条目是 sanity 测试的 fixture（a/Allowed.java 为虚拟路径，验证登记槽可用）；
                    // 真实登记示例格式：
                    // "a/X.java#@SuppressWarnings(\"unchecked\") // 泛型数组构造无法避免，评审 #N，复核 2027-10-09"
                    "a/Allowed.java#@SuppressWarnings(\"unchecked\") // 泛型数组构造无法避免，评审 #N，复核 2027-10-09"
            ));

    // ---------- 匹配键 ----------

    // ---------- 主门禁测试 ----------

    @Test
    void registryMatchesSourceOccurrencesAndIsCurrent() throws Exception {
        Path repoRoot = resolveRepoRoot();
        requireWorkTreeConsistentWithIndex(repoRoot);

        Map<Key, Integer> actual = new HashMap<>();
        List<String> tracked = trackedJavaFiles(repoRoot);
        List<String> scanned = new ArrayList<>();
        for (String rel : tracked) {
            if (SELF_EXCLUDED.contains(rel)) {
                continue;
            }
            scanned.add(rel);
            String content = new String(
                    Files.readAllBytes(repoRoot.resolve(Paths.get(rel))), StandardCharsets.UTF_8);
            mergeAll(actual, scanSingleFile(rel, content));
        }
        assertThat(scanned).isNotEmpty();

        Path registry = repoRoot.resolve(Paths.get(REGISTRY_RELATIVE));
        List<Exemption> entries = ExemptionsParser.parse(registry);
        assertRegistryEntriesCurrent(entries, LocalDate.now());

        Map<Key, Integer> expected = new HashMap<>();
        for (Exemption e : entries) {
            mergeAll(expected, java.util.Collections.singletonMap(new Key(e.file(), e.rule()), 1));
        }
        assertBidirectionalMatch(expected, actual);
    }

    // ---------- 扫描核心（供主门禁与 sanity 共用，AC-2.2） ----------

    /**
     * 扫描单个 .java 文件内容，返回 (file, rule) → 出现次数。
     * 集外疑似形态 / 缺 rule token / 无法提取 rule 的注解形态一律抛异常（fail-closed）。
     */
    private static Map<Key, Integer> scanSingleFile(String relPath, String content) {
        Map<Key, Integer> counts = new HashMap<>();
        rejectExtraSuspectForms(relPath, content);
        scanNopmd(relPath, content, counts);
        scanSuppressFbWarnings(relPath, content, counts);
        scanCheckstyle(relPath, content, counts);
        return counts;
    }

    private static void rejectExtraSuspectForms(String relPath, String content) {
        for (Object[] suspect : EXTRA_SUSPECT) {
            Pattern suspectPattern = Pattern.compile((String) suspect[0]);
            Matcher m = suspectPattern.matcher(content);
            while (m.find()) {
                // 命中行若已在登记槽显式登记（整行精确匹配），放行
                int lineStart = content.lastIndexOf('\n', m.start()) + 1;
                int lineEnd = content.indexOf('\n', m.start());
                if (lineEnd < 0) {
                    lineEnd = content.length();
                }
                String hitLine = content.substring(lineStart, lineEnd).trim();
                if (ALLOWED_SUSPECT_LINES.contains(relPath + "#" + hitLine)) {
                    continue;
                }
                throw new AssertionError(relPath + " line " + lineAt(content, m.start())
                        + ": 发现标记集之外的疑似豁免形态 [" + suspect[0] + "] —— fail-closed。"
                        + suspect[1]);
            }
        }
    }

    private static void scanNopmd(String relPath, String content, Map<Key, Integer> counts) {
        Matcher nopmd = NOPMD_WITH_RULE.matcher(content);
        while (nopmd.find()) {
            String rule = nopmd.group(1);
            if (rule == null) {
                throw new AssertionError(relPath + " line " + lineAt(content, nopmd.start())
                        + ": NOPMD 缺少 rule token（规范：NOPMD 后必须跟 rule 名，否则无法登记）");
            }
            mergeAll(counts, java.util.Collections.singletonMap(new Key(relPath, rule), 1));
        }
    }

    private static void scanSuppressFbWarnings(String relPath, String content, Map<Key, Integer> counts) {
        Matcher sfbOcc = SFB_ANNOTATION.matcher(content);
        int occurrences = 0;
        while (sfbOcc.find()) {
            occurrences++;
        }
        // 逐个注解切出实参，再提取其中全部规则名（单值 / value= / 数组三种语法统一处理）
        Matcher sfbAnn = SFB_ANNOTATION_WITH_ARGS.matcher(content);
        int annotated = 0;
        while (sfbAnn.find()) {
            annotated++;
            String args = sfbAnn.group(1);
            // 只取 value 部分：以 justification 为界截断，避免自然语言里的引号被误当规则名
            Matcher cut = JUSTIFICATION_CUT.matcher(args);
            String valuePart = cut.find() ? args.substring(0, cut.start()) : args;
            Matcher nameM = SFB_RULE_NAME.matcher(valuePart);
            int found = 0;
            while (nameM.find()) {
                mergeAll(counts, java.util.Collections.singletonMap(new Key(relPath, nameM.group(1)), 1));
                found++;
            }
            if (found == 0) {
                throw new AssertionError(relPath + ": SuppressFBWarnings 的 value 中未找到 rule 名："
                        + valuePart.trim() + "（fail-closed）");
            }
        }
        if (occurrences != annotated) {
            throw new AssertionError(relPath + ": SuppressFBWarnings 出现 " + occurrences
                    + " 次但仅解析到 " + annotated + " 个带括号实参的注解"
                    + " —— 存在无法解析的注解形态，fail-closed");
        }
    }

    private static void scanCheckstyle(String relPath, String content, Map<Key, Integer> counts) {
        Matcher csOcc = CS_OCCURRENCE.matcher(content);
        int occurrences = 0;
        while (csOcc.find()) {
            occurrences++;
        }
        Matcher csVal = CS_VALUE.matcher(content);
        int values = 0;
        while (csVal.find()) {
            mergeAll(counts, java.util.Collections.singletonMap(new Key(relPath, csVal.group(1)), 1));
            values++;
        }
        if (occurrences != values) {
            throw new AssertionError(relPath + ": -@cs[ 出现 " + occurrences
                    + " 次但仅提取到 " + values + " 个 rule（仅支持单 rule 中括号形态），fail-closed");
        }
    }

    // ---------- 双向核对与有效期（AC-2.3 / AC-2.5） ----------

    private static void assertBidirectionalMatch(Map<Key, Integer> expected, Map<Key, Integer> actual) {
        List<String> problems = new ArrayList<>();
        List<Key> actualKeys = new ArrayList<>(actual.keySet());
        List<Key> expectedKeys = new ArrayList<>(expected.keySet());
        actualKeys.sort(null);
        expectedKeys.sort(null);
        for (Key k : actualKeys) {
            if (!expected.containsKey(k)) {
                problems.add("源码出现但未登记: " + k + " (出现 " + actual.get(k) + " 次)");
            }
        }
        for (Key k : expectedKeys) {
            if (!actual.containsKey(k)) {
                problems.add("孤儿条目（清单已登记但源码无此出现，请移除或复核）: " + k);
            } else if (!actual.get(k).equals(expected.get(k))) {
                problems.add("出现次数不符: " + k + " 清单=" + expected.get(k) + " 源码=" + actual.get(k));
            }
        }
        if (!problems.isEmpty()) {
            throw new AssertionError("exemptions.yaml 与源码豁免标记双向核对失败（匹配键 file+rule，按出现次数核对）:\n  "
                    + String.join("\n  ", problems));
        }
    }

    /** reviewBy==today 通过、更早已失败；reason 必须非空。today 由调用方注入（时钟可测）。 */
    private static void assertRegistryEntriesCurrent(List<Exemption> entries, LocalDate today) {
        List<String> problems = new ArrayList<>();
        for (Exemption e : entries) {
            if (e.reason() == null || e.reason().trim().isEmpty()) {
                problems.add("reason 为空: " + e.file() + " | rule=" + e.rule());
            }
            LocalDate reviewBy = LocalDate.parse(e.reviewBy());
            if (reviewBy.isBefore(today)) {
                problems.add("豁免已过复核期限（reviewBy " + e.reviewBy() + " < " + today + "）: "
                        + e.file() + " | rule=" + e.rule() + " —— 请复核后更新 reviewBy 或移除");
            }
        }
        if (!problems.isEmpty()) {
            throw new AssertionError("exemptions.yaml 复核期限/登记完整性检查失败:\n  "
                    + String.join("\n  ", problems));
        }
    }

    // ---------- repo-root / git 基础设施（AC-2.4 fail-closed） ----------

    /** 自当前工作目录向上查找同时含 whaleaudit-core 与 whaleaudit-demo 的祖先目录；找不到即失败。 */
    private static Path resolveRepoRoot() {
        return resolveRepoRootFrom(Paths.get(System.getProperty("user.dir")).toAbsolutePath());
    }

    private static Path resolveRepoRootFrom(Path start) {
        Path dir = start;
        while (dir != null) {
            if (Files.isDirectory(dir.resolve("whaleaudit-core"))
                    && Files.isDirectory(dir.resolve("whaleaudit-demo"))) {
                return dir;
            }
            dir = dir.getParent();
        }
        throw new AssertionError("repo-root 解析失败：自 " + start
                + " 向上未找到同时含 whaleaudit-core 与 whaleaudit-demo 的祖先目录 —— "
                + "本测试是跨模块元测试，模块拆分时必须显式失败而非静默失效");
    }

    /** 工作树与索引必须一致（防止半完成提交误判清零）；只看 Y 位（worktree 状态）。 */
    private static void requireWorkTreeConsistentWithIndex(Path repoRoot) throws Exception {
        String out = git(repoRoot, "-c", "core.quotepath=off", "status", "--porcelain", "--", "*.java");
        List<String> dirty = new ArrayList<>();
        for (String raw : out.split("\n")) {
            String line = raw.replace("\r", "");
            if (line.isEmpty() || line.length() < 4) {
                continue;
            }
            char worktreeStatus = line.charAt(1);
            if (worktreeStatus != ' ') {
                dirty.add(line);
            }
        }
        if (!dirty.isEmpty()) {
            throw new AssertionError("工作树与索引不一致（存在未暂存/未跟踪的 .java，扫描结果不可信）:\n  "
                    + String.join("\n  ", dirty));
        }
    }

    private static List<String> trackedJavaFiles(Path repoRoot) throws Exception {
        String out = git(repoRoot, "-c", "core.quotepath=off", "ls-files", "--", "*.java");
        List<String> files = new ArrayList<>();
        for (String raw : out.split("\n")) {
            String line = raw.replace("\r", "").trim();
            if (line.endsWith(".java")) {
                files.add(line);
            }
        }
        return files;
    }

    @SuppressFBWarnings(value = "COMMAND_INJECTION", justification = "固定 git 命令与仓库内路径，无外部输入")
    private static String git(Path dir, String... args) throws IOException, InterruptedException {
        String[] cmd = new String[args.length + 1];
        cmd[0] = "git";
        System.arraycopy(args, 0, cmd, 1, args.length);
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(dir.toFile());
        Process p = pb.start();
        String out = readAll(p.getInputStream());
        String err = readAll(p.getErrorStream());
        int code = p.waitFor();
        if (code != 0) {
            throw new AssertionError("git " + String.join(" ", args) + " 失败 (exit " + code + "): " + err);
        }
        return out;
    }

    private static String readAll(InputStream in) throws IOException {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) >= 0) {
            bos.write(buf, 0, n);
        }
        in.close();
        return new String(bos.toByteArray(), StandardCharsets.UTF_8);
    }

    private static void mergeAll(Map<Key, Integer> target, Map<Key, Integer> source) {
        for (Map.Entry<Key, Integer> e : source.entrySet()) {
            Integer old = target.get(e.getKey());
            target.put(e.getKey(), old == null ? e.getValue() : old + e.getValue());
        }
    }

    private static int lineAt(String content, int index) {
        int line = 1;
        for (int i = 0; i < index && i < content.length(); i++) {
            if (content.charAt(i) == '\n') {
                line++;
            }
        }
        return line;
    }

    // ---------- sanity / fail-closed 边界单测（AC-2.4 / AC-2.5；样本经 @TempDir 注入，不进被扫描源码） ----------

    /** 未登记标记样本：三类各一（字面量仅存在于本测试源文件——已被扫描集排除）。 */
    private enum UnregisteredMarker {
        NOPMD("// NOPMD SomeRule\n"),
        SPOTBUGS("@SuppressFBWarnings(value = \"SomeRule\", justification = \"t\")\n"),
        CHECKSTYLE("-@cs[SomeRule] keep\n");

        private final String snippet;

        UnregisteredMarker(String snippet) {
            this.snippet = snippet;
        }

        String snippet() {
            return snippet;
        }
    }

    // ---------- 嵌套类型（置于内层测试类之前以满足 InnerTypeLast） ----------

    private static final class Key implements Comparable<Key> {
        private final String file;
        private final String rule;

        private Key(String file, String rule) {
            this.file = file;
            this.rule = rule;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof Key)) {
                return false;
            }
            Key key = (Key) o;
            return file.equals(key.file) && rule.equals(key.rule);
        }

        @Override
        public int hashCode() {
            return Objects.hash(file, rule);
        }

        @Override
        public int compareTo(Key o) {
            int byFile = file.compareTo(o.file);
            return byFile != 0 ? byFile : rule.compareTo(o.rule);
        }

        @Override
        public String toString() {
            return file + " | rule=" + rule;
        }
    }

    @Nested
    class Sanity {

        @TempDir
        Path tempDir;

        private String writeSample(String name, String content) throws IOException {
            Path file = tempDir.resolve(name);
            Files.write(file, content.getBytes(StandardCharsets.UTF_8));
            return name;
        }

        @ParameterizedTest
        @EnumSource(UnregisteredMarker.class)
        void unregisteredMarkerFails(UnregisteredMarker marker) throws IOException {
            String rel = writeSample("Sample.java", "class Sample {\n" + marker.snippet() + "}\n");
            // 样本从 @TempDir 文件真实读回（AC-2.4：参数化 scan-root 注入未登记样本，非装饰性写入）
            String content = new String(
                    Files.readAllBytes(tempDir.resolve(rel)), StandardCharsets.UTF_8);
            Map<Key, Integer> actual = scanSingleFile(rel, content);
            Map<Key, Integer> expected = new HashMap<>();
            assertThatThrownBy(() -> assertBidirectionalMatch(expected, actual))
                    .isInstanceOf(AssertionError.class)
                    .hasMessageContaining("未登记")
                    .hasMessageContaining(rel);
        }

        @Test
        void registeredMarkerPassesPositiveControl() throws IOException {
            String rel = writeSample("Control.java",
                    "class Control {\n// NOPMD SomeRule\n}\n");
            Map<Key, Integer> actual = scanSingleFile(rel, "class Control {\n// NOPMD SomeRule\n}\n");
            Map<Key, Integer> expected = new HashMap<>();
            expected.put(new Key(rel, "SomeRule"), 1);
            assertBidirectionalMatch(expected, actual);
        }

        @Test
        void occurrenceCountMismatchFails() {
            Map<Key, Integer> actual = new HashMap<>();
            actual.put(new Key("a/X.java", "SomeRule"), 1);
            Map<Key, Integer> expected = new HashMap<>();
            expected.put(new Key("a/X.java", "SomeRule"), 2);
            assertThatThrownBy(() -> assertBidirectionalMatch(expected, actual))
                    .isInstanceOf(AssertionError.class)
                    .hasMessageContaining("出现次数不符");
        }

        @Test
        void orphanEntryFails() {
            Map<Key, Integer> actual = new HashMap<>();
            Map<Key, Integer> expected = new HashMap<>();
            expected.put(new Key("a/X.java", "GoneRule"), 1);
            assertThatThrownBy(() -> assertBidirectionalMatch(expected, actual))
                    .isInstanceOf(AssertionError.class)
                    .hasMessageContaining("孤儿条目");
        }

        @Test
        void bareNopmdWithoutRuleTokenFails() {
            assertThatThrownBy(() -> scanSingleFile("a/Bare.java", "// NOPMD\n"))
                    .isInstanceOf(AssertionError.class)
                    .hasMessageContaining("缺少 rule token");
        }

        @Test
        void extraSuspectFormFailsWithExtensionHint() {
            assertThatThrownBy(() -> scanSingleFile("a/Suspect.java",
                    "class Suspect { void f() { int x = 1; } } // @SuppressWarnings(\"all\")\n"))
                    .isInstanceOf(AssertionError.class)
                    .hasMessageContaining("fail-closed")
                    .hasMessageContaining("ALLOWED_SUSPECT_LINES");
        }

        @Test
        void allowedSuspectLineRegisteredPasses() {
            // 登记槽放行正例：整行精确匹配后不再失败
            String content = "class Allowed {\n"
                    + "    @SuppressWarnings(\"unchecked\") // 泛型数组构造无法避免，评审 #N，复核 2027-10-09\n"
                    + "}\n";
            Map<Key, Integer> actual = scanSingleFile("a/Allowed.java", content);
            assertThat(actual).isEmpty();
        }

        @Test
        void crossLineSuppressFbWarningsValueExtracted() {
            Map<Key, Integer> actual = scanSingleFile("a/Cross.java",
                    "@SuppressFBWarnings(value = \"SomeRule\",\n"
                    + "        justification = \"x\")\nclass Cross {\n}\n");
            assertThat(actual).containsOnlyKeys(new Key("a/Cross.java", "SomeRule"));
        }

        @Test
        void fqnSuppressFbWarningsValueExtracted() {
            Map<Key, Integer> actual = scanSingleFile("a/Fqn.java",
                    "@edu.umd.cs.findbugs.annotations.SuppressFBWarnings(value = \"SomeRule\",\n"
                    + "        justification = \"x\")\nclass Fqn {\n}\n");
            assertThat(actual).containsOnlyKeys(new Key("a/Fqn.java", "SomeRule"));
        }

        @Test
        void arrayValueSuppressFbWarningsCoversAllRules() {
            // 数组形态是 SpotBugs 注解在"一个方法抑制多条规则"时的唯一合法写法（注解不可重复），
            // 必须被完整登记，否则该压制点会静默逃过双向核对。
            Map<Key, Integer> actual = scanSingleFile("a/Arr.java",
                    "@SuppressFBWarnings(value = {\"A\", \"B\"}, justification = \"x\")\nclass Arr {\n}\n");
            assertThat(actual).containsOnlyKeys(new Key("a/Arr.java", "A"), new Key("a/Arr.java", "B"));
        }

        @Test
        void emptyArgsSuppressFbWarningsFailsClosed() {
            assertThatThrownBy(() -> scanSingleFile("a/Empty.java",
                    "@SuppressFBWarnings(value = {}, justification = \"x\")\nclass Empty {\n}\n"))
                    .isInstanceOf(AssertionError.class)
                    .hasMessageContaining("未找到 rule 名");
        }

        @Test
        void missingRegistryFileFailsClosed() {
            Path missing = tempDir.resolve("not-exists.yaml");
            assertThatThrownBy(() -> ExemptionsParser.parse(missing))
                    .isInstanceOf(IOException.class);
        }

        @Test
        void invalidRegistryContentFailsClosed() {
            assertThatThrownBy(() -> ExemptionsParser.parseString("\t- file: \"a.java\"\n"))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        void repoRootResolutionFailsOutsideProject() {
            assertThatThrownBy(() -> resolveRepoRootFrom(tempDir))
                    .isInstanceOf(AssertionError.class)
                    .hasMessageContaining("repo-root 解析失败");
        }

        @Test
        void reviewByTodayPasses() {
            LocalDate today = LocalDate.of(2027, 10, 9);
            List<Exemption> entries = ExemptionsParser.parseString(
                    "- file: \"a/X.java\"\n  rule: \"R\"\n  reason: \"ok\"\n  reviewBy: \"2027-10-09\"\n");
            assertRegistryEntriesCurrent(entries, today); // == today 通过，不抛
        }

        @Test
        void reviewByYesterdayFails() {
            LocalDate today = LocalDate.of(2027, 10, 9);
            List<Exemption> entries = ExemptionsParser.parseString(
                    "- file: \"a/X.java\"\n  rule: \"R\"\n  reason: \"ok\"\n  reviewBy: \"2027-10-08\"\n");
            assertThatThrownBy(() -> assertRegistryEntriesCurrent(entries, today))
                    .isInstanceOf(AssertionError.class)
                    .hasMessageContaining("复核期限");
        }

        @Test
        void blankReasonFails() {
            LocalDate today = LocalDate.of(2027, 10, 9);
            List<Exemption> entries = ExemptionsParser.parseString(
                    "- file: \"a/X.java\"\n  rule: \"R\"\n  reason: \"  \"\n  reviewBy: \"2027-10-09\"\n");
            assertThatThrownBy(() -> assertRegistryEntriesCurrent(entries, today))
                    .isInstanceOf(AssertionError.class)
                    .hasMessageContaining("reason 为空");
        }
    }
}
