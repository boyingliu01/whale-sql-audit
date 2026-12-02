package io.github.boyingliu01.whaleaudit.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;

/**
 * 违规例外台账（YAML）的手写严格 fail-closed 解析器（REQ-001 / Fork2A，config 层，零新依赖）。
 *
 * <p>沿用 {@code gate.ExemptionsParser}（静态扫描豁免台账）已验证的受限子集模式，schema 为 8 字段：
 * 固定键序 {@code id → appName → dbType → rule → fingerprint → reason → owner → reviewBy}，
 * 其中前 7 个必填、{@code reviewBy} 可选（缺省长期有效）。</p>
 *
 * <p>语法契约（schema 外任何结构抛 {@link IllegalArgumentException} 带 1-based 行号，绝不放行）：</p>
 * <ul>
 *   <li>值一律双引号标量；内部 {@code \"} {@code \\} {@code \n} {@code \r} {@code \t} 转义合法
 *       （后三者承载 parameterize 多行指纹）；冒号/井号在引号内合法</li>
 *   <li>仅整行 {@code #} 注释；禁行内注释；禁 tab；剥 UTF-8 BOM；CRLF 兼容</li>
 *   <li>rule 先 trim + 转大写再校验 ∈ {@code RuleConfigLoader.knownRuleIds()}（WH001-WH009）</li>
 *   <li>dbType ∈ mysql/postgresql/oracle；reviewBy 若存在必须是合法 ISO 日期</li>
 *   <li>id 唯一性硬错误；四元组归一后重复 first-wins + WARN（带两 id + 行号，不阻断加载）</li>
 * </ul>
 *
 * <p>fail-closed 体现在「解析失败保留上一份有效台账」（由 {@code RuleConfigLoader} 执行），
 * 本类只负责把任何非法输入显式拒绝为异常，绝不静默吸收成放行。</p>
 */
final class ExemptionsParser {

    private static final Logger LOG = LoggerFactory.getLogger(ExemptionsParser.class);

    private ExemptionsParser() {
    }

    /** 条目 8 标量键，固定顺序；前 {@link #REQUIRED_COUNT} 个必填，reviewBy 可选。 */
    private static final String[] KEYS = {
            "id", "appName", "dbType", "rule", "fingerprint", "reason", "owner", "reviewBy"};

    private static final int REQUIRED_COUNT = 7;

    /** 键在 {@link #KEYS} 中的下标。具名下标让 buildEntry 读起来是「取 rule」而不是「取第 3 个」。 */
    private static final int IDX_ID = 0;
    private static final int IDX_APP_NAME = 1;
    private static final int IDX_DB_TYPE = 2;
    private static final int IDX_RULE = 3;
    private static final int IDX_FINGERPRINT = 4;
    private static final int IDX_REASON = 5;
    private static final int IDX_OWNER = 6;
    private static final int IDX_REVIEW_BY = 7;

    /**
     * 受限子集支持的转义：源字符（{@code ESCAPE_CHARS}）与解码目标（{@code DECODED_CHARS}）按下标一一对应，
     * 必须同步增删。{@code \n}/{@code \r}/{@code \t} 把 parameterize 的多行指纹压成单行标量承载，
     * 解析时逐字符还原，保证与处置点指纹严格相等（REQ-005 字节级闭环）。
     */
    private static final String ESCAPE_CHARS = "\"\\nrt";
    private static final String DECODED_CHARS = "\"\\\n\r\t";

    private static final Pattern ENTRY_START = Pattern.compile("^- id: (.*)$");
    private static final Pattern CONTINUATION = Pattern.compile("^  ([A-Za-z]+): (.*)$");
    private static final Pattern REVIEW_BY = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}$");

    private static final Set<String> SUPPORTED_DB_TYPES;

    static {
        Set<String> s = new LinkedHashSet<String>();
        s.add("mysql");
        s.add("postgresql");
        s.add("oracle");
        SUPPORTED_DB_TYPES = Collections.unmodifiableSet(s);
    }

    static List<ExemptionEntry> parse(Path path) throws IOException {
        byte[] raw = Files.readAllBytes(path);
        return parseString(new String(raw, StandardCharsets.UTF_8));
    }

    /** 解析台账文本；任何词法/结构/schema 违规抛 {@link IllegalArgumentException}（消息带 1-based 行号）。 */
    static List<ExemptionEntry> parseString(String text) {
        String[] lines = splitLines(text);
        Grouping grouping = new Grouping();
        for (int i = 0; i < lines.length; i++) {
            grouping.accept(normalizeLine(lines[i], i + 1), i + 1);
        }
        return grouping.finish();
    }

    // ---------- 词法（沿用 gate.ExemptionsParser 先例） ----------

    private static String[] splitLines(String text) {
        String body = text;
        if (!body.isEmpty() && body.charAt(0) == 0xFEFF) {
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

    private static boolean isBlankOrComment(String line) {
        String firstNonSpace = line.replaceFirst("^[ ]*", "");
        return firstNonSpace.isEmpty() || firstNonSpace.charAt(0) == '#';
    }

    private static String quoted(String rest, int lineNo, String key) {
        requireOpeningQuote(rest, lineNo, key);
        StringBuilder sb = new StringBuilder(rest.length());
        int i = 1;
        while (i < rest.length()) {
            char c = rest.charAt(i);
            if (c == '\\') {
                i = appendEscape(rest, i, sb, lineNo);
                continue;
            }
            if (c == '"') {
                return closeQuote(rest, i, sb, lineNo);
            }
            sb.append(c);
            i++;
        }
        throw fail(lineNo, "键 \"" + key + "\" 的双引号标量未闭合");
    }

    private static void requireOpeningQuote(String rest, int lineNo, String key) {
        if (rest.isEmpty() || rest.charAt(0) != '"') {
            throw fail(lineNo, "键 \"" + key + "\" 的值必须是双引号标量");
        }
    }

    private static String closeQuote(String rest, int i, StringBuilder sb, int lineNo) {
        if (i != rest.length() - 1) {
            throw fail(lineNo, "闭合引号后存在尾随内容（行内注释非法，仅支持整行 # 注释）");
        }
        return sb.toString();
    }

    private static int appendEscape(String rest, int backslash, StringBuilder sb, int lineNo) {
        if (backslash + 1 >= rest.length()) {
            throw fail(lineNo, "悬空转义符 \\（转义必须出现在闭合引号前）");
        }
        char e = rest.charAt(backslash + 1);
        int idx = ESCAPE_CHARS.indexOf(e);
        if (idx < 0) {
            throw fail(lineNo, "不支持的转义 \\" + e + "（仅支持 \\\" \\\\ \\n \\r \\t）");
        }
        sb.append(DECODED_CHARS.charAt(idx));
        return backslash + 2;
    }

    private static boolean isKnownKey(String key) {
        for (String k : KEYS) {
            if (k.equals(key)) {
                return true;
            }
        }
        return false;
    }

    // ---------- 单条目 schema 解析 ----------

    private static ExemptionEntry parseEntry(List<String> group, int startLineNo) {
        String[] values = new String[KEYS.length];
        int[] valueLines = new int[KEYS.length];
        int stage = 0;
        for (int j = 0; j < group.size(); j++) {
            int lineNo = startLineNo + j;
            String line = group.get(j);
            if (isBlankOrComment(line)) {
                continue;
            }
            if (stage == 0) {
                values[0] = parseEntryStart(line, lineNo);
            } else {
                values[stage] = parseContinuation(line, lineNo, stage);
            }
            valueLines[stage] = lineNo;
            stage++;
        }
        if (stage < REQUIRED_COUNT) {
            throw fail(startLineNo, "条目不完整：缺必填键 \"" + KEYS[stage]
                    + "\"（需 id/appName/dbType/rule/fingerprint/reason/owner）");
        }
        return buildEntry(values, valueLines);
    }

    private static String parseEntryStart(String line, int lineNo) {
        Matcher m = ENTRY_START.matcher(line);
        if (!m.matches()) {
            throw fail(lineNo, "期待条目起始行 \"- id: \\\"...\\\"\"");
        }
        return quoted(m.group(1), lineNo, "id");
    }

    private static String parseContinuation(String line, int lineNo, int stage) {
        Matcher m = CONTINUATION.matcher(line);
        if (!m.matches()) {
            throw fail(lineNo, "期待键行（两个空格缩进，双引号标量），实际不符合 schema");
        }
        String key = m.group(1);
        if (!isKnownKey(key)) {
            throw fail(lineNo, "schema 外的未知键 \"" + key + "\"");
        }
        if (stage >= KEYS.length) {
            throw fail(lineNo, "reviewBy 之后不应再出现键 \"" + key + "\"");
        }
        if (!KEYS[stage].equals(key)) {
            throw fail(lineNo, "条目键顺序错乱：此处应为 \"" + KEYS[stage] + "\"，却是 \"" + key + "\"");
        }
        return quoted(m.group(2), lineNo, key);
    }

    private static ExemptionEntry buildEntry(String[] v, int[] lines) {
        requireNonEmpty(v, lines);
        String rule = v[IDX_RULE].trim().toUpperCase(Locale.ROOT);
        if (!RuleConfigLoader.knownRuleIds().contains(rule)) {
            throw fail(lines[IDX_RULE], "未知 ruleId: \"" + v[IDX_RULE] + "\"（支持 WH001-WH009）");
        }
        String dbType = v[IDX_DB_TYPE].trim().toLowerCase(Locale.ROOT);
        if (!SUPPORTED_DB_TYPES.contains(dbType)) {
            throw fail(lines[IDX_DB_TYPE], "非法 dbType: \"" + v[IDX_DB_TYPE] + "\"（支持 mysql/postgresql/oracle）");
        }
        LocalDate reviewBy = parseReviewBy(v[IDX_REVIEW_BY], lines[IDX_REVIEW_BY]);
        return new ExemptionEntry(v[IDX_ID], v[IDX_APP_NAME], dbType, rule,
                v[IDX_FINGERPRINT], v[IDX_REASON], v[IDX_OWNER], reviewBy);
    }

    private static void requireNonEmpty(String[] v, int[] lines) {
        for (int k = 0; k < REQUIRED_COUNT; k++) {
            if (v[k] == null || v[k].trim().isEmpty()) {
                throw fail(lines[k], "必填键 \"" + KEYS[k] + "\" 缺失或为空");
            }
        }
    }

    /** reviewBy 可选：键缺省（null）→ 长期有效；存在则必须是合法 ISO 日期（保留首因异常）。 */
    private static LocalDate parseReviewBy(String raw, int lineNo) {
        if (raw == null) {
            return null;
        }
        if (!REVIEW_BY.matcher(raw).matches()) {
            throw fail(lineNo, "reviewBy 必须是 ISO 日期（yyyy-MM-dd）：\"" + raw + "\"");
        }
        try {
            return LocalDate.parse(raw);
        } catch (DateTimeParseException e) {
            throw fail(lineNo, "reviewBy 不是合法日期：" + raw, e);
        }
    }

    private static IllegalArgumentException fail(int lineNo, String message) {
        return new IllegalArgumentException("exemptions.yaml line " + lineNo + ": " + message);
    }

    private static IllegalArgumentException fail(int lineNo, String message, Throwable cause) {
        return new IllegalArgumentException("exemptions.yaml line " + lineNo + ": " + message, cause);
    }

    @SuppressFBWarnings(value = "CRLF_INJECTION_LOGS",
            justification = "日志实参为台账 id/行号，运维配置非外部不可信输入，无日志注入面")
    private static void warnDuplicate(ExemptionEntry first, int firstLine, ExemptionEntry dup, int dupLine) {
        if (LOG.isWarnEnabled()) {
            LOG.warn("whaleAudit 例外台账四元组重复，first-wins 保留 id={}（line {}），忽略 id={}（line {}）",
                    first.id(), firstLine, dup.id(), dupLine);
        }
    }

    // ---------- 条目分组（保持原始行连续，行号 = 起始行 + 偏移） ----------

    /** 把逐行输入按 {@code - id:} 边界分组；组内保留空行/注释（parseEntry 自行跳过），行号得以精确。 */
    private static final class Grouping {
        private final List<ExemptionEntry> result = new ArrayList<ExemptionEntry>();
        private final Dedup dedup = new Dedup();
        private List<String> group = new ArrayList<String>();
        private int groupStart;

        void accept(String line, int lineNo) {
            if (ENTRY_START.matcher(line).matches()) {
                flush();
                group = new ArrayList<String>();
                groupStart = lineNo;
                group.add(line);
            } else if (!group.isEmpty()) {
                group.add(line);
            } else if (!isBlankOrComment(line)) {
                throw fail(lineNo, "期待条目起始行 \"- id: \\\"...\\\"\"，实际结构不符合 schema");
            }
        }

        List<ExemptionEntry> finish() {
            flush();
            return result;
        }

        private void flush() {
            if (!group.isEmpty()) {
                dedup.accept(parseEntry(group, groupStart), groupStart, result);
            }
        }
    }

    // ---------- id 唯一性 + 四元组 first-wins 去重（REQ-001 / DD-007） ----------

    /** id 重复=硬错误；四元组归一后重复=保留首条 + WARN（带两 id + 行号），不阻断加载。 */
    private static final class Dedup {
        private final Map<String, Integer> seenIds = new HashMap<String, Integer>();
        private final Map<String, ExemptionEntry> firstByTuple = new LinkedHashMap<String, ExemptionEntry>();
        private final Map<String, Integer> firstLine = new HashMap<String, Integer>();

        void accept(ExemptionEntry e, int lineNo, List<ExemptionEntry> out) {
            Integer prev = seenIds.get(e.id());
            if (prev != null) {
                throw fail(lineNo, "id 重复: \"" + e.id() + "\"（首次出现于 line " + prev + "）");
            }
            seenIds.put(e.id(), lineNo);
            String key = e.comparisonKey();
            ExemptionEntry first = firstByTuple.get(key);
            if (first != null) {
                warnDuplicate(first, firstLine.get(key), e, lineNo);
                return;
            }
            firstByTuple.put(key, e);
            firstLine.put(key, lineNo);
            out.add(e);
        }
    }
}
