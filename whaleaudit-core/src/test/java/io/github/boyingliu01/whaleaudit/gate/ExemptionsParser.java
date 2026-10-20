package io.github.boyingliu01.whaleaudit.gate;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * exemptions.yaml 的手写严格解析器（REQ-2 / AC-2.1，仅测试源码，不进主 jar）。
 *
 * <p>语法契约（schema 外任何结构抛异常，fail-closed）：</p>
 * <ul>
 *   <li>根 = 条目映射序列，条目键固定顺序：file → rule → reason → reviewBy</li>
 *   <li>值一律双引号标量；内部 {@code \"} 与 {@code \\} 转义合法；
 *       冒号 / 井号 / 引号在双引号内合法（引号经转义）</li>
 *   <li>仅整行 {@code #} 注释；禁止行内注释；禁止 tab 字符</li>
 *   <li>显式剥离 UTF-8 BOM；CRLF 兼容（行尾 \r 剥离）</li>
 *   <li>reviewBy 必须是合法 ISO 日期（yyyy-MM-dd）</li>
 * </ul>
 *
 * <p>不校验 file 是否存在、rule 是否在标记集中——那是 {@code ExemptionReviewTest} 的职责；
 * 本类只负责词法与 schema 的 fail-closed。</p>
 */
final class ExemptionsParser {

    private ExemptionsParser() {
    }

    /** 条目四标量键，固定顺序。 */
    private static final String[] KEYS = {"file", "rule", "reason", "reviewBy"};

    /** 条目起始行：{@code - file: "<quoted>"}。 */
    private static final Pattern ENTRY_START = Pattern.compile("^- file: (.*)$");

    /** 条目后续键行：恰好两个空格缩进（键名先宽松捕获，再做 schema 校验以给出精确诊断）。 */
    private static final Pattern CONTINUATION = Pattern.compile("^  ([A-Za-z]+): (.*)$");

    private static final Pattern REVIEW_BY = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}$");

    static List<Exemption> parse(Path path) throws IOException {
        byte[] raw = Files.readAllBytes(path);
        String text = new String(raw, StandardCharsets.UTF_8);
        return parseString(text);
    }

    /**
     * 解析 exemptions.yaml 文本。任何词法/结构违规抛 {@link IllegalArgumentException}，
     * 消息带 1 起始行号。
     */
    static List<Exemption> parseString(String text) {
        List<Exemption> result = new ArrayList<>();
        String[] lines = splitLines(text);

        String[] current = new String[KEYS.length];
        int stage = 0; // 0 = 期待条目起始；1..3 = 期待 KEYS[stage] 行

        for (int i = 0; i < lines.length; i++) {
            int lineNo = i + 1;
            String line = normalizeLine(lines[i], lineNo);
            if (isBlankOrComment(line)) {
                continue; // 空行 / 整行注释，任何位置均允许
            }
            if (stage == 0) {
                current[0] = parseEntryStart(line, lineNo);
                stage = 1;
            } else {
                current[stage] = parseContinuation(line, lineNo, stage);
                stage++;
                if (stage == KEYS.length) {
                    validate(current, lineNo);
                    result.add(new Exemption(current[0], current[1], current[2], current[3]));
                    current = new String[KEYS.length];
                    stage = 0;
                }
            }
        }
        if (stage != 0) {
            throw fail(lines.length, "条目在 " + KEYS[stage] + " 之前意外结束（缺 " + (KEYS.length - stage)
                    + " 个键）");
        }
        return result;
    }

    /** 去 BOM、按行拆分、并去掉 trailing newline 产生的空尾元素 */
    private static String[] splitLines(String text) {
        String body = text;
        if (body.startsWith("\uFEFF")) {
            body = body.substring(1);
        }
        String[] lines = body.split("\n", -1);
        if (lines.length > 0 && lines[lines.length - 1].isEmpty()) {
            String[] trimmed = new String[lines.length - 1];
            System.arraycopy(lines, 0, trimmed, 0, trimmed.length);
            return trimmed;
        }
        return lines;
    }

    /** 去掉行尾 \\r 并校验禁用的 tab；返回后续处理可用的行文本 */
    private static String normalizeLine(String raw, int lineNo) {
        String line = raw;
        if (line.endsWith("\r")) {
            line = line.substring(0, line.length() - 1);
        }
        if (line.indexOf('\t') >= 0) {
            throw fail(lineNo, "tab 字符是非法缩进/分隔（规范禁用 tab）");
        }
        return line;
    }

    /** 空行或整行注释（首个非空格字符为 '#'） */
    private static boolean isBlankOrComment(String line) {
        String firstNonSpace = line.replaceFirst("^[ ]*", "");
        return firstNonSpace.isEmpty() || firstNonSpace.charAt(0) == '#';
    }

    /** 解析条目起始行，返回 file 值 */
    private static String parseEntryStart(String line, int lineNo) {
        Matcher m = ENTRY_START.matcher(line);
        if (!m.matches()) {
            throw fail(lineNo, "期待条目起始行 \"- file: \\\"...\\\"\"，实际结构不符合 schema");
        }
        return quoted(m.group(1), lineNo, "file");
    }

    /** 解析第 {@code stage} 个键行，返回其值 */
    private static String parseContinuation(String line, int lineNo, int stage) {
        Matcher m = CONTINUATION.matcher(line);
        if (!m.matches()) {
            throw fail(lineNo, "期待键行 " + KEYS[stage] + "（两个空格缩进，双引号标量）");
        }
        if (!isKnownKey(m.group(1))) {
            throw fail(lineNo, "schema 外的未知键 \"" + m.group(1)
                    + "\"（schema 仅含 file/rule/reason/reviewBy）");
        }
        if (!KEYS[stage].equals(m.group(1))) {
            throw fail(lineNo, "条目键顺序错乱：此处应为 \"" + KEYS[stage] + "\"，却是 \""
                    + m.group(1) + "\"");
        }
        return quoted(m.group(2), lineNo, m.group(1));
    }


    /** 解析 "value" 引号标量：仅 \" 与 \\ 转义；闭合引号后不容许任何尾随内容。 */
    private static String quoted(String rest, int lineNo, String key) {
        if (rest.isEmpty() || rest.charAt(0) != '"') {
            throw fail(lineNo, "键 \"" + key + "\" 的值必须是双引号标量");
        }
        StringBuilder sb = new StringBuilder(rest.length());
        int i = 1;
        while (i < rest.length()) {
            char c = rest.charAt(i);
            if (c == '\\') {
                // 转义序列一次消费两个字符，交由 appendEscape 处理并返回新游标
                i = appendEscape(rest, i, sb, lineNo);
                continue;
            }
            if (c == '"') {
                if (i != rest.length() - 1) {
                    throw fail(lineNo, "闭合引号后存在尾随内容（行内注释非法，仅支持整行 # 注释）");
                }
                return sb.toString();
            }
            sb.append(c);
            i++;
        }
        throw fail(lineNo, "键 \"" + key + "\" 的双引号标量未闭合");
    }

    /**
     * 处理一个转义序列，把解码后的字符追加到 {@code sb}，返回下一个待读位置。
     *
     * <p>抽出来是为了让 {@link #quoted} 的主循环只关心"普通字符 / 引号 / 转义"三分支，
     * 转义的校验细节不外溢。调用方保证 {@code rest.charAt(backslash) == '\\'}。</p>
     */
    private static int appendEscape(String rest, int backslash, StringBuilder sb, int lineNo) {
        if (backslash + 1 >= rest.length()) {
            throw fail(lineNo, "悬空转义符 \\（转义必须出现在闭合引号前）");
        }
        char e = rest.charAt(backslash + 1);
        if (e == '"' || e == '\\') {
            sb.append(e);
            return backslash + 2;
        }
        throw fail(lineNo, "不支持的转义 \\" + e + "（仅支持 \\\" 与 \\\\）");
    }

    private static boolean isKnownKey(String key) {
        for (String k : KEYS) {
            if (k.equals(key)) {
                return true;
            }
        }
        return false;
    }

    private static void validate(String[] current, int lineNo) {
        if (!REVIEW_BY.matcher(current[3]).matches()) {
            throw fail(lineNo, "reviewBy 必须是 ISO 日期（yyyy-MM-dd）：\"" + current[3] + "\"");
        }
        try {
            LocalDate.parse(current[3]); // NOPMD UselessOperationOnImmutable parse 仅作校验，返回值有意丢弃
        } catch (DateTimeParseException e) {
            throw fail(lineNo, "reviewBy 不是合法日期：" + current[3]); // NOPMD PreserveStackTrace 有意保留/转发原始异常，首因不丢失
        }
    }

    private static IllegalArgumentException fail(int lineNo, String message) {
        return new IllegalArgumentException("exemptions.yaml line " + lineNo + ": " + message);
    }

    /** 单条豁免记录（Java 8 兼容，不用 record）。 */
    static final class Exemption {
        private final String file;
        private final String rule;
        private final String reason;
        private final String reviewBy;

        private Exemption(String file, String rule, String reason, String reviewBy) {
            this.file = file;
            this.rule = rule;
            this.reason = reason;
            this.reviewBy = reviewBy;
        }

        String file() {
            return file;
        }

        String rule() {
            return rule;
        }

        String reason() {
            return reason;
        }

        String reviewBy() {
            return reviewBy;
        }
    }
}
