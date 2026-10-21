package io.github.boyingliu01.whaleaudit.sql;

/**
 * 顶层 {@code RETURNING} 子句剥离器（issue #12 恢复路径专用）。
 *
 * <p><b>背景</b>：Druid 1.2.25 PG 方言不支持 {@code DELETE ... RETURNING}
 * （INSERT/UPDATE 的 RETURNING 均正常，唯 DELETE 报 ParserException）。
 * Prisma/Hibernate 的 delete 路径恒生成此形态，导致解析失败走 fail-open，
 * WH001 等规则对 ORM delete 全量失效（漏报盲区）。</p>
 *
 * <p><b>策略</b>：定位<b>顶层</b>（括号深度 0、不在任何引号/注释内）的
 * {@code RETURNING} 关键字，在其位置截断。RETURNING 是语句尾缀子句，
 * 剥除后主语句（DELETE ... WHERE ...）形态完整，可被现有规则正常评估；
 * 当前 WH001–WH008 无一规则检查 RETURNING 列表，剥离不改变任何规则结论。</p>
 *
 * <p><b>保守守卫</b>（宁可放弃恢复也不误伤）：</p>
 * <ul>
 *   <li>出现「分号后还有非空白内容」的未加引号分号（多语句）→ 返回 null 放弃：截断会丢语句</li>
 *   <li>括号深度 {@code > 0} 处的 RETURNING（子查询内）→ 不剥，只剥顶层</li>
 *   <li>引号（{@code ' " `}`）、行/块注释、PG dollar-quote（{@code $$ / $tag$}）
 *       内的 RETURNING 字样 → 跳过，不当关键字</li>
 * </ul>
 */
public final class ReturningStripper {

    private ReturningStripper() {
    }

    /**
     * 剥离 SQL 中顶层 RETURNING 子句。
     *
     * @param sql 原始 SQL（解析失败的语句）
     * @return 剥离后的 SQL；不存在顶层 RETURNING 或触发保守守卫时返回 null
     */
    public static String stripTopLevelReturning(String sql) {
        if (sql == null || sql.isEmpty()) {
            return null;
        }
        Scan scan = new Scan(sql);
        while (scan.i < scan.n) {
            // 先整体跳过不参与结构判定的片段（注释/引号串/美元引用）
            int skipped = skipNonStructural(sql, scan.i, sql.charAt(scan.i));
            if (skipped >= 0) {
                scan.i = skipped;
                continue;
            }
            // 再按结构字符分派；返回值语义见 Step
            Step step = scan.step();
            if (step.kind == Step.Kind.BAIL_OUT) {
                return null;
            }
            if (step.kind == Step.Kind.FOUND_RETURNING) {
                return trimTrailingWhitespace(sql.substring(0, step.cutAt));
            }
        }
        return null;
    }



    /**
     * 跳过不参与结构判定的片段（注释、引号串、美元引用），返回跳过后的下标。
     *
     * <p>这些片段内部的括号/分号/RETURNING 关键字都不应影响结构判定，因此必须先整体跳过。
     * 返回 -1 表示当前位置不是这类片段，由调用方继续按结构字符处理。</p>
     */
    private static int skipNonStructural(String sql, int i, char c) {
        if (isLineCommentStart(sql, i, c)) {
            return skipLineComment(sql, i);
        }
        if (isBlockCommentStart(sql, i, c)) {
            return skipBlockComment(sql, i);
        }
        if (isQuoteChar(c)) {
            return skipQuoted(sql, i, c);
        }
        if (c == '$') {
            return skipDollarQuoted(sql, i);
        }
        return -1;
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

    /** from 起是否存在非空白字符。 */
    private static boolean hasNonWhitespaceAfter(String sql, int from) {
        for (int j = from; j < sql.length(); j++) {
            if (!Character.isWhitespace(sql.charAt(j))) {
                return true;
            }
        }
        return false;
    }

    /** from 起是否存在「分号后还有非空白内容」（即 RETURNING 之后还挂着其他语句）。 */
    private static boolean hasMoreStatementsAfter(String sql, int from) {
        for (int j = from; j < sql.length(); j++) {
            if (sql.charAt(j) == ';' && hasNonWhitespaceAfter(sql, j + 1)) {
                return true;
            }
        }
        return false;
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
     * 不计嵌套深度会导致 {@code DELETE ... /* /* *​/ RETURNING x *​/ WHERE id=1}
     * 在首个 {@code *​/} 提前结束、误剥 RETURNING、对实际带 WHERE 的语句产生假阳性。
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
     * 反引号标识符（MySQL，双写转义）。同时处理<b>反斜杠转义</b>（{@code \'} / {@code \"})
     * ——覆盖 PG {@code E'...'} 字符串与通用转义写法，避免转义引号被误判为字符串结束、
     * 进而把串内的 RETURNING 字样误当关键字剥离（假阳性）。未闭合跳到末尾。
     */
    private static int skipQuoted(String sql, int start, char quote) {
        int i = start + 1;
        final int n = sql.length();
        while (i < n) {
            char c = sql.charAt(i);
            if (c == '\\') {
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
     * PG dollar-quote：{@code $$ ... $$} 或 {@code $tag$ ... $tag$}。
     * 非 dollar-quote 形态的 {@code $}（如 JDBC 参数 {@code $1}）按普通字符步进。
     */
    private static int skipDollarQuoted(String sql, int start) {
        int tagEnd = start + 1;
        final int n = sql.length();
        while (tagEnd < n && isTagChar(sql.charAt(tagEnd))) {
            tagEnd++;
        }
        if (tagEnd >= n || sql.charAt(tagEnd) != '$') {
            return start + 1; // 不是 dollar-quote 起始（如 $1）
        }
        String tag = sql.substring(start, tagEnd + 1); // 含两侧 $
        int close = sql.indexOf(tag, tagEnd + 1);
        return close < 0 ? n : close + tag.length();
    }

    private static boolean isTagChar(char c) {
        return c == '_' || (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9');
    }

    /**
     * 位置 i 是否为关键字 keyword 的词首匹配（大小写不敏感，且前一个字符不是标识符组成）。
     */
    private static boolean isKeywordAt(String sql, int i, String keyword) {
        final int kwLen = keyword.length();
        if (i + kwLen > sql.length()) {
            return false;
        }
        if (i > 0 && isWordChar(sql.charAt(i - 1))) {
            return false;
        }
        if (i + kwLen < sql.length() && isWordChar(sql.charAt(i + kwLen))) {
            return false;
        }
        return sql.regionMatches(true, i, keyword, 0, kwLen);
    }

    private static boolean isWordChar(char c) {
        return c == '_' || c == '$' || (c >= 'a' && c <= 'z')
                || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9');
    }

    private static String trimTrailingWhitespace(String s) {
        int end = s.length();
        while (end > 0 && Character.isWhitespace(s.charAt(end - 1))) {
            end--;
        }
        return s.substring(0, end);
    }

    // ---------- 扫描状态机载体（置于类末尾以满足 InnerTypeLast；Java 前向引用无需前置声明） ----------

    /** 扫描游标：持有 SQL、当前下标与括号深度，把「推进一格」的判定集中在一处。 */
    private static final class Scan {
        private final String sql;
        private final int n;
        private int i;
        private int depth;

        Scan(String sql) {
            this.sql = sql;
            this.n = sql.length();
        }

        /**
         * 处理当前位置的结构字符（分号 / 括号 / 顶层 RETURNING），推进游标。
         *
         * <p>把「认字符 + 改状态 + 决定下一步」收拢为一个方法，使主循环只剩
         * 「跳过装饰片段 → 推进一格 → 看结果」三步，避免分支堆叠在主循环里。</p>
         */
        Step step() {
            char c = sql.charAt(i);
            if (c == ';') {
                return onSemicolon();
            }
            if (c == '(') {
                depth++;
                i++;
                return Step.CONTINUE;
            }
            if (c == ')') {
                if (depth > 0) {
                    depth--;
                }
                i++;
                return Step.CONTINUE;
            }
            if (depth == 0 && isKeywordAt(sql, i, "returning")) {
                return onTopLevelReturning();
            }
            i++;
            return Step.CONTINUE;
        }

        /**
         * 分号处理：保守守卫——分号后若还有非空白内容即为多语句，截断会丢语句，放弃恢复；
         * 仅尾部终止分号（其后全空白）时放行并结束扫描。
         */
        private Step onSemicolon() {
            if (hasNonWhitespaceAfter(sql, i + 1)) {
                return Step.BAIL_OUT;
            }
            i = n;
            return Step.CONTINUE;
        }

        /**
         * 顶层 RETURNING：兜底守卫——其后若还有「分号 + 非空白」（第二条款语句），放弃恢复；
         * 否则记录截断位置。
         */
        private Step onTopLevelReturning() {
            if (hasMoreStatementsAfter(sql, i + "returning".length())) {
                return Step.BAIL_OUT;
            }
            return Step.foundAt(i);
        }
    }

    /** 扫描一步的结果：继续 / 放弃恢复 / 在指定位置截断。 */
    private static final class Step {
        enum Kind { CONTINUE, BAIL_OUT, FOUND_RETURNING }

        static final Step CONTINUE = new Step(Kind.CONTINUE, -1);
        static final Step BAIL_OUT = new Step(Kind.BAIL_OUT, -1);

        final Kind kind;
        final int cutAt;

        private Step(Kind kind, int cutAt) {
            this.kind = kind;
            this.cutAt = cutAt;
        }

        static Step foundAt(int cutAt) {
            return new Step(Kind.FOUND_RETURNING, cutAt);
        }
    }
}
