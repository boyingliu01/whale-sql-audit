package io.github.boyingliu01.whaleaudit.sql;

/**
 * SQL 文本片段的跳过器：注释、引号串、PG dollar-quote。
 *
 * <h3>为什么单独成类</h3>
 * <p>{@link ReturningStripper} 只关心「结构字符」（分号、括号、顶层 RETURNING）；
 * 而「哪些区间根本不参与结构判定」是一份独立的、与 RETURNING 无关的 SQL 词法知识。
 * 两者混在一个类里，读代码的人必须在每一行判断「这是 SQL 词法还是 RETURNING 策略」。
 * 拆开之后，{@link ReturningStripper} 的主循环退化成「跳过装饰 → 推进一格 → 看结果」，
 * 而本类可以独立被其他需要「跳过字符串字面量」的场景复用与单独测试。</p>
 *
 * <h3>为什么全部是静态纯函数</h3>
 * <p>这些判定不持有任何状态：输入是「原串 + 下标」，输出是「下一个待检查下标」。
 * 做成实例方法只会诱使调用方缓存可变游标，从而让「同一次扫描内 SQL 被改过」
 * 这类缺陷成为可能。纯函数版天然可测、线程安全。</p>
 *
 * <h3>为什么「跳到末尾」是合法答案</h3>
 * <p>未闭合的注释 / 引号串一律返回 {@code length()}。这不是"猜一个值"：未闭合
 * 意味着后面的文本语义未定，交给 Druid 解析器裁决比在这里自创语义安全得多 ——
 * 本类只负责「不要在这些区间里误判关键字」。</p>
 */
final class SqlLexicalSkipper {

    private SqlLexicalSkipper() {
    }

    /**
     * 跳过不参与结构判定的片段（注释、引号串、美元引用），返回跳过后的下标。
     *
     * @param sql 原 SQL 文本
     * @param i   当前位置
     * @return 跳过后的下标；{@code -1} 表示当前位置不是这类片段，由调用方按结构字符处理
     */
    static int skipNonStructural(String sql, int i) {
        return skipNonStructural(sql, i, EscapeMode.ANY);
    }

    /**
     * 反斜杠在单引号字面量里的语义（issue #29）。
     *
     * <p>本来就是方言相关的：MySQL 默认反斜杠转义；PostgreSQL 自 9.1 起
     * {@code standard_conforming_strings=on} 是默认值，普通字面量里的反斜杠是普通字符，
     * 只有 {@code E'...'} 才转义。</p>
     */
    enum EscapeMode {
        /** 两种都认：E 串与「反斜杠即转义」都按转义处理（对未知方言最保守，即旧行为）。 */
        ANY,
        /** PostgreSQL 语义：仅 {@code E'...'} 转义。 */
        PG,
        /** MySQL 语义：单引号串里的反斜杠一律转义。 */
        MYSQL
    }

    /**
     * 按指定反斜杠语义跳过不参与结构判定的片段。
     *
     * @param mode 反斜杠语义；{@link EscapeMode#ANY} 与旧行为一致
     */
    static int skipNonStructural(String sql, int i, EscapeMode mode) {
        char c = sql.charAt(i);
        if (isLineCommentStart(sql, i, c)) {
            return skipLineComment(sql, i);
        }
        if (isBlockCommentStart(sql, i, c)) {
            return skipBlockComment(sql, i);
        }
        if (isQuoteChar(c)) {
            return skipQuoted(sql, i, c, mode);
        }
        if (c == '$') {
            return skipDollarQuoted(sql, i);
        }
        return -1;
    }

    /**
     * 位置 i 是否为<b>注释</b>起始（行注释或块注释）。
     *
     * <p>{@link #skipNonStructural} 把注释、引号串、美元引用一并跳过，调用方因此无法区分
     * 「跳过的是注释」与「跳过的是字符串」——而尾部锚点必须区分：字符串字面量里的
     * {@code ;} 是数据，注释里的 {@code ;} 是装饰，两者都不该被当成语句分隔符，
     * 但只有前者算「代码」。</p>
     */
    static boolean isCommentStart(String sql, int i) {
        char c = sql.charAt(i);
        return isLineCommentStart(sql, i, c) || isBlockCommentStart(sql, i, c);
    }

    /** from 起是否存在非空白字符。 */
    static boolean hasNonWhitespaceAfter(String sql, int from) {
        for (int j = from; j < sql.length(); j++) {
            if (!Character.isWhitespace(sql.charAt(j))) {
                return true;
            }
        }
        return false;
    }

    /** from 起是否存在「分号后还有非空白内容」（即后面还挂着其他语句）。 */
    static boolean hasMoreStatementsAfter(String sql, int from) {
        for (int j = from; j < sql.length(); j++) {
            if (sql.charAt(j) == ';' && hasNonWhitespaceAfter(sql, j + 1)) {
                return true;
            }
        }
        return false;
    }

    /** 位置 i 是否为行注释起始（两个连字符）。 */
    private static boolean isLineCommentStart(String sql, int i, char c) {
        return c == '-' && i + 1 < sql.length() && sql.charAt(i + 1) == '-';
    }

    /** 位置 i 是否为块注释起始（斜杠加星号）。 */
    private static boolean isBlockCommentStart(String sql, int i, char c) {
        return c == '/' && i + 1 < sql.length() && sql.charAt(i + 1) == '*';
    }

    /** 是否为引号类字符（单引号串、双引号标识符、反引号标识符）。 */
    private static boolean isQuoteChar(char c) {
        return c == '\'' || c == '"' || c == '`';
    }

    /** 行注释 {@code -- ...}：跳到行尾（不含换行符，由主循环步进）。 */
    private static int skipLineComment(String sql, int start) {
        int i = start;
        final int n = sql.length();
        while (i < n && sql.charAt(i) != '\n' && sql.charAt(i) != '\r') {
            i++;
        }
        return i;
    }

    /**
     * 块注释（slash-star 起、star-slash 止）：PG 支持<b>嵌套</b>块注释，按深度计数，
     * 仅在深度归零时结束。未闭合则跳到末尾（由 Druid 解析器裁决）。
     * 不计嵌套深度会导致 {@code DELETE ... /* /* *}{@code / RETURNING x *}{@code / WHERE id=1}
     * 在首个闭合符提前结束、误剥 RETURNING、对实际带 WHERE 的语句产生假阳性。
     */
    private static int skipBlockComment(String sql, int start) {
        int i = start + 2;
        final int n = sql.length();
        int depth = 1;
        while (i < n) {
            if (sql.charAt(i) == '/' && i + 1 < n && sql.charAt(i + 1) == '*') {
                depth++;
                i += 2;
            } else if (sql.charAt(i) == '*' && i + 1 < n && sql.charAt(i + 1) == '/') {
                depth--;
                i += 2;
                if (depth == 0) {
                    return i;
                }
            } else {
                i++;
            }
        }
        return n;
    }

    /**
     * 引号段：单引号字符串（{@code ''} 双写转义）、双引号标识符（{@code ""} 双写转义）、
     * 反引号标识符（MySQL，双写转义）。同时处理<b>反斜杠转义</b>（{@code \'} / {@code \"}）
     * ——覆盖 PG {@code E'...'} 字符串与通用转义写法，避免转义引号被误判为字符串结束、
     * 进而把串内的 RETURNING 字样误当关键字剥离（假阳性）。未闭合跳到末尾。
     *
     * <p><b>已知边界（PG 的 {@code standard_conforming_strings}）</b>：本方法对
     * <b>所有</b>引号一律把 {@code \} 当作转义符，即假定「反斜杠开启转义」。
     * PG 侧这个假设只对 {@code E'...'} 成立：普通字面量 {@code '...'} 是否把
     * {@code \} 当转义，取决于会话参数 {@code standard_conforming_strings}
     * （PG 9.1 起的默认值是 {@code on}，即普通字面量里 {@code \} 只是一个普通字符）。</p>
     *
     * <p><b>后果与方向</b>：在 {@code standard_conforming_strings = on} 下，
     * {@code 'a\'} 是「值为 {@code a\} 的字符串」，本方法却会越过那个收尾引号，
     * 把余下文本一并当成串内容——从而漏剥顶层 RETURNING、漏判串外的分号。
     * 漏剥 RETURNING 只影响「Druid 解析失败后的恢复路径」：
     * 该路径剥不掉 RETURNING，重试仍然失败，最终<b>fail-open 放行</b>，
     * 也就是<b>漏检</b>（该 SQL 没被检查），<b>不是误报</b>。
     * 方向与 fail-open 的默认口径一致：宁可漏检，不可误拦。</p>
     *
     * <p>本类不接收方言参数，因此无法按方言切换这条规则；
     * 若将来要按会话参数精确化，需要把方言（或该参数）传进扫描层。</p>
     */
    private static int skipQuoted(String sql, int start, char quote) {
        return skipQuoted(sql, start, quote, EscapeMode.ANY);
    }

    private static int skipQuoted(String sql, int start, char quote, EscapeMode mode) {
        // issue #29：反斜杠是否转义取决于**字面量前缀**，而不是全局假设。
        //   E'...'  —— 反斜杠开启转义（PG 语法的显式声明，与会话参数无关）
        //   '...'   —— standard_conforming_strings=on（PG 9.1+ 默认）时反斜杠是普通字符
        // 只对 E 前缀按转义处理，普通字面量里的 \ 当普通字符，与 PG 默认语义一致。
        boolean backslashEscapes = quote == '\'' && escapesBackslash(sql, start, mode);
        int i = start + 1;
        final int n = sql.length();
        while (i < n) {
            char c = sql.charAt(i);
            if (backslashEscapes && c == '\\') {
                i += 2; // 反斜杠转义：跳过被转义的字符（不自作字符串结束）
                continue;
            }
            if (c == quote) {
                if (i + 1 < n && sql.charAt(i + 1) == quote) {
                    i += 2; // 转义的双写引号
                    continue;
                }
                return i + 1;
            }
            i++;
        }
        return n;
    }

    /**
     * 该单引号前面是否是 {@code E} / {@code e} 前缀（PG 的转义字符串）。
     *
     * <p>只认「紧邻的单字母 E」且它本身不是标识符的一部分：
     * {@code name'E'} 这种写法在 PG 里是别名后接字面量，不是 E 串。
     * 也排除 {@code U&amp;'...'}（Oracle 风格）——本项目不处理该前缀，走普通字面量语义。</p>
     */
    /**
     * 该字面量里的反斜杠是否开启转义（issue #29）。
     *
     * <ul>
     *   <li>{@link EscapeMode#PG}：仅 {@code E'...'} 转义（与 standard_conforming_strings=on 一致）</li>
     *   <li>{@link EscapeMode#MYSQL}：单引号串一律转义</li>
     *   <li>{@link EscapeMode#ANY}：都按转义（旧行为，对未知方言最保守）</li>
     * </ul>
     */
    private static boolean escapesBackslash(String sql, int quoteIndex, EscapeMode mode) {
        if (mode == EscapeMode.MYSQL || mode == EscapeMode.ANY) {
            return true;
        }
        return isEscapeStringPrefix(sql, quoteIndex);
    }

    private static boolean isEscapeStringPrefix(String sql, int quoteIndex) {
        int p = quoteIndex - 1;
        if (p < 0) {
            return false;
        }
        char e = sql.charAt(p);
        if (e != 'E' && e != 'e') {
            return false;
        }
        if (p == 0) {
            return true;
        }
        char before = sql.charAt(p - 1);
        return !Character.isLetterOrDigit(before) && before != '_' && before != '$';
    }

    /**
     * PG dollar-quote：{@code $$ ... $$} 或 {@code $tag$ ... $tag$}。
     * 非 dollar-quote 形态的 {@code $}（如 JDBC 参数 {@code $1}）按普通字符步进。
     *
     * <p><b>tag 规则必须与 PG 一致</b>：tag 形似标识符（字母/数字/下划线），
     * 但<b>不能以数字开头</b>，因此 {@code $1$} 不是 dollar-quote。
     * {@link PgDollarQuoteRewriter} 复用本类的 tag 判定，两处不再各写一份规则。</p>
     */
    private static int skipDollarQuoted(String sql, int start) {
        final int n = sql.length();
        int tagEnd = dollarTagEnd(sql, start);
        if (tagEnd < 0) {
            return start + 1; // 不是 dollar-quote 起始（如 $1）
        }
        String tag = sql.substring(start, tagEnd + 1); // 含两侧 $
        int close = sql.indexOf(tag, tagEnd + 1);
        return close < 0 ? n : close + tag.length();
    }

    /**
     * dollar-quote tag 的闭合 {@code $} 下标；不是 dollar-quote 形态时返回 -1。
     *
     * <p>tag 形似标识符且不能以数字开头：{@code $1$} 不是 dollar-quote，
     * {@code $$}（空 tag）与 {@code $tag$} 是。</p>
     */
    private static int dollarTagEnd(String sql, int start) {
        final int n = sql.length();
        int i = start + 1;
        if (i < n && isTagStartChar(sql.charAt(i))) {
            i = skipTagBody(sql, i + 1);
        }
        if (i >= n || sql.charAt(i) != '$') {
            return -1;
        }
        return i;
    }

    /** 跳过 tag 的后续字符，返回下一个待判下标。 */
    private static int skipTagBody(String sql, int from) {
        final int n = sql.length();
        int i = from;
        while (i < n && isTagBodyChar(sql.charAt(i))) {
            i++;
        }
        return i;
    }

    /**
     * dollar-quote tag 的首字符：字母或下划线。
     *
     * <p>PG 规定 tag 形似标识符且不能以数字开头，故 {@code $1$} 不是 dollar-quote
     * （{@code $1} 是 JDBC 位置参数）。</p>
     */
    static boolean isTagStartChar(char c) {
        return c == '_' || (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
    }

    /** dollar-quote tag 的后续字符：字母、下划线或数字。 */
    static boolean isTagBodyChar(char c) {
        return isTagStartChar(c) || (c >= '0' && c <= '9');
    }
}
