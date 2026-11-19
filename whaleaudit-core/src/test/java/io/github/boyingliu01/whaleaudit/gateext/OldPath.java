package io.github.boyingliu01.whaleaudit.gateext;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 复刻旧路（F-6b / F-6c）：在同一新增文件内等价复刻既有 {@code IMPORT_LINE} 的匹配语义，
 * 提供两个判定器——
 *
 * <ul>
 *   <li><b>原版</b>：逐字复刻既有模式与行锚定，只产 {@code old-false-positive} 证据；</li>
 *   <li><b>修正版</b>：模式与行锚定不变，仅在判定前排除「命中处位于注释/字符串内」的位置，
 *       门禁一致性判定用它。</li>
 * </ul>
 *
 * <p><b>模式权威源</b>：运行时从既有 gate 源文件按 Java 字符串字面量扫描（处理转义），
 * 候选 = 以 {@code "(?m)"} 开头且含 {@code io.github} 的字面量；候选数 ≠ 1 或相邻/加号拼接
 * 一律红；提取值与 {@link #PATTERN_TEXT} <b>逐字符相等</b>，任何归一化都禁止。既有文件被改动时
 * 失败消息同时打印 {@code git diff --name-status BASE_SHA} 与 {@code git status --porcelain}——
 * 两者皆空 ⇒ 差异只可能来自复刻侧（修复刻）；任一非空 ⇒ 点名「GATE_DIR 被改动」（Q01 的违例）。</p>
 *
 * <p><b>已知限界</b>：原版/修正版只在单文件内判定；跨文件的「import 行落在前一人未闭合的
 * 块注释里」会被原版误报，属 (ii) 类之外的对照器差异，按 F-6b 逐条落档并以 fail-loud 暴露。</p>
 */
final class OldPath {

    /** 与既有源字面量逐字符相等（含反斜杠的双重转义原始形态）。 */
    static final String PATTERN_TEXT =
            "(?m)^\\s*import\\s+(?:static\\s+)?(io\\.github\\.boyingliu01\\.whaleaudit\\.[\\w.]+)\\s*;";

    static final String GATE_SOURCE_REL = "ArchitectureConstraintTest.java";

    /**
     * 候选判据只认「值里含 {@code io\.github}」：正则字面量把包名的点转义成 {@code \.}，
     * 反转义后值的形态与 {@link #PATTERN_TEXT} 一致；改用解析形态 {@code io.github} 会筛空。
     */
    private static final String PACKAGE_PREFIX = "io\\.github";

    private static final String PATTERN_PREFIX = "(?m)";

    private OldPath() {
    }

    static final class Hit {
        final String file;
        final int line;
        final String fqcn;
        final int start;
        final int end;

        Hit(String file, int line, String fqcn, int start, int end) {
            this.file = file;
            this.line = line;
            this.fqcn = fqcn;
            this.start = start;
            this.end = end;
        }

        String key() {
            return file + "|" + line + "|" + DependencyReference.sourceForm(fqcn);
        }

        String oldFalsePositiveLine() {
            return "old-false-positive " + file + ":" + line + " " + DependencyReference.sourceForm(fqcn);
        }
    }

    static Hit hit(String file, int line, String fqcn, int start, int end) {
        return new Hit(file, line, DependencyReference.sourceForm(fqcn), start, end);
    }

    /** 原版：整段缓冲上逐条 {@code ^import} 行锚定命中，不做代码区过滤。 */
    static List<Hit> original(String text, OffsetSource src, Pattern p) {
        List<Hit> hits = new ArrayList<>();
        Matcher m = p.matcher(text);
        while (m.find()) {
            int at = m.start(1);
            hits.add(hit(src.file(src.fileOf(at)), src.lineOf(at), m.group(1), m.start(), m.end()));
        }
        return hits;
    }

    /**
     * 修正版：逐文件判定（与单文件直接扫描同语义），命中起点位于代码区才保留。
     * {@code inCode} 谓词由新信源的词法剥离结果提供（不是第二次正则解释）。
     */
    static List<Hit> fixed(OffsetSource src, Pattern p, CodePredicate inCode) {
        List<Hit> hits = new ArrayList<>();
        String text = src.text();
        Matcher m = p.matcher(text);
        while (m.find()) {
            int at = m.start(1);
            if (!inCode.isCode(text, at)) {
                continue;
            }
            hits.add(hit(src.file(src.fileOf(at)), src.lineOf(at), m.group(1), m.start(), m.end()));
        }
        return hits;
    }

    interface CodePredicate {
        /** 以 {@code offset} 为起点的整段 import 语句是否有任一个非空白代码字符（注释/字面量内恒 false）。 */
        boolean isCode(String source, int offset);
    }

    // ---------- F-6c 运行时提取 + 全等对拍 ----------

    static final class Extraction {
        final List<String> allCandidates;
        final String chosen;
        final String evidence;

        Extraction(List<String> allCandidates, String chosen, String evidence) {
            this.allCandidates = Collections.unmodifiableList(allCandidates);
            this.chosen = chosen;
            this.evidence = evidence;
        }
    }

    static Extraction extractFrom(Path gateFile) {
        String sha;
        String source;
        try {
            byte[] bytes = Files.readAllBytes(gateFile);
            sha = sha256(bytes);
            source = new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new AssertionError("无法读取既有 gate 源文件（fail-closed）: " + gateFile + " — " + e.getMessage(), e);
        }
        List<String> containing = new ArrayList<>();
        List<Literal> literals = literals(source);
        for (Literal l : literals) {
            if (ExactSearch.contains(l.value, PACKAGE_PREFIX)) {
                containing.add("line " + l.line + ": " + l.value);
            }
        }
        List<Literal> candidates = new ArrayList<>();
        for (Literal l : literals) {
            if (ExactSearch.startsWith(l.value, PATTERN_PREFIX) && ExactSearch.contains(l.value, PACKAGE_PREFIX)) {
                candidates.add(l);
            }
        }
        String evidence = "file=" + GATE_SOURCE_REL + " sha256=" + sha + " literals=" + literals.size()
                + " candidates=" + candidates.size() + " containing io\\.github=" + containing;
        if (candidates.size() != 1) {
            throw new AssertionError("旧路模式提取失败（fail-closed）：候选数必须恰为 1，实际 " + candidates.size()
                    + "。\n既有文件内全部含 io\\.github 的字符串字面量（源码形态）：" + containing
                    + "\n复刻常量原文：" + PATTERN_TEXT
                    + "\n" + evidence);
        }
        Literal only = candidates.get(0);
        if (only.concatenated) {
            throw new AssertionError("旧路模式已被重构为拼接字面量（判为「非单字面量」）：line " + only.line
                    + "。请同步复刻常量并刷新证据。\n" + evidence);
        }
        if (!only.value.equals(PATTERN_TEXT)) {
            throw new AssertionError("复刻常量与既有源字面量不逐字符相等：\n  既有(" + only.line + "): " + only.value
                    + "\n  复刻:        " + PATTERN_TEXT
                    + "\n" + evidence
                    + "\n归责：" + blame(gateFile));
        }
        return new Extraction(containing, only.value, evidence);
    }

    /** 全等失败时的归责（CI-01）：既有源 diff/status 皆空 ⇒ 修复刻；任一非空 ⇒ 点名 GATE_DIR 被改动。 */
    private static String blame(Path gateFile) {
        String rel = "whaleaudit-core/src/test/java/io/github/boyingliu01/whaleaudit/gate/" + GATE_SOURCE_REL;
        GuardInvariantsTest.GitResult diff =
                GuardInvariantsTest.runGit(GuardInvariantsTest.asList("diff", "--name-status",
                        GuardInvariantsTest.BASE_SHA, "--", rel));
        GuardInvariantsTest.GitResult status =
                GuardInvariantsTest.runGit(GuardInvariantsTest.asList("status", "--porcelain", "--", rel));
        boolean dirty = !diff.stdout.trim().isEmpty() || !status.stdout.trim().isEmpty();
        if (dirty) {
            return "既有 gate 源在本 sprint 内被改动（「GATE_DIR 被改动」）—— diff=" + diff.stdout.trim()
                    + " status=" + status.stdout.trim() + "。本 sprint 不提供「随重构同步复刻」的通道";
        }
        return "既有源未被改动（diff/status 皆空）⇒ 差异只可能来自复刻侧 ⇒ 修复刻（属 REQ-01 自身缺陷，(i) 类）";
    }

    static final class Literal {
        /** 反转义后的值（运行期实际内容；候选筛选与逐字符对拍都用它）。 */
        final String value;
        final int line;
        final boolean concatenated;

        Literal(String value, int line, boolean concatenated) {
            this.value = value;
            this.line = line;
            this.concatenated = concatenated;
        }
    }

    /** 按 Java 字符串字面量扫描并反转义；相邻或 {@code +} 拼接的字符串按编译期语义合并为一条并标记。 */
    private static String unescape(String raw) {
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c != '\\' || i + 1 >= raw.length()) {
                sb.append(c);
                continue;
            }
            char e = raw.charAt(++i);
            switch (e) {
                case 'n':
                    sb.append('\n');
                    break;
                case 't':
                    sb.append('\t');
                    break;
                case 'r':
                    sb.append('\r');
                    break;
                case 'b':
                    sb.append('\b');
                    break;
                case 'f':
                    sb.append('\f');
                    break;
                case '0':
                case '1':
                case '2':
                case '3':
                case '4':
                case '5':
                case '6':
                case '7': {
                    int value = e - '0';
                    int digits = 1;
                    while (digits < 3 && i + 1 < raw.length()
                            && raw.charAt(i + 1) >= '0' && raw.charAt(i + 1) <= '7'
                            && (digits < 2 || (value * 8 + (raw.charAt(i + 1) - '0')) <= 255)) {
                        value = value * 8 + (raw.charAt(++i) - '0');
                        digits++;
                    }
                    sb.append((char) value);
                    break;
                }
                case '"':
                case '\'':
                case '\\':
                    sb.append(e);
                    break;
                default:
                    // Java 不认的通配转义（如正则里的 "\\s" 写成 "\s"）原样保留反斜杠
                    sb.append('\\').append(e);
                    break;
            }
        }
        return sb.toString();
    }

    /** 扫描 {@code '...'} 字符字面量（处理转义），返回闭合引号之后的下标。 */
    private static int skipChar(String source, int open) {
        int n = source.length();
        int j = open + 1;
        while (j < n) {
            char d = source.charAt(j);
            if (d == '\\' && j + 1 < n) {
                j += 2;
            } else if (d == '\'') {
                return j + 1;
            } else {
                j++;
            }
        }
        return n;
    }

    static List<Literal> literals(String source) {
        List<Literal> out = new ArrayList<>();
        int n = source.length();
        int i = 0;
        while (i < n) {
            char c = source.charAt(i);
            if (c == '/' && i + 1 < n && source.charAt(i + 1) == '/') {
                while (i < n && source.charAt(i) != '\n') {
                    i++;
                }
            } else if (c == '/' && i + 1 < n && source.charAt(i + 1) == '*') {
                int end = ExactSearch.indexOf(source, "*/", i + 2);
                i = end < 0 ? n : end + 2;
            } else if (c == '"') {
                int start = i;
                StringBuilder raw = new StringBuilder();
                int j = i + 1;
                while (j < n) {
                    char d = source.charAt(j);
                    if (d == '\\' && j + 1 < n) {
                        raw.append(d).append(source.charAt(j + 1));
                        j += 2;
                    } else if (d == '"') {
                        j++;
                        break;
                    } else {
                        raw.append(d);
                        j++;
                    }
                }
                StringBuilder val = new StringBuilder(unescape(raw.toString()));
                boolean concatenated = false;
                int k = j;
                while (true) {
                    while (k < n && (source.charAt(k) == ' ' || source.charAt(k) == '\t'
                            || source.charAt(k) == '\n' || source.charAt(k) == '\r')) {
                        k++;
                    }
                    if (k < n && source.charAt(k) == '+') {
                        int m = k + 1;
                        while (m < n && Character.isWhitespace(source.charAt(m))) {
                            m++;
                        }
                        if (m < n && source.charAt(m) == '"') {
                            concatenated = true;
                            int close = m + 1;
                            while (close < n && source.charAt(close) != '"') {
                                close += source.charAt(close) == '\\' ? 2 : 1;
                            }
                            StringBuilder next = new StringBuilder();
                            for (int x = m + 1; x < close && x < n; x++) {
                                next.append(source.charAt(x));
                            }
                            val.append(unescape(next.toString()));
                            k = Math.min(close + 1, n);
                            continue;
                        }
                    }
                    break;
                }
                out.add(new Literal(val.toString(), lineOf(source, start), concatenated));
                i = k;
            } else {
                i++;
            }
        }
        return out;
    }

    private static int lineOf(String s, int off) {
        int line = 1;
        for (int i = 0; i < off; i++) {
            if (s.charAt(i) == '\n') {
                line++;
            }
        }
        return line;
    }

    static String sha256(byte[] bytes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(bytes);
            StringBuilder sb = new StringBuilder();
            for (byte b : d) {
                sb.append(String.format(java.util.Locale.ROOT, "%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new AssertionError("SHA-256 不可用（fail-closed）: " + e.getMessage(), e);
        }
    }

    static Pattern compile(String text) {
        try {
            return Pattern.compile(text);
        } catch (RuntimeException e) {
            throw new AssertionError("复刻常量不是合法正则（fail-closed）: " + e.getMessage(), e);
        }
    }
}
