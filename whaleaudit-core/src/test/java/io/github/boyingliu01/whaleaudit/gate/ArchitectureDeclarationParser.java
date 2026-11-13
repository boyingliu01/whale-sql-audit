package io.github.boyingliu01.whaleaudit.gate;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * architecture.yaml 的手写严格解析器（仅测试源码，不进主 jar）。
 *
 * <p>语法契约（超出 schema 的任何结构抛 {@link IllegalArgumentException}，fail-closed）：</p>
 * <ul>
 *   <li>顶层只有两个键：{@code layers}（层序列）与 {@code forbidden}（自由文本说明序列）</li>
 *   <li>{@code layers} 下每项以 {@code - name: xxx} 起始，后接 {@code paths} 与
 *       {@code allowed_imports}</li>
 *   <li>{@code paths} / {@code allowed_imports} 是行内流式序列
 *       {@code ["a", "b"]}，元素一律双引号标量（{@code allowed_imports: []} 表示空集）</li>
 *   <li>{@code allowed_imports} 里的每个名字必须指向一个已声明层的 name
 *       （否则是拼写错误，必须当场失败）</li>
 *   <li>层 name 唯一；层之间不允许同名</li>
 *   <li>仅整行 {@code #} 注释；禁止行内注释；禁止 tab 字符</li>
 *   <li>显式剥离 UTF-8 BOM；CRLF 兼容（行尾 \r 剥离）</li>
 * </ul>
 *
 * <p><b>本解析器刻意不做的两件事</b>：</p>
 * <ol>
 *   <li><b>不解释 paths 的通配符语义</b>——那是 {@link ArchitectureDeclaration}
 *       在匹配文件时的职责；本类只把 {@code .../whaleaudit/api/**} 原样保留。</li>
 *   <li><b>不判断依赖是否合规</b>——那是 {@code ArchitectureConstraintTest} 的职责。
 *       本类只负责把「声明」忠实地读进来；一旦解析宽松，门禁就会拿一份错误的
 *       声明去比对代码，比没有门禁更危险。</li>
 * </ol>
 */
final class ArchitectureDeclarationParser {

    private ArchitectureDeclarationParser() {
    }

    /** 顶层键：层序列。 */
    private static final String KEY_LAYERS = "layers";
    /** 顶层键：自由文本禁忌说明（不参与机器判定）。 */
    private static final String KEY_FORBIDDEN = "forbidden";

    /** 层起始行：{@code - name: xxx}（name 后可带行尾 {@code #} 注释）。 */
    private static final Pattern LAYER_START =
            Pattern.compile("^  - name: ([A-Za-z][A-Za-z0-9]*)(?:\\s+#.*)?\\s*$");

    /** 层内键行：{@code paths: [...]} 或 {@code allowed_imports: [...]}。 */
    private static final Pattern LAYER_KEY = Pattern.compile("^    (paths|allowed_imports): (.*)$");

    /** 顶层键起始行（无缩进）。 */
    private static final Pattern TOP_KEY = Pattern.compile("^([A-Za-z_]+):\\s*(?:#.*)?$");

    /** forbidden 下的序列项。 */
    private static final Pattern FORBIDDEN_ITEM = Pattern.compile("^  - .+$");

    /**
     * 解析 architecture.yaml 文本。
     *
     * @param text yaml 全文
     * @return 已校验过内部一致性的声明
     * @throws IllegalArgumentException 词法或结构违规，消息带 1 起始行号
     */
    static ArchitectureDeclaration parseString(String text) {
        ParseState state = new ParseState();
        String[] lines = splitLines(text);
        for (int i = 0; i < lines.length; i++) {
            int lineNo = i + 1;
            String line = lines[i];
            if (line.trim().isEmpty() || line.trim().startsWith("#")) {
                continue;
            }
            rejectTab(line, lineNo);
            consumeLine(state, line, lineNo);
        }
        return build(state.drafts, state.forbidden);
    }

    /**
     * 消费一行非空非注释内容，更新解析状态。
     *
     * <p>判定顺序是有讲究的：层序列项（{@code  - name: xxx}）也以非空白字符开头，
     * 若先判顶层键会被误判成"未知顶层键"，故必须先识别层起始行。</p>
     */
    private static void consumeLine(ParseState state, String line, int lineNo) {
        if (KEY_LAYERS.equals(state.topKey)) {
            Matcher start = LAYER_START.matcher(line);
            if (start.matches()) {
                state.draft = new LayerDraft(start.group(1), lineNo);
                state.drafts.add(state.draft);
                return;
            }
        }
        if (!Character.isWhitespace(line.charAt(0))) {
            consumeTopKey(state, line, lineNo);
            return;
        }
        if (KEY_LAYERS.equals(state.topKey)) {
            state.draft = applyLayerKey(line, lineNo, state.draft);
            return;
        }
        if (KEY_FORBIDDEN.equals(state.topKey)) {
            if (!FORBIDDEN_ITEM.matcher(line).matches()) {
                throw fail(lineNo, "forbidden 下只允许 '  - 说明文字' 形态的序列项", line);
            }
            state.forbidden.add(line.trim().substring(2).trim());
            return;
        }
        throw fail(lineNo, "内容出现在任何顶层键之前", line);
    }

    /** 消费一个顶层键行（{@code layers:} / {@code forbidden:}）。 */
    private static void consumeTopKey(ParseState state, String line, int lineNo) {
        Matcher top = TOP_KEY.matcher(line);
        if (!top.matches()) {
            throw fail(lineNo, "顶层只允许 'layers:' 或 'forbidden:' 两种键", line);
        }
        String key = top.group(1);
        if (!KEY_LAYERS.equals(key) && !KEY_FORBIDDEN.equals(key)) {
            throw fail(lineNo, "未知顶层键 '" + key + "'（只允许 layers / forbidden）", line);
        }
        state.topKey = key;
        if (KEY_LAYERS.equals(key)) {
            state.draft = null;
        }
    }

    /** 解析一个层内键行并写回 draft；draft 为 null 说明该行出现在任何层之前。 */
    private static LayerDraft applyLayerKey(String line, int lineNo, LayerDraft draft) {
        Matcher m = LAYER_KEY.matcher(line);
        if (!m.matches()) {
            throw fail(lineNo, "层内只允许 4 空格缩进的 'paths:' 或 'allowed_imports:'", line);
        }
        if (draft == null) {
            throw fail(lineNo, "层内键出现在任何 '- name:' 之前", line);
        }
        String key = m.group(1);
        List<String> values = parseFlowSequence(m.group(2), lineNo, line);
        if ("paths".equals(key)) {
            if (draft.paths != null) {
                throw fail(lineNo, "同一层重复声明 paths", line);
            }
            draft.paths = values;
        } else {
            if (draft.allowedImports != null) {
                throw fail(lineNo, "同一层重复声明 allowed_imports", line);
            }
            draft.allowedImports = values;
        }
        return draft;
    }

    /**
     * 解析行内序列 {@code []} / {@code [api]} / {@code [api, config]} /
     * {@code ["a/b/**", "c/d/**"]}。
     *
     * <p>元素两种形态都接受：<b>无引号裸标识符</b>（层名，如 {@code [api, config]}）与
     * <b>双引号标量</b>（路径含 {@code * / ,} 等字符，必须加引号）。按逗号切分后逐段
     * trim，因此两种写法可以混用；每个元素再做各自的合法性校验。</p>
     */
    private static List<String> parseFlowSequence(String raw, int lineNo, String line) {
        String body = stripTrailingCommentless(raw);
        if (!body.startsWith("[") || !body.endsWith("]")) {
            throw fail(lineNo, "值必须是行内序列 '[...]'", line);
        }
        String inner = body.substring(1, body.length() - 1).trim();
        List<String> values = new ArrayList<>();
        if (inner.isEmpty()) {
            return values;
        }
        for (String rawItem : inner.split(",", -1)) {
            String item = rawItem.trim();
            if (item.isEmpty()) {
                throw fail(lineNo, "序列中存在空元素（多余逗号？）", line);
            }
            values.add(parseFlowScalar(item, lineNo, line));
        }
        return values;
    }

    /** 单个元素：整段双引号标量，或一个裸 token（不含引号/方括号/逗号）。 */
    private static String parseFlowScalar(String item, int lineNo, String line) {
        if (item.startsWith("\"")) {
            Matcher quoted = Pattern.compile("^\"((?:[^\"\\\\]|\\\\.)*)\"$").matcher(item);
            if (!quoted.matches()) {
                throw fail(lineNo, "双引号标量未正确闭合: '" + item + "'", line);
            }
            return unescape(quoted.group(1));
        }
        if (item.indexOf('"') >= 0 || item.indexOf('[') >= 0 || item.indexOf(']') >= 0) {
            throw fail(lineNo, "裸元素不得包含引号或方括号: '" + item + "'", line);
        }
        return item;
    }

    /** 去掉行尾空白（本 schema 不接受行内注释）。 */
    private static String stripTrailingCommentless(String raw) {
        String s = raw.trim();
        while (s.endsWith(",")) {
            s = s.substring(0, s.length() - 1).trim();
        }
        return s;
    }

    /** 支持 {@code \"} 与 {@code \\} 两种转义。 */
    private static String unescape(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        int i = 0;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) {
                char next = s.charAt(i + 1);
                if (next != '"' && next != '\\') {
                    throw new IllegalArgumentException("不支持的转义序列 '\\" + next + "'");
                }
                sb.append(next);
                i += 2;
            } else {
                sb.append(c);
                i++;
            }
        }
        return sb.toString();
    }

    /** 把草稿层转成不可变规格，并校验层间一致性。 */
    private static ArchitectureDeclaration build(List<LayerDraft> drafts, List<String> forbidden) {
        if (drafts.isEmpty()) {
            throw new IllegalArgumentException("architecture.yaml 未声明任何层");
        }
        Set<String> names = new LinkedHashSet<>();
        Map<String, Integer> lineOfLayer = new LinkedHashMap<>();
        List<LayerSpec> specs = new ArrayList<>();
        for (LayerDraft d : drafts) {
            if (!names.add(d.name)) {
                throw new IllegalArgumentException(
                        "architecture.yaml 第 " + d.lineNo + " 行：层名 '" + d.name + "' 重复声明");
            }
            lineOfLayer.put(d.name, d.lineNo);
            if (d.paths == null) {
                throw new IllegalArgumentException(
                        "architecture.yaml 第 " + d.lineNo + " 行：层 '" + d.name + "' 缺少 paths");
            }
            if (d.allowedImports == null) {
                throw new IllegalArgumentException(
                        "architecture.yaml 第 " + d.lineNo + " 行：层 '" + d.name
                                + "' 缺少 allowed_imports（空集请显式写 []）");
            }
            specs.add(new LayerSpec(d.name, new ArrayList<>(d.paths), new ArrayList<>(d.allowedImports)));
        }
        // allowed_imports 必须指向已声明层：拼错一个名字等于悄悄放开一个依赖方向
        for (LayerSpec spec : specs) {
            int declLine = lineOfLayer.get(spec.name());
            for (String dep : spec.allowedImports()) {
                if (!names.contains(dep)) {
                    throw new IllegalArgumentException(
                            "architecture.yaml 第 " + declLine + " 行：层 '" + spec.name()
                                    + "' 的 allowed_imports 引用了未声明的层 '" + dep + "'");
                }
                if (dep.equals(spec.name())) {
                    throw new IllegalArgumentException(
                            "architecture.yaml 第 " + declLine + " 行：层 '" + spec.name()
                                    + "' 的 allowed_imports 不应包含自身");
                }
            }
        }
        return new ArchitectureDeclaration(specs, new ArrayList<>(forbidden));
    }

    private static void rejectTab(String line, int lineNo) {
        if (line.indexOf('\t') >= 0) {
            throw fail(lineNo, "禁止 tab 字符（统一用空格缩进）", line);
        }
    }

    private static IllegalArgumentException fail(int lineNo, String message, String line) {
        return new IllegalArgumentException(
                "architecture.yaml 第 " + lineNo + " 行：" + message + " | 实际: " + line.trim());
    }

    private static String[] splitLines(String text) {
        String normalized = text.startsWith("\uFEFF") ? text.substring(1) : text;
        // 必须先归一化 CRLF：后续各行用 Matcher.matches() 整行匹配，
        // 行尾残留的 \r 不会被 '.' 消费，会让合法行判成非法
        return normalized.replace("\r\n", "\n").split("\n", -1);
    }

    /** 解析中的可变层草稿。 */
    private static final class LayerDraft {
        private final String name;
        private final int lineNo;
        private List<String> paths;
        private List<String> allowedImports;

        private LayerDraft(String name, int lineNo) {
            this.name = name;
            this.lineNo = lineNo;
        }
    }

    /** 单个层的不可变规格。 */
    static final class LayerSpec {
        private final String name;
        private final List<String> paths;
        private final List<String> allowedImports;

        LayerSpec(String name, List<String> paths, List<String> allowedImports) {
            this.name = name;
            this.paths = paths;
            this.allowedImports = allowedImports;
        }

        String name() {
            return name;
        }

        List<String> paths() {
            return Collections.unmodifiableList(paths);
        }

        List<String> allowedImports() {
            return Collections.unmodifiableList(allowedImports);
        }
    }

    /** 解析结果：层规格 + 自由文本禁忌说明。 */
    static final class ArchitectureDeclaration {
        private final List<LayerSpec> layers;
        private final List<String> forbidden;

        ArchitectureDeclaration(List<LayerSpec> layers, List<String> forbidden) {
            this.layers = layers;
            this.forbidden = forbidden;
        }

        List<LayerSpec> layers() {
            return Collections.unmodifiableList(layers);
        }

        List<String> forbidden() {
            return Collections.unmodifiableList(forbidden);
        }

        /** 从文件读取并解析。 */
        static ArchitectureDeclaration load(Path path) throws IOException {
            return parseString(new String(Files.readAllBytes(path), StandardCharsets.UTF_8));
        }
    }

    /** 解析过程中的可变状态。 */
    private static final class ParseState {
        private final List<LayerDraft> drafts = new ArrayList<>();
        private final List<String> forbidden = new ArrayList<>();
        private String topKey;
        private LayerDraft draft;
    }

}
