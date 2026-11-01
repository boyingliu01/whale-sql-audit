package demo;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;

/**
 * 子进程输出流的编码契约：<b>两条流都必须以 UTF-8 发出</b>。
 *
 * <h3>它拦的是什么</h3>
 * <p>父进程用 {@link StandardCharsets#UTF_8} 解码子进程的 stdout 与 stderr，
 * 因此子进程必须以 UTF-8 发出两者的字节。少钉一条流，后果不对称：</p>
 * <ul>
 *   <li><b>stdout 少钉</b>：报告正文变成乱码，逐字比对必然红——响亮地失败，不会漏检。</li>
 *   <li><b>stderr 少钉</b>：stderr 只在子进程失败时才被读到，而父进程把它落盘
 *       供人排查。子进程按平台编码（Windows 上是 GBK）发出、父进程按 UTF-8 解，
 *       落盘文件里是一片 {@code ?}——<b>失败时唯一能查的产物变成了乱码</b>，
 *       而且这条路径平时完全静默，CI 全绿也没人发现。</li>
 * </ul>
 *
 * <h3>为什么用「起一个真子进程」而不是断言属性清单</h3>
 * <p>断言「命令行里有 {@code -Dstderr.encoding=UTF-8}」只能证明字符串在，
 * 证明不了它<b>生效</b>：属性名在不同 JDK 代际上被认或被忽略（JDK 8 认
 * {@code sun.*}、忽略 {@code stdout.encoding}；JDK 19+ 反之）。唯一能证明
 * 「字节确实是 UTF-8」的办法是让一个真子进程写出中文，看它吐出的字节。</p>
 *
 * <p>断言用的是 {@link MySqlReportBaseline#encodingFlags()}——真正发给子进程的那份，
 * 而不是这里另抄一份：两份清单各写各的，改一处忘一处，断言照样绿。</p>
 */
@DisplayName("子进程 stdout/stderr 的编码契约")
class SubprocessEncodingTest { // NOPMD UseUtilityClass JUnit 测试类须可实例化且非 final，PMD 对测试类固有误报

    /** 探针写到两条流上的中文标记。 */
    private static final String MARKER = "编码探针·中文";

    @Test
    @DisplayName("子进程的 stdout 与 stderr 都以 UTF-8 字节发出（父进程按 UTF-8 解码）")
    @SuppressFBWarnings(value = "COMMAND_INJECTION",
            justification = "命令表由 JVM 系统属性拼成（java.home 与 surefire 暴露的 classpath），无外部输入")
    void childStreamsAreUtf8() throws Exception {
        List<String> cmd = new ArrayList<String>();
        cmd.add(javaBinary());
        cmd.addAll(MySqlReportBaseline.encodingFlags());
        cmd.add("-cp");
        cmd.add(MySqlReportBaseline.classpath());
        cmd.add("demo.SubprocessEncodingTest$Probe");

        ProcessBuilder builder = new ProcessBuilder(cmd);
        builder.redirectErrorStream(false);
        Process process = builder.start();
        // 两条流顺序读是安全的：探针每条流只写一行（几十字节），远小于管道缓冲，
        // 不会「写满一条管道等另一条」而互锁。
        byte[] out = readFully(process.getInputStream());
        byte[] err = readFully(process.getErrorStream());
        int exit = process.waitFor();

        assertThat(exit).as("探针子进程应正常退出").isZero();

        assertThat(new String(out, StandardCharsets.UTF_8))
                .as("stdout 必须以 UTF-8 字节发出，否则报告正文会变乱码")
                .contains(MARKER);
        assertThat(new String(err, StandardCharsets.UTF_8))
                .as("stderr 必须以 UTF-8 字节发出，否则失败时落盘的 stderr 是乱码、无法排查")
                .contains(MARKER);

        // 反向排除「碰巧也是平台编码」：GBK 下的字节与 UTF-8 不同，
        // 一旦子进程退回平台编码，这两条断言会先红。
        // 只比前 N 个字节：原始字节含行尾分隔符，整段比较会因为多出来的换行
        // 而永远不相等——那样的断言恒绿，等于没断言。
        byte[] gbk = MARKER.getBytes(Charset.forName("GBK"));
        assertThat(Arrays.copyOf(out, gbk.length)).as("stdout 不应是平台编码的字节（Windows 上是 GBK）")
                .isNotEqualTo(gbk);
        assertThat(Arrays.copyOf(err, gbk.length)).as("stderr 不应是平台编码的字节（Windows 上是 GBK）")
                .isNotEqualTo(gbk);
    }

    /**
     * 编码属性清单必须<b>恰好</b>是那 5 条。
     *
     * <p>这里刻意不用「形态断言」（每条都以 {@code -D} 开头、以 {@code =UTF-8} 结尾）：
     * 形态断言对属性名没有任何拦截力——{@code -Dstdout.encoding=GBK} 同样满足形态，
     * 却把子进程的编码改回了平台默认，而断言照样绿。它给人「已校验形态」的错觉，
     * 实际钉不住任何事实。</p>
     *
     * <p>精确键集断言把三件事一次钉死：<b>键名</b>（拼错即红）、
     * <b>值</b>（漏写 {@code =UTF-8} 即红）、<b>条数</b>（多一条可能改写编码的属性即红）。
     * 属性名的分工：{@code stdout.encoding}/{@code stderr.encoding} 是 JDK 19+ 的生效名，
     * {@code sun.stdout.encoding}/{@code sun.stderr.encoding} 是 JDK 8 的生效名（19+ 仍认），
     * {@code file.encoding} 两代都认——三者并列，哪个代际都至少有一条生效。</p>
     */
    @Test
    @DisplayName("编码属性清单恰好覆盖两个 JDK 代际各自的生效名")
    void encodingFlagsCoverBothGenerations() {
        List<String> flags = MySqlReportBaseline.encodingFlags();

        assertThat(flags)
                .as("编码属性清单必须恰好是这 5 条：少一条 = 某个 JDK 代际漏钉了生效名；"
                        + "多一条 = 有人加了个可能改写编码的属性（形态断言拦不住这种）")
                .containsExactlyInAnyOrder(
                        "-Dfile.encoding=UTF-8",
                        "-Dstdout.encoding=UTF-8",
                        "-Dstderr.encoding=UTF-8",
                        "-Dsun.stdout.encoding=UTF-8",
                        "-Dsun.stderr.encoding=UTF-8");
    }

    /** 当前 JVM 的 java 可执行文件路径。 */
    private static String javaBinary() {
        return java.nio.file.Paths.get(System.getProperty("java.home"), "bin", "java").toString();
    }

    /** 读干一个流。 */
    private static byte[] readFully(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        byte[] chunk = new byte[4096];
        int n = in.read(chunk);
        while (n >= 0) {
            buf.write(chunk, 0, n);
            n = in.read(chunk);
        }
        return buf.toByteArray();
    }

    /**
     * 探针程序：往 stdout 与 stderr 各写一行中文。
     *
     * <p>做成嵌套类而不是独立 main 类：它只在测试里被当作子进程拉起，
     * 不属于 demo 程序本身，不该出现在 demo 的产物里。</p>
     *
     * <p>它<b>必须</b>用 {@code System.out}/{@code System.err} 而不是自建
     * {@code PrintStream(…, "UTF-8")}：后者绕开了 JVM 的默认编码，
     * 那样就测不到 {@code -Dstdout.encoding} 是否真的作用到 {@code System.out} 上，
     * 整条断言会恒绿。</p>
     */
    public static final class Probe {
        private Probe() {
        }

        /** 子进程入口。 */
        public static void main(String[] args) {
            // -@cs[RegexpSinglelineJava] the probe must write to the real stdout stream
            System.out.println(MARKER);
            // -@cs[RegexpSinglelineJava] the probe must write to the real stderr stream
            System.err.println(MARKER);
            System.out.flush();
            System.err.flush();
        }
    }
}
