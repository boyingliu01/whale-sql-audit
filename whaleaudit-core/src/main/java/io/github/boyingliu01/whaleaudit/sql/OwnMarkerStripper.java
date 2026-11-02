package io.github.boyingliu01.whaleaudit.sql;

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
     * 返回剥离自有标记后的 SQL；没有可剥离内容时返回原对象。
     */
    public static String strip(String sql) {
        if (sql == null || sql.indexOf(LABEL) < 0 || sql.indexOf("/*") < 0) {
            return sql;
        }
        StringBuilder out = new StringBuilder(sql.length());
        int i = 0;
        int n = sql.length();
        while (i < n) {
            i = copyNext(sql, i, out);
        }
        return out.toString();
    }

    /** 按词法位置复制下一个片段，返回下一个待处理下标。 */
    private static int copyNext(String sql, int i, StringBuilder out) {
        char c = sql.charAt(i);
        if (c == '\'' || c == '"' || c == '`') {
            return copyQuoted(sql, i, c, out);
        }
        if (startsWith(sql, i, "--")) {
            return copyLineComment(sql, i, out);
        }
        if (startsWith(sql, i, "/*")) {
            return copyBlockComment(sql, i, out);
        }
        out.append(c);
        return i + 1;
    }

    private static boolean startsWith(String sql, int i, String token) {
        return i + token.length() <= sql.length() && sql.startsWith(token, i);
    }

    /** 原样复制一段引号文本（字符串或引号标识符），返回闭合引号之后的位置。 */
    private static int copyQuoted(String sql, int start, char quote, StringBuilder out) {
        int n = sql.length();
        out.append(quote);
        int i = start + 1;
        while (i < n) {
            char c = sql.charAt(i);
            if (c == '\\' && i + 1 < n) {
                // MySQL 字符串/标识符的反斜杠转义；宁可多跳过一位，也不误判闭合引号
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
     * <p>按嵌套深度寻找结束位置：PostgreSQL 允许块注释嵌套，提前在第一个
     * {@code *}{@code /} 收尾会把注释后半段当成 SQL 代码。</p>
     */
    private static int copyBlockComment(String sql, int start, StringBuilder out) {
        int end = findBlockCommentEnd(sql, start);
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

    /** 返回最外层块注释结束后的下标；注释未闭合时返回 -1。 */
    private static int findBlockCommentEnd(String sql, int start) {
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
}
