package io.github.boyingliu01.whaleaudit.gateext;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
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
 * 失败消息同时打印 {@code git diff --name-status HEAD} 与 {@code git status --porcelain}——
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

    // ---------- F-6c 运行时提取 + 全等对拍 ----------

    static Extraction extractFrom(Path gateFile) {
        String sha;
        String source;
        try {
            byte[] bytes = Files.readAllBytes(gateFile);
            sha = sha256(bytes);
            source = new String(bytes, StandardCharsets.UTF_8);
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
        if (!PATTERN_TEXT.equals(only.value)) {
            throw new AssertionError("复刻常量与既有源字面量不逐字符相等：\n  既有(" + only.line + "): " + only.value
                    + "\n  复刻:        " + PATTERN_TEXT
                    + "\n" + evidence
                    + "\n归责：" + blame());
        }
        return new Extraction(containing, only.value, evidence);
    }

    /** 全等失败时的归责（CI-01）：既有源相对 HEAD 的 diff/status 皆空 ⇒ 修复刻；任一非空 ⇒ 点名 GATE_DIR 被本次改动碰过。 */
    private static String blame() {
        String rel = "whaleaudit-core/src/test/java/io/github/boyingliu01/whaleaudit/gate/" + GATE_SOURCE_REL;
        GuardInvariantsTest.GitResult diff =
                GuardInvariantsTest.runGit(GuardInvariantsTest.asList("diff", "--name-status",
                        "HEAD", "--", rel));
        GuardInvariantsTest.GitResult status =
                GuardInvariantsTest.runGit(GuardInvariantsTest.asList("status", "--porcelain", "--", rel));
        boolean dirty = !diff.stdout.trim().isEmpty() || !status.stdout.trim().isEmpty();
        if (dirty) {
            return "既有 gate 源相对 HEAD 被改动（「GATE_DIR 被改动」）—— diff=" + diff.stdout.trim()
                    + " status=" + status.stdout.trim() + "。既有 gate 源不得随功能改动同步改写";
        }
        return "既有源未被改动（diff/status 皆空）⇒ 差异只可能来自复刻侧 ⇒ 修复刻（属 REQ-01 自身缺陷，(i) 类）";
    }

    // ---------- Java 字符串字面量扫描 ----------

    /** 反转义 {@code raw} 中的 Java 转义序列。 */
    private static String unescape(String raw) {
        StringBuilder sb = new StringBuilder(raw.length());
        int i = 0;
        while (i < raw.length()) {
            char c = raw.charAt(i);
            if (c != '\\' || i + 1 >= raw.length()) {
                sb.append(c);
                i++;
                continue;
            }
            Escaped esc = escapeOf(raw.charAt(i + 1), raw, i + 2);
            if (esc.keepBackslash) {
                sb.append(c);
            }
            sb.append(esc.value);
            i += 2 + esc.consumed;
        }
        return sb.toString();
    }

    /**
     * 反转义接在 {@code '\\'} 之后的单个字符；{@code next} 为它之后的下标（八进制位从那里取）。
     * 返回值的 {@code consumed} 是额外吃掉的连续八进制位数。
     */
    private static Escaped escapeOf(char e, String raw, int next) {
        switch (e) {
            case 'n':
                return Escaped.simple('\n');
            case 't':
                return Escaped.simple('\t');
            case 'r':
                return Escaped.simple('\r');
            case 'b':
                return Escaped.simple('\b');
            case 'f':
                return Escaped.simple('\f');
            case '"':
            case '\'':
            case '\\':
                return Escaped.simple(e);
            default:
                break;
        }
        if (e >= '0' && e <= '7') {
            return octalOf(e - '0', raw, next);
        }
        // Java 不认的通配转义（如正则里的 "\\s" 写成 "\s"）原样保留反斜杠
        return new Escaped(e, 0, true);
    }

    /** 八进制转义最多三位；加上某一位会超过 255 时该位不消耗。 */
    private static Escaped octalOf(int first, String raw, int next) {
        int value = first;
        int digits = 1;
        int i = next;
        while (digits < 3 && i < raw.length()) {
            int d = raw.charAt(i) - '0';
            if (d < 0 || d > 7 || (digits >= 2 && value * 8 + d > 255)) {
                break;
            }
            value = value * 8 + d;
            digits++;
            i++;
        }
        return new Escaped((char) value, digits - 1, false);
    }

    /** 跳过 {@code '...'} 字符字面量（处理转义），返回闭合引号之后的下标。 */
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

    /** 扫出源文件里全部字符串字面量（注释与字符字面量不参与）；相邻或 {@code +} 拼接的按编译期语义合并。 */
    static List<Literal> literals(String source) {
        List<Literal> out = new ArrayList<>();
        int n = source.length();
        int i = 0;
        while (i < n) {
            char c = source.charAt(i);
            int next = i + 1;
            if (startsWith(source, i, "//")) {
                next = skipLineComment(source, i);
            } else if (startsWith(source, i, "/*")) {
                next = skipBlockComment(source, i);
            } else if (c == '"') {
                LiteralScan scan = scanLiteral(source, i);
                out.add(scan.literal);
                next = scan.end;
            } else if (c == '\'') {
                next = skipChar(source, i);
            }
            i = next;
        }
        return out;
    }

    private static boolean startsWith(String source, int at, String token) {
        return at + token.length() <= source.length() && source.startsWith(token, at);
    }

    private static int skipLineComment(String source, int start) {
        int i = start;
        while (i < source.length() && source.charAt(i) != '\n') {
            i++;
        }
        return i;
    }

    private static int skipBlockComment(String source, int start) {
        int end = ExactSearch.indexOf(source, "*/", start + 2);
        return end < 0 ? source.length() : end + 2;
    }

    /** 从开引号起读出整串字面量（含拼接），返回字面量与下一个待扫描下标。 */
    private static LiteralScan scanLiteral(String source, int open) {
        StringBuilder value = new StringBuilder();
        boolean concatenated = false;
        int quote = open;
        int end = open;
        while (quote >= 0) {
            Quoted part = readQuoted(source, quote);
            value.append(part.value);
            end = part.end;
            concatenated = concatenated || quote != open;
            quote = quoteAfterPlus(source, end);
        }
        return new LiteralScan(new Literal(value.toString(), lineOf(source, open), concatenated), end);
    }

    /** 跳过空白后若遇到 {@code +} 且其后紧接开引号，返回该引号下标；否则 {@code -1}。 */
    private static int quoteAfterPlus(String source, int from) {
        int k = skipBlank(source, from);
        if (k >= source.length() || source.charAt(k) != '+') {
            return -1;
        }
        k = skipBlank(source, k + 1);
        return k < source.length() && source.charAt(k) == '"' ? k : -1;
    }

    private static int skipBlank(String source, int from) {
        int k = from;
        while (k < source.length() && Character.isWhitespace(source.charAt(k))) {
            k++;
        }
        return k;
    }

    /** 读一条 {@code "..."} 并反转义；返回其值与闭合引号之后的下标。 */
    private static Quoted readQuoted(String source, int open) {
        int n = source.length();
        StringBuilder raw = new StringBuilder();
        int j = open + 1;
        while (j < n) {
            char d = source.charAt(j);
            if (d == '\\' && j + 1 < n) {
                raw.append(d).append(source.charAt(j + 1));
                j += 2;
            } else if (d == '"') {
                j++;
                return new Quoted(unescape(raw.toString()), j);
            } else {
                raw.append(d);
                j++;
            }
        }
        return new Quoted(unescape(raw.toString()), n);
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
                sb.append(String.format(Locale.ROOT, "%02x", b));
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

    // ---------- 嵌套类型（InnerTypeLast：必须是本类最后一批成员） ----------

    interface CodePredicate {
        /** 以 {@code offset} 为起点的整段 import 语句是否有任一个非空白代码字符（注释/字面量内恒 false）。 */
        boolean isCode(String source, int offset);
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

    /** 反转义后的字面量值；候选筛选与逐字符对拍都用它。 */
    static final class Literal {
        final String value;
        final int line;
        final boolean concatenated;

        Literal(String value, int line, boolean concatenated) {
            this.value = value;
            this.line = line;
            this.concatenated = concatenated;
        }
    }

    /** 反转义结果：{@code consumed} 为额外吃掉的字符数，{@code keepBackslash} 表示原样保留反斜杠。 */
    private static final class Escaped {
        final char value;
        final int consumed;
        final boolean keepBackslash;

        Escaped(char value, int consumed, boolean keepBackslash) {
            this.value = value;
            this.consumed = consumed;
            this.keepBackslash = keepBackslash;
        }

        static Escaped simple(char value) {
            return new Escaped(value, 0, false);
        }
    }

    private static final class Quoted {
        final String value;
        final int end;

        Quoted(String value, int end) {
            this.value = value;
            this.end = end;
        }
    }

    private static final class LiteralScan {
        final Literal literal;
        final int end;

        LiteralScan(Literal literal, int end) {
            this.literal = literal;
            this.end = end;
        }
    }
}
