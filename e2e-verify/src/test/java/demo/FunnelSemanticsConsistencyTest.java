package demo;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 采集漏斗口径的「两处副本必须一致」守卫（issue #43）。
 *
 * <h3>为什么需要这个守卫</h3>
 * <p>同一套漏斗口径（Submitted / Eligible / Sampled / Succeeded 的关系）写在两处：</p>
 * <ol>
 *   <li>{@code demo/JmxReport} 里给 e2e 报告读者看的解释文本；</li>
 *   <li>{@code PlanFunnelMetricsSink} 的类 javadoc，给读代码的人看。</li>
 * </ol>
 * <p>两处<b>没有任何机制保证同步</b>。任一处被单独修改都不会被发现，
 * 直到报告里的解释与指标的真实含义出现分歧——而那时错误的口径已经印在报告上，
 * 读者无从察觉。</p>
 *
 * <h3>为什么是「断言关键约定」而不是「断言文本逐字相同」</h3>
 * <p>两处的读者不同（报告读者 / 代码读者），措辞本来就该不同；
 * 强行要求逐字相同会把其中一处逼成另一处的复制品，反而降低可读性。
 *
 * <p>真正必须一致的是**那条最容易被误读的约定**：
 * {@code Submitted} 与 {@code Eligible} <b>不可相减</b>。
 * 717 与 6 相差两个数量级，任何读者的第一反应都是「丢了 711 个」，
 * 而实际是「711 个还没到采样阈值」。这条约定一旦在其中一处消失，
 * 那一处的读者就会被引导向错误结论。</p>
 */
@DisplayName("采集漏斗口径：两处说明都保留「不可相减」这条约定（issue #43）")
class FunnelSemanticsConsistencyTest {

    /** e2e 报告里给读者看的漏斗解释。 */
    private static final String JMX_REPORT =
            "e2e-verify/src/main/java/demo/JmxReport.java";

    /** 指标接口上给代码读者看的漏斗说明。 */
    private static final String FUNNEL_SINK =
            "whaleaudit-core/src/main/java/io/github/boyingliu01/whaleaudit/explain/PlanFunnelMetricsSink.java";

    @Test
    @DisplayName("★ 报告侧写明 Submitted 与 Eligible 不可相减")
    void reportKeepsTheNonSubtractableRule() throws IOException {
        String text = read(JMX_REPORT);
        assertThat(text)
                .as("JmxReport 里的漏斗解释必须保留「Submitted 与 Eligible 不可相减」——"
                        + "717 与 6 相差两个数量级，没有这句话读者会以为丢了 711 个请求")
                .contains("Submitted 与 Eligible 不可相减");
    }

    @Test
    @DisplayName("★ 指标接口 javadoc 同样写明不是直接相减的关系")
    void sinkKeepsTheNonSubtractableRule() throws IOException {
        String text = read(FUNNEL_SINK);
        assertThat(text)
                .as("PlanFunnelMetricsSink 的 javadoc 必须保留同一条约定；"
                        + "两处读者不同，措辞可以不同，但这条不能只在其中一处存在")
                .contains("不是");
        assertThat(normalise(text))
                .as("同一条约定的两个措辞都应指向「不可相减」")
                .contains("直接相减");
    }

    @Test
    @DisplayName("两侧都解释了「中间的差是什么」——否则「不可相减」只是禁止而没给替代")
    void bothSidesExplainWhatSitsInBetween() throws IOException {
        String report = read(JMX_REPORT);
        String sink = read(FUNNEL_SINK);

        assertThat(report)
                .as("报告侧必须说明中间隔了什么（阈值过滤 / 在途请求），"
                        + "只写「不可相减」会让读者无从理解该看哪个数")
                .contains("阈值");
        assertThat(sink)
                .as("指标侧同理：必须点明中间是阈值过滤与缓存命中")
                .contains("阈值");
    }

    /** 去掉空白，让「直接相减」这类短语不受换行影响。 */
    private static String normalise(String text) {
        return text.replaceAll("\\s+", "");
    }

    private static String read(String relative) throws IOException {
        Path path = repoRoot().resolve(relative);
        assertThat(Files.exists(path))
                .as("找不到 %s；若文件被移动，请同步更新本守卫", relative)
                .isTrue();
        return new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
    }

    /** 仓库根：向上找到同时含两个模块 pom 的目录。 */
    private static Path repoRoot() {
        Path dir = Paths.get("").toAbsolutePath();
        List<String> seen = new ArrayList<String>();
        while (dir != null) {
            seen.add(dir.toString());
            if (Files.exists(dir.resolve("e2e-verify/pom.xml"))
                    && Files.exists(dir.resolve("whaleaudit-core/pom.xml"))) {
                return dir;
            }
            dir = dir.getParent();
        }
        throw new AssertionError("找不到仓库根（需同时含两个模块 pom.xml）；已查：" + seen);
    }
}
