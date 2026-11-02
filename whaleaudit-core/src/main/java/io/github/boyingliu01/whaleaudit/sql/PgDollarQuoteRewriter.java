package io.github.boyingliu01.whaleaudit.sql;

/**
 * PG dollar-quote 归一化：{@code $$...$$} / {@code $tag$...$tag$} 改写为单引号字面量。
 *
 * <p><b>为什么需要</b>：Druid 1.2.25 不把 dollar-quote 当字符串，
 * {@code LIKE $$%abc$$} 会被解析成「{@code $$} 取模 {@code abc$$}」的表达式，
 * 解析结果与指纹都偏离 PG 语义。本类在 {@link SqlParser#normalizeForDialect} 内被调用，
 * 把 dollar-quote 改写为 Druid 能正确识别的单引号字面量：<b>内容原样保留</b>
 * （尤其前导 {@code %}），内部单引号双写转义。指针对同一文本生效，解析与指纹看到同一形态。</p>
 *
 * <p>1.2.28 已原生解析 dollar-quote；保留本改写是为了让同一 SQL 在升级前后得到
 * 逐字相同的指纹输入，避免升级本身造成模板缓存键漂移。</p>
 *
 * <p><b>不改写的情况</b>：{@code $1} 等位置参数（tags 必须以字母或下划线开头）、
 * 单/双/反引号串与注释内的 {@code $$}（它们不是结构字符）、未闭合的 dollar-quote
 * （语义未定，交给 Druid 解析失败兜底，而不是在这里自创补全规则）。</p>
 */
final class PgDollarQuoteRewriter {

    /**
     * 改写后 StringBuilder 的额外容量余量。
     *
     * <p>每个 dollar-quote 改写后净增 2 个字符（外层单引号），内部单引号还会各多一个。
     * 余量取 16 只是为了少几次扩容，不影响正确性（StringBuilder 会自动扩容）。</p>
     */
    private static final int CAPACITY_SLACK = 16;

    private PgDollarQuoteRewriter() {
    }

    /**
     * 主循环的推进量：{@code skipped} 必须是严格大于当前位置的结束下标，否则按字符步进。
     *
     * <p>为什么不能直接信被调方：{@link SqlLexicalSkipper#skipNonStructural} 目前对普通字符
     * 返回 -1、对结构字符返回大于起点的下标，两种情况都能让循环前进。但这是一条<b>口头约定</b>：
     * 一旦它漂移成「返回等于起点」（比如把「跳过失败」误写成「起点本身」），
     * 本循环会原地打转——解析路径上的死循环不会抛异常，只会把请求线程挂死。
     * 与 {@code SqlTailAnchor.nextChunkEnd} 同样加一道 {@code end > i ? end : i + 1} 的守卫，
     * 把「约定」变成「结构上不可能」。</p>
     *
     * @param i       当前下标
     * @param skipped 跳过的结构段结束下标（-1 表示无结构段）
     * @return 新的下标，严格大于 {@code i}
     */
    static int nextAdvance(int i, int skipped) {
        return skipped > i ? skipped : i + 1;
    }

    /**
     * 改写文本中的全部 dollar-quote；无 dollar-quote 时原样返回（不分配新串）。
     */
    static String rewrite(String sql) {
        if (sql == null || sql.isEmpty()) {
            return sql;
        }
        final int n = sql.length();
        StringBuilder out = null;
        int copyFrom = 0;
        int i = 0;
        while (i < n) {
            if (sql.charAt(i) == '$') {
                DollarQuote quote = matchDollarQuote(sql, i);
                if (quote == null) {
                    i++;
                    continue;
                }
                if (out == null) {
                    out = new StringBuilder(n + CAPACITY_SLACK);
                }
                out.append(sql, copyFrom, i);
                appendQuotedLiteral(out, sql, quote);
                i = quote.end;
                copyFrom = i;
                continue;
            }
            int skipped = SqlLexicalSkipper.skipNonStructural(sql, i);
            i = nextAdvance(i, skipped);
        }
        if (out == null) {
            return sql;
        }
        out.append(sql, copyFrom, n);
        return out.toString();
    }

    /** 从 start 处的 {@code $} 起匹配一个完整 dollar-quote；不是或未闭合返回 null。 */
    private static DollarQuote matchDollarQuote(String sql, int start) {
        final int n = sql.length();
        int i = start + 1;
        if (i < n && SqlLexicalSkipper.isTagStartChar(sql.charAt(i))) {
            i++;
            while (i < n && SqlLexicalSkipper.isTagBodyChar(sql.charAt(i))) {
                i++;
            }
        }
        if (i >= n || sql.charAt(i) != '$') {
            return null; // $1、$foo 等非 dollar-quote 形态
        }
        String tag = sql.substring(start, i + 1); // 含两侧 $
        int close = sql.indexOf(tag, i + 1);
        if (close < 0) {
            return null; // 未闭合：原样保留
        }
        return new DollarQuote(i + 1, close, close + tag.length());
    }

    /** 内容区按单引号字面量输出：内部单引号双写，其余字符原样（保留 % 等）。 */
    private static void appendQuotedLiteral(StringBuilder out, String sql, DollarQuote quote) {
        out.append('\'');
        for (int i = quote.contentStart; i < quote.contentEnd; i++) {
            char c = sql.charAt(i);
            if (c == '\'') {
                out.append('\'');
            }
            out.append(c);
        }
        out.append('\'');
    }

    /** 一个匹配成功的 dollar-quote 区间：[contentStart, contentEnd) 为内容，end 为闭合后下标。 */
    private static final class DollarQuote {
        private final int contentStart;
        private final int contentEnd;
        private final int end;

        DollarQuote(int contentStart, int contentEnd, int end) {
            this.contentStart = contentStart;
            this.contentEnd = contentEnd;
            this.end = end;
        }
    }
}
