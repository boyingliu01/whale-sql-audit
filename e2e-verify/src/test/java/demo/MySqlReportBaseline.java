package demo;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;

/**
 * MySQL 模式 stdout 基线的采集与归一化（AC-018 的机器可核对方案，L-11）。
 *
 * <h3>一、它顶替的是什么</h3>
 * <p>AC-018 的口径是「e2e MySQL 模式 stdout 逐字不变」。这条口径此前靠<b>人工 diff</b> 维持：
 * 跑两遍、归一化时间戳、逐行比。人工口径有两个硬伤——不可重复（每次回归都要人肉比对，
 * 漏看一行就是一次漏检），且「除了版本行以外不变」这条豁免只活在某次操作的记录里，
 * 没有任何可执行的检查守着它。</p>
 * <p>本类把这条口径变成机器断言：把 MySQL 模式的 stdout 归一化后，与<b>已提交的基线</b>
 * 逐行比对；出现差异即失败，并指出第一处差异的行号。</p>
 *
 * <h3>二、为什么用子进程，而不是在本进程里跑</h3>
 * <p>本程序结尾会调用 {@code System.exit}：在本进程里跑会连测试 JVM 一起带走。
 * 即便绕开退出，logback 的 ConsoleAppender 与本程序各自持有 {@code System.out} 引用，
 * 两条写通道的<b>相对顺序不可控</b>，逐行比对会随机假红。<b>子进程</b>把两个问题一并消掉：
 * 输出写进同一个文件描述符、顺序天然确定；退出码是进程级的、可直接断言。</p>
 * <p>代价是要自己拼 classpath。取值顺序：surefire 暴露的 {@code surefire.real.class.path}
 * （真实依赖 classpath）优先；退回 {@code java.class.path}——surefire 默认以
 * manifest-only jar 启动测试 JVM，该 jar 的 manifest 里带 {@code Class-Path}，
 * JVM 同样能据此解析出完整 classpath。</p>
 *
 * <h3>三、归一化只做三件事，其余一律逐字比对</h3>
 * <ol>
 *   <li><b>行尾</b>：{@code \r\n} → {@code \n}。{@code println} 用平台行分隔符，
 *       不归一化的话同一份报告在 Windows 与 Linux 上无法共用一份基线。</li>
 *   <li><b>日志行时间戳</b>：行首的 {@code HH:mm:ss.SSS} → 占位符。logback 的 pattern
 *       带毫秒，天然逐次不同。</li>
 *   <li><b>版本标识行</b>：本仓唯一被显式豁免的差异（CHANGELOG 已声明
 *       「除首行版本标识外逐字一致」）。归一化后该行必须<b>恰好命中一次</b>：
 *       命中 0 次说明 banner 被删或改名，命中多次说明豁免范围被放宽——
 *       两种都必须判失败，不能默默放过。</li>
 * </ol>
 *
 * <h3>四、刻意不归一化的东西</h3>
 * <p>JMX 计数、规则指纹、告警文案、用例名、汇总行<b>一律逐字比对</b>。它们才是
 * 「MySQL 行为未变」的真正证据；把它们也归一化，等于把要守的东西一起放过。</p>
 */
final class MySqlReportBaseline {

    /** 基线快照在 test resources 里的路径。 */
    static final String BASELINE_RESOURCE = "e2e-mysql-report.baseline.txt";

    /** 重新生成基线的系统属性（值为目标文件路径）；设置后只写不比对。 */
    static final String REGENERATE_PROPERTY = "whaleaudit.e2e.baseline.regenerate";

    /** 子进程最长执行时间（秒）。 */
    private static final int TIMEOUT_SECONDS = 180;

    /** 差异清单最多展示的条目数（再多只会淹没首处差异）。 */
    private static final int MAX_SHOWN_DIFFS = 10;

    /** 日志行时间戳前缀（logback pattern 的 {@code %d{HH:mm:ss.SSS}}）。 */
    private static final Pattern LOG_TIMESTAMP = Pattern.compile("^\\d{2}:\\d{2}:\\d{2}\\.\\d{3} ");

    /** 版本标识行：前缀 + 版本号。 */
    private static final Pattern VERSION_BANNER = Pattern.compile("^(.*被测版本\\s+)\\S+\\s*$");

    /** 版本占位符（归一化后写入基线）。 */
    private static final String VERSION_PLACEHOLDER = "<VERSION>";

    /** 时间戳占位符（归一化后写入基线）。 */
    private static final String TIMESTAMP_PLACEHOLDER = "HH:mm:ss.SSS ";

    private MySqlReportBaseline() {
    }

    /**
     * 跑一遍 MySQL 模式验证程序，取归一化后的 stdout。
     *
     * @return 归一化后的报告文本
     */
    static String currentReport() throws IOException, InterruptedException {
        RunResult result = runProgram();
        if (result.exitCode != 0) {
            throw new IllegalStateException("e2e MySQL 模式退出码非 0（期望 0，实际 " + result.exitCode
                    + "）。程序自身结论已是失败，报告比对无意义。stderr:\n" + result.stderr);
        }
        return normalize(result.stdout);
    }

    /**
     * 读出已提交的基线快照。
     *
     * @return 基线文本
     */
    static String baseline() throws IOException {
        try (InputStream in = MySqlReportBaseline.class.getClassLoader()
                .getResourceAsStream(BASELINE_RESOURCE)) {
            if (in == null) {
                throw new IllegalStateException("基线快照缺失：" + BASELINE_RESOURCE
                        + "（用 -D" + REGENERATE_PROPERTY + "=<路径> 重新生成）");
            }
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            copy(in, buf);
            return new String(buf.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    /**
     * 把基线写到指定路径（重新生成用）。
     *
     * @param target 目标文件
     * @param report 归一化后的报告文本
     */
    static void writeBaseline(Path target, String report) throws IOException {
        Path resolved = resolveAgainstRepoRoot(target);
        Path parent = resolved.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Files.write(resolved, report.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * 相对路径按<b>仓库根</b>解析，绝对路径原样使用。
     *
     * <p>为什么要多这一层：surefire 的工作目录是<b>模块目录</b>（{@code e2e-verify/}），
     * 而手册里给的命令是按<b>仓库根</b>写的（{@code e2e-verify/src/test/resources/...}）。
     * 直接 {@code Paths.get(target)} 会把文件落成 {@code e2e-verify/e2e-verify/src/...}——
     * 一次「生成成功」却什么也没提交到仓库根，是最难察觉的一类假绿。
     * 这里从当前工作目录向上找<b>同时含 {@code e2e-verify} 与 {@code whaleaudit-core}
     * 两个模块目录</b>的那一层，作为仓库根。</p>
     *
     * @param target 目标路径（可相对）
     * @return 解析后的路径
     */
    private static Path resolveAgainstRepoRoot(Path target) {
        if (target.isAbsolute()) {
            return target;
        }
        Path dir = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        while (dir != null) {
            if (Files.isDirectory(dir.resolve("e2e-verify"))
                    && Files.isDirectory(dir.resolve("whaleaudit-core"))) {
                return dir.resolve(target);
            }
            dir = dir.getParent();
        }
        return target.toAbsolutePath();
    }

    /**
     * 归一化：行尾 + 日志时间戳 + 版本标识行。
     *
     * @param raw 原始 stdout 文本
     * @return 归一化后的文本
     */
    static String normalize(String raw) {
        String unix = raw.replace("\r\n", "\n").replace('\r', '\n');
        boolean endsWithNewline = unix.endsWith("\n");
        String[] parts = unix.split("\n", -1);
        List<String> normalized = new ArrayList<String>();
        int versionHits = 0;
        for (int i = 0; i < contentLineCount(parts.length, endsWithNewline); i++) {
            String stamped = LOG_TIMESTAMP.matcher(parts[i])
                    .replaceFirst(Matcher.quoteReplacement(TIMESTAMP_PLACEHOLDER));
            Matcher banner = VERSION_BANNER.matcher(stamped);
            if (banner.matches()) {
                versionHits++;
                normalized.add(banner.group(1) + VERSION_PLACEHOLDER);
            } else {
                normalized.add(stamped);
            }
        }
        if (versionHits != 1) {
            throw new IllegalStateException(versionBannerError(versionHits));
        }
        return joinLines(normalized, endsWithNewline);
    }

    /** 内容行数：文本以换行结尾时，{@code split} 的最后一个元素是空串，不算内容行。 */
    private static int contentLineCount(int partsLength, boolean endsWithNewline) {
        return endsWithNewline ? partsLength - 1 : partsLength;
    }

    /** 拼回文本；末尾换行按原样保留（空文本拼出空串，不额外补换行）。 */
    private static String joinLines(List<String> lines, boolean endsWithNewline) {
        StringBuilder sb = new StringBuilder();
        for (String line : lines) {
            sb.append(line).append('\n');
        }
        if (endsWithNewline) {
            sb.append('\n');
        }
        return sb.toString();
    }

    /** 版本标识行命中数不符时的失败说明。 */
    private static String versionBannerError(int hits) {
        return "版本标识行命中数必须恰好为 1（实际 " + hits
                + "）。命中 0 次说明 banner 被删除或改名；命中多次说明豁免范围被放宽——"
                + "两者都必须判失败，不能默默放过。";
    }

    /**
     * 逐行比对基线与实际报告，产出可读的差异清单。
     *
     * @param expected 基线文本
     * @param actual 实际报告文本
     * @return 差异描述；无差异时为空列表
     */
    static List<String> differences(String expected, String actual) {
        String[] e = expected.split("\n", -1);
        String[] a = actual.split("\n", -1);
        List<String> diffs = collectLineDiffs(e, a);
        if (e.length != a.length) {
            diffs.add("行数不同：基线 " + e.length + " 行，实际 " + a.length + " 行");
        }
        return diffs;
    }

    /** 逐行比对，最多展示 {@link #MAX_SHOWN_DIFFS} 处差异。 */
    private static List<String> collectLineDiffs(String[] e, String[] a) {
        List<String> diffs = new ArrayList<String>();
        int shown = 0;
        int n = Math.max(e.length, a.length);
        for (int i = 0; i < n; i++) {
            if (shown >= MAX_SHOWN_DIFFS) {
                break;
            }
            String le = lineAt(e, i, "<基线无此行>");
            String la = lineAt(a, i, "<实际无此行>");
            if (!le.equals(la)) {
                shown++;
                addDiffBlock(diffs, i + 1, le, la);
            }
        }
        return diffs;
    }

    /** 取第 index 行；越界时返回给定的缺行占位文案。 */
    private static String lineAt(String[] lines, int index, String missing) {
        return index < lines.length ? lines[index] : missing;
    }

    /** 追加一处差异的三行描述（行号 / 基线 / 实际）。 */
    private static void addDiffBlock(List<String> diffs, int lineNumber, String expectedLine, String actualLine) {
        diffs.add("第 " + lineNumber + " 行：");
        diffs.add("  基线: " + expectedLine);
        diffs.add("  实际: " + actualLine);
    }

    // -----------------------------------------------------------------
    // 子进程
    // -----------------------------------------------------------------

    /**
     * 起一个子进程跑 MySQL 模式验证程序。
     *
     * @return 退出码 + stdout + stderr
     */
    @SuppressFBWarnings(value = "COMMAND_INJECTION",
            justification = "命令表由 JVM 系统属性拼成（java.home + surefire 暴露的 classpath），无外部输入")
    private static RunResult runProgram() throws IOException, InterruptedException {
        final Process process = new ProcessBuilder(command()).start();
        final ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        Thread errReader = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    copy(process.getErrorStream(), errBuf);
                } catch (IOException e) {
                    // stderr 只是诊断信息，读不出来不影响 stdout 的比对结论，但原因必须留下
                    byte[] note = ("[stderr 读取失败] " + e).getBytes(StandardCharsets.UTF_8);
                    errBuf.write(note, 0, note.length);
                }
            }
        });
        errReader.setDaemon(true);
        errReader.start();

        byte[] stdout = copy(process.getInputStream(), null);
        if (!process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new IllegalStateException("e2e MySQL 模式在 " + TIMEOUT_SECONDS + " 秒内未结束，已强制终止");
        }
        errReader.join(5000L);
        return new RunResult(process.exitValue(),
                new String(stdout, StandardCharsets.UTF_8),
                new String(errBuf.toByteArray(), StandardCharsets.UTF_8));
    }

    /**
     * 子进程命令行。
     *
     * <p>显式指定 UTF-8：不指定的话子进程的输出编码跟随平台（Windows 上是 GBK），
     * 基线文件就没法跨平台共用。</p>
     *
     * @return 命令行参数
     */
    private static List<String> command() {
        List<String> cmd = new ArrayList<String>();
        cmd.add(javaBinary());
        cmd.add("-Dstdout.encoding=UTF-8");
        cmd.add("-Dfile.encoding=UTF-8");
        cmd.add("-cp");
        cmd.add(classpath());
        cmd.add("demo.VerifyMain");
        return cmd;
    }

    /** 当前 JVM 的 java 可执行文件路径。 */
    private static String javaBinary() {
        return Paths.get(System.getProperty("java.home"), "bin", "java").toString();
    }

    /**
     * 子进程 classpath。
     *
     * <p>优先用 surefire 暴露的真实 classpath；退回 {@code java.class.path}
     * （surefire 默认以 manifest-only jar 启动，该 jar 的 manifest 里带 Class-Path，
     * JVM 能据此解析出完整 classpath）。</p>
     *
     * @return classpath
     */
    private static String classpath() {
        String real = System.getProperty("surefire.real.class.path");
        if (real != null && !real.trim().isEmpty()) {
            return real;
        }
        return System.getProperty("java.class.path");
    }

    /**
     * 读完一个流。
     *
     * @param in 输入流
     * @param sink 非空时同时写入该缓冲
     * @return 读到的字节
     */
    private static byte[] copy(InputStream in, ByteArrayOutputStream sink) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        int n = in.read(chunk);
        while (n >= 0) {
            buf.write(chunk, 0, n);
            if (sink != null) {
                sink.write(chunk, 0, n);
            }
            n = in.read(chunk);
        }
        return buf.toByteArray();
    }

    /**
     * 一次子进程运行的结果。
     */
    private static final class RunResult {
        /** 进程退出码。 */
        private final int exitCode;
        /** stdout 文本。 */
        private final String stdout;
        /** stderr 文本（诊断用）。 */
        private final String stderr;

        RunResult(int exitCode, String stdout, String stderr) {
            this.exitCode = exitCode;
            this.stdout = stdout;
            this.stderr = stderr;
        }
    }
}
