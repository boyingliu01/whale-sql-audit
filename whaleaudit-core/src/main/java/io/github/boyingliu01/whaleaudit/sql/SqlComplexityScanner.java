package io.github.boyingliu01.whaleaudit.sql;

/**
 * 病态 SQL 的规模预检（D-07 修复，issue #50）。
 *
 * <h3>为什么需要它</h3>
 * <p>Druid {@code SQLUtils.parseStatements} 对 {@code OR}/{@code IN} 的每一项<b>递归</b>下降，
 * 因此<b>单条</b>超大语句（实测 268,931 B / 20,000 个 {@code OR} 项）就会在业务线程上抛
 * {@code StackOverflowError}。该溢出每次执行都会复现：既能拖慢业务线程，也能被用来
 * 稳定规避审计。本类在<b>调用解析器之前</b>按「单条 SQL 的规模」判定是否值得解析。</p>
 *
 * <h3>三个维度</h3>
 * <ol>
 *   <li><b>字节数</b>（{@code maxSqlBytes}）：兜底闸，挡住任何「文本本身大到不该进解析器」的输入；</li>
 *   <li><b>布尔项数</b>（{@code maxBooleanTerms}）：统计 {@code OR}/{@code AND} 连接词与
 *       {@code IN (...)} 列表的逗号分隔项数 —— 每一项都对应一层解析递归；</li>
 *   <li><b>括号深度</b>（{@code maxParenDepth}）：挡住 {@code ((((…))))} 型深嵌套与子查询嵌套。</li>
 * </ol>
 *
 * <h3>为什么与「SQL 条数」无关</h3>
 * <p>本类只看<b>一条</b> SQL 的内部结构。系统里有多少条不同的 SQL、模板缓存能装多少条，
 * 与解析栈溢出没有因果关系 —— 哪怕全系统只有这一条语句，2 万项 {@code OR} 照样溢出。</p>
 *
 * <h3>方向性：判决偏保守，处置 fail-open</h3>
 * <p>词法不确定处（未闭合引号/注释、超长 dollar-quote 标签）一律判超限，宁可短路也不冒险
 * 送进解析器。短路只意味着「这条 SQL 不被审计」，而 diag 链路对「不审计」的处置是
 * fail-open（放行 + 独立计数 + 上报），与解析失败同一口径 —— 宁可漏检，不可拖垮业务。</p>
 *
 * <h3>不算的数</h3>
 * <p>注释、字符串字面量、引号标识符、PG dollar-quote 里的 {@code OR}/括号/逗号都不是语法结构；
 * {@code WHERE remark = 'a OR b'} 不应被判超限。JDBC 位置参数 {@code $1} 不算 dollar-quote 起始。</p>
 */
public final class SqlComplexityScanner {

    /**
     * dollar-quote 标签的判定上限（同 {@link PgDollarQuoteRewriter} 的口径）：
     * 标签形似标识符，正常写法不超过几十字符；超出即判超限而非继续扫描。
     */
    private static final int MAX_DOLLAR_TAG_CHARS = 64;

    /** {@link #skipNonStructural} 的「不是非结构片段」返回值（0 已被「$1 前进一格」占用）。 */
    private static final int NOT_A_FRAGMENT = 0;

    /** {@link #step} 的「词法不确定」返回值：未闭合注释/引号、超长标签、括号超深。 */
    private static final int LEXICALLY_UNCERTAIN = -1;

    /** {@link #step} 的「OR/AND/IN 项数超限」返回值。 */
    private static final int TERM_OVERFLOW = -2;

    /** UTF-8 单字节编码上限（不含）：{@code c < 0x80} 为一字节。 */
    private static final char UTF8_ONE_BYTE_MAX = 0x80;
    /** UTF-8 编码宽度（字节数）：与上面的码点边界一一对应。 */
    private static final int UTF8_ONE_BYTE = 1;
    private static final int UTF8_TWO_BYTES = 2;
    private static final int UTF8_THREE_BYTES = 3;
    private static final int UTF8_SURROGATE_PAIR_BYTES = 4;

    /** 关键字长度：与下面 wordIs(...) 的字符序列一一对应，改字符必须同步改长度。 */
    private static final int WHERE_LEN = 5;
    private static final int HAVING_LEN = 6;
    private static final int AND_LEN = 3;
    private static final int OR_LEN = 2;

    /** UTF-8 双字节编码上限（不含）：{@code c < 0x800} 为二字节，否则进入三/四字节分支。 */
    private static final char UTF8_TWO_BYTE_MAX = 0x800;

    /** 结构字符：左/右圆括号与逗号，用于布尔区域记账。 */
    private static final char OPEN_PAREN = '(';
    private static final char CLOSE_PAREN = ')';
    private static final char COMMA = ',';

    /** JDBC 位置参数前缀（PG 的 {@code $1}），与 dollar-quote 起始区分。 */
    private static final char DOLLAR = '$';

    /** 需要整体跳过的引号族：单引号字符串、双引号/反引号标识符。 */
    private static final char SINGLE_QUOTE = '\'';
    private static final char DOUBLE_QUOTE = '"';
    private static final char BACKTICK = '`';

    /** 终止子句关键字长度：{@code GROUP}/{@code ORDER}/{@code LIMIT}。 */
    private static final int LEN_GROUP = 5;
    /** 终止子句关键字长度：{@code UNIONS}/{@code OFFSET}。 */
    private static final int LEN_UNION_OFFSET = 6;
    /** 终止子句关键字长度：{@code RETURNING}。 */
    private static final int LEN_RETURNING = 9;

    private SqlComplexityScanner() {
    }

    /**
     * 判定一条 SQL 是否超出规模阈值。
     *
     * @param sql      原始 SQL；{@code null} 视为超限（调用方已保证非空，此处只为 fail-closed）
     * @param maxBytes 字节数上限（UTF-8；{@code <= 0} 表示不限）
     * @param maxTerms OR/AND/IN 项数上限（{@code <= 0} 表示不限）
     * @param maxDepth 括号深度上限（{@code <= 0} 表示不限）
     * @return 首个命中的超限原因；未超限返回 {@code null}
     */
    public static Reason check(String sql, int maxBytes, int maxTerms, int maxDepth) {
        if (sql == null) {
            return Reason.BYTES;
        }
        if (maxBytes > 0 && utf8LengthExceeds(sql, maxBytes)) {
            return Reason.BYTES;
        }
        if (maxTerms <= 0 && maxDepth <= 0) {
            return null;
        }
        return scan(sql, maxTerms, maxDepth);
    }

    /**
     * UTF-8 编码后的字节数是否超过上限。
     *
     * <p>边算边比较、超限即返回，避免为超大串构造完整字节数组（那本身就是一次大块分配）。
     * 代理对按 4 字节计；孤立代理按 3 字节（与 {@link String#getBytes} 的替换字符一致）。</p>
     */
    static boolean utf8LengthExceeds(String sql, int maxBytes) {
        int count = 0;
        int i = 0;
        while (i < sql.length()) {
            char c = sql.charAt(i);
            int width;
            if (c < UTF8_ONE_BYTE_MAX) {
                width = UTF8_ONE_BYTE;
            } else if (c < UTF8_TWO_BYTE_MAX) {
                width = UTF8_TWO_BYTES;
            } else if (Character.isHighSurrogate(c) && i + 1 < sql.length()
                    && Character.isLowSurrogate(sql.charAt(i + 1))) {
                width = UTF8_SURROGATE_PAIR_BYTES;
                i++;
            } else {
                width = UTF8_THREE_BYTES;
            }
            count += width;
            if (count > maxBytes) {
                return true;
            }
            i++;
        }
        return false;
    }

    /**
     * 词法主循环：跳过非结构片段，把结构字符交给 {@link ScanState} 记账。
     *
     * <p>每轮必然前进（跳过片段至少前进 1，单词前进到词尾，其余前进 1），无死循环面。</p>
     */
    private static Reason scan(String sql, int maxTerms, int maxDepth) {
        final ScanState st = new ScanState(maxTerms, maxDepth);
        final int n = sql.length();
        int i = 0;
        while (i < n) {
            int next = step(sql, i, st);
            if (next == LEXICALLY_UNCERTAIN) {
                return Reason.PAREN_DEPTH;
            }
            if (next == TERM_OVERFLOW) {
                return Reason.BOOLEAN_TERMS;
            }
            i = next;
        }
        return null;
    }

    /**
     * 处理位置 {@code i} 起的一个片段，返回下一个待处理下标。
     *
     * <p>每次调用必然前进：非结构片段至少前进 1，单词前进到词尾，其余至少前进 1。</p>
     */
    private static int step(String sql, int i, ScanState st) {
        int skip = skipNonStructural(sql, i);
        if (skip != NOT_A_FRAGMENT) {
            return skip;
        }
        char c = sql.charAt(i);
        if (c == OPEN_PAREN) {
            return st.openParen() ? LEXICALLY_UNCERTAIN : i + 1;
        }
        if (c == CLOSE_PAREN) {
            st.closeParen();
            return i + 1;
        }
        if (isWordStart(c)) {
            return stepWord(sql, i, st);
        }
        if (c == COMMA && st.onComma()) {
            return TERM_OVERFLOW;
        }
        return i + 1;
    }

    private static int stepWord(String sql, int i, ScanState st) {
        int end = st.nextWordIndex(sql, i);
        return st.onWord(sql, i, end - i) ? TERM_OVERFLOW : end;
    }

    /**
     * 跳过从 {@code i} 起的一段非结构文本（注释 / 引号 / dollar-quote）。
     *
     * @return 片段之后的下标（必然 {@code > i}）；{@link #NOT_A_FRAGMENT} 表示这里不是片段；
     *         {@link #LEXICALLY_UNCERTAIN} 表示是片段但未闭合或标签过长
     */
    private static int skipNonStructural(String sql, int i) {
        if (isLineCommentStart(sql, i)) {
            return skipLineComment(sql, i);
        }
        if (isBlockCommentStart(sql, i)) {
            return skipBlockComment(sql, i);
        }
        char c = sql.charAt(i);
        if (c == SINGLE_QUOTE || c == DOUBLE_QUOTE || c == BACKTICK) {
            return skipQuoted(sql, i);
        }
        if (c == DOLLAR) {
            int end = skipDollarQuoted(sql, i);
            // 非 dollar-quote 形态（如 JDBC 参数 $1）返回 0：不是片段，按普通字符处理
            return end == 0 ? NOT_A_FRAGMENT : end;
        }
        return NOT_A_FRAGMENT;
    }

    private static boolean isWhereOrHaving(String sql, int start, int len) {
        return (len == WHERE_LEN && wordIs(sql, start, 'W', 'H', 'E', 'R', 'E'))
                || (len == HAVING_LEN && wordIs(sql, start, 'H', 'A', 'V', 'I', 'N', 'G'));
    }

    private static boolean isLineCommentStart(String sql, int i) {
        return sql.charAt(i) == '-' && i + 1 < sql.length() && sql.charAt(i + 1) == '-';
    }

    private static int skipLineComment(String sql, int start) {
        int i = start + 2;
        final int n = sql.length();
        while (i < n && sql.charAt(i) != '\n' && sql.charAt(i) != '\r') {
            i++;
        }
        return i;
    }

    private static boolean isBlockCommentStart(String sql, int i) {
        return sql.charAt(i) == '/' && i + 1 < sql.length() && sql.charAt(i + 1) == '*';
    }

    /** 块注释（支持 PG 嵌套）：返回闭合后下标；未闭合返回 -1（词法不确定）。 */
    private static int skipBlockComment(String sql, int start) {
        int i = start + 2;
        final int n = sql.length();
        int level = 1;
        while (i < n) {
            if (sql.charAt(i) == '/' && i + 1 < n && sql.charAt(i + 1) == '*') {
                level++;
                i += 2;
            } else if (sql.charAt(i) == '*' && i + 1 < n && sql.charAt(i + 1) == '/') {
                level--;
                i += 2;
                if (level == 0) {
                    return i;
                }
            } else {
                i++;
            }
        }
        return -1;
    }

    /**
     * 引号片段（双写转义）：返回闭合后下标；未闭合返回 -1（词法不确定）。
     *
     * <p><b>反斜杠只在 {@code E'...'} 中才是转义</b>：PG 9.1 起
     * {@code standard_conforming_strings} 默认为 {@code on}，普通字面量里的 {@code \}
     * 是普通字符。若像 {@link SqlLexicalSkipper} 那样对所有引号都跳过被反斜杠转义的字符，
     * 一个以 {@code \} 结尾的字面量（如 {@code 'C:\'}）会吞掉收尾引号，使后续全部文本
     * 被当作字符串内容 —— 超长语句因此漏判。本类的方向是「宁可判超限」，
     * 因此这里只认双写转义；{@code E'} 前缀不做特判，最坏结果是多算而非漏算。</p>
     */
    private static int skipQuoted(String sql, int start) {
        final char quote = sql.charAt(start);
        int i = start + 1;
        final int n = sql.length();
        while (i < n) {
            char c = sql.charAt(i);
            if (c == quote) {
                if (i + 1 < n && sql.charAt(i + 1) == quote) {
                    i += 2;
                    continue;
                }
                return i + 1;
            }
            i++;
        }
        return -1;
    }

    /**
     * dollar-quote（{@code $$ … $$} / {@code $tag$ … $tag$}）：
     * 返回闭合后下标；不是 dollar-quote 形态返回 0（调用方按普通字符前进）；
     * 是起始但未闭合、或标签过长时返回 -1（词法不确定）。
     *
     * <p><b>tag 不能以数字开头</b>：{@code $1} 是 JDBC 位置参数，{@code $1$} 不是引用起点。
     * 若把 {@code $1$ … $1$} 当成引用体，其中的 {@code OR} 会被一并跳过而漏计。
     * 下面用 {@link #isTagStartChar} 排除数字，{@code $1} / {@code $1$} 因此落到
     * 「下一个字符不是 '$'」→ 返回 0，逐个字符前进。</p>
     */
    private static int skipDollarQuoted(String sql, int start) {
        final int n = sql.length();
        int j = start + 1;
        if (j < n && isTagStartChar(sql.charAt(j))) {
            j++;
            while (j < n && isTagBodyChar(sql.charAt(j))) {
                j++;
            }
        }
        if (j >= n || sql.charAt(j) != '$') {
            return 0;
        }
        if (j - start - 1 > MAX_DOLLAR_TAG_CHARS) {
            return -1;
        }
        String tag = sql.substring(start, j + 1);
        int close = sql.indexOf(tag, j + 1);
        return close < 0 ? -1 : close + tag.length();
    }

    /** {@code IN} 后是否紧跟列表左括号（中间允许空白）。 */
    private static boolean isListStart(String sql, int from) {
        final int n = sql.length();
        int j = from;
        while (j < n && Character.isWhitespace(sql.charAt(j))) {
            j++;
        }
        return j < n && sql.charAt(j) == '(';
    }

    /** 布尔区域的终止子句（在区域同层出现即退出）。 */
    private static boolean isRegionTerminator(String sql, int wordStart, int len) {
        switch (len) {
            case LEN_GROUP:
                return isGroupOrderLimit(sql, wordStart);
            case LEN_UNION_OFFSET:
                return isUnionOffset(sql, wordStart);
            case LEN_RETURNING:
                return wordIs(sql, wordStart, 'R', 'E', 'T', 'U', 'R', 'N', 'I', 'N', 'G');
            default:
                return false;
        }
    }

    /** 长度 5 的终止子句：{@code GROUP} / {@code ORDER} / {@code LIMIT}。 */
    private static boolean isGroupOrderLimit(String sql, int wordStart) {
        return wordIs(sql, wordStart, 'G', 'R', 'O', 'U', 'P')
                || wordIs(sql, wordStart, 'O', 'R', 'D', 'E', 'R')
                || wordIs(sql, wordStart, 'L', 'I', 'M', 'I', 'T');
    }

    /** 长度 6 的终止子句：{@code UNIONS} / {@code OFFSET}（{@code UNIONS} 覆盖 {@code UNION ALL} 的词法）。 */
    private static boolean isUnionOffset(String sql, int wordStart) {
        return wordIs(sql, wordStart, 'U', 'N', 'I', 'O', 'N', 'S')
                || wordIs(sql, wordStart, 'O', 'F', 'F', 'S', 'E', 'T');
    }

    private static boolean wordIs(String sql, int from, char... upperChars) {
        if (from + upperChars.length > sql.length()) {
            return false;
        }
        for (int k = 0; k < upperChars.length; k++) {
            char c = sql.charAt(from + k);
            char u = c >= 'a' && c <= 'z' ? (char) (c - 'a' + 'A') : c;
            if (u != upperChars[k]) {
                return false;
            }
        }
        return true;
    }

    private static boolean isWordStart(char c) {
        return c == '_' || (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
    }

    private static boolean isWordChar(char c) {
        return isWordStart(c) || (c >= '0' && c <= '9');
    }

    private static boolean isTagStartChar(char c) {
        return c == '_' || (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
    }

    private static boolean isTagBodyChar(char c) {
        return isTagStartChar(c) || (c >= '0' && c <= '9');
    }

    /** 超限原因（三者互斥，取首个命中）。 */
    public enum Reason {
        /** 字节数超限 */
        BYTES,
        /** OR/AND/IN 项数超限 */
        BOOLEAN_TERMS,
        /** 括号嵌套深度超限，或词法状态不确定 */
        PAREN_DEPTH
    }
    /**
     * 扫描状态：括号深度、布尔区域、IN 列表区域与累计项数。
     *
     * <p>独立成类是为了把「哪些逗号算布尔项」这条易错规则集中在一处；
     * {@link #scan} 只负责词法切分。</p>
     *
     * <p><b>必须留在本类最后</b>：Checkstyle 9.3 的 {@code InnerTypeLastCheck} 只判
     * 「嵌套类型之后不能有字段或方法」，却对前缀加 {@code private static final} 的类
     * 递归下降，把其中每个方法都误报到<b>外层</b>类上。把嵌套类放在类型声明与方法之后，
     * 这条误报即消失，无需压制。</p>
     */
    private static final class ScanState {
        private final long termLimit;
        private final int depthLimit;
        private int depth;
        /** WHERE/HAVING 区域的括号深度；-1 表示不在区域内。 */
        private int regionDepth = -1;
        /** 正在扫描的 IN(...) 列表的括号深度；-1 表示不在 IN 列表内。 */
        private int inDepth = -1;
        private long terms;

        ScanState(int maxTerms, int maxDepth) {
            this.termLimit = maxTerms > 0 ? maxTerms : Long.MAX_VALUE;
            this.depthLimit = maxDepth;
        }
        /** 左括号：返回 true 表示超深。 */
        boolean openParen() {
            depth++;
            return depthLimit > 0 && depth > depthLimit;
        }

        void closeParen() {
            if (depth > 0) {
                depth--;
            }
            if (regionDepth >= 0 && depth < regionDepth) {
                regionDepth = -1;
            }
            if (inDepth >= 0 && depth < inDepth) {
                inDepth = -1;
            }
        }

        /**
         * 处理一个单词；返回 true 表示项数超限。
         *
         * <p>{@code OR}/{@code AND} 无需在 WHERE 区域内才计数：Druid 的布尔表达式解析在
         * 任何位置都逐项递归，而顶层多出几次计数只会让阈值略紧，不会漏放过长语句。
         * 唯一的例外是 IN 列表的直接层：那里每一项由逗号计，{@code (a, b) OR c} 中的
         * {@code OR} 属于列表之外，仍按连接词计。</p>
         */
        boolean onWord(String sql, int start, int len) {
            if (isConnector(sql, start, len) && !isAtInListLevel()) {
                return ++terms > termLimit;
            }
            if (len == 2 && wordIs(sql, start, 'I', 'N') && isListStart(sql, start + len)) {
                // IN (…)：左括号由主循环计入深度，这里只标记「列表内的逗号是递归点」
                if (inDepth < 0) {
                    inDepth = depth + 1;
                }
                return false;
            }
            trackBooleanRegion(sql, start, len);
            return false;
        }

        /** 从 {@code start} 起的单词之后的下标（主循环与 {@link #onWord} 共用同一单词边界）。 */
        int nextWordIndex(String sql, int start) {
            int end = start;
            while (end < sql.length() && isWordChar(sql.charAt(end))) {
                end++;
            }
            return end;
        }

        private boolean isAtInListLevel() {
            return inDepth >= 0 && depth == inDepth;
        }

        private static boolean isConnector(String sql, int start, int len) {
            return len == OR_LEN && wordIs(sql, start, 'O', 'R')
                    || len == AND_LEN && wordIs(sql, start, 'A', 'N', 'D');
        }

        /** 维护 WHERE/HAVING 区域：进入时记深度，到同层终止子句时退出。 */
        private void trackBooleanRegion(String sql, int start, int len) {
            if (isWhereOrHaving(sql, start, len)) {
                if (regionDepth < 0) {
                    regionDepth = depth;
                }
            } else if (regionDepth >= 0 && depth == regionDepth && isRegionTerminator(sql, start, len)) {
                regionDepth = -1;
            }
        }

        /** 逗号：WHERE/HAVING 区域顶层或 IN 列表顶层的逗号都是递归点。 */
        boolean onComma() {
            if (inDepth >= 0 && depth == inDepth) {
                return ++terms > termLimit;
            }
            if (regionDepth >= 0 && depth == regionDepth) {
                return ++terms > termLimit;
            }
            return false;
        }
    }
}
