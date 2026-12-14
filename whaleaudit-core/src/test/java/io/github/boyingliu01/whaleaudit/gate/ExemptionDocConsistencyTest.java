package io.github.boyingliu01.whaleaudit.gate;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 例外（豁免）机制文档同源守卫（sprint-20261112-52 REQ-006 / AC-006-01 / AC-006-03 / AC-006-04）。
 *
 * <p>守的是「文档里写死、但写错时没有任何运行时报错」的安全关键声明：威胁模型（appName 非安全边界）、
 * 完整性补偿控制（版本控制 + PR 审批 + 0640 文件权限）、UTC 到期口径、无需 redeploy 的回滚路径、
 * parameterize 漂移 fail-safe、WH005 模板级豁免=放行该指纹下所有绑定值，以及例外指标文档⇄代码同源。
 * 这些声明一旦被误删/改写，运维会据过时文档误判豁免的安全边界与值域——与
 * {@link DocNumericConsistencyTest} / {@link MetricsDocConsistencyTest} 同一「活文档守卫」姿态：
 * fail-closed，锚点缺失即失败而非静默跳过。</p>
 *
 * <p>分工：分层不变量（AC-006-02）由 {@link ArchitectureConstraintTest} 强制、版本号同源（AC-006-05）
 * 由 {@link DocNumericConsistencyTest} 强制；本测试只负责例外机制特有的文档声明与指标登记，
 * 不重复它们的校验逻辑。</p>
 */
@DisplayName("例外机制文档同源守卫（威胁模型 / 补偿控制 / UTC / 回滚 / 漂移 / WH005 模板级 / 指标登记）")
class ExemptionDocConsistencyTest {

    private static final String MANUAL_RELATIVE = "docs/whaleaudit-使用手册.md";
    private static final String TEMPLATE_RELATIVE = "docs/例外豁免审批模板.md";
    private static final String VERDICT_MXBEAN_RELATIVE =
            "whaleaudit-core/src/main/java/io/github/boyingliu01/whaleaudit/metrics/AuditVerdictMXBean.java";

    /** 代码侧：AuditVerdictMXBean 的例外指标 getter（getExemptionHits / getExemptionExpired）。 */
    private static final Pattern MXBEAN_GETTER = Pattern.compile("get(Exemption[A-Za-z]+)\\s*\\(\\s*\\)");

    /** 文档侧：§11.11 指标表内反引号包裹的例外指标属性名。 */
    private static final Pattern DOC_METRIC = Pattern.compile("`(Exemption[A-Za-z]+)`");

    @Test
    @DisplayName("AC-006-01/03：手册声明威胁模型 + 版本控制/PR 审批/0640 补偿控制 + 漂移 fail-safe")
    void manualDeclaresThreatModelAndCompensatingControls() throws IOException {
        String manual = readRepoFile(MANUAL_RELATIVE);
        assertThat(manual).as("手册须声明 appName 非安全边界的威胁模型（§11.10）")
                .contains("威胁模型").contains("不是安全边界");
        assertThat(manual).as("手册须声明版本控制 + PR 审批补偿控制（§11.10）")
                .contains("版本控制 + PR 审批");
        assertThat(manual).as("手册须声明 0640 文件权限基线（§11.10）")
                .contains("0640");
        assertThat(manual).as("手册须声明 parameterize 漂移 fail-safe（§11.10）")
                .contains("parameterize 漂移 fail-safe");
    }

    @Test
    @DisplayName("AC-006-01：手册声明 UTC 到期口径 + 无需 redeploy 的回滚路径")
    void manualDeclaresUtcExpiryAndRollbackPath() throws IOException {
        String manual = readRepoFile(MANUAL_RELATIVE);
        assertThat(manual).as("手册须声明 reviewBy 的 UTC 口径（当日 inclusive / 次日失效，§11.6）")
                .contains("UTC 口径").contains("当日 inclusive 有效、次日 UTC 失效");
        assertThat(manual).as("手册须声明无需 redeploy 的回滚路径（§11.9）")
                .contains("回滚路径（无需 redeploy）").contains("撤销单条豁免").contains("整体关闭例外");
    }

    @Test
    @DisplayName("AC-006-04：手册声明 WH005 模板级豁免=放行该指纹下所有绑定值")
    void manualDeclaresWh005TemplateLevelWaiver() throws IOException {
        String manual = readRepoFile(MANUAL_RELATIVE);
        assertThat(manual).as("手册须显式声明 WH005 模板级豁免=所有绑定值（§11.10）")
                .contains("WH005 模板级豁免 = 豁免该指纹下所有绑定值");
    }

    @Test
    @DisplayName("AC-006-03/04：审批模板声明 WH005 模板级豁免 + 版本控制/PR/0640 补偿控制")
    void approvalTemplateDeclaresTemplateLevelAndCompensatingControls() throws IOException {
        String template = readRepoFile(TEMPLATE_RELATIVE);
        assertThat(template).as("审批模板须声明 WH005 模板级豁免=所有绑定值（第四节）")
                .contains("一旦命中即豁免该模板的所有绑定值");
        assertThat(template).as("审批模板须含 Git 版本控制 + PR 评审勾选项（第六节）")
                .contains("Git 版本控制").contains("PR 评审");
        assertThat(template).as("审批模板须含 0640 文件权限基线勾选项（第六节）")
                .contains("0640").contains("属主为审计运维账号");
        assertThat(template).as("审批模板须声明 parameterize 漂移 fail-safe（第六节）")
                .contains("parameterize 漂移 fail-safe");
    }

    @Test
    @DisplayName("AC-006-01：例外指标文档（§11.11）⇄ AuditVerdictMXBean getter 双向同源")
    void exemptionMetricsDocMatchesVerdictMXBeanBidirectionally() throws IOException {
        Path repoRoot = resolveRepoRoot();
        Set<String> codeMetrics = extractCodeMetrics(
                repoRoot.resolve(Paths.get(VERDICT_MXBEAN_RELATIVE)));
        Set<String> docMetrics = extractDocMetrics(readRepoFile(MANUAL_RELATIVE));

        assertThat(codeMetrics).as("代码侧例外指标 getter 提取不得为空（扫描契约破坏?）").isNotEmpty();
        assertThat(docMetrics).as("手册 §11.11 指标表提取不得为空（锚点缺失?）").isNotEmpty();

        Set<String> missingInDoc = new TreeSet<String>(codeMetrics);
        missingInDoc.removeAll(docMetrics);
        Set<String> orphansInDoc = new TreeSet<String>(docMetrics);
        orphansInDoc.removeAll(codeMetrics);

        assertThat(missingInDoc).as("代码有而手册 §11.11 缺的例外指标（补进指标表）").isEmpty();
        assertThat(orphansInDoc).as("手册 §11.11 登记而代码无的例外指标（移除或补 getter）").isEmpty();
    }

    /** 从 AuditVerdictMXBean 源文本提取例外指标属性名（getExemptionXxx → ExemptionXxx）。 */
    private static Set<String> extractCodeMetrics(Path mxbeanJava) throws IOException {
        String src = new String(Files.readAllBytes(mxbeanJava), StandardCharsets.UTF_8);
        Set<String> names = new LinkedHashSet<String>();
        Matcher m = MXBEAN_GETTER.matcher(src);
        while (m.find()) {
            names.add(m.group(1));
        }
        return names;
    }

    /** 从手册 §11.11 指标表（11.11 与 11.12 之间）提取反引号例外指标名；锚点缺失 fail-closed。 */
    private static Set<String> extractDocMetrics(String manual) {
        int start = manual.indexOf("### 11.11");
        int end = manual.indexOf("### 11.12");
        if (start < 0 || end < 0 || end < start) {
            throw new AssertionError("手册缺少成对的 ### 11.11 / ### 11.12 指标章节锚点"
                    + "（例外指标登记缺失，fail-closed）");
        }
        String section = manual.substring(start, end);
        Set<String> names = new LinkedHashSet<String>();
        Matcher m = DOC_METRIC.matcher(section);
        while (m.find()) {
            names.add(m.group(1));
        }
        return names;
    }

    private static String readRepoFile(String relative) throws IOException {
        return new String(Files.readAllBytes(resolveRepoRoot().resolve(Paths.get(relative))),
                StandardCharsets.UTF_8);
    }

    private static Path resolveRepoRoot() {
        Path dir = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        while (dir != null) {
            if (Files.isDirectory(dir.resolve("whaleaudit-core"))
                    && Files.isDirectory(dir.resolve("whaleaudit-demo"))) {
                return dir;
            }
            dir = dir.getParent();
        }
        throw new AssertionError("repo-root 解析失败：自 " + System.getProperty("user.dir")
                + " 向上未找到同时含 whaleaudit-core 与 whaleaudit-demo 的祖先目录");
    }
}
