package io.github.boyingliu01.whaleaudit.gateext;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 多文件拼接缓冲：段首插入 {@code // <相对路径>\n} 归属注释（对旧路正则不可见：它要求
 * {@code import} 前只有空白），正文从 {@code fileStart} 起。
 *
 * <p>{@link #lineOf(int)} 与位置证据都按<b>正文</b>（{@link #body(int)}）从 1 起计行——与单文件
 * 直接扫描同一坐标系，归属注释不占正文行号；注入的只是整行注释，不改变任何 {@code import}
 * 行的行首性（旧路 {@code (?m)^import} 语义不受影响）。</p>
 */
final class OffsetSource {

    private final String text;
    private final List<Integer> fileStart;
    private final List<Integer> fileEnd;
    private final List<String> files;

    OffsetSource() {
        this.text = "";
        this.fileStart = Collections.emptyList();
        this.fileEnd = Collections.emptyList();
        this.files = Collections.emptyList();
    }

    private OffsetSource(String text, List<Integer> fileStart, List<Integer> fileEnd, List<String> files) {
        this.text = text;
        this.fileStart = Collections.unmodifiableList(fileStart);
        this.fileEnd = Collections.unmodifiableList(fileEnd);
        this.files = Collections.unmodifiableList(files);
    }

    OffsetSource append(String rel, String body) {
        int prefix = text.isEmpty() ? 0 : text.length() + 1;
        // 归属注释以 "//" 起、以换行止：正文从换行之后开始，行号因此与单文件扫描一致
        String header = "// " + rel + "\n";
        int start = prefix + header.length();
        int end = start + body.length();
        List<Integer> s = new ArrayList<>(fileStart);
        List<Integer> e = new ArrayList<>(fileEnd);
        List<String> f = new ArrayList<>(files);
        s.add(start);
        e.add(end);
        f.add(rel);
        String next = text + (text.isEmpty() ? "" : "\n");
        return new OffsetSource(next + header + body, s, e, f);
    }

    static OffsetSource of(String rel, String body) {
        return new OffsetSource().append(rel, body);
    }

    String text() {
        return text;
    }

    int fileCount() {
        return fileStart.size();
    }

    int fileOf(int offset) {
        for (int i = 0; i < fileStart.size(); i++) {
            if (offset >= fileStart.get(i) && offset < fileEnd.get(i)) {
                return i;
            }
        }
        return -1;
    }

    String file(int index) {
        return files.get(index);
    }

    int start(int index) {
        return fileStart.get(index);
    }

    int end(int index) {
        return fileEnd.get(index);
    }

    /** 文件段正文：与单文件扫描的输入逐字相同（不含归属注释与段间换行）。 */
    String body(int index) {
        return text.substring(fileStart.get(index), fileEnd.get(index));
    }

    /**
     * 文件内 1 起的行号：按 {@code \n} 计数，从正文起点算——与单文件直接扫描一致，
     * 不把归属注释算进正文行号。位置证据另走 {@link JavaLexer.Locator} 对
     * {@link #body(int)} 的同一坐标系（见 {@code DependencyReference#position}）。
     */
    int lineOf(int offset) {
        int idx = fileOf(offset);
        if (idx < 0) {
            throw new AssertionError("偏移 " + offset + " 不属于任何文件段（fail-closed）");
        }
        int line = 1;
        for (int i = fileStart.get(idx); i < offset; i++) {
            if (text.charAt(i) == '\n') {
                line++;
            }
        }
        return line;
    }
}
