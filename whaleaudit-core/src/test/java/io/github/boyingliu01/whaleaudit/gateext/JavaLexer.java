package io.github.boyingliu01.whaleaudit.gateext;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 词法剥离扫描器：与既有 {@code IMPORT_LINE} 正则**不共享任何解析假设**。
 *
 * <p>步骤：① 按 Java 词法把注释 / 字符串 / 字符字面量 / 文本块整段剥成等长空白（保留换行，
 * 使字符偏移与原始文本一一对应）；② 在剥离后的文本上采集<b>完整点分名</b>（位置无关：
 * 字段、参数、返回、throws、extends、注解、泛型实参、类字面量、局部变量、new、cast、
 * instanceof、catch/资源、匿名类体、lambda 体一视同仁）；③ 在剥离后的文本上解析
 * {@code import} 声明（含 {@code static} 与 {@code .*}）。</p>
 *
 * <p><b>fail-closed</b>：未闭合注释/字符串、文本块、非法转义（含 {@code '\u0027'} 作弊形态）
 * 一律抛 {@link LexException} 并给出 UTF-16 偏移与上下文片段；调用方不得跳过。</p>
 *
 * <p><b>不覆盖</b>：反射字符串（{@code Class.forName("io.github…")}）。字面量内容被剥除，
 * 这是有意留下的残留通道（A44 ①），不得把本类读成「绝对识别」。</p>
 */
final class JavaLexer {

    /** 词法失败的异常：偏移 + 片段，不猜测行号。 */
    static final class LexException extends RuntimeException {
        final int offset;

        LexException(int offset, String source, String reason) {
            super(reason + " @char " + offset + " " + Context.of(source, offset));
            this.offset = offset;
        }
    }

    /** 一次采集到的点分名：原文、起始偏移、结束偏移（左闭右开）、是否处在代码区（恒 true）。 */
    static final class Name {
        final String text;
        final int start;
        final int end;

        Name(String text, int start, int end) {
            this.text = text;
            this.start = start;
            this.end = end;
        }

        @Override
        public String toString() {
            return text + "@" + start;
        }
    }

    /** 一条 import 声明。 */
    static final class ImportDecl {
        final boolean isStatic;
        final boolean isWildcard;
        final String target;
        final int start;
        final int end;

        ImportDecl(boolean isStatic, boolean isWildcard, String target, int start, int end) {
            this.isStatic = isStatic;
            this.isWildcard = isWildcard;
            this.target = target;
            this.start = start;
            this.end = end;
        }
    }

    /** 解析一条 import 的产物：声明本身 + 扫描应继续的位置。 */
    static final class ParsedImport {
        final ImportDecl decl;
        final int nextOffset;

        ParsedImport(ImportDecl decl, int nextOffset) {
            this.decl = decl;
            this.nextOffset = nextOffset;
        }
    }

    /**
     * 剥离结果：{@code stripped} 与输入等长，注释/字面量内容替换为空格（换行保留）。
     */
    static final class Stripped {
        final String original;
        final String stripped;
        final int charOffsetOrigin;
        final List<Name> names;
        final List<ImportDecl> imports;

        Stripped(String original, String stripped, int charOffsetOrigin, List<Name> names,
                 List<ImportDecl> imports) {
            this.original = original;
            this.stripped = stripped;
            this.charOffsetOrigin = charOffsetOrigin;
            this.names = Collections.unmodifiableList(names);
            this.imports = Collections.unmodifiableList(imports);
        }

        /** 该偏移处的原文是否为代码区（剥离后非空白）。 */
        boolean isCode(int offset) {
            return offset >= 0 && offset < stripped.length() && !Character.isWhitespace(stripped.charAt(offset));
        }

        /** 从 {@code offset} 起至行尾的整段逻辑行是否有任一非空白代码字符（注释/字面量已置空格）。 */
        boolean lineHasCodeFrom(int offset) {
            if (offset < 0 || offset >= stripped.length()) {
                return false;
            }
            int end = stripped.indexOf('\n', offset);
            String line = stripped.substring(offset, end < 0 ? stripped.length() : end);
            for (int i = 0; i < line.length(); i++) {
                if (!Character.isWhitespace(line.charAt(i))) {
                    return true;
                }
            }
            return false;
        }
    }

    private JavaLexer() {
    }

    /** 两个斜杠且未到行尾。 */
    private static boolean isLineCommentStart(String source, int i) {
        return i + 1 < source.length() && source.charAt(i + 1) == '/';
    }

    /** 斜杠星号。 */
    private static boolean isBlockCommentStart(String source, int i) {
        return i + 1 < source.length() && source.charAt(i + 1) == '*';
    }

    /** 把行注释逐字符抹成空格（保留行尾），返回行尾偏移。 */
    private static int blankLineComment(String source, char[] out, int start) {
        int n = source.length();
        int j = start;
        while (j < n && source.charAt(j) != '\n' && source.charAt(j) != '\r') {
            out[j] = ' ';
            j++;
        }
        return j;
    }

    /** 把块注释抹成空格（保留换行），返回 {@code *}{@code /} 之后的偏移。 */
    private static int blankBlockComment(String source, char[] out, int start) {
        int end = source.indexOf("*/", start + 2);
        if (end < 0) {
            throw new LexException(start, source, "未闭合块注释");
        }
        for (int j = start; j < end + 2; j++) {
            if (out[j] != '\n' && out[j] != '\r') {
                out[j] = ' ';
            }
        }
        return end + 2;
    }

    static Stripped scan(String source) {
        if (source == null) {
            throw new LexException(0, "", "源码为 null（fail-closed）");
        }
        int origin = ExactSearch.startsWith(source, "\uFEFF") ? 1 : 0;
        char[] out = source.toCharArray();
        for (int i = 0; i < origin; i++) {
            out[i] = ' ';
        }
        int n = source.length();
        int i = origin;
        while (i < n) {
            char c = source.charAt(i);
            if (c == '/' && isLineCommentStart(source, i)) {
                i = blankLineComment(source, out, i);
            } else if (c == '/' && isBlockCommentStart(source, i)) {
                i = blankBlockComment(source, out, i);
            } else if (c == '"' && ExactSearch.startsWith(source, "\"\"\"", i)) {
                i = skipTextBlock(source, out, i);
            } else if (c == '"') {
                i = skipQuoted(source, out, i, '"', "字符串");
            } else if (c == '\'') {
                i = skipCharLiteral(source, out, i);
            } else {
                i++;
            }
        }
        String stripped = new String(out);
        List<Name> names = collectNames(stripped, origin, n);
        return new Stripped(source, stripped, origin, names, parseImports(stripped, n));
    }

    /**
     * 从已抹除注释/字面量的文本里收集限定名（含点号的标识符序列）。
     *
     * <p>数字常量整体跳过，避免把 {@code 1.5} 之类的点号当成包分隔符。</p>
     */
    private static List<Name> collectNames(String stripped, int origin, int n) {
        List<Name> names = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        int k = origin;
        while (k < n) {
            char c = stripped.charAt(k);
            if (Character.isJavaIdentifierStart(c)) {
                int s = k;
                k = readQualifiedName(stripped, k, n);
                String text = stripped.substring(s, k);
                if (text.indexOf('.') >= 0 && seen.add(text + "@" + s)) {
                    names.add(new Name(text, s, k));
                }
            } else if (Character.isDigit(c)) {
                k = skipNumericLiteral(stripped, k, n);
            } else {
                k++;
            }
        }
        return names;
    }

    /** 跳过一个数字字面量（字母/数字/点/下划线连续段）。 */
    private static int skipNumericLiteral(String s, int start, int n) {
        int k = start;
        while (k < n && (Character.isLetterOrDigit(s.charAt(k)) || s.charAt(k) == '.'
                || s.charAt(k) == '_')) {
            k++;
        }
        return k;
    }

    /** 从标识符起点连续读取 {@code ident(.ident)*}；遇到 {@code ..} 或尾随点即停在该点之前。 */
    private static int readQualifiedName(String s, int start, int n) {
        int k = start;
        while (true) {
            while (k < n && Character.isJavaIdentifierPart(s.charAt(k))) {
                k++;
            }
            if (k + 1 < n && s.charAt(k) == '.' && Character.isJavaIdentifierStart(s.charAt(k + 1))) {
                k++;
                continue;
            }
            return k;
        }
    }

    /** 把 {@code out} 的 {@code [from, to)} 区间抹成空格（不碰换行）。 */
    private static void blankRange(char[] out, int from, int to) {
        int stop = Math.min(out.length, to);
        for (int j = from; j < stop; j++) {
            blankChar(out, j);
        }
    }

    /** 抹掉单个字符，换行保留。 */
    private static void blankChar(char[] out, int i) {
        if (out[i] != '\n' && out[i] != '\r') {
            out[i] = ' ';
        }
    }

    /** 抹掉反斜杠转义的两个字符（跨行时保留换行），返回新偏移。 */
    private static int blankEscape(String source, char[] out, int start, int n) {
        int stop = Math.min(n, start + 2);
        blankRange(out, start, stop);
        return stop;
    }

    private static int skipTextBlock(String source, char[] out, int start) {
        int n = source.length();
        for (int j = start; j < start + 3; j++) {
            out[j] = ' ';
        }
        int i = start + 3;
        while (i < n) {
            char c = source.charAt(i);
            if (c == '\\') {
                i = blankEscape(source, out, i, n);
            } else if (ExactSearch.startsWith(source, "\"\"\"", i)) {
                blankRange(out, i, i + 3);
                return i + 3;
            } else {
                blankChar(out, i);
                i++;
            }
        }
        throw new LexException(start, source, "未闭合文本块");
    }

    private static int skipQuoted(String source, char[] out, int start, char quote, String what) {
        int n = source.length();
        out[start] = ' ';
        int i = start + 1;
        while (i < n) {
            char c = source.charAt(i);
            if (c == '\\') {
                if (i + 1 >= n) {
                    throw new LexException(start, source, "未闭合" + what);
                }
                out[i] = ' ';
                if (out[i + 1] != '\n' && out[i + 1] != '\r') {
                    out[i + 1] = ' ';
                }
                i += 2;
            } else if (c == quote) {
                out[i] = ' ';
                return i + 1;
            } else if (c == '\n' || c == '\r') {
                throw new LexException(start, source, "未闭合" + what);
            } else {
                out[i] = ' ';
                i++;
            }
        }
        throw new LexException(start, source, "未闭合" + what);
    }

    private static int skipCharLiteral(String source, char[] out, int start) {
        int n = source.length();
        if (start + 1 >= n) {
            throw new LexException(start, source, "未闭合字符字面量");
        }
        out[start] = ' ';
        char first = source.charAt(start + 1);
        if (first == '\'') {
            out[start + 1] = ' ';
            return start + 2;
        }
        if (first == '\\') {
            if (start + 2 >= n) {
                throw new LexException(start, source, "未闭合字符字面量");
            }
            out[start + 1] = ' ';
            char esc = source.charAt(start + 2);
            if (esc == 'u') {
                if (start + 5 < n && source.charAt(start + 5) == '\'') {
                    throw new LexException(start, source,
                            "字符字面量内使用 \\u 转义绕过词法（fail-closed，或为未闭合字符字面量）");
                }
                throw new LexException(start, source, "非法转义序列");
            }
            out[start + 2] = ' ';
            if (start + 3 < n && source.charAt(start + 3) == '\'') {
                out[start + 3] = ' ';
                return start + 4;
            }
            throw new LexException(start, source, "未闭合字符字面量");
        }
        out[start + 1] = ' ';
        if (start + 2 < n && source.charAt(start + 2) == '\'') {
            out[start + 2] = ' ';
            return start + 3;
        }
        throw new LexException(start, source, "未闭合字符字面量");
    }

    private static List<ImportDecl> parseImports(String stripped, int n) {
        List<ImportDecl> imports = new ArrayList<>();
        int i = 0;
        while (i < n) {
            if (!isIdentifierStartAt(stripped, i)) {
                i++;
                continue;
            }
            int s = i;
            i = skipIdentifier(stripped, i, n);
            if ("import".equals(stripped.substring(s, i))) {
                ParsedImport parsed = readImportDecl(stripped, n, s, i);
                imports.add(parsed.decl);
                i = parsed.nextOffset;
            }
        }
        return imports;
    }

    /** 该位置是标识符起点，且前面不是标识符字符或点号（否则就是限定名的一部分）。 */
    private static boolean isIdentifierStartAt(String s, int i) {
        if (!Character.isJavaIdentifierStart(s.charAt(i))) {
            return false;
        }
        if (i == 0) {
            return true;
        }
        char prev = s.charAt(i - 1);
        return !Character.isJavaIdentifierPart(prev) && prev != '.';
    }

    /** 跳过一个标识符，返回其后的偏移。 */
    private static int skipIdentifier(String s, int start, int n) {
        int k = start;
        while (k < n && Character.isJavaIdentifierPart(s.charAt(k))) {
            k++;
        }
        return k;
    }

    /** 跳过空白。 */
    private static int skipWhitespace(String s, int start, int n) {
        int k = start;
        while (k < n && Character.isWhitespace(s.charAt(k))) {
            k++;
        }
        return k;
    }

    /**
     * 解析 {@code import} 之后的部分，返回一条声明；目标为空时 fail-closed。
     *
     * <p>调用方已确认 {@code [s, p)} 是关键字 {@code import}。</p>
     */
    private static ParsedImport readImportDecl(String s, int n, int keywordStart, int afterKeyword) {
        int p = skipWhitespace(s, afterKeyword, n);
        boolean isStatic = false;
        if (s.startsWith("static", p)
                && (p + 6 >= n || !Character.isJavaIdentifierPart(s.charAt(p + 6)))) {
            isStatic = true;
            p = skipWhitespace(s, p + 6, n);
        }
        int q = p;
        while (q < n && (Character.isJavaIdentifierPart(s.charAt(q)) || s.charAt(q) == '.')) {
            q++;
        }
        boolean wildcard = q > p && s.charAt(q - 1) == '.' && q < n && s.charAt(q) == '*';
        if (wildcard) {
            q++;
        }
        while (q > p && s.charAt(q - 1) == '.') {
            q--;
        }
        String name = s.substring(p, q);
        String target = wildcard && name.endsWith(".*") ? name.substring(0, name.length() - 2) : name;
        if (target.isEmpty()) {
            throw new LexException(keywordStart, s, "import 声明缺少目标");
        }
        int semi = s.indexOf(';', q);
        ImportDecl decl = new ImportDecl(isStatic, wildcard, target, keywordStart, semi < 0 ? n : semi + 1);
        return new ParsedImport(decl, q);
    }

    /** 位置证据：BOM 剥离后按 {@code \n} 切行；列 = 行内 UTF-16 code unit 数 + 1（每行独立从 1 起）。 */
    static final class Locator {
        private Locator() {
        }

        static String locate(String source, int charIndex) {
            int origin = ExactSearch.startsWith(source, "\uFEFF") ? 1 : 0;
            int line = 1;
            int lineStart = origin;
            for (int i = origin; i < charIndex && i < source.length(); i++) {
                if (source.charAt(i) == '\n') {
                    line++;
                    lineStart = i + 1;
                }
            }
            int col = charIndex - lineStart + 1;
            return line + ":" + col;
        }

        static String span(String source, int start, int endExclusive) {
            return locate(source, start) + "-" + locate(source, endExclusive);
        }
    }

    /** 未闭合构造的上下文片段：前后各 ≤40 个 code unit、总长 ≤80、不含换行、截断侧加省略号。 */
    static final class Context {
        private Context() {
        }

        static String of(String source, int offset) {
            StringBuilder sb = new StringBuilder();
            sb.append("[");
            int start = Math.max(0, offset - 40);
            int end = Math.min(source.length(), offset + 40);
            if (start > 0) {
                sb.append('\u2026');
            }
            for (int i = start; i < end && sb.length() < 82; i++) {
                char c = source.charAt(i);
                if (c == '\n' || c == '\r') {
                    sb.append(' ');
                } else if (Character.isHighSurrogate(c) && (i + 1 >= end || !Character.isLowSurrogate(source.charAt(i + 1)))) {
                    break;
                } else {
                    if (Character.isLowSurrogate(c) && sb.length() > 0 && sb.charAt(sb.length() - 1) == ' ') {
                        continue;
                    }
                    sb.append(c);
                    if (Character.isHighSurrogate(c) && i + 1 < end) {
                        sb.append(source.charAt(i + 1));
                        i++;
                    }
                }
            }
            if (end < source.length()) {
                sb.append('\u2026');
            }
            sb.append("]");
            return sb.toString();
        }
    }
}
