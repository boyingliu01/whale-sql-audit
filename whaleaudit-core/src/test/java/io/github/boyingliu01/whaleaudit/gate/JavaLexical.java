package io.github.boyingliu01.whaleaudit.gate;

/**
 * 禁止依赖门禁专用的最小词法工具（仅测试源码）。
 *
 * <h3>为什么不复用 {@code gateext.JavaLexer}</h3>
 * <p>{@code JavaLexer} 是更完整的词法剥离器，但它的<b>步骤顺序与本门禁的需求相反</b>：
 * 它直接在原文上剥注释与字面量。而本门禁处理的第一个问题恰恰是
 * <b>Unicode 转义必须先于一切词法处理</b>——这是 Java 语言规范的规定：</p>
 * <blockquote>
 * An eligible Unicode escape is translated to the corresponding character,
 * and this translation happens <b>before</b> any other lexical element is recognized.
 * </blockquote>
 * <p>后果很具体：{@code com.alibaba.druid.proxy.jdbc.<U+0043 转义>onnectionProxy} 在纯文本上
 * 搜不到包名，但它编译后<b>就是</b> {@code ConnectionProxy}。若先剥注释再解转义，
 * 还会漏掉 {@code // [U+000A] import ...} 这类「注释里的转义换行」形态。</p>
 *
 * <p>所以本类只做两件<b>有明确先后顺序</b>的事，并且顺序写在方法名里：
 * {@link #stripUnicodeEscapes} 先，{@link #stripCommentsAndLiterals} 后。
 * 两者都保持<b>字符偏移与换行位置不变</b>，使行号可以原样报告。</p>
 */
final class JavaLexical {

    /** Unicode 转义的十六进制位数。
     *
     * <p>写法是反斜杠 + {@code u} + 4 位十六进制——本文档刻意不写完整形态，
     * 因为{@code javac} 会在**词法分析前**处理转义，写在注释里也会被解码，
     * 把注释本身变成非法转义。**这条规则对本文件同样成立**，所以这里只能描述、不能举例。</p>
     */
    private static final int HEX_DIGITS = 4;

    /** 十六进制基数。 */
    private static final int HEX_RADIX = 16;

    /** 文本块定界符 {@code """} 的长度。 */
    private static final int TEXT_BLOCK_DELIMITER = 3;

    private JavaLexical() {
    }

    /**
     * 把 Java 的 Unicode 转义（反斜杠 + 一个或多个 u + 4 位十六进制）解码成实际字符。
     *
     * <p>解码后<b>用等量空格补齐</b>以保持偏移不变？不行——那会让
     * {@code [U+0043]} 变成长度不符的空白，破坏包名连续性。
     * 因此这里<b>允许长度变化</b>，并明确：调用方拿到的行号仍然正确，
     * 因为转义里不可能出现换行（{@code [U+000A]} 除外，见下）。</p>
     *
     * <p><b>「转义出的换行/回车」 特殊处理</b>：它们会在解转义后
     * <b>真的产生换行</b>，从而改变行号。这是 Java 规范的真实行为
     * （{@code // [U+000A] int x;} 里 {@code int x;} 不在注释内）。
     * 本方法<b>照实产生换行</b>而不是掩盖它——掩盖会得到错误的行号，
     * 而错误的行号比「少了这一行」更难排查。</p>
     *
     * @param src 原始源码
     * @return 解转义后的源码
     */
    static String stripUnicodeEscapes(String src) {
        if (src == null || src.indexOf("\\u") < 0) {
            return src;
        }
        StringBuilder out = new StringBuilder(src.length());
        int i = 0;
        int n = src.length();
        while (i < n) {
            char c = src.charAt(i);
            if (c == '\\' && isEligibleUnicodeEscape(src, i)) {
                // 跳过所有连续的 u：单个 u 与多个 u 等价（{@code \} 后接 u，再接 4 位十六进制）
                int j = i + 1;
                while (j < n && src.charAt(j) == 'u') {
                    j++;
                }
                if (j + HEX_DIGITS <= n && isHex4(src, j)) {
                    out.append((char) Integer.parseInt(src.substring(j, j + HEX_DIGITS), HEX_RADIX));
                    i = j + 4;
                    continue;
                }
            }
            out.append(c);
            i++;
        }
        return out.toString();
    }

    /**
     * 判断位置 {@code i} 的反斜杠是否构成一个<b>合法的</b> Unicode 转义起始。
     *
     * <p>Java 要求反斜杠前必须是<b>偶数个连续反斜杠</b>（即它不是被转义掉的那个）。
     * {@code "[U+0041]"} 在 Java 里是字符串 {@code [U+0041]}，不是一个转义——
     * 若不区分，会把本该保留的文本解码掉，反过来制造误报。</p>
     */
    private static boolean isEligibleUnicodeEscape(String src, int i) {
        int backslashes = 0;
        int k = i;
        while (k >= 0 && src.charAt(k) == '\\') {
            backslashes++;
            k--;
        }
        return backslashes % 2 == 1;
    }

    /** {@code src[from..from+4)} 是否全为十六进制数字。 */
    private static boolean isHex4(String src, int from) {
        if (from + HEX_DIGITS > src.length()) {
            return false;
        }
        for (int k = from; k < from + HEX_DIGITS; k++) {
            if (Character.digit(src.charAt(k), HEX_RADIX) < 0) {
                return false;
            }
        }
        return true;
    }

    /**
     * 把注释、字符串、字符字面量、文本块替换为空格（<b>保留换行</b>）。
     *
     * <p>保留换行有两个作用：① 行号不变；② 后续的行首匹配不会把两行粘成一行。</p>
     *
     * <p><b>未闭合构造一律 fail-closed</b>（抛 {@link IllegalStateException}）：
     * 一个未闭合的字符串会让「后面全部代码」被当成字面量，
     * 于是违规被静默吞掉——这正是本门禁要防的形态。
     * 真实源码不可能有未闭合构造（它编译不过），所以 fail-closed 不会制造误报。</p>
     *
     * @param src 已解 Unicode 转义的源码
     * @return 等长、仅注释与字面量被置为空白的源码
     */
    static String stripCommentsAndLiterals(String src) {
        char[] out = src.toCharArray();
        int i = 0;
        int n = src.length();
        while (i < n) {
            char c = src.charAt(i);
            if (c == '/' && i + 1 < n && src.charAt(i + 1) == '/') {
                i = blankToEndOfLine(src, out, i);
            } else if (c == '/' && i + 1 < n && src.charAt(i + 1) == '*') {
                i = blankBlockComment(src, out, i);
            } else if (c == '"' && startsWith(src, i, "\"\"\"")) {
                i = blankTextBlock(src, out, i);
            } else if (c == '"' || c == '\'') {
                i = blankQuoted(src, out, i, c);
            } else {
                i++;
            }
        }
        return new String(out);
    }

    /** 注释抹到行尾（不含换行符本身）。 */
    private static int blankToEndOfLine(String src, char[] out, int start) {
        int i = start;
        while (i < src.length() && src.charAt(i) != '\n') {
            out[i] = ' ';
            i++;
        }
        return i;
    }

    /** 块注释整段抹白（保留其中换行）。 */
    private static int blankBlockComment(String src, char[] out, int start) {
        int i = start;
        out[i] = ' ';
        out[i + 1] = ' ';
        i += 2;
        while (i < src.length()) {
            if (src.charAt(i) == '*' && i + 1 < src.length() && src.charAt(i + 1) == '/') {
                out[i] = ' ';
                out[i + 1] = ' ';
                return i + 2;
            }
            if (src.charAt(i) != '\n') {
                out[i] = ' ';
            }
            i++;
        }
        throw new IllegalStateException("fail-closed：未闭合的块注释（起点偏移 " + start + "）");
    }

    /** 文本块抹白（保留换行）。 */
    private static int blankTextBlock(String src, char[] out, int start) {
        for (int k = start; k < start + TEXT_BLOCK_DELIMITER; k++) {
            out[k] = ' ';
        }
        int i = start + TEXT_BLOCK_DELIMITER;
        while (i < src.length()) {
            if (src.charAt(i) == '\\') {
                if (src.charAt(i) != '\n') {
                    out[i] = ' ';
                }
                if (i + 1 < src.length() && src.charAt(i + 1) != '\n') {
                    out[i + 1] = ' ';
                }
                i += 2;
                continue;
            }
            if (startsWith(src, i, "\"\"\"")) {
                for (int k = i; k < i + TEXT_BLOCK_DELIMITER; k++) {
                    out[k] = ' ';
                }
                return i + TEXT_BLOCK_DELIMITER;
            }
            if (src.charAt(i) != '\n') {
                out[i] = ' ';
            }
            i++;
        }
        throw new IllegalStateException("fail-closed：未闭合的文本块（起点偏移 " + start + "）");
    }

    /** 普通字符串 / 字符字面量抹白。 */
    private static int blankQuoted(String src, char[] out, int start, char quote) {
        int i = blankOne(out, start);
        while (i < src.length()) {
            char c = src.charAt(i);
            if (c == '\\') {
                i = blankEscape(src, out, i);
                continue;
            }
            if (c == '\n') {
                break;
            }
            if (c == quote) {
                out[i] = ' ';
                return i + 1;
            }
            out[i] = ' ';
            i++;
        }
        throw new IllegalStateException("fail-closed：未闭合的字面量（起点偏移 " + start + "）");
    }

    /** 抹白单个字符并返回下一个下标。 */
    private static int blankOne(char[] out, int i) {
        if (i < out.length && out[i] != '\n') {
            out[i] = ' ';
        }
        return i + 1;
    }

    /** 抹白一个转义序列（反斜杠 + 被转义字符）。 */
    private static int blankEscape(String src, char[] out, int at) {
        int i = blankOne(out, at);
        return i < src.length() ? blankOne(out, i) : i;
    }

    /** {@code src} 在 {@code at} 处是否以 {@code token} 开头。 */
    private static boolean startsWith(String src, int at, String token) {
        return src.startsWith(token, at);
    }
}
