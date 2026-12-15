package io.github.boyingliu01.whaleaudit.gate;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 扫描单个 Java 源文件，找出违反 {@link ForbiddenImportRules} 的<b>第三方</b>引用。
 *
 * <h3>为什么不能只看 import 行</h3>
 * <p>一条禁止依赖至少有五种写法能绕过一个「只扫 {@code import} 行」的检查：</p>
 * <ol>
 *   <li>{@code import com.alibaba.druid.proxy.jdbc.ConnectionProxy;}</li>
 *   <li>{@code import static com.alibaba.druid.proxy.jdbc.X.method;}（static import）</li>
 *   <li>{@code import com.alibaba.druid.proxy.jdbc.*;}（包通配）</li>
 *   <li><b>不 import，直接在使用处写全限定名</b>
 *       —— {@code com.alibaba.druid.proxy.jdbc.ConnectionProxy c = ...;}
 *       这条最容易漏，而它恰恰是最常见的「临时取巧」写法；</li>
 *   <li><b>Unicode 转义</b>：Java 在<b>词法分析之前</b>就把 {@code [U+0043]onnectionProxy}
 *       翻译成 {@code ConnectionProxy}，所以 {@code com.alibaba.druid.proxy.jdbc.[U+0043]onnectionProxy}
 *       是合法的、能编译的引用，但在纯文本上搜不到包名。</li>
 * </ol>
 *
 * <h3>为什么必须「先解转义再扫」</h3>
 * <p>这是 java 语言规范里<br>
 * 「Unicode escape is processed before any other lexical element」的直接后果。
 * 先解转义，第 5 种写法就自动落回前 4 种的形态，不需要为它单独写规则——
 * <b>而且解转义必须在剥注释之前做</b>，否则 {@code // [U+000A] import ...}
 * 这类写法会因为「注释里的转义换行」把后面一行带进注释，漏掉真实引用。</p>
 *
 * <h3>为什么必须剥注释与字符串</h3>
 * <p>本仓库的文档与注释里大量出现「我们<b>不</b>导入 com.alibaba.druid.proxy」这样的
 * 说明文字。不剥掉就会把它们当成违规——<b>一条会把自身文档判红的规则，
 * 最终只会被删文档来绕过</b>。</p>
 *
 * <h3>前缀匹配必须是「点分段边界」</h3>
 * <p>禁止 {@code com.alibaba.druid.proxy} 时，{@code com.alibaba.druid.proxyfoo.X}
 * <b>不该</b>命中。这是 issue #80 第 6 类用例要钉的点：
 * 直接用 {@code startsWith} 会把不相关的东西一起判红，制造噪声，
 * 而噪声会让真违规淹没。</p>
 */
final class ForbiddenImportScanner {

    private ForbiddenImportScanner() {
    }

    /** 一处违规。 */
    static final class Violation {
        private final String ruleName;
        private final String prefix;
        private final int line;

        Violation(String ruleName, String prefix, int line) {
            this.ruleName = ruleName;
            this.prefix = prefix;
            this.line = line;
        }

        String ruleName() {
            return ruleName;
        }

        String prefix() {
            return prefix;
        }

        int line() {
            return line;
        }

        @Override
        public String toString() {
            return "line " + line + ": 命中规则 " + ruleName + "（前缀 " + prefix + "）";
        }
    }

    /**
     * 扫描一个源文件。
     *
     * @param source Java 源码
     * @param rules  禁止规则
     * @return 违规列表（按首次命中顺序；同一行同一前缀只报一次）
     */
    static List<Violation> scan(String source, ForbiddenImportRules rules) {
        String decoded = decodeUnicodeEscapes(source);
        String code = stripCommentsAndLiterals(decoded);

        List<Violation> out = new ArrayList<Violation>();
        for (ForbiddenImportRules.Rule rule : rules.rules()) {
            for (String prefix : rule.prefixes()) {
                out.addAll(scanPrefix(code, rule.name(), prefix));
            }
        }
        Collections.sort(out, new java.util.Comparator<Violation>() {
            @Override
            public int compare(Violation a, Violation b) {
                return Integer.compare(a.line(), b.line());
            }
        });
        return out;
    }

    /** 扫一个前缀的所有命中（同一行只报一次）。 */
    private static List<Violation> scanPrefix(String code, String ruleName, String prefix) {
        List<Violation> found = new ArrayList<Violation>();
        Matcher m = Pattern.compile("(?<![\\w$.])" + Pattern.quote(prefix) + "(?![\\w$])").matcher(code);
        int lastLine = -1;
        while (m.find()) {
            int line = lineOf(code, m.start());
            if (line != lastLine) {
                found.add(new Violation(ruleName, prefix, line));
                lastLine = line;
            }
        }
        return found;
    }

    /** 判断文本里是否出现给定前缀（点分段边界匹配）。 */
    static boolean containsPrefix(String code, String prefix) {
        return Pattern.compile("(?<![\\w$.])" + Pattern.quote(prefix) + "(?![\\w$])").matcher(code).find();
    }

    /** 供测试复用：解 Unicode 转义。 */
    static String decodeUnicodeEscapes(String src) {
        return JavaLexical.stripUnicodeEscapes(src);
    }

    /** 供测试复用：剥注释与字符串/字符字面量。 */
    static String stripCommentsAndLiterals(String src) {
        return JavaLexical.stripCommentsAndLiterals(src);
    }

    /** 第 n 个字符所在行号（1-based）。 */
    private static int lineOf(String text, int index) {
        int line = 1;
        for (int i = 0; i < index && i < text.length(); i++) {
            if (text.charAt(i) == '\n') {
                line++;
            }
        }
        return line;
    }

    /**
     * 扫描一个文件，但跳过调用方指定的豁免路径（适配器自身必须能引用连接池类型）。
     *
     * <p>豁免<b>按文件精确匹配</b>而不是按目录：「适配器可以引用」与
     * 「适配器所在目录下的任何文件都可以引用」是两件不同的事，
     * 后者会让新增一个同目录的工具类时又悄悄把耦合带回来。</p>
     *
     * @param relativePath 相对模块根的路径
     * @param source       源码
     * @param rules        规则
     * @param exemptions   豁免的完整相对路径集合
     * @return 违规列表；路径被豁免时返回空
     */
    static List<Violation> scanFile(String relativePath, String source, ForbiddenImportRules rules,
                                    Set<String> exemptions) {
        if (exemptions.contains(relativePath)) {
            return Collections.emptyList();
        }
        List<Violation> out = new ArrayList<Violation>();
        for (ForbiddenImportRules.Rule rule : rules.rules()) {
            if (inScope(rule, relativePath)) {
                out.addAll(scan(source, ForbiddenImportRules.of(java.util.Arrays.asList(rule))));
            }
        }
        Collections.sort(out, new java.util.Comparator<Violation>() {
            @Override
            public int compare(Violation a, Violation b) {
                return Integer.compare(a.line(), b.line());
            }
        });
        return out;
    }

    /** 便捷入口：给定文件路径是否落在规则的作用域内。 */
    static boolean inScope(ForbiddenImportRules.Rule rule, String relativePath) {
        Set<String> scopes = rule.scopes();
        for (String scope : scopes) {
            String normalized = scope.endsWith("/") ? scope : scope + "/";
            if (relativePath.equals(scope) || relativePath.startsWith(normalized)) {
                return true;
            }
        }
        return false;
    }
}
