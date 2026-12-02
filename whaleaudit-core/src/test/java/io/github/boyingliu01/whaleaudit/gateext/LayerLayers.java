package io.github.boyingliu01.whaleaudit.gateext;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 层前缀集合 {@code P} 与 Q03/Q04 要求的路径规范化、前缀判定、通配三分、规范形 {@code canon}。
 *
 * <p>四个函数都是 {@link String}→{@link String} 纯函数；Q03 的「期望值逐条机检表」以
 * {@code NORMALIZE_CASES} 常量承载，由 {@link ImportBlindSpotTest} 全量比对（含幂等性）。</p>
 *
 * <p><b>不解析简单名</b>：本类只认完整点分名，简单名逃逸的安全性由调用方的 fail-closed
 * 前提（单源根 + 同包不被多层覆盖）保证，见 {@link #checkPreconditions}。</p>
 */
final class LayerLayers {

    static final String RED = "__RED__";

    /** Q03 期望值表：{@code {输入, 期望}}，期望为 {@link #RED} 表示必须红。 */
    static final List<String[]> NORMALIZE_CASES = Collections.unmodifiableList(Arrays.asList(
            new String[]{"a/b/", "a/b"},
            new String[]{"a/**/", "a"},
            new String[]{"a/**", "a"},
            new String[]{"a//", "a"},
            new String[]{"a/*", "a"},
            new String[]{"a/", "a"},
            new String[]{"a/./b", "a/./b"},
            new String[]{"a/../b", "a/../b"},
            new String[]{"*", RED},
            new String[]{"**", RED},
            new String[]{"/", RED},
            new String[]{"//", RED},
            new String[]{".", RED},
            new String[]{"./", RED},
            new String[]{"C:/", RED},
            new String[]{"C:\\", RED},
            new String[]{"   ", RED},
            new String[]{"", RED},
            new String[]{"src//", "src"},
            new String[]{"C:\\src\\", RED},
            new String[]{"C:src", "C:src"},
            new String[]{"whaleaudit-core/src/main/java/io/github/boyingliu01/whaleaudit/api/**",
                    "whaleaudit-core/src/main/java/io/github/boyingliu01/whaleaudit/api"}));

    /** Q04 {@code canon} 期望值表：{@code {输入, 期望}}。 */
    static final List<String[]> CANON_CASES = Collections.unmodifiableList(Arrays.asList(
            new String[]{"p.C.m.n.*", "p.C.m"},
            new String[]{"p.C.m.*", "p.C"},
            new String[]{"p.C", "p"},
            new String[]{"p.C.Foo[]", "p.C"},
            new String[]{"p.C.Foo...", "p.C"},
            new String[]{"p.C.<Foo>", "p.C"},
            new String[]{"p.C.Foo<java.util.List<String>>", "p.C"}));

    private final Map<String, String> pathToLayer;
    private final Map<String, Set<String>> allowed;

    private LayerLayers(Map<String, String> pathToLayer, Map<String, Set<String>> allowed) {
        this.pathToLayer = pathToLayer;
        this.allowed = allowed;
    }

    /**
     * 由「层名 → 声明 paths」构造。paths 一律先规范化；任一 path 规范化红 ⇒ 抛
     * {@link AssertionError} 并点名该 path（MC-03：中段 {@code *}、非尾部 {@code **} 不受支持）。
     */
    /** 把一层的 paths 规范化后登记进 map，返回该层的包前缀集合。 */
    private static Set<String> registerPaths(Map<String, String> map, String name, List<String> paths) {
        Set<String> packagePrefixes = new LinkedHashSet<>();
        for (String raw : paths) {
            checkPathForm(raw);
            String norm = normalize(raw);
            if (RED.equals(norm)) {
                throw new AssertionError("路径规范化后为空（fail-closed，__RED__）: '" + raw + "'");
            }
            String prev = map.put(norm, name);
            if (prev != null && !prev.equals(name)) {
                throw new AssertionError("路径 '" + norm + "' 同时被层 '" + prev + "' 与 '" + name
                        + "' 声明（fail-closed：前缀集合必须两两不相交）");
            }
            packagePrefixes.add(packageNameOf(norm));
        }
        return packagePrefixes;
    }

    /** 本层前缀不得与其它层前缀互相覆盖（fail-closed：最长前缀判定才有唯一解）。 */
    private static void assertPrefixesDisjoint(Map<String, String> map, String name,
                                               Set<String> packagePrefixes) {
        Map<String, String> packageOwners = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : map.entrySet()) {
            packageOwners.put(packageNameOf(entry.getKey()), entry.getValue());
        }
        for (String p : packagePrefixes) {
            for (Map.Entry<String, String> other : packageOwners.entrySet()) {
                String q = other.getKey();
                if (!q.equals(p) && (q.startsWith(p + ".") || p.startsWith(q + "."))) {
                    throw new AssertionError("包前缀 '" + p + "'（层 '" + name + "'）与 '" + q + "'（层 '"
                            + other.getValue() + "'）互相覆盖（fail-closed：前缀集合必须两两不相交）");
                }
            }
        }
    }

    static LayerLayers from(Map<String, ? extends List<String>> declarations,
                            Map<String, ? extends List<String>> allowedImports) {
        if (declarations == null || declarations.isEmpty()) {
            throw new AssertionError("层列表为空：前缀集合 P 无从构造（fail-closed）");
        }
        Map<String, String> map = new LinkedHashMap<>();
        Map<String, Set<String>> allowedMap = new LinkedHashMap<>();
        for (Map.Entry<String, ? extends List<String>> e : declarations.entrySet()) {
            String name = e.getKey();
            if (name == null || name.trim().isEmpty()) {
                throw new AssertionError("层名为空白（fail-closed）");
            }
            List<String> paths = e.getValue();
            if (paths == null || paths.isEmpty()) {
                throw new AssertionError("层 '" + name + "' 的 paths 为空（fail-closed）");
            }
            Set<String> packagePrefixes = registerPaths(map, name, paths);
            assertPrefixesDisjoint(map, name, packagePrefixes);
            List<String> allowedList = allowedImports.get(name);
            allowedMap.put(name, new LinkedHashSet<>(allowedList == null
                    ? Collections.<String>emptyList() : allowedList));
        }
        return new LayerLayers(map, allowedMap);
    }

    static LayerLayers fromDeclaration(Map<String, List<String>> declarations) {
        Map<String, List<String>> allowedMap = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> e : declarations.entrySet()) {
            allowedMap.put(e.getKey(), Collections.<String>emptyList());
        }
        return from(declarations, allowedMap);
    }

    /** 副本：替换 {@code allowed_imports}（合成负例用）。 */
    LayerLayers withAllowed(Map<String, ? extends List<String>> newAllowed) {
        Map<String, Set<String>> m = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : pathToLayer.entrySet()) {
            List<String> list = newAllowed.get(e.getValue());
            m.put(e.getValue(), list == null ? new LinkedHashSet<String>() : new LinkedHashSet<>(list));
        }
        return new LayerLayers(pathToLayer, m);
    }

    /** 层名 → 规范化后的目录前缀（相对模块根，形如 {@code src/main/java/com/acme/sql}）。 */
    Map<String, String> paths() {
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : pathToLayer.entrySet()) {
            out.put(e.getValue(), stripModule(e.getKey()));
        }
        return out;
    }

    /**
     * 去掉诸如 {@code whaleaudit-core/} 的模块前缀：包名推导只看 {@code src/main/java/} 之后的部分。
     * 无该段时原样返回（合成负例的路径本就从 {@code src/main/java} 起）。
     */
    static String stripModule(String normPath) {
        int idx = normPath.indexOf("src/main/java/");
        if (idx > 0) {
            return normPath.substring(idx);
        }
        return normPath;
    }

    /** 层前缀（完整点分名）→ 相对模块根的目录前缀，如 {@code com.acme.sql → src/main/java/com/acme/sql}。 */
    String packageRoot(String dottedPrefix) {
        for (Map.Entry<String, String> e : pathToLayer.entrySet()) {
            if (packageNameOf(e.getKey()).equals(dottedPrefix)) {
                return stripModule(e.getKey());
            }
        }
        return null;
    }

    /** 目录前缀 → 包名；先剥模块名与 {@code src/main/java/}（及变体），剩余部分 {@code /} 换 {@code .}。 */
    static String packageNameOf(String normPath) {
        String rel = normPath.replace('\\', '/');
        while (rel.endsWith("/")) {
            rel = rel.substring(0, rel.length() - 1);
        }
        int idx = rel.indexOf("src/main/java/");
        if (idx >= 0) {
            rel = rel.substring(idx + "src/main/java/".length());
        } else {
            int slash = rel.indexOf('/');
            if (slash > 0 && !rel.startsWith("src/")) {
                rel = rel.substring(slash + 1);
            }
        }
        return rel.replace('/', '.');
    }

    /** {@code allowed_imports} 查表：目标层是否被 owner 层允许。 */
    boolean allows(String owner, String target) {
        Set<String> set = allowed.get(owner);
        return set != null && set.contains(target);
    }

    /** {@code prefixOf(x)}：层 path 的包名 {@code p} 满足 {@code x == p ∨ x.startWith(p + ".")} 时，返回点分前缀 {@code p}；无则 null。 */
    String prefixOf(String name) {
        if (name == null || name.isEmpty()) {
            return null;
        }
        String best = null;
        for (String path : pathToLayer.keySet()) {
            String p = packageNameOf(path);
            if (name.equals(p) || name.startsWith(p + ".")) {
                if (best == null || p.length() > best.length()) {
                    best = p;
                }
            }
        }
        return best;
    }

    /** {@code layerOf(x)}：完整点分名所属层；不在任何前缀之下 ⇒ null（不计依赖）。 */
    String layerNameOf(String name) {
        String p = prefixOf(name);
        return p == null ? null : pathToLayer.get(packageRoot(p));
    }

    /** 绝对文件路径 → 所属层名；不属于任何层 ⇒ null。 */
    String layerOfFile(String moduleRelativeUnixPath) {
        String owner = null;
        for (Map.Entry<String, String> e : pathToLayer.entrySet()) {
            String dir = e.getKey();
            if (moduleRelativeUnixPath.startsWith(dir + "/")) {
                if (owner == null || dir.length() > longestDirFor(owner)) {
                    owner = e.getValue();
                }
            }
        }
        return owner;
    }

    private int longestDirFor(String layer) {
        int len = 0;
        for (Map.Entry<String, String> e : pathToLayer.entrySet()) {
            if (e.getValue().equals(layer) && e.getKey().length() > len) {
                len = e.getKey().length();
            }
        }
        return len;
    }

    // ---------- Q03 规范化 ----------

    /** 形态校验：只认「无通配的字面目录」；尾部 {@code /**} 在规范化中剥除。 */
    static void checkPathForm(String raw) {
        if (raw == null) {
            throw new AssertionError("path 为 null（fail-closed）");
        }
        String s = raw.replace('\\', '/').trim();
        // 只剥尾部的 '/'：'*' 必须留在末段里参与判定，否则 "s*t" 会退化成 "s" 而漏检
        String withoutTail = s;
        while (withoutTail.endsWith("/")) {
            withoutTail = withoutTail.substring(0, withoutTail.length() - 1);
        }
        // 末段起点 = 最后一个 '/' 之后；末段内除末尾以外的 '*' 同属中段通配（"s*t"）
        int lastSegmentStart = withoutTail.lastIndexOf('/') + 1;
        if (withoutTail.contains("?")
                || withoutTail.contains("[") || withoutTail.contains("{")) {
            throw new AssertionError("不支持的 glob 形态（fail-closed）: '" + raw
                    + "'。只支持无通配的目录前缀（尾部落尾 * 在 Q03 下永远退化为上一段目录，与整段删除等价，"
                    + "故不算形态错误）；? 与字符类一律红，请收窄为具体目录");
        }
        // 每个 '**' 都必须整体落在尾部第一段（"**" 或 "**/..." 之外无合法形态）
        for (int i = withoutTail.indexOf('*'); i >= 0; i = withoutTail.indexOf('*', i + 1)) {
            boolean pair = i + 1 < withoutTail.length() && withoutTail.charAt(i + 1) == '*';
            if (!pair) {
                if (i < lastSegmentStart || i != withoutTail.length() - 1) {
                    throw new AssertionError("不支持的 glob 形态（fail-closed）: '" + raw
                            + "'。路径中段出现 *（只认整段落尾 * 或尾部 **），请收窄为具体目录");
                }
                continue;
            }
            if (i != withoutTail.length() - 2) {
                throw new AssertionError("不支持的 glob 形态（fail-closed）: '" + raw + "'。非尾部 ** 不受支持");
            }
            break;
        }
    }

    /**
     * Q03 唯一算法：① {@code \}→{@code /}；② 去首尾空白、不折叠大小写；③ 循环剥尾部
     * {@code /[/*]+$} 直到不变；④ 盘符形态去盘符；⑤ 空形态 ⇒ 红。
     */
    static String normalize(String raw) {
        if (raw == null) {
            return RED;
        }
        String s = raw.replace('\\', '/').trim();
        int end = s.length();
        while (end > 0 && (s.charAt(end - 1) == '/' || s.charAt(end - 1) == '*')) {
            end--;
        }
        s = s.substring(0, end);
        if (s.matches("^[A-Za-z]:(/[^/].*)?$")) {
            return RED;
        }
        if (s.isEmpty() || s.equals(".")) {
            return RED;
        }
        return s;
    }

    /**
     * Q04 规范形（候选域判定，不是依赖名）：去泛型实参、去 {@code []}/{@code ...}/尾 {@code .*}（各一次），
     * 再剥一次最后一段；不递归。因此 {@code p.C.m.n.* → p.C.m}、而 {@code p.C → p}（类型名剥成所属包）。
     */
    static String canon(String x) {
        if (x == null) {
            return x;
        }
        String s = x.trim();
        StringBuilder noGenerics = new StringBuilder();
        int depth = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '<') {
                depth++;
            } else if (c == '>') {
                if (depth > 0) {
                    depth--;
                }
            } else if (depth == 0) {
                noGenerics.append(c);
            }
        }
        s = noGenerics.toString();
        while (s.endsWith("[]")) {
            s = s.substring(0, s.length() - 2);
        }
        while (s.endsWith("...")) {
            s = s.substring(0, s.length() - 3);
        }
        if (s.endsWith(".*")) {
            s = s.substring(0, s.length() - 2);
        }
        if (s.indexOf('.') > 0) {
            s = s.substring(0, s.lastIndexOf('.'));
        }
        return s;
    }
}
