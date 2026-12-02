package io.github.boyingliu01.whaleaudit.gateext;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Q05：编译期可归约字符串不计依赖、只入证据；不可归约同样不计、同样入证据；
 * {@code jdk.internal.} 禁令只作用于「清单条目文本」与「证据 source/literal 字段值」两处载体。
 *
 * <p>本类只用纯文本函数判断「能否归约」：文本里出现非字符串字面量的标识符引用 ⇒ 不可归约。
 * 不解析真实常量值、不做 class-loading——那属 M0-b。</p>
 */
final class ConstantFold {

    /** 一条证据：{@code counted} 恒为 false（计入依赖的判定不在本类）。 */
    static final class Evidence {
        final String source;
        final int line;
        final String literal;
        final String canonical;

        Evidence(String source, int line, String literal, String canonical) {
            this.source = source;
            this.line = line;
            this.literal = literal;
            this.canonical = canonical;
        }

        String toJson() {
            return "{\"counted\":false,\"source\":" + quote(source) + ",\"line\":" + line
                    + ",\"literal\":" + quote(literal) + ",\"canonical\":" + quote(canonical) + "}";
        }

        private static String quote(String s) {
            StringBuilder b = new StringBuilder("\"");
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c == '"' || c == '\\') {
                    b.append('\\').append(c);
                } else if (c < 0x20) {
                    b.append(String.format("\\u%04x", (int) c));
                } else {
                    b.append(c);
                }
            }
            return b.append('"').toString();
        }
    }

    private ConstantFold() {
    }

    /**
     * {@code static final String A = "io.github…" + "Foo";} 形态：右值全部是字符串字面量 ⇒ 可归约。
     * 右值含标识符、方法调用、条件表达式 ⇒ 不可归约。
     */
    static boolean isReducible(String initializer) {
        if (initializer == null) {
            return false;
        }
        String s = initializer.trim();
        if (s.isEmpty()) {
            return false;
        }
        boolean sawQuoted = false;
        int i = 0;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c == '"') {
                sawQuoted = true;
                i = skipQuoted(s, i + 1);
                if (i < 0) {
                    return false;
                }
            } else if (c == '+' || Character.isWhitespace(c)) {
                i++;
            } else {
                return false;
            }
        }
        return sawQuoted;
    }

    /**
     * 从 {@code start} 起跳过一段字符串字面量内容，返回闭合引号之后的偏移。
     *
     * <p>未闭合时返回 -1（调用方判为不可归约），把「转义 / 闭合 / 推进」这层循环
     * 从 isReducible 里移出来，主循环因此只保留三种字符分支。</p>
     */
    private static int skipQuoted(String s, int start) {
        int i = start;
        while (i < s.length()) {
            char d = s.charAt(i);
            if (d == '\\') {
                i += 2;
                continue;
            }
            if (d == '"') {
                return i + 1;
            }
            i++;
        }
        return -1;
    }

    /** 字符串字面量拼接的归约值（调用方须先用 {@link #isReducible} 判定）。 */
    static String reduce(String initializer) {
        if (!isReducible(initializer)) {
            throw new AssertionError("不可归约的初始值被当作可归约处理（fail-closed）: '" + initializer + "'");
        }
        StringBuilder out = new StringBuilder();
        int i = 0;
        while (i < initializer.length()) {
            if (initializer.charAt(i) != '"') {
                i++;
                continue;
            }
            i++;
            while (i < initializer.length()) {
                char d = initializer.charAt(i);
                if (d == '\\' && i + 1 < initializer.length()) {
                    out.append(initializer.charAt(i + 1));
                    i += 2;
                    continue;
                }
                if (d == '"') {
                    i++;
                    break;
                }
                out.append(d);
                i++;
            }
        }
        return out.toString();
    }

    /** 清单条目文本的禁令面（(a)）。 */
    static void checkStarterEntry(String entry) {
        if (entry == null || entry.contains("jdk.internal.")) {
            throw new AssertionError("启动清单条目非法（fail-closed）：条目为空或含 jdk.internal. ⇒ '" + entry + "'");
        }
    }

    /** 证据字段值的禁令面（(b)）：只查 {@code source} 与 {@code literal}，其余自由文本不判红。 */
    static void checkEvidenceField(String field, String value) {
        if (!"source".equals(field) && !"literal".equals(field)) {
            return;
        }
        if (value != null && value.contains("jdk.internal.")) {
            throw new AssertionError("证据字段 '" + field + "' 含 jdk.internal.（fail-closed）: '" + value + "'");
        }
    }

    /**
     * 反射校验器：手工枚举清单是唯一权威，注册表是校验对象；缺项或多出都红。
     *
     * @return 缺项；多出项经 {@link #diff} 由调用方点名
     */
    static Set<String> refDiff(List<String> starters, List<String> registry) {
        Set<String> registrySet = new LinkedHashSet<>(registry);
        for (String s : starters) {
            checkStarterEntry(s);
        }
        Set<String> missing = new LinkedHashSet<>(starters);
        missing.removeAll(registrySet);
        return Collections.unmodifiableSet(missing);
    }

    static Set<String> diff(List<String> a, List<String> b) {
        Set<String> out = new LinkedHashSet<>(a);
        out.removeAll(new LinkedHashSet<>(b));
        return Collections.unmodifiableSet(out);
    }

    static List<String> evidenceLines(List<Evidence> items) {
        List<String> out = new ArrayList<>();
        for (Evidence e : items) {
            out.add(e.toJson());
        }
        return Collections.unmodifiableList(out);
    }
}
