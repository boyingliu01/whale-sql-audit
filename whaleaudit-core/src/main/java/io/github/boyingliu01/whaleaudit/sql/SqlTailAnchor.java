package io.github.boyingliu01.whaleaudit.sql;

/**
 * SQL 尾部锚点：定位「末尾标记注释」应当插入的位置。
 *
 * <h3>为什么需要锚点</h3>
 * <p>把归因标记直接拼在 SQL 末尾，会在两种常见形态下失去作用：</p>
 * <ul>
 *   <li>SQL 以行注释收尾（{@code SELECT 1 -- c}）：拼在末尾的标记被行注释整段吞掉，
 *       数据库侧（慢日志）根本看不到归因信息；</li>
 *   <li>SQL 以分号收尾（{@code SELECT 1;}）：标记落在分号之后，
 *       与「标记属于这条语句」的语义相反，解析器也可能把它算成下一条语句的碎片。</li>
 * </ul>
 *
 * <h3>锚点规则（设计 §4.4）</h3>
 * <ol>
 *   <li>从尾部向前跳过空白与尾部注释；</li>
 *   <li>若有效末尾是分号，标记插在分号<b>之前</b>；</li>
 *   <li>否则若存在尾部注释，标记插在<b>注释之前</b>；</li>
 *   <li>否则追加到末尾。</li>
 * </ol>
 *
 * <h3>为什么扫描复用 {@link SqlLexicalSkipper}</h3>
 * <p>分号与注释必须按<b>词法</b>而不是按字符判断：字符串字面量里的分号是数据，
 * 注释里的分号是装饰，两者都不是语句分隔符。词法知识只应有一份，
 * 故本类不自行实现扫描，而是复用 sql 层已有的 {@link SqlLexicalSkipper}。</p>
 *
 * <h3>为什么只有「最后一个片段」才有意义</h3>
 * <p>锚点关心的是 SQL 的<b>尾巴</b>，不是全文。前面任何一个注释块都不影响锚点，
 * 只有紧跟在最后一段代码之后的那组注释才决定标记该插在哪。因此本类只做一次
 * 单向扫描并记住「最后一段代码的结束位置」与「尾部注释组的起点」。</p>
 */
public final class SqlTailAnchor {

    private SqlTailAnchor() {
    }

    /**
     * 锚点下标：标记文本应插入在该下标处（{@code 0..sql.length()}）。
     *
     * @param sql 原始 SQL 文本
     * @return 插入位置；无尾分号、无尾部注释时返回文本长度（即追加到末尾）
     */
    public static int anchorIndex(String sql) {
        int codeEnd = lastCodeEnd(sql);
        if (endsWithSemicolon(sql, codeEnd)) {
            return codeEnd - 1;
        }
        int commentStart = firstCommentFrom(sql, codeEnd);
        return commentStart >= 0 ? commentStart : sql.length();
    }

    /**
     * {@code from} 起是否只剩「空白 + 注释 + 分号」，即没有真正的代码。
     *
     * <p>用于「这段文本后面是否已经是我们插过的标记」的判定：标记插在分号之前或
     * 尾部注释之前时，它后面会跟着这些装饰，因此幂等判定不能只认「标记在末尾」。</p>
     *
     * @param sql  原始 SQL 文本
     * @param from 判定起点（通常是标记注释的结束下标）
     * @return 尾部只有装饰时返回 {@code true}
     */
    public static boolean isTailOnly(String sql, int from) {
        int n = sql.length();
        int i = from;
        while (i < n) {
            int end = nextChunkEnd(sql, i);
            if (end < 0) {
                i++;
                continue;
            }
            if (!isTailChunk(sql, i)) {
                return false;
            }
            i = end;
        }
        return true;
    }

    /** 最后一段「代码」（非空白、非注释）的结束下标（不含）；没有代码时返回 -1。 */
    private static int lastCodeEnd(String sql) {
        int n = sql.length();
        int i = 0;
        int codeEnd = -1;
        while (i < n) {
            int end = nextChunkEnd(sql, i);
            if (end < 0) {
                i++;
                continue;
            }
            if (!SqlLexicalSkipper.isCommentStart(sql, i)) {
                codeEnd = end;
            }
            i = end;
        }
        return codeEnd;
    }

    /** 有效末尾是否为分号（即最后一段代码以分号收尾）。 */
    private static boolean endsWithSemicolon(String sql, int codeEnd) {
        return codeEnd > 0 && sql.charAt(codeEnd - 1) == ';';
    }

    /** 从 {@code from} 起第一处注释的起点；没有注释返回 -1。 */
    private static int firstCommentFrom(String sql, int from) {
        int i = skipWhitespaceFrom(sql, Math.max(from, 0));
        if (i < sql.length() && SqlLexicalSkipper.isCommentStart(sql, i)) {
            return i;
        }
        return -1;
    }

    /** 从 {@code from} 起第一处非空白字符的下标；其后全为空白时返回文本长度。 */
    private static int skipWhitespaceFrom(String sql, int from) {
        int i = from;
        while (i < sql.length() && Character.isWhitespace(sql.charAt(i))) {
            i++;
        }
        return i;
    }

    /**
     * 下一个片段的结束下标；空白返回 -1（调用方按字符步进）。
     *
     * <p>片段分三类：注释（整段跳过）、引号串（整段跳过）、普通字符（单字符）。</p>
     */
    private static int nextChunkEnd(String sql, int i) {
        if (Character.isWhitespace(sql.charAt(i))) {
            return -1;
        }
        if (SqlLexicalSkipper.isCommentStart(sql, i)) {
            return SqlLexicalSkipper.skipNonStructural(sql, i);
        }
        int end = SqlLexicalSkipper.skipNonStructural(sql, i);
        return end > i ? end : i + 1;
    }

    /** 尾部可接受的片段：注释与分号。字符串字面量不算——它意味着标记后面还有代码。 */
    private static boolean isTailChunk(String sql, int i) {
        return SqlLexicalSkipper.isCommentStart(sql, i) || sql.charAt(i) == ';';
    }
}
