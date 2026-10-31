package io.github.boyingliu01.whaleaudit.explain;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * PG {@code EXPLAIN (FORMAT JSON)} 的最小 JSON 解析器（包私有，单遍递归下降）。
 *
 * <h3>一、为什么自带解析器（维护边界）</h3>
 * <p>见 {@link PgJsonValue} 的类注释：不为读一条执行计划给接入方引入 JSON 库依赖。
 * 本类只承诺覆盖 PG {@code EXPLAIN (FORMAT JSON)} 的实测形状（PG 13–16），
 * <b>不承诺完整 JSON 规范</b>；未来换成熟 JSON 库时只替换本类，
 * 输出契约（{@link PgJsonValue} 的取值语义 + 三项上限 + 重复键取首次）不变。</p>
 *
 * <h3>二、三项上限（防「一个畸形计划把采集线程拖垮」）</h3>
 * <table border="1">
 *   <caption>上限</caption>
 *   <tr><th>项</th><th>上限</th><th>为什么是这个数</th></tr>
 *   <tr><td>输入字节数</td><td>1 MiB（UTF-8）</td>
 *       <td>PG 单条语句的计划 JSON 实测在 KB 量级；1 MiB 已经比「正常计划」大三个数量级，
 *           再大只可能是异常输入</td></tr>
 *   <tr><td>嵌套深度</td><td>100</td>
 *       <td>PG 计划的实际深度是个位数（JOIN 嵌套），100 足够宽松，
 *           同时挡住「深嵌套爆栈」这类输入</td></tr>
 *   <tr><td>值节点数</td><td>10000</td>
 *       <td>与深度上限互补：宽而浅的畸形输入靠它挡住</td></tr>
 * </table>
 * <p><b>字节数按 code point 累计，不调用 {@code getBytes(UTF_8)}</b>：
 * 后者会为整串再分配一份字节数组（1 MiB 输入 = 再来 1 MiB 垃圾），
 * 而我们只需要知道「有没有超过 1 MiB」。</p>
 *
 * <h3>三、失败一律返回 null，绝不抛异常</h3>
 * <p>解析是旁路只读动作（HC-1 fail-open）：非法输入、截断、超限、深度炸弹，
 * 一律收敛为「解析不出来」= 没有计划证据，而不是把采集线程的失败计数污染成
 * 「采集失败」，更不能让异常外溢到业务路径。内部用包私有 {@link ParseException}
 * 表达失败，入口 catch 后返回 null。</p>
 *
 * <h3>四、重复键取首次</h3>
 * <p>PG 官方 EXPLAIN 不产生重复键。本解析器固定「<b>取首次出现</b>」：
 * ① 语义确定，便于夹具固化；② 若未来 PG 版本真的产生重复键，
 * 取首次会掩盖后值 —— 换解析器时必须显式适配这一语义（设计 §5.2 已登记该风险）。</p>
 *
 * <p>本类无状态（状态全在实例字段里），每个实例只解析一份文档，可单线程使用。</p>
 */
final class PgPlanJsonParser {

    /** 输入上限：1 MiB（UTF-8 字节）。 */
    static final int MAX_INPUT_BYTES = 1024 * 1024;

    /** 嵌套深度上限（对象/数组各算一层）。 */
    static final int MAX_DEPTH = 100;

    /** 值节点数上限。 */
    static final int MAX_NODES = 10000;

    /** 简单转义字符 → 实际字符（Unicode 转义单独处理）。 */
    private static final Map<Character, String> SIMPLE_ESCAPES;

    static {
        Map<Character, String> m = new LinkedHashMap<Character, String>();
        m.put('"', "\"");
        m.put('\\', "\\");
        m.put('/', "/");
        m.put('b', "\b");
        m.put('f', "\f");
        m.put('n', "\n");
        m.put('r', "\r");
        m.put('t', "\t");
        SIMPLE_ESCAPES = Collections.unmodifiableMap(m);
    }

    private final String text;
    private int pos;
    private int depth;
    private int nodes;
    private int byteCount;

    private PgPlanJsonParser(String text) {
        this.text = text;
    }

    /**
     * 解析入口。
     *
     * @param text 待解析文本，可为 null
     * @return 解析结果；非法输入/超限/截断时返回 null（绝不抛异常）
     */
    static PgJsonValue parse(String text) {
        // 字符数 ≥ 字节数的反面不成立，但字符数 > 上限时字节数必然 > 上限 → 可先按字符数快速拒绝。
        // 这一步避免为「明显超限」的输入做完整扫描。
        if (text == null || text.length() > MAX_INPUT_BYTES) {
            return null;
        }
        try {
            return new PgPlanJsonParser(text).parseDocument();
        } catch (ParseException e) {
            return null;
        }
    }

    // ------------------------------------------------------------------
    // 文档与值
    // ------------------------------------------------------------------

    private PgJsonValue parseDocument() {
        skipWhitespace();
        PgJsonValue value = parseValue();
        skipWhitespace();
        if (pos < text.length()) {
            throw new ParseException("文档尾部存在多余内容");
        }
        return value;
    }

    private PgJsonValue parseValue() {
        countNode();
        char c = peek();
        if (c == '{') {
            return parseObject();
        }
        if (c == '[') {
            return parseArray();
        }
        if (c == '"') {
            return PgJsonValue.string(parseStringText());
        }
        return parseLiteralOrNumber();
    }

    private PgJsonValue parseLiteralOrNumber() {
        if (matchWord("true")) {
            return PgJsonValue.bool(true);
        }
        if (matchWord("false")) {
            return PgJsonValue.bool(false);
        }
        if (matchWord("null")) {
            return PgJsonValue.nullValue();
        }
        return PgJsonValue.number(parseNumberText());
    }

    // ------------------------------------------------------------------
    // 对象
    // ------------------------------------------------------------------

    private PgJsonValue parseObject() {
        expect('{');
        depth++;
        checkDepth();
        Map<String, PgJsonValue> members = new LinkedHashMap<String, PgJsonValue>();
        fillObjectMembers(members);
        depth--;
        return PgJsonValue.object(members);
    }

    private void fillObjectMembers(Map<String, PgJsonValue> members) {
        skipWhitespace();
        if (peek() == '}') {
            advance();
            return;
        }
        boolean more = true;
        while (more) {
            String key = readMemberKey();
            PgJsonValue value = readMemberValue();
            // 重复键取首次：后出现的同名键被丢弃（见类注释「四」）
            if (!members.containsKey(key)) {
                members.put(key, value);
            }
            more = continueAfterMember('}');
        }
    }

    private String readMemberKey() {
        skipWhitespace();
        String key = parseStringText();
        skipWhitespace();
        expect(':');
        return key;
    }

    private PgJsonValue readMemberValue() {
        skipWhitespace();
        return parseValue();
    }

    // ------------------------------------------------------------------
    // 数组
    // ------------------------------------------------------------------

    private PgJsonValue parseArray() {
        expect('[');
        depth++;
        checkDepth();
        List<PgJsonValue> items = new ArrayList<PgJsonValue>();
        fillArrayItems(items);
        depth--;
        return PgJsonValue.array(items);
    }

    private void fillArrayItems(List<PgJsonValue> items) {
        skipWhitespace();
        if (peek() == ']') {
            advance();
            return;
        }
        boolean more = true;
        while (more) {
            items.add(readArrayItem());
            more = continueAfterMember(']');
        }
    }

    private PgJsonValue readArrayItem() {
        skipWhitespace();
        return parseValue();
    }

    /**
     * 成员/元素之后的分隔处理：{@code ,} 继续，{@code closeChar} 结束。
     *
     * @param closeChar 对象的 {@code }} 或数组的 {@code ]}
     * @return true=还有下一个成员/元素
     */
    private boolean continueAfterMember(char closeChar) {
        skipWhitespace();
        char c = peek();
        if (c == ',') {
            advance();
            skipWhitespace();
            return true;
        }
        if (c == closeChar) {
            advance();
            return false;
        }
        throw new ParseException("期望 , 或结束符");
    }

    // ------------------------------------------------------------------
    // 字符串
    // ------------------------------------------------------------------

    /** 解析一个字符串字面量（含首尾引号）。 */
    private String parseStringText() {
        expect('"');
        StringBuilder sb = new StringBuilder();
        boolean closed = false;
        while (!closed) {
            closed = readStringChar(sb);
        }
        return sb.toString();
    }

    private boolean readStringChar(StringBuilder sb) {
        char c = peek();
        if (c == '"') {
            advance();
            return true;
        }
        appendStringChar(sb, c);
        return false;
    }

    private void appendStringChar(StringBuilder sb, char c) {
        if (c == '\\') {
            appendEscape(sb);
            return;
        }
        // 裸控制字符在 JSON 里非法；同时它也意味着字符串未闭合（读到串尾）
        if (c == '\0' || c < 0x20) {
            throw new ParseException("字符串未闭合或含控制字符");
        }
        sb.append(c);
        advance();
    }

    private void appendEscape(StringBuilder sb) {
        advance();
        char c = peek();
        if (c == 'u') {
            appendUnicodeEscape(sb);
            return;
        }
        String replacement = SIMPLE_ESCAPES.get(c);
        if (replacement == null) {
            throw new ParseException("非法转义");
        }
        sb.append(replacement);
        advance();
    }

    private void appendUnicodeEscape(StringBuilder sb) {
        advance();
        sb.append((char) readHex4());
    }

    private int readHex4() {
        int value = 0;
        for (int i = 0; i < 4; i++) {
            int digit = hexDigit(peek());
            if (digit < 0) {
                throw new ParseException("非法 \\u 转义");
            }
            value = value * 16 + digit;
            advance();
        }
        return value;
    }

    private static int hexDigit(char c) {
        if (c >= '0' && c <= '9') {
            return c - '0';
        }
        if (c >= 'a' && c <= 'f') {
            return c - 'a' + 10;
        }
        if (c >= 'A' && c <= 'F') {
            return c - 'A' + 10;
        }
        return -1;
    }

    // ------------------------------------------------------------------
    // 数字
    // ------------------------------------------------------------------

    private String parseNumberText() {
        int start = pos;
        parseNumberSign();
        parseIntegerPart();
        parseFractionPart();
        parseExponentPart();
        return text.substring(start, pos);
    }

    private void parseNumberSign() {
        if (peek() == '-') {
            advance();
        }
    }

    private void parseIntegerPart() {
        if (skipDigits() == 0) {
            throw new ParseException("数字缺少整数部分");
        }
    }

    private void parseFractionPart() {
        if (peek() != '.') {
            return;
        }
        advance();
        if (skipDigits() == 0) {
            throw new ParseException("数字的小数部分为空");
        }
    }

    private void parseExponentPart() {
        char c = peek();
        if (c != 'e' && c != 'E') {
            return;
        }
        advance();
        parseExponentSign();
        if (skipDigits() == 0) {
            throw new ParseException("数字的指数部分为空");
        }
    }

    private void parseExponentSign() {
        char c = peek();
        if (c == '+' || c == '-') {
            advance();
        }
    }

    private int skipDigits() {
        int count = 0;
        while (pos < text.length() && isDigit(text.charAt(pos))) {
            advance();
            count++;
        }
        return count;
    }

    private static boolean isDigit(char c) {
        return c >= '0' && c <= '9';
    }

    // ------------------------------------------------------------------
    // 词法辅助
    // ------------------------------------------------------------------

    private void skipWhitespace() {
        while (pos < text.length() && Character.isWhitespace(text.charAt(pos))) {
            advance();
        }
    }

    private boolean matchWord(String word) {
        if (!text.startsWith(word, pos)) {
            return false;
        }
        for (int i = 0; i < word.length(); i++) {
            advance();
        }
        return true;
    }

    private char peek() {
        return pos < text.length() ? text.charAt(pos) : '\0';
    }

    private void expect(char expected) {
        if (peek() != expected) {
            throw new ParseException("期望字符 " + expected);
        }
        advance();
    }

    /**
     * 前进一步并累计 UTF-8 字节数。
     *
     * <p>代理对按 4 字节计（UTF-8 编码长度），其余按 1/2/3 字节计。</p>
     */
    private void advance() {
        char c = text.charAt(pos);
        if (Character.isHighSurrogate(c) && pos + 1 < text.length()
                && Character.isLowSurrogate(text.charAt(pos + 1))) {
            byteCount += 4;
            pos += 2;
        } else {
            byteCount += utf8Length(c);
            pos++;
        }
        if (byteCount > MAX_INPUT_BYTES) {
            throw new ParseException("输入超过字节上限");
        }
    }

    private static int utf8Length(char c) {
        if (c < 0x80) {
            return 1;
        }
        if (c < 0x800) {
            return 2;
        }
        return 3;
    }

    private void countNode() {
        nodes++;
        if (nodes > MAX_NODES) {
            throw new ParseException("节点数超过上限");
        }
    }

    private void checkDepth() {
        if (depth > MAX_DEPTH) {
            throw new ParseException("嵌套深度超过上限");
        }
    }

    // ------------------------------------------------------------------
    // 内部类型（必须置于所有成员之后，满足 InnerTypeLastCheck）
    // ------------------------------------------------------------------

    /** 内部失败信号：包私有，入口处统一 catch 后转为 null。 */
    static final class ParseException extends RuntimeException {

        private static final long serialVersionUID = 1L;

        ParseException(String message) {
            super(message);
        }
    }
}
