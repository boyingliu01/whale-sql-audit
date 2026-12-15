package io.github.boyingliu01.whaleaudit.filter;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 池接缝边界（issue #79 子问题 1 / #80 重做的落地前提）。
 *
 * <h3>它守的是什么</h3>
 * <p>「{@link AuditEngine} 是池中性的」这件事，如果只写在注释里，下一次有人
 * 为了图方便 {@code import com.alibaba.druid.proxy.jdbc.ConnectionProxy}
 * 就会悄悄破坏它——而破坏之后<b>一切照常编译、照常通过测试</b>，
 * 只有真正接入第二个连接池时才会发现「审计逻辑根本抽不出来」。</p>
 *
 * <h3>为什么禁止面这么窄（这条比规则本身更重要）</h3>
 * <p>Druid 在本项目有两个角色：</p>
 * <ul>
 *   <li><b>SQL AST 解析器</b>（{@code DbType} / {@code SQLUtils}）——核心引擎，与连接池无关，
 *       接入 Hikari 时<b>照用</b>；</li>
 *   <li><b>连接池拦截</b>（{@code .filter} / {@code .proxy} 包）——只属于适配器。</li>
 * </ul>
 * <p>所以规则<b>不能</b>粗到「禁止 {@code com.alibaba.druid} 前缀」：那会把解析器一起禁掉，
 * 等于要求重写整个引擎。这正是 issue #80 里「重做时请先确认
 * {@code ArchitectureConstraintTest} 的实际边界」所要问的问题。</p>
 *
 * <h3>为什么用源码扫描而不是 import 白名单</h3>
 * <p>要防的不只是 {@code import}：还有全限定名内联（{@code com.alibaba.druid.proxy...}
 * 直接写在使用处，不 import）。只查 import 列表会漏掉这一半。</p>
 */
class PoolSeamBoundaryTest {

    /** 引擎所在文件（相对模块根；surefire 的工作目录是模块目录）。 */
    private static final String ENGINE_SOURCE =
            "src/main/java/io/github/boyingliu01/whaleaudit/filter/AuditEngine.java";

    /** 适配器所在文件。 */
    private static final String ADAPTER_SOURCE =
            "src/main/java/io/github/boyingliu01/whaleaudit/filter/WhaleAuditFilter.java";

    /**
     * 只属于「连接池接入面」的包前缀。
     *
     * <p>刻意不含 {@code com.alibaba.druid.DbType} / {@code SQLUtils}：它们是 AST 解析器，
     * 属于引擎的一部分（见类注释「为什么禁止面这么窄」）。</p>
     */
    private static final String[] POOL_ONLY_PREFIXES = {
        "com.alibaba.druid.filter",
        "com.alibaba.druid.proxy",
        "com.alibaba.druid.pool",
        "com.alibaba.druid.stat",
    };

    @Test
    @DisplayName("引擎不得依赖任何 Druid 连接池接入面的类型")
    void engineHasNoConnectionPoolCoupling() throws IOException {
        // 只看**代码**（剥掉注释与字符串）。理由：本文档就在用纯文本描述这条规则
        // （「本类不 import com.alibaba.druid.filter 与 .proxy」），若连注释一起扫，
        // 说明规则的注释本身会把自己判红——那会让守卫无法与它的文档共存，
        // 最终只能靠删文档来让它变绿。
        String source = stripCommentsAndStrings(read(ENGINE_SOURCE));

        List<String> violations = new ArrayList<String>();
        for (String prefix : POOL_ONLY_PREFIXES) {
            if (source.contains(prefix)) {
                violations.add(prefix);
            }
        }
        assertThat(violations)
                .as("AuditEngine 出现连接池接入面类型：%s。"
                        + "引擎必须池中性——把这些类型留在 WhaleAuditFilter 适配器里，"
                        + "否则接入第二个连接池时只能复制一份审计逻辑", violations)
                .isEmpty();
    }

    @Test
    @DisplayName("引擎仍可使用 Druid 的 AST 解析器（DbType / VERSION）——这是有意的")
    void engineMayStillUseDruidAstCore() throws IOException {
        // 反面守卫：若有人把规则收紧成「禁止 com.alibaba.druid」，
        // 引擎会立刻失去 AST 解析能力。这条断言把「允许面」也钉住，
        // 使边界的两侧都是明确的，而不是只规定了一侧。
        String source = read(ENGINE_SOURCE);
        assertThat(source)
                .as("DbType 是 SQL 方言枚举，属于 AST 解析核心，引擎应当继续使用它")
                .contains("com.alibaba.druid.DbType");
    }

    @Test
    @DisplayName("适配器确实是 Druid 适配器：实现 FilterAdapter 且引用了连接池类型")
    void adapterIsTheOnlyPoolSpecificPlace() throws IOException {
        String source = read(ADAPTER_SOURCE);
        assertThat(source)
                .as("适配器的存在意义就是「把某个池接进来」；若它不再引用池类型，说明职责搬错了地方")
                .contains("extends FilterAdapter")
                .contains("com.alibaba.druid.proxy.jdbc.");
    }

    @Test
    @DisplayName("适配器不再持有审计状态：只剩 engine 引用与探测防重入标记")
    void adapterHoldsNoAuditState() throws IOException {
        String source = stripCommentsAndStrings(read(ADAPTER_SOURCE));
        // 审计状态的典型特征：配置加载器、缓存、判定器、指标、旁路。
        // 它们若出现在适配器里，说明「适配」又变回了「兼任」。
        //
        // 注意 getMetrics()/getGovernanceController()/templateCache() 这类**委派访问器**
        // 会以返回类型的形式出现，那是门面的签名（外部已依赖），不是状态持有。
        // 故只禁「字段/构造/方法体里真的在使用」，不禁签名 —— 见下方 FIELD_LIKE 匹配。
        String[] auditStateTypes = {
            "RuleConfigLoader", "TemplateCache", "NegativeCache", "StatementEvaluator",
            "SqlParseStage", "ViolationDisposer", "ExplainSidecar", "AttributionResolver",
            "GovernanceController", "PlanMetrics",
        };
        List<String> found = new ArrayList<String>();
        for (String type : auditStateTypes) {
            // 只统计「被 new 出来 / 作为局部变量或字段声明」的出现；
            // 方法返回类型与 import 不算持有状态。
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("\\b" + type + "\\s+[a-zA-Z_]\\w*\\s*[=;)]"
                            + "|new\\s+" + type + "\\s*\\(")
                    .matcher(source);
            if (m.find()) {
                found.add(type);
            }
        }
        assertThat(found)
                .as("适配器里出现了审计状态类型：%s。它们属于 AuditEngine；"
                        + "适配器只该做「取 SQL → 交 engine → 放行/阻断」", found)
                .isEmpty();
    }

    @Test
    @DisplayName("面向运维的 logger 名不随拆类改变（否则运维的日志过滤会静默失效）")
    void operatorVisibleLoggerNameIsStable() throws IOException {
        String engine = read(ENGINE_SOURCE);
        assertThat(engine)
                .as("engine 的运行日志必须沿用 WhaleAuditFilter 的记录器名——"
                        + "运维与测试按这个名字过滤/挂 appender，改名会让日志「消失」而不是报错")
                .contains("io.github.boyingliu01.whaleaudit.filter.WhaleAuditFilter");
    }

    /**
     * 剥掉 Java 注释与字符串/字符字面量，只留下代码。
     *
     * <p>不追求完整词法分析（本项目已有 {@code SqlLexicalSkipper} 处理 SQL，不是 Java）：
     * 这里只需要「注释与字符串里的同形文本不参与判定」这一点，足以让
     * 「规则文档」与「规则实现」共存。</p>
     */
    private static String stripCommentsAndStrings(String src) {
        StringBuilder out = new StringBuilder(src.length());
        int i = 0;
        int n = src.length();
        while (i < n) {
            char c = src.charAt(i);
            if (c == '/' && i + 1 < n && src.charAt(i + 1) == '/') {
                while (i < n && src.charAt(i) != '\n') {
                    i++;
                }
            } else if (c == '/' && i + 1 < n && src.charAt(i + 1) == '*') {
                i += 2;
                while (i + 1 < n && !(src.charAt(i) == '*' && src.charAt(i + 1) == '/')) {
                    i++;
                }
                i += 2;
            } else if (c == '"' || c == '\'') {
                char quote = c;
                i++;
                while (i < n && src.charAt(i) != quote) {
                    if (src.charAt(i) == '\\') {
                        i++;
                    }
                    i++;
                }
                i++;
            } else {
                out.append(c);
                i++;
            }
        }
        return out.toString();
    }

    /** 读模块内相对路径的源文件。 */
    private static String read(String relative) throws IOException {
        Path path = Paths.get(relative).toAbsolutePath();
        assertThat(Files.exists(path))
                .as("被测源码必须存在，否则守卫会空跑：%s", path)
                .isTrue();
        return new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
    }
}
