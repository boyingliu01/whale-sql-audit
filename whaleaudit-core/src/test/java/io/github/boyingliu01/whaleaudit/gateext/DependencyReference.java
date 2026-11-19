package io.github.boyingliu01.whaleaudit.gateext;

import java.util.Objects;

/**
 * 一条内部依赖引用（导入 或 内联 FQCN）。
 *
 * <p>违规元素五元组 = {@link #describe()}；差分比对与去重键 = {@link #key()}（相对路径、行号、
 * 目标名源码形态）。命中原文与目标层只作证据列，不参与键。</p>
 */
final class DependencyReference implements Comparable<DependencyReference> {

    enum Kind {
        IMPORT("import"),
        WILDCARD("wildcard"),
        INLINE("inline");

        final String label;

        Kind(String label) {
            this.label = label;
        }
    }

    final String file;
    final int line;
    final String ownerLayer;
    final String fqcn;
    final Kind kind;
    final int start;
    final int end;

    DependencyReference(String file, int line, String ownerLayer, String fqcn, Kind kind, int start, int end) {
        this.file = file;
        this.line = line;
        this.ownerLayer = ownerLayer;
        this.fqcn = fqcn;
        this.kind = kind;
        this.start = start;
        this.end = end;
    }

    /** 源码形态点分名：嵌套类 {@code Outer.Inner}、剥数组与泛型。 */
    static String sourceForm(String raw) {
        String s = raw;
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
        return s;
    }

    String key() {
        return file + "|" + line + "|" + fqcn;
    }

    String describe() {
        return "(" + file + ", " + line + ", " + ownerLayer + ", " + fqcn + ", " + kind.label + ")";
    }

    /** {@code extra-ref <路径>:<行号> <FQCN>} 单空格分隔、行尾无空白。 */
    String extraRefLine() {
        return "extra-ref " + file + ":" + line + " " + fqcn;
    }

    /**
     * Q08 位置证据：{@code 相对路径:行:列-行:列}，列由 {@link JavaLexer.Locator} 唯一产出。
     * 命中跨文件 ⇒ 两段路径不同 ⇒ 这里直接判红（调用方须先拆成两条记录），不回退到行号。
     */
    String position(OffsetSource source) {
        int idx = source.fileOf(start);
        int endFile = source.fileOf(end);
        if (idx < 0 || endFile != idx || !file.equals(source.file(endFile))) {
            throw new AssertionError("位置证据的起止落在不同文件（fail-closed，跨文件命中必须拆成两条记录）: "
                    + file + " offset " + start + " → offset " + end);
        }
        int base = source.start(idx);
        return file + ":" + JavaLexer.Locator.span(source.body(idx), start - base, end - base);
    }

    @Override
    public int compareTo(DependencyReference o) {
        return key().compareTo(o.key());
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof DependencyReference && key().equals(((DependencyReference) o).key());
    }

    @Override
    public int hashCode() {
        return Objects.hash(file, line, fqcn);
    }

    @Override
    public String toString() {
        return describe();
    }
}
