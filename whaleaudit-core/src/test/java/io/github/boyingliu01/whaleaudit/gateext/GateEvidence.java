package io.github.boyingliu01.whaleaudit.gateext;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.Attributes;
import java.util.jar.JarFile;
import java.util.jar.Manifest;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Q08/Q09 的判定内核：位置证据、证据 JSON 校验、{@code @Test} 计数与甲乙短路、环境与代际。
 *
 * <p>全部输入可注入：合成负例直接喂字符串 / 手工 {@link Method} 清单，判定分支里不读工作区。
 * 证据 JSON 的解析是<b>最小严格解析器</b>（只认本门禁自己写出的形态），解析失败即红——不用宽松
 * 库把「格式坏」读成「字段缺」。</p>
 */
final class GateEvidence {

    private GateEvidence() {
    }

    // ---------- Q08 位置证据 ----------

    /** 坐标系唯一真值：BOM 剥离后字符流，列 = 行内 UTF-16 code unit 数 + 1。 */
    static final String CHAR_OFFSET_ORIGIN_VALUE = "after_bom";

    /** {@code 相对路径:行:列-行:列}：两端路径必须逐字相同（跨文件命中必须已拆成两条）。 */
    static final String POSITION_FORM =
            "^([^:]+):(\\d+):(\\d+)-(\\d+):(\\d+)$";

    /**
     * 校验位置证据字符串，返回 {@code [起行, 起列, 终行, 终列]}。
     * 行/列均须 ≥1；起点不得晚于终点（左闭右开允许同点，即空区间）。
     */
    static int[] parsePosition(String file, String position) {
        if (file == null || file.trim().isEmpty()) {
            throw new AssertionError("位置证据缺少文件路径（fail-closed）");
        }
        Matcher m = Pattern.compile(POSITION_FORM).matcher(position == null ? "" : position);
        if (!m.matches()) {
            throw new AssertionError("位置证据格式不符（fail-closed，须为 路径:行:列-行:列）: '" + position + "'");
        }
        if (!m.group(1).equals(file)) {
            throw new AssertionError("位置证据两端路径不一致或与记录文件不符（fail-closed）: '" + position
                    + "' vs '" + file + "'。跨文件命中必须拆成两条记录");
        }
        int[] v = new int[4];
        for (int i = 0; i < 4; i++) {
            String digits = m.group(i + 2);
            if (digits.length() > 9) {
                throw new AssertionError("位置证据行列越界（fail-closed）: '" + position + "'");
            }
            v[i] = Integer.parseInt(digits);
            if (v[i] < 1) {
                throw new AssertionError("位置证据行列均须 1 起（fail-closed）: '" + position + "'");
            }
        }
        if (v[0] > v[2] || (v[0] == v[2] && v[1] > v[3])) {
            throw new AssertionError("位置证据起点晚于终点（fail-closed，左闭右开）: '" + position + "'");
        }
        return v;
    }

    // ---------- Q08 证据 JSON ----------

    private static final Set<String> EVIDENCE_KEYS = Collections.unmodifiableSet(new LinkedHashSet<>(
            java.util.Arrays.asList("source", "line", "literal", "canonical", "counted")));

    /**
     * 最小严格 JSON 对象解析：只接受扁平 {@code {"k": v, ...}}，键不得重复、不得缺首尾花括号、
     * 字符串内不允许原始换行。返回类型一律为 {@link String}（数字与布尔保留字面量）。
     */
    static Map<String, String> parseFlatJsonObject(String json) {
        if (json == null) {
            throw new AssertionError("证据 JSON 为 null（fail-closed）");
        }
        String s = json.trim();
        if (s.length() < 2 || s.charAt(0) != '{' || s.charAt(s.length() - 1) != '}') {
            throw new AssertionError("证据 JSON 不是单层对象（fail-closed）: '" + json + "'");
        }
        Map<String, String> out = new LinkedHashMap<>();
        List<String> parts = splitTopLevel(s.substring(1, s.length() - 1));
        for (String part : parts) {
            if (part.trim().isEmpty()) {
                continue;
            }
            int colon = ExactSearch.indexOf(part, ':');
            if (colon <= 0) {
                throw new AssertionError("证据 JSON 成员缺键值分隔（fail-closed）: '" + part + "'");
            }
            String key = parseJsonScalar(part.substring(0, colon).trim(), true);
            String value = parseJsonScalar(part.substring(colon + 1).trim(), false);
            if (out.containsKey(key)) {
                throw new AssertionError("证据 JSON 键重复（fail-closed）: '" + key + "'");
            }
            out.put(key, value);
        }
        return out;
    }

    private static List<String> splitTopLevel(String body) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inString = false;
        for (int i = 0; i < body.length(); i++) {
            char c = body.charAt(i);
            if (inString) {
                cur.append(c);
                if (c == '\\' && i + 1 < body.length()) {
                    cur.append(body.charAt(++i));
                } else if (c == '"') {
                    inString = false;
                }
            } else if (c == '"') {
                inString = true;
                cur.append(c);
            } else if (c == ',') {
                out.add(cur.toString());
                cur.setLength(0);
            } else if (c == '{' || c == '[') {
                throw new AssertionError("证据 JSON 出现嵌套容器（fail-closed）: '" + body + "'");
            } else {
                cur.append(c);
            }
        }
        if (inString) {
            throw new AssertionError("证据 JSON 字符串未闭合（fail-closed）: '" + body + "'");
        }
        out.add(cur.toString());
        return out;
    }

    private static String parseJsonScalar(String token, boolean asKey) {
        if (token.isEmpty()) {
            throw new AssertionError("证据 JSON 出现空值（fail-closed）");
        }
        if (token.charAt(0) == '"') {
            if (token.length() < 2 || token.charAt(token.length() - 1) != '"') {
                throw new AssertionError("证据 JSON 字符串未闭合（fail-closed）: '" + token + "'");
            }
            String inner = token.substring(1, token.length() - 1);
            if (ExactSearch.indexOf(inner, '\n') >= 0 || ExactSearch.indexOf(inner, '\r') >= 0) {
                throw new AssertionError("证据 JSON 字符串内含原始换行（fail-closed）: '" + token + "'");
            }
            return inner;
        }
        if (asKey) {
            throw new AssertionError("证据 JSON 键必须是字符串（fail-closed）: '" + token + "'");
        }
        if (token.equals("true") || token.equals("false") || token.matches("-?(0|[1-9]\\d*)")) {
            return token;
        }
        throw new AssertionError("证据 JSON 值既非字符串、布尔也非整数（fail-closed）: '" + token + "'");
    }

    /**
     * 依赖证据对象：字段集恰为 {@code {source, line, literal, canonical, counted}}，{@code line} 为正整数，
     * {@code counted} 为布尔。字段多余同样红（多一个字段通常意味着写错了字段名）。
     */
    static Map<String, String> parseDependencyEvidence(String json) {
        Map<String, String> obj = parseFlatJsonObject(json);
        Set<String> keys = obj.keySet();
        if (!EVIDENCE_KEYS.equals(keys)) {
            Set<String> missing = new LinkedHashSet<>(EVIDENCE_KEYS);
            missing.removeAll(keys);
            Set<String> extra = new LinkedHashSet<>(keys);
            extra.removeAll(EVIDENCE_KEYS);
            throw new AssertionError("证据对象字段不符（fail-closed）：缺 " + missing + "，多 " + extra + "。原文 '" + json + "'");
        }
        if (!obj.get("line").matches("[1-9]\\d*")) {
            throw new AssertionError("证据 line 必须是 1 起的整数（fail-closed）: '" + obj.get("line") + "'");
        }
        if (!obj.get("counted").equals("true") && !obj.get("counted").equals("false")) {
            throw new AssertionError("证据 counted 必须是布尔（fail-closed）: '" + obj.get("counted") + "'");
        }
        return obj;
    }

    /** 证据头：{@code char_offset_origin} 与 {@code sourceEncoding} 都必须在场且取值合规。 */
    static void requireEvidenceHeader(Map<String, String> header, String effectiveSourceEncoding) {
        Map<String, String> h = header == null ? Collections.<String, String>emptyMap() : header;
        String enc = h.get("sourceEncoding");
        if (enc == null || enc.trim().isEmpty()) {
            throw new AssertionError("证据头缺 sourceEncoding（单列为红，不按来源数判）: " + h);
        }
        if (!CHAR_OFFSET_ORIGIN_VALUE.equals(h.get("char_offset_origin"))) {
            throw new AssertionError("证据头 char_offset_origin 必须为 '" + CHAR_OFFSET_ORIGIN_VALUE + "'（fail-closed），实际："
                    + h.get("char_offset_origin"));
        }
        if (!enc.equals(effectiveSourceEncoding)) {
            throw new AssertionError("证据头 sourceEncoding 与 Maven 生效值不一致（唯一判据是生效值）：证据 " + enc
                    + " vs 生效 " + effectiveSourceEncoding);
        }
    }

    /** Maven 生效的 {@code project.build.sourceEncoding}：本模块可见的全部来源中，生效值必须唯一且非空。 */
    static String effectiveSourceEncoding(List<String> declaredValues) {
        if (declaredValues == null || declaredValues.isEmpty()) {
            throw new AssertionError("sourceEncoding 来源缺失（fail-closed）：生效值无从确定");
        }
        String first = declaredValues.get(0);
        if (first == null || first.trim().isEmpty()) {
            throw new AssertionError("sourceEncoding 生效值为空白（fail-closed）: " + declaredValues);
        }
        for (String v : declaredValues) {
            if (!first.equals(v)) {
                throw new AssertionError("sourceEncoding 出现互相矛盾的生效值（fail-closed）: " + declaredValues);
            }
        }
        return first;
    }

    // ---------- Q09 短路 ----------

    enum Outcome {
        RED,
        GREEN,
        ENV
    }

    static final class ShortCircuit {
        final Outcome first;
        final Outcome second;

        ShortCircuit(Outcome first, Outcome second) {
            this.first = first;
            this.second = second;
        }

        boolean secondEvaluated() {
            return second != null;
        }
    }

    /**
     * 甲段先执行：甲红 ⇒ 整体终止，乙段 {@code null}（不求值）。甲绿才进入乙段。
     */
    static ShortCircuit shortCircuit(Outcome first, Outcome secondAlways) {
        if (first == null) {
            throw new AssertionError("甲段结论为空（fail-closed）：不存在「没判定」的甲段");
        }
        if (first == Outcome.RED) {
            return new ShortCircuit(Outcome.RED, null);
        }
        if (secondAlways == null) {
            throw new AssertionError("甲段为 " + first + " 时乙段必须求值（fail-closed）");
        }
        return new ShortCircuit(first, secondAlways);
    }

    /** 甲段判据：本类任一 skipped ⇒ 红。{@code skipped} 为已归并的用例标识。 */
    static Outcome firstSegment(Set<String> skipped) {
        if (skipped == null) {
            throw new AssertionError("甲段无法取得 skipped 集合（fail-closed）：不得读作「无 skipped」");
        }
        if (!skipped.isEmpty()) {
            return Outcome.RED;
        }
        return Outcome.GREEN;
    }

    enum Mark {
        TEST,
        DISABLED
    }

    /** {@code @Disabled} 出现即计入 skipped（与普通 {@code @Test} 区分）；空类同样按甲红处置。 */
    static Set<String> skippedFromAnnotations(List<Mark> marks) {
        if (marks == null || marks.isEmpty()) {
            throw new AssertionError("甲段无法取得注解清单（fail-closed）：不得读作「无 skipped」");
        }
        Set<String> skipped = new LinkedHashSet<>();
        for (Mark m : marks) {
            if (m == Mark.DISABLED) {
                skipped.add(m.name());
            }
        }
        return skipped;
    }

    /** 乙段分子：{@code all − skipped} 的基数；{@code skipped} 不在 {@code all} 中 ⇒ 红。 */
    static int nonSkippedCount(Set<String> all, Set<String> skipped) {
        if (all == null) {
            throw new AssertionError("乙段无法取得方法集（fail-closed）");
        }
        Set<String> out = new LinkedHashSet<>(all);
        for (String s : skipped == null ? Collections.<String>emptySet() : skipped) {
            if (!out.remove(s)) {
                throw new AssertionError("skipped 用例不在方法集中（fail-closed）: " + s);
            }
        }
        return out.size();
    }

    // ---------- Q09 计数 ----------

    /** 用例标识：{@code 类名#方法名(参数类型列表)}，参数列表用二进制名（擦除后）。 */
    static String testId(Class<?> owner, String method, Class<?>[] params) {
        StringBuilder sb = new StringBuilder();
        sb.append(owner.getName()).append('#').append(method).append('(');
        for (int i = 0; i < params.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(params[i].getName());
        }
        return sb.append(')').toString();
    }

    /**
     * surefire {@code testcase@name} → 方法名：去尾部 {@code [...]}（参数化用例归并到所属方法）。
     * 尾段截断后剩下的必须是合法 Java 标识符（{@code checks(io.x.Y)[3] → checks}），否则红。
     */
    static String stripCaseSuffix(String name) {
        if (name == null || name.trim().isEmpty()) {
            throw new AssertionError("surefire 报告出现缺失 testcase@name（fail-closed，FC-04）");
        }
        String s = name.trim();
        int open = s.lastIndexOf('[');
        if (open < 0) {
            return s;
        }
        if (s.charAt(s.length() - 1) != ']') {
            throw new AssertionError("surefire testcase@name 的 '[' 未闭合，无法归并（fail-closed）: '" + name + "'");
        }
        int paren = s.indexOf('(');
        String method = paren > 0 && paren < open ? s.substring(0, paren) : s.substring(0, open);
        if (!method.matches("[A-Za-z_$][A-Za-z0-9_$]*")) {
            throw new AssertionError("surefire testcase@name 无法归并为方法名（fail-closed）: '" + name + "'");
        }
        return method;
    }

    /**
     * 报告条目 → 归并后的方法名集；同名出现多次 ⇒ 红（MC-02），空报告 ⇒ 红（FC-04）。
     * 参数化用例（带 {@code [...]}）相互去重后归并到所属方法，不触发 MC-02。
     */
    static Set<String> mergeReportedCases(List<String> reportedNames) {
        if (reportedNames == null || reportedNames.isEmpty()) {
            throw new AssertionError("surefire 报告为空（fail-closed，FC-04）：计数无从归并");
        }
        Set<String> out = new LinkedHashSet<>();
        Set<String> bare = new LinkedHashSet<>();
        for (String raw : reportedNames) {
            boolean parameterized = raw.trim().endsWith("]");
            String merged = stripCaseSuffix(raw);
            if (!parameterized) {
                if (!bare.add(merged)) {
                    throw new AssertionError("同一方法在报告中以多条非参数化用例出现（fail-closed，MC-02）: '" + merged + "'");
                }
            }
            out.add(merged);
        }
        return out;
    }

    /** 分子 = 反射枚举的 {@code @Test} 方法集基数（按标识去重）。 */
    static int numerator(Set<String> testIds) {
        if (testIds == null || testIds.isEmpty()) {
            throw new AssertionError("反射枚举的 @Test 方法集为空（fail-closed）");
        }
        return testIds.size();
    }

    /** 矩阵条目归属：{@code fail-closed:<ID>} 只计 1 次；SPI 可达条目计「架构反射（SPI）」。 */
    static String attribute(String item, boolean spiReachable) {
        if (item == null || item.trim().isEmpty()) {
            throw new AssertionError("矩阵条目为空（fail-closed）");
        }
        if (ExactSearch.startsWith(item, "fail-closed:")) {
            return "fail-closed";
        }
        if (spiReachable) {
            return "架构反射（SPI）";
        }
        return "静态扫描";
    }

    /** fail-closed 条目去重后计数：同一 ID 写两次只计 1 次；前缀后为空 ⇒ 红。 */
    static int countFailClosed(List<String> items) {
        Set<String> ids = new LinkedHashSet<>();
        boolean sawAny = false;
        for (String item : items) {
            if (!ExactSearch.startsWith(item, "fail-closed:")) {
                continue;
            }
            sawAny = true;
            String id = item.substring("fail-closed:".length()).trim();
            if (id.isEmpty()) {
                throw new AssertionError("fail-closed 条目缺少 ID（fail-closed）: '" + item + "'");
            }
            ids.add(id);
        }
        if (!sawAny) {
            throw new AssertionError("没有任何 fail-closed 条目（fail-closed）：计数不得读作 0");
        }
        return ids.size();
    }

    // ---------- Q09 环境与代际 ----------

    /** 判定环境的唯一读取入口：只经 {@code System.getenv}，不提供任何 Map/属性注入变体。 */
    static String gateEnv() {
        return gateEnv(System.getenv());
    }

    /**
     * Map 变体只服务合成负例（注入环境矩阵）；判定分支永远只认 {@code System.getenv} 的返回值，
     * 调用方不得把 {@code System.getProperty} 的值传进来（它只能入证据）。
     */
    static String gateEnv(Map<String, String> env) {
        if (env == null) {
            throw new AssertionError("WHALEAUDIT_GATE_ENV 缺失（fail-closed）：环境读取失败，判定只读 System.getenv");
        }
        String v = env.get("WHALEAUDIT_GATE_ENV");
        if (v == null || v.trim().isEmpty()) {
            throw new AssertionError("WHALEAUDIT_GATE_ENV 缺失（fail-closed）：本类的判定环境无法确定。"
                    + "请在跑门禁的 shell 里导出该变量后重跑，不得以系统属性值替代");
        }
        return v.trim();
    }

    /** {@code jdk.compiler} 探针：编译器不可用 ⇒ 判定环境内红，消息点名探针。 */
    static void requireCompiler(boolean compilerAvailable) {
        if (!compilerAvailable) {
            throw new AssertionError("jdk.compiler 不可用（fail-closed，判定环境内红）：ToolProvider.getSystemJavaCompiler() == null");
        }
    }

    enum JUnitGeneration {
        PROBE,
        VERSION,
        NONE
    }

    /**
     * 代际裁决只用「运行时探针 + surefire 生效版本」两项：探针可加载 ⇒ 按探针判（不看版本）；
     * 探针不可加载且版本可得 ⇒ 按版本判；两者皆无 ⇒ 红。
     */
    static JUnitGeneration junitGeneration(boolean probeLoadable, String surefireVersion) {
        if (probeLoadable) {
            return JUnitGeneration.PROBE;
        }
        if (surefireVersion != null && !surefireVersion.trim().isEmpty()) {
            return JUnitGeneration.VERSION;
        }
        throw new AssertionError("JUnit 代际无法裁决（fail-closed）：运行时探针不可加载且 surefire 生效版本不可得。"
                + "mvn -v 只入证据，不参与判定");
    }

    /**
     * surefire 生效版本：插件 jar 清单的 {@code Implementation-Version} 必须是纯版本号；
     * 取不到或不合法 ⇒ 返回空串（由 {@link #junitGeneration} 决定是否红）。
     */
    static String surefireVersionFrom(Manifest m) {
        if (m == null) {
            return "";
        }
        String v = m.getMainAttributes().getValue(Attributes.Name.IMPLEMENTATION_VERSION);
        return v != null && v.matches("[0-9][0-9A-Za-z.\\-]*") ? v : "";
    }

    /** 合成负例用：输入是插件 {@code META-INF/MANIFEST.MF} 的原始字节。 */
    static String surefireVersionFrom(byte[] manifestBytes) throws IOException {
        if (manifestBytes == null || manifestBytes.length == 0) {
            return "";
        }
        return surefireVersionFrom(new Manifest(new ByteArrayInputStream(manifestBytes)));
    }

    /** 从已打开的 surefire 插件 jar 读版本；调用方负责关闭 jar。 */
    static String surefireVersionFrom(JarFile jar) throws IOException {
        return surefireVersionFrom(jar.getManifest());
    }
}
