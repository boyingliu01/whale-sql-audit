package io.github.boyingliu01.whaleaudit.gateext;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 独立第二信源的内核（REQ-M0A-01/02）：纯判定，输入全部可注入，合成负例直接喂字符串。
 *
 * <p>识别对象 = 源码中以层前缀开头的<b>完整点分名</b>，位置无关；判定只针对完整 FQCN 与
 * import 声明，<b>不解析简单名</b>——其安全前提（单源根 + 同包不被多层覆盖）由
 * {@link #checkPreconditions} 落为 fail-closed 检查。</p>
 *
 * <p>通配三分（Q04）：{@code prefixOf(X) == X} 或 {@code ∅} ⇒ 包通配（目标 X，按磁盘顶层类型展开）；
 * 其余 ⇒ 成员通配（目标 X，<b>本 sprint 不展开、不判红</b>，A44 ②）。外部包通配既不展开也不判红。</p>
 */
final class InternalReferenceScanner {

    static final String SRC_MAIN = "src/main/java";

    /** 一条命中：不含层归属，层归属由 {@link #classify} 补。 */
    static final class Extracted {
        final JavaLexer.Stripped stripped;
        final String text;
        final int start;
        final int end;
        final DependencyReference.Kind kind;

        Extracted(JavaLexer.Stripped stripped, String text, int start, int end, DependencyReference.Kind kind) {
            this.stripped = stripped;
            this.text = text;
            this.start = start;
            this.end = end;
            this.kind = kind;
        }
    }

    private final LayerLayers layers;
    private final Path sourceRoot;
    private final Map<String, Set<String>> packageTypes;

    private InternalReferenceScanner(LayerLayers layers, Path sourceRoot, Map<String, Set<String>> packageTypes) {
        this.layers = layers;
        this.sourceRoot = sourceRoot;
        this.packageTypes = packageTypes;
    }

    /** 磁盘视图：包名 → 该包目录下的顶层类型名（不递归子包）。 */
    static InternalReferenceScanner withDiskView(LayerLayers layers, Path sourceRoot) {
        if (!Files.isDirectory(sourceRoot)) {
            throw new AssertionError("源根不存在（fail-closed）: " + sourceRoot.toAbsolutePath().normalize());
        }
        return new InternalReferenceScanner(layers, sourceRoot, Collections.<String, Set<String>>emptyMap());
    }

    /** 合成视图：只认已登记包（合成负例用），未登记包 ⇒ 展开时红。 */
    static InternalReferenceScanner withPackageView(LayerLayers layers, Map<String, ? extends List<String>> view) {
        Map<String, Set<String>> m = new LinkedHashMap<>();
        for (Map.Entry<String, ? extends List<String>> e : view.entrySet()) {
            m.put(e.getKey(), new LinkedHashSet<>(e.getValue()));
        }
        return new InternalReferenceScanner(layers, null, m);
    }

    // ---------- 提取 ----------

    List<Extracted> extract(String file, String source) {
        JavaLexer.Stripped s = JavaLexer.scan(source);
        List<Extracted> out = new ArrayList<>();
        int importEnd = 0;
        for (JavaLexer.ImportDecl imp : s.imports) {
            importEnd = Math.max(importEnd, imp.end);
            if (!imp.isWildcard) {
                if (layers.prefixOf(imp.target) != null) {
                    out.add(new Extracted(s, imp.target, imp.start, imp.end, DependencyReference.Kind.IMPORT));
                }
            } else {
                String p = layers.prefixOf(imp.target);
                boolean memberWildcard = p != null && !p.equals(imp.target);
                if (p != null && !memberWildcard) {
                    out.add(new Extracted(s, imp.target, imp.start, imp.end, DependencyReference.Kind.WILDCARD));
                }
            }
        }
        Set<String> imported = new LinkedHashSet<>();
        Set<String> wildcardTargets = new LinkedHashSet<>();
        for (JavaLexer.ImportDecl imp : s.imports) {
            if (imp.isWildcard) {
                wildcardTargets.add(imp.target);
            } else {
                imported.add(imp.target);
            }
        }
        for (JavaLexer.Name name : s.names) {
            if (name.start < importEnd) {
                continue;
            }
            if (name.start > 0 && s.stripped.charAt(name.start - 1) == '.') {
                continue;
            }
            if (ExactSearch.indexOf(name.text, '*') >= 0) {
                continue;
            }
            String resolved = resolve(stripClassLiteralTail(name.text), imported, wildcardTargets);
            if (resolved == null || layers.prefixOf(resolved) == null) {
                continue;
            }
            String key = DependencyReference.sourceForm(resolved);
            boolean duplicate = false;
            for (Extracted e : out) {
                if (e.kind != DependencyReference.Kind.INLINE
                        && DependencyReference.sourceForm(e.text).equals(key)
                        && lineOf(s, e.start) == lineOf(s, name.start)) {
                    duplicate = true;
                    break;
                }
            }
            if (!duplicate) {
                out.add(new Extracted(s, resolved, name.start, name.end, DependencyReference.Kind.INLINE));
            }
        }
        return out;
    }

    /**
     * 简单名/短名 → 完整点分名。先剥「类字面量尾段」（{@code .class} / {@code .this} / {@code .super}
     * / {@code new} 之后的构造参数前缀），再按「整段在最左层前缀下 ⇒ 原样；外层类名可解析 ⇒ 外层解析结果；
     * 否则按简单名查单类型 import 与包通配 import」。
     * 前缀判定始终作用于<b>解析后的完整名</b>；歧义（≥2 候选）⇒ 红，不做猜测。
     */
    private String resolve(String text, Set<String> imported, Set<String> wildcardTargets) {
        String cut = stripClassLiteralTail(text);
        if (layers.prefixOf(cut) != null) {
            return cut;
        }
        int dot = cut.lastIndexOf('.');
        if (dot > 0) {
            String outer = resolveType(cut.substring(0, dot), imported, wildcardTargets);
            if (outer != null) {
                return outer;
            }
            cut = cut.substring(dot + 1);
        }
        return resolveType(cut, imported, wildcardTargets);
    }

    /** 剥类字面量/实例访问尾段：{@code .class}、{@code .this}、{@code .super}，以及 {@code foo(...)} 的参数前缀。 */
    static String stripClassLiteralTail(String text) {
        String cut = text;
        for (String suffix : new String[]{".class", ".this", ".super"}) {
            if (cut.endsWith(suffix) && cut.length() > suffix.length()) {
                cut = cut.substring(0, cut.length() - suffix.length());
                break;
            }
        }
        int paren = cut.indexOf('(');
        if (paren > 0) {
            cut = cut.substring(0, paren);
        }
        return cut;
    }

    /** 单段类型名 → 完整名（单类型 import 优先，再包通配展开）；无法解析或歧义分别返回 null / 抛红。 */
    private String resolveType(String name, Set<String> imported, Set<String> wildcardTargets) {
        String found = null;
        for (String fqcn : imported) {
            int cut = fqcn.lastIndexOf('.');
            if (cut > 0 && fqcn.substring(cut + 1).equals(name)) {
                return fqcn;
            }
        }
        for (String pkg : wildcardTargets) {
            if (layers.prefixOf(pkg) == null || !isType(pkg, name)) {
                continue;
            }
            String candidate = pkg + "." + name;
            if (found != null && !found.equals(candidate)) {
                throw new AssertionError("简单名 '" + name + "' 同时被多个包通配 import 候选："
                        + found + " / " + candidate + "（fail-closed）");
            }
            found = candidate;
        }
        return found;
    }

    /** 类型是否存在于该包（磁盘视图看文件，合成视图查登记表）。 */
    private boolean isType(String pkg, String type) {
        try {
            return typesIn(pkg).contains(type);
        } catch (AssertionError e) {
            if (packageTypes.containsKey(pkg)) {
                throw e;
            }
            return false;
        }
    }

    /**
     * 按 Q04 判定为违规：owner 层无法归属 ⇒ 红；越层 ⇒ 红；同层 ⇒ 不计。
     * 包通配先按磁盘展开（候选跨层 / 目录为空或不存在 ⇒ 红），成员通配明示不覆盖。
     */
    List<DependencyReference> classify(String file, List<Extracted> extracted) {
        String owner = layers.layerOfFile(file);
        if (owner == null) {
            throw new AssertionError("owner 无法归属层（fail-closed）: " + file
                    + "。新信源作用域必须与既有门禁逐字相同，且每个包都必须被某层覆盖");
        }
        List<DependencyReference> out = new ArrayList<>();
        for (Extracted e : extracted) {
            String src = e.stripped.original;
            int line = lineOf(e.stripped, e.start);
            if (e.kind == DependencyReference.Kind.WILDCARD) {
                Set<String> types = typesIn(e.text);
                Set<String> targetLayers = new LinkedHashSet<>();
                for (String t : types) {
                    String tl = layers.layerNameOf(e.text + "." + t);
                    if (tl == null) {
                        throw new AssertionError("通配候选未归层（fail-closed）: " + e.text + "." + t + " in " + file);
                    }
                    targetLayers.add(tl);
                }
                if (targetLayers.size() > 1) {
                    throw new AssertionError("通配候选跨层（fail-closed）: " + e.text + " → " + targetLayers
                            + " in " + file + ":" + line);
                }
                for (String t : types) {
                    String fqcn = e.text + "." + t;
                    String target = targetLayers.iterator().next();
                    if (!target.equals(owner) && !layers.allows(owner, target)) {
                        out.add(new DependencyReference(file, line, owner, fqcn,
                                DependencyReference.Kind.WILDCARD, e.start, e.end));
                    }
                }
                continue;
            }
            String target = layers.layerNameOf(e.text);
            if (target == null || target.equals(owner)) {
                continue;
            }
            if (!layers.allows(owner, target)) {
                out.add(new DependencyReference(file, line, owner, DependencyReference.sourceForm(e.text),
                        e.kind, e.start, e.end));
            }
        }
        return out;
    }

    /** 全部命中（含同层合法命中），供差分与 extra-ref 使用。 */
    List<DependencyReference> references(String file, List<Extracted> extracted) {
        String owner = layers.layerOfFile(file);
        if (owner == null) {
            throw new AssertionError("owner 无法归属层（fail-closed）: " + file);
        }
        List<DependencyReference> out = new ArrayList<>();
        for (Extracted e : extracted) {
            if (e.kind == DependencyReference.Kind.WILDCARD) {
                continue;
            }
            String target = layers.layerNameOf(e.text);
            if (target == null) {
                continue;
            }
            out.add(new DependencyReference(file, lineOf(e.stripped, e.start), owner,
                    DependencyReference.sourceForm(e.text), e.kind, e.start, e.end));
        }
        return out;
    }

    Set<String> typesIn(String pkg) {
        if (packageTypes.containsKey(pkg)) {
            return packageTypes.get(pkg);
        }
        if (sourceRoot == null) {
            throw new AssertionError("通配展开目标包不存在（fail-closed）: " + pkg);
        }
        String root = layers.packageRoot(pkg);
        if (root == null) {
            throw new AssertionError("通配展开目标包未归层（fail-closed）: " + pkg);
        }
        Path dir = sourceRoot.resolve(root.substring(SRC_MAIN.length() + 1));
        if (!Files.isDirectory(dir)) {
            throw new AssertionError("通配展开目标包目录不存在（fail-closed）: " + pkg + " → "
                    + dir.toAbsolutePath().normalize());
        }
        Set<String> types = new TreeSet<>();
        try (Stream<Path> list = Files.list(dir)) {
            for (Path p : list.collect(Collectors.toList())) {
                String n = p.getFileName().toString();
                if (Files.isRegularFile(p) && n.endsWith(".java")) {
                    types.add(n.substring(0, n.length() - ".java".length()));
                }
            }
        } catch (IOException e) {
            throw new AssertionError("通配展开读取失败（fail-closed）: " + dir + " — " + e.getMessage(), e);
        }
        if (types.isEmpty()) {
            throw new AssertionError("通配展开目标包为空（fail-closed）: " + pkg + " → "
                    + dir.toAbsolutePath().normalize());
        }
        packageTypes.put(pkg, types);
        return types;
    }

    static int lineOf(JavaLexer.Stripped s, int offset) {
        int line = 1;
        for (int i = 0; i < offset && i < s.original.length(); i++) {
            if (s.original.charAt(i) == '\n') {
                line++;
            }
        }
        return line;
    }

    // ---------- 前置检查（fail-closed） ----------

    /**
     * 扫描前前置：单源根 + 同一包名不被 ≥2 个 layer paths 覆盖；paths 规范化为
     * 反斜杠转斜杠、去尾部 {@code /} 与 {@code /**}、不做大小写折叠。
     */
    static void checkPreconditions(LayerLayers layers, List<Path> sourceRoots) {
        if (sourceRoots == null || sourceRoots.size() != 1) {
            throw new AssertionError("源根必须唯一（fail-closed），实际 " + (sourceRoots == null ? "null" : sourceRoots.size())
                    + " 个：简单名不解析的安全前提失效");
        }
        Map<String, String> seen = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : layers.paths().entrySet()) {
            String pkg = LayerLayers.packageNameOf(e.getKey());
            String prev = seen.put(pkg, e.getValue());
            if (prev != null && !prev.equals(e.getValue())) {
                throw new AssertionError("同一包 '" + pkg + "' 被 ≥2 个 layer paths 覆盖（fail-closed）：'"
                        + prev + "' 与 '" + e.getValue() + "'");
            }
        }
    }

    static String readUtf8(Path p) {
        return readDecoded(p, "UTF-8");
    }

    /** 编码 fail-closed：解码失败 ⇒ 点名「非法字节」红；不降级、不回退。 */
    static String readDecoded(Path p, String encoding) {
        byte[] bytes;
        try {
            bytes = Files.readAllBytes(p);
        } catch (IOException e) {
            throw new AssertionError("源文件无法读取（fail-closed）: " + p + " — " + e.getMessage(), e);
        }
        try {
            return java.nio.charset.Charset.forName(encoding).newDecoder()
                    .decode(java.nio.ByteBuffer.wrap(bytes)).toString();
        } catch (java.nio.charset.CharacterCodingException e) {
            throw new AssertionError("非法字节：源文件无法按 " + encoding + " 解码（fail-closed）: " + p, e);
        }
    }

    static Path coreMainRoot() {
        Path p = Paths.get(SRC_MAIN);
        if (!Files.isDirectory(p)) {
            throw new AssertionError("找不到主源码根（fail-closed）: " + p.toAbsolutePath().normalize());
        }
        return p;
    }
}
