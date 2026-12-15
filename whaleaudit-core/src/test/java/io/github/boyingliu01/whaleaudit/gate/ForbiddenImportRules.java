package io.github.boyingliu01.whaleaudit.gate;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * forbidden-imports.yaml 的手写严格解析器（仅测试源码，不进主 jar）。
 *
 * <h3>它解决什么问题</h3>
 * <p>{@link ArchitectureConstraintTest} 只看<b>本项目</b>的层间依赖
 * （{@code allowed_imports}）。这意味着「某个层引了不该引的三方库」这件事
 * <b>没有任何门禁会发现</b>——只要那个库本身能被解析到。
 * 支持第二个连接池（HikariCP）时，这条漏网正好落在最要紧的位置：
 * 审计引擎必须保持池中性，而「不小心 import 了一个 Druid 连接池类型」
 * 是<b>编译通过、测试全绿</b>的。</p>
 *
 * <h3>为什么禁止面必须窄（本项目的关键判断）</h3>
 * <p>Druid 在本项目有两个角色：</p>
 * <ul>
 *   <li><b>SQL AST 解析器</b>（{@code DbType} / {@code SQLUtils}）——核心引擎，
 *       与连接池无关，接入 Hikari 时照用；</li>
 *   <li><b>连接池拦截</b>（{@code .filter} / {@code .proxy} 包）——只属于适配器。</li>
 * </ul>
 * <p>所以规则<b>不能</b>写成「禁止 {@code com.alibaba.druid}」：那会把解析器一起禁掉，
 * 等于要求重写整个引擎。配置里禁止的是<b>子包前缀</b>
 * （{@code com.alibaba.druid.filter} / {@code .proxy}），而不是整个 groupId。</p>
 *
 * <h3>schema（超出即抛异常，fail-closed）</h3>
 * <pre>
 * rules:
 *   - name: druid-pool-api
 *     prefixes: ["com.alibaba.druid.filter", "com.alibaba.druid.proxy"]
 *     scope: ["src/main/java"]          # 相对模块根；可多行
 *     reason: "引擎必须池中性"
 * </pre>
 *
 * <ul>
 *   <li>顶层只有 {@code rules}；每条必须有 {@code name} / {@code prefixes} / {@code scope} / {@code reason}</li>
 *   <li>{@code prefixes} 与 {@code scope} 是行内流式序列 {@code ["a", "b"]}，元素双引号标量</li>
 *   <li><b>空集一律报错</b>：一条不禁止任何东西的规则会让门禁看起来配好了、其实什么都没查</li>
 *   <li>前缀必须形如 {@code a.b.c}（点分段，不含通配符）——glob 前缀无法做分段边界匹配</li>
 *   <li>规则 name 唯一；{@code reason} 至少 10 字符（空理由等于没写）</li>
 *   <li>仅整行 {@code #} 注释；禁 tab；剥 BOM；CRLF 兼容</li>
 * </ul>
 */
final class ForbiddenImportRules {

    /** 规则 name 的最小长度约束不存在，但 reason 必须足够长以说明「为什么禁」。 */
    static final int MIN_REASON_LENGTH = 10;

    private final List<Rule> rules;
    private final Set<String> exemptions;

    private ForbiddenImportRules(List<Rule> rules, Set<String> exemptions) {
        this.rules = Collections.unmodifiableList(rules);
        this.exemptions = Collections.unmodifiableSet(exemptions);
    }

    /** 按文件精确豁免的相对路径（适配器自身等）。 */
    Set<String> exemptions() {
        return exemptions;
    }

    /**
     * 只含给定规则的临时集合（供按作用域逐条扫描时使用）。
     *
     * @param rules 规则
     * @return 新集合（不继承原豁免，调用方另行判断）
     */
    static ForbiddenImportRules of(List<Rule> rules) {
        return new ForbiddenImportRules(new ArrayList<Rule>(rules), Collections.<String>emptySet());
    }

    /** 全部规则（不可变，按声明顺序）。 */
    List<Rule> rules() {
        return rules;
    }

    /** 一条禁止规则。 */
    static final class Rule {
        private final String name;
        private final Set<String> prefixes;
        private final Set<String> scopes;
        private final String reason;

        Rule(String name, Set<String> prefixes, Set<String> scopes, String reason) {
            this.name = name;
            this.prefixes = Collections.unmodifiableSet(prefixes);
            this.scopes = Collections.unmodifiableSet(scopes);
            this.reason = reason;
        }

        String name() {
            return name;
        }

        Set<String> prefixes() {
            return prefixes;
        }

        Set<String> scopes() {
            return scopes;
        }

        String reason() {
            return reason;
        }
    }

    /** 顶层键：规则序列。 */
    private static final String KEY_RULES = "rules";

    /** 顶层键：按文件精确豁免的相对路径序列（可选）。 */
    private static final String KEY_EXEMPTIONS = "exemptions";

    /** 豁免行：{@code   - "path/to/File.java"}。 */
    private static final Pattern EXEMPTION_ITEM = Pattern.compile("^  - \"([^\"]+)\"\\s*$");

    /** 规则起始行：{@code   - name: xxx}。 */
    private static final Pattern RULE_START = Pattern.compile("^  - name: (\\S+)\\s*$");

    /** 规则内键行。 */
    private static final Pattern RULE_KEY =
            Pattern.compile("^    (prefixes|scope|reason): (.+)$");

    /** 合法的前缀/作用域元素：点分段的包名或路径，不允许通配符与空段。 */
    private static final Pattern SAFE_TOKEN = Pattern.compile("[A-Za-z0-9_.*/-]+");

    /**
     * 从文件加载并严格解析。
     *
     * @param file 配置路径
     * @return 解析结果
     * @throws IOException              读取失败
     * @throws IllegalArgumentException schema 违规（fail-closed）
     */
    static ForbiddenImportRules load(Path file) throws IOException {
        return parse(new String(Files.readAllBytes(file), StandardCharsets.UTF_8));
    }

    /**
     * 解析配置文本。
     *
     * @param raw 原始文本
     * @return 解析结果
     */
    static ForbiddenImportRules parse(String raw) {
        List<String> lines = preprocess(raw);
        int cursor = 0;
        Set<String> exemptions = new LinkedHashSet<String>();
        if (lines.get(0).equals(KEY_EXEMPTIONS + ":")) {
            int i = 1;
            for (; i < lines.size() && !lines.get(i).equals(KEY_RULES + ":"); i++) {
                Matcher m = EXEMPTION_ITEM.matcher(lines.get(i));
                if (!m.matches()) {
                    throw new IllegalArgumentException("exemptions 下必须是 '  - \"path\"'，实得: " + lines.get(i));
                }
                if (!exemptions.add(m.group(1))) {
                    throw new IllegalArgumentException("exemptions 重复: " + m.group(1));
                }
            }
            cursor = i;
        }
        if (cursor >= lines.size() || !lines.get(cursor).equals(KEY_RULES + ":")) {
            throw new IllegalArgumentException("缺少 '" + KEY_RULES + ':' + "' 行");
        }
        List<String> ruleLines = lines.subList(cursor, lines.size());
        List<Rule> parsed = new ArrayList<Rule>();
        Set<String> names = new LinkedHashSet<String>();
        int i = 1;
        while (i < ruleLines.size()) {
            Matcher start = RULE_START.matcher(ruleLines.get(i));
            if (!start.matches()) {
                throw new IllegalArgumentException("第 " + (i + 1) + " 行不是规则起始 '  - name: xxx': " + ruleLines.get(i));
            }
            String name = start.group(1);
            if (!names.add(name)) {
                throw new IllegalArgumentException("规则 name 重复: " + name);
            }
            Body body = new Body();
            i = readRuleBody(ruleLines, i + 1, name, body);
            parsed.add(buildRule(name, body.prefixes, body.scopes, body.reason));
        }
        if (parsed.isEmpty()) {
            throw new IllegalArgumentException("rules 为空：没有任何禁止规则（fail-closed）");
        }
        return new ForbiddenImportRules(parsed, exemptions);
    }

    /** 规则体收集器（解析过程中逐步填满，缺失字段在 buildRule 里统一报）。 */
    private static final class Body {
        private Set<String> prefixes;
        private Set<String> scopes;
        private String reason;
    }

    /**
     * 预处理：去 BOM、统一行尾、拒绝 tab、丢弃空行与整行注释。
     *
     * @return 非空行序列（首行必须是 {@code rules:}）
     */
    private static List<String> preprocess(String raw) {
        if (raw == null) {
            throw new IllegalArgumentException("forbidden-imports 配置为 null");
        }
        if (raw.indexOf('\t') >= 0) {
            throw new IllegalArgumentException("禁止 tab 字符（缩进必须是空格）");
        }
        String text = raw.startsWith("\uFEFF") ? raw.substring(1) : raw;
        text = text.replace("\r\n", "\n").replace('\r', '\n');

        List<String> lines = new ArrayList<String>();
        for (String line : text.split("\n", -1)) {
            if (line.trim().isEmpty() || line.trim().startsWith("#")) {
                continue;
            }
            lines.add(line);
        }
        if (lines.isEmpty()) {
            throw new IllegalArgumentException("配置为空：没有任何规则");
        }
        return lines;
    }

    /**
     * 读一条规则的键值行，返回下一条规则的起始下标。
     */
    private static int readRuleBody(List<String> lines, int start, String name, Body body) {
        int i = start;
        while (i < lines.size() && !RULE_START.matcher(lines.get(i)).matches()) {
            Matcher key = RULE_KEY.matcher(lines.get(i));
            if (!key.matches()) {
                throw new IllegalArgumentException("规则 " + name + " 出现未知键或缩进错误: " + lines.get(i));
            }
            String which = key.group(1);
            String value = key.group(2).trim();
            if ("prefixes".equals(which)) {
                body.prefixes = parseList(name, which, value);
            } else if ("scope".equals(which)) {
                body.scopes = parseList(name, which, value);
            } else {
                body.reason = parseScalar(name, value);
            }
            i++;
        }
        return i;
    }

    /** 组装并校验一条规则。 */
    private static Rule buildRule(String name, Set<String> prefixes, Set<String> scopes, String reason) {
        if (prefixes == null) {
            throw new IllegalArgumentException("规则 " + name + " 缺少 prefixes");
        }
        if (scopes == null) {
            throw new IllegalArgumentException("规则 " + name + " 缺少 scope");
        }
        if (reason == null) {
            throw new IllegalArgumentException("规则 " + name + " 缺少 reason");
        }
        if (prefixes.isEmpty()) {
            // 空集的规则会「看起来配好了，实际什么都没禁」，与「扫 0 个文件的 jscpd」同类。
            throw new IllegalArgumentException("规则 " + name + " 的 prefixes 为空："
                    + "一条不禁止任何东西的规则会让门禁显示已配置却什么都没查");
        }
        if (scopes.isEmpty()) {
            throw new IllegalArgumentException("规则 " + name + " 的 scope 为空：不知道要扫哪里");
        }
        if (reason.length() < MIN_REASON_LENGTH) {
            throw new IllegalArgumentException("规则 " + name + " 的 reason 过短（至少 "
                    + MIN_REASON_LENGTH + " 字符），实得: " + reason);
        }
        for (String prefix : prefixes) {
            if (!SAFE_TOKEN.matcher(prefix).matches() || prefix.contains("*")) {
                throw new IllegalArgumentException("规则 " + name + " 的前缀 '" + prefix
                        + "' 非法：必须是点分段的包前缀，不支持通配符（globs 无法做分段边界匹配）");
            }
            if (prefix.startsWith(".") || prefix.endsWith(".") || prefix.contains("..")) {
                throw new IllegalArgumentException("规则 " + name + " 的前缀 '" + prefix + "' 有空段");
            }
        }
        return new Rule(name, prefixes, scopes, reason);
    }

    /** 解析行内流式序列 {@code ["a", "b"]}。 */
    private static Set<String> parseList(String rule, String key, String value) {
        if (!value.startsWith("[") || !value.endsWith("]")) {
            throw new IllegalArgumentException("规则 " + rule + " 的 " + key + " 必须是流式序列 [\"a\", \"b\"]，实得: " + value);
        }
        String inner = value.substring(1, value.length() - 1).trim();
        Set<String> out = new LinkedHashSet<String>();
        if (inner.isEmpty()) {
            return out;
        }
        for (String part : inner.split(",")) {
            String item = part.trim();
            if (!item.startsWith("\"") || !item.endsWith("\"") || item.length() < 2) {
                throw new IllegalArgumentException("规则 " + rule + " 的 " + key + " 元素必须是双引号标量，实得: " + item);
            }
            String bare = item.substring(1, item.length() - 1);
            if (!SAFE_TOKEN.matcher(bare).matches()) {
                throw new IllegalArgumentException("规则 " + rule + " 的 " + key + " 元素含非法字符: " + bare);
            }
            if (!out.add(bare)) {
                throw new IllegalArgumentException("规则 " + rule + " 的 " + key + " 元素重复: " + bare);
            }
        }
        return out;
    }

    /** 解析双引号标量。 */
    private static String parseScalar(String rule, String value) {
        if (!value.startsWith("\"") || !value.endsWith("\"") || value.length() < 2) {
            throw new IllegalArgumentException("规则 " + rule + " 的 reason 必须是双引号标量，实得: " + value);
        }
        return value.substring(1, value.length() - 1);
    }
}
