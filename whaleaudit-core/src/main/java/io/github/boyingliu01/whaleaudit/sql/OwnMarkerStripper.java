package io.github.boyingliu01.whaleaudit.sql;

import com.alibaba.druid.DbType;

import java.util.regex.Pattern;

/**
 * 剥离本工具注入的染色注释。
 *
 * <p><b>为什么需要</b>：Druid 1.2.25 在 PG/Oracle 的参数化输出中丢弃注释，
 * 1.2.28 起会保留注释。若不处理，同一条模板「染色前」与「染色后」会得到两个
 * 指纹，把模板缓存和归因解析拆成两套键。染色注释不参与 SQL 语义，因此在进入
 * 解析/指纹之前统一剥离。</p>
 *
 * <p><b>识别边界</b>：只识别与 {@code attribution.SqlMarking} 注入形态完全一致的
 * 注释（{@code whaleAudit: 类名#方法名}），并且只在注释位置识别；
 * 字符串字面量、引号标识符、行注释里的同名文本原样保留，业务 SQL 自带的其它
 * 注释也不受影响。这样既消除了染色对指纹的影响，又不会改写业务 SQL 的字面量。</p>
 *
 * <p><b>方言相关词法</b>：注释与转义的识别按目标方言区分，因为同一段文本在不同
 * 方言里的词法边界不同：PostgreSQL 的块注释可嵌套；MySQL 的块注释不嵌套、支持
 * {@code #} 行注释、且 {@code --} 之后必须有空白；只有 MySQL 的字符串默认用反斜杠
 * 转义。统一按 PostgreSQL 语义扫描会在 MySQL 业务 SQL 上过度消费文本，反过来则会
 * 漏掉真正的注释边界——两种方向都会让标记剥离位置偏离实际注释。</p>
 *
 * <p><b>方言覆盖范围</b>：MySQL/MariaDB 与 PostgreSQL 的词法按各自规则精确实现；
 * 其它方言（Oracle、SQL Server 等）按标准 SQL 近似处理——块注释不嵌套、无反斜杠
 * 转义。已知近似点：T-SQL 的块注释可嵌套、Oracle 的 {@code q'[...]'} 字符串、
 * MySQL 的 {@code NO_BACKSLASH_ESCAPES}/{@code ANSI_QUOTES} sql_mode、MySQL 可执行
 * 注释 {@code /*!50000 ... *}{@code /} 与优化器提示 {@code /*+ ... *}{@code /}、
 * 以及 {@code --} 后跟不换行空格等 Unicode 空白时的边界判定，均未建模。
 * 这些形态里若出现本工具标记的同名文本，最坏结果是剥离位置与真实注释边界不一致：
 * 要么漏剥（同一模板多出一个指纹），要么多剥一段注释内文本（注释不参与 SQL 语义）；
 * 不会改动字符串字面量或引号标识符等参与语义的文本。需要精确支持的方言应扩展
 * {@code Syntax}，不要放宽匹配规则。</p>
 *
 * <p><b>与 PG dollar-quote 改写的边界</b>：{@code PgDollarQuoteRewriter} 会把
 * dollar-quote 内容包进单引号字面量并双写内嵌单引号；内容含反斜杠时（如
 * {@code $q$a\'$q$}），改写结果在按反斜杠转义的解析器下可能提前闭合。该形态
 * 染色前后走同一条 fail-open 路径（都解析失败、都不产出指纹），不会让同一模板
 * 在染色前后分裂成两个指纹；本类只保证不把字面量内的标记误判成注释。</p>
 *
 * <p><b>无标记时零拷贝</b>：文本里没有 {@code whaleAudit} 时直接返回原对象，
 * 这是所有正常审计语句的路径。</p>
 */
public final class OwnMarkerStripper {

    /** 标记正文与 {@code attribution.SqlMarking} 的 SAFE_TEXT 保持一致：类名#方法名。 */
    private static final Pattern MARKER = Pattern.compile(
            "/\\*\\s*whaleAudit:\\s*[A-Za-z0-9_$.]+#[A-Za-z0-9_$]+\\s*\\*/");

    private static final String LABEL = "whaleAudit";

    private OwnMarkerStripper() {
    }

    /**
     * 按指定方言的词法剥离自有标记；方言为 {@code null} 时按标准 SQL 处理。
     *
     * <p>生产路径必须传入真实方言（{@code SqlParser.normalizeForDialect} 的
     * {@code dbType} 本就来自调用方）。{@code null} 只用于按标准 SQL 词法验证
     * 剥离器本身的单元测试与内部工具，不要在生产代码里传。</p>
     *
     * @return 剥离后的文本；没有可剥离内容时返回原对象
     */
    public static String strip(String sql, DbType dbType) {
        if (sql == null || sql.indexOf(LABEL) < 0 || sql.indexOf("/*") < 0) {
            return sql;
        }
        Syntax syntax = Syntax.of(dbType);
        StringBuilder out = new StringBuilder(sql.length());
        int i = 0;
        int n = sql.length();
        while (i < n) {
            i = copyNext(sql, i, out, syntax);
        }
        return out.toString();
    }

    /** 按词法位置复制下一个片段，返回下一个待处理下标。 */
    private static int copyNext(String sql, int i, StringBuilder out, Syntax syntax) {
        char c = sql.charAt(i);
        if (c == '\'' || c == '"' || c == '`') {
            return copyQuoted(sql, i, c, out, syntax);
        }
        if (c == '-' && isDashDashComment(sql, i, syntax)) {
            return copyLineComment(sql, i, out);
        }
        if (c == '#' && syntax.hashLineComments) {
            return copyLineComment(sql, i, out);
        }
        if (startsWith(sql, i, "/*")) {
            return copyBlockComment(sql, i, out, syntax.nestedBlockComments);
        }
        out.append(c);
        return i + 1;
    }

    /**
     * {@code --} 是否为行注释起点。MySQL 要求其后紧跟空白/控制字符或已到末尾，
     * 否则 {@code a--b} 是减法表达式；其余方言一律视为注释。
     */
    private static boolean isDashDashComment(String sql, int i, Syntax syntax) {
        if (!startsWith(sql, i, "--")) {
            return false;
        }
        if (!syntax.dashDashRequiresSpace) {
            return true;
        }
        int next = i + 2;
        if (next >= sql.length()) {
            return true;
        }
        char c = sql.charAt(next);
        return Character.isWhitespace(c) || Character.isISOControl(c);
    }

    private static boolean startsWith(String sql, int i, String token) {
        return i + token.length() <= sql.length() && sql.startsWith(token, i);
    }

    /**
     * 原样复制一段引号文本（字符串或引号标识符），返回闭合引号之后的位置。
     *
     * <p>反斜杠转义只在目标方言确实如此时才生效：MySQL 的引号字符串默认支持；
     * PostgreSQL 只对 {@code E'...'} 生效；双引号标识符在 PostgreSQL/Oracle 里
     * 只用双写转义。把所有引号都按 MySQL 规则处理，会让 PG 的普通字符串把后续 SQL
     * 误吞进字面量。</p>
     */
    private static int copyQuoted(String sql, int start, char quote, StringBuilder out, Syntax syntax) {
        boolean backslashEscapes = usesBackslashEscapes(sql, start, quote, syntax);
        int n = sql.length();
        out.append(quote);
        int i = start + 1;
        while (i < n) {
            char c = sql.charAt(i);
            if (backslashEscapes && c == '\\' && i + 1 < n) {
                out.append(c).append(sql.charAt(i + 1));
                i += 2;
                continue;
            }
            if (c == quote) {
                if (i + 1 < n && sql.charAt(i + 1) == quote) {
                    out.append(quote).append(quote);
                    i += 2;
                    continue;
                }
                out.append(quote);
                return i + 1;
            }
            out.append(c);
            i++;
        }
        return i;
    }

    /** 该段引号文本在当前方言下是否启用反斜杠转义。 */
    private static boolean usesBackslashEscapes(String sql, int start, char quote, Syntax syntax) {
        if (quote == '\'') {
            return syntax.backslashInSingleQuote
                    || (syntax.escapeStringPrefix && isEscapeStringPrefix(sql, start));
        }
        return quote == '"' && syntax.backslashInDoubleQuote;
    }

    /** PostgreSQL 的 {@code E'...'} 转义字符串：前缀 E/e 不能是标识符的一部分。 */
    private static boolean isEscapeStringPrefix(String sql, int quoteIndex) {
        if (quoteIndex == 0) {
            return false;
        }
        char prev = sql.charAt(quoteIndex - 1);
        if (prev != 'E' && prev != 'e') {
            return false;
        }
        return quoteIndex == 1 || !isIdentifierPart(sql.charAt(quoteIndex - 2));
    }

    private static boolean isIdentifierPart(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '$';
    }

    /** 原样复制行注释（含换行），返回下一行位置。 */
    private static int copyLineComment(String sql, int start, StringBuilder out) {
        int i = start;
        int n = sql.length();
        while (i < n) {
            char c = sql.charAt(i++);
            out.append(c);
            if (c == '\n') {
                break;
            }
        }
        return i;
    }

    /**
     * 复制块注释；若整段注释与本工具标记完全一致则丢弃（不写入 out）。
     *
     * <p>结束位置按方言确定：PostgreSQL 允许块注释嵌套，提前在第一个
     * {@code *}{@code /} 收尾会把注释后半段当成 SQL 代码；MySQL/Oracle/标准 SQL
     * 在第一个 {@code *}{@code /} 处结束。</p>
     */
    private static int copyBlockComment(String sql, int start, StringBuilder out, boolean nested) {
        int end = findBlockCommentEnd(sql, start, nested);
        if (end < 0) {
            out.append(sql, start, sql.length());
            return sql.length();
        }
        String comment = sql.substring(start, end);
        if (!MARKER.matcher(comment).matches()) {
            out.append(comment);
        }
        return end;
    }

    /** 返回块注释结束后的下标；注释未闭合时返回 -1。 */
    private static int findBlockCommentEnd(String sql, int start, boolean nested) {
        if (!nested) {
            int end = sql.indexOf("*/", start + 2);
            return end < 0 ? -1 : end + 2;
        }
        int depth = 0;
        int i = start;
        int n = sql.length();
        while (i < n) {
            if (startsWith(sql, i, "/*")) {
                depth++;
                i += 2;
            } else if (startsWith(sql, i, "*/")) {
                depth--;
                i += 2;
                if (depth == 0) {
                    return i;
                }
            } else {
                i++;
            }
        }
        return -1;
    }

    /** 目标方言的词法开关；只收录会改变扫描边界的差异。 */
    private static final class Syntax {

        static final Syntax STANDARD = new Syntax(false, false, false, false, false, false);
        static final Syntax MYSQL = new Syntax(false, true, true, true, true, false);
        static final Syntax POSTGRESQL = new Syntax(true, false, false, false, false, true);

        final boolean nestedBlockComments;
        final boolean hashLineComments;
        final boolean dashDashRequiresSpace;
        final boolean backslashInSingleQuote;
        final boolean backslashInDoubleQuote;
        final boolean escapeStringPrefix;

        private Syntax(boolean nestedBlockComments, boolean hashLineComments,
                       boolean dashDashRequiresSpace, boolean backslashInSingleQuote,
                       boolean backslashInDoubleQuote, boolean escapeStringPrefix) {
            this.nestedBlockComments = nestedBlockComments;
            this.hashLineComments = hashLineComments;
            this.dashDashRequiresSpace = dashDashRequiresSpace;
            this.backslashInSingleQuote = backslashInSingleQuote;
            this.backslashInDoubleQuote = backslashInDoubleQuote;
            this.escapeStringPrefix = escapeStringPrefix;
        }

        static Syntax of(DbType dbType) {
            if (dbType == DbType.mysql || dbType == DbType.mariadb) {
                return MYSQL;
            }
            if (dbType == DbType.postgresql) {
                return POSTGRESQL;
            }
            return STANDARD;
        }
    }
}
