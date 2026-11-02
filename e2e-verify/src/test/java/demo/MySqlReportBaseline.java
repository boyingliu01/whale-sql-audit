package demo;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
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
 * <h3>三、归一化只做四件事，其余一律逐字比对</h3>
 * <ol>
 *   <li><b>行尾</b>：{@code \r\n} 与<b>孤立的 {@code \r}</b> → {@code \n}。
 *       {@code println} 用平台行分隔符，不归一化的话同一份报告在 Windows 与 Linux 上
 *       无法共用一份基线；孤立的 {@code \r} 是老式 Mac 换行，保留它会让同一份内容
 *       在三种平台上产生三种基线。</li>
 *   <li><b>日志行时间戳</b>：行首的 {@code HH:mm:ss.SSS} → 占位符。logback 的 pattern
 *       带毫秒，天然逐次不同。</li>
 *   <li><b>版本标识行</b>：本仓唯一被显式豁免的差异（CHANGELOG 已声明
 *       「除首行版本标识外逐字一致」）。豁免<b>锚定在 banner 的稳定前缀上</b>：
 *       只有「固定文案 + 一个版本号」这一形态才算版本标识行，且归一化后该行必须
 *       <b>恰好命中一次</b>——命中 0 次说明 banner 被删或改名，命中多次说明豁免范围
 *       被放宽；两种都必须判失败，不能默默放过。</li>
 *   <li><b>末尾换行</b>：<b>按原样保留</b>，既不补也不删。归一化因此是<b>幂等</b>的：
 *       {@code normalize(normalize(x)) == normalize(x)}。这一点是硬要求——基线文件就是
 *       归一化的产物，若归一化不幂等，重新生成基线这件事本身就会改变下一次比对的结论。</li>
 * </ol>
 *
 * <h3>四、刻意不归一化的东西</h3>
 * <p>规则指纹、告警文案、用例名、汇总行<b>一律逐字比对</b>。它们才是
 * 「MySQL 行为未变」的真正证据；把它们也归一化，等于把要守的东西一起放过。</p>
 *
 * <p><b>唯一按「等价」而非「逐字」比对的，是四个采样漏斗计数</b>
 * （{@code Eligible}/{@code Sampled}/{@code CacheHits}/{@code CacheMisses}）。
 * 它们的取值时刻是采样线程处理请求时，阈值判定读的是<b>当时</b>的指纹累计数
 * （{@code ExplainSidecar.process}）：队列一旦滞后，比阈值更早提交的请求也会被计入，
 * 于是取值随机器快慢漂移——2026-11-02 的发布流水线就因此在 CI 上得到 8、本地得到 6。
 * 这四个值改为「标签相同即等价」（汇总行还须双方都含「执行计划采集链路」锚点），
 * 同时由 {@link #assertPlanFunnelConsistent(String)} 约束顺序、缓存拆分、零值项、
 * 汇总行一致与单块结构；{@code Submitted}/{@code Succeeded} 等其余计数仍逐字比对。</p>
 */
final class MySqlReportBaseline {

    /** 基线快照在 test resources 里的路径。 */
    static final String BASELINE_RESOURCE = "e2e-mysql-report.baseline.txt";

    /** 重新生成基线的系统属性（值为目标文件路径）；设置后只写不比对。 */
    static final String REGENERATE_PROPERTY = "whaleaudit.e2e.baseline.regenerate";

    /** 覆盖子进程超时秒数的系统属性（CI 机器慢时放宽）。 */
    static final String TIMEOUT_PROPERTY = "whaleaudit.e2e.baseline.timeout.seconds";

    /** 子进程最长执行时间（秒），{@link #TIMEOUT_PROPERTY} 未设置时取此值。 */
    private static final int DEFAULT_TIMEOUT_SECONDS = 180;

    /** 差异清单最多展示的条目数（再多只会淹没首处差异）。 */
    private static final int MAX_SHOWN_DIFFS = 10;

    /**
     * 读干一个流后等待读取线程结束的时限（毫秒）。
     *
     * <p>取 5 秒的依据：子进程退出后管道写端关闭，读取线程读到 EOF 即结束，
     * 正常情况下是毫秒级；5 秒给的是「进程刚死、线程刚被唤醒」的宽裕量。
     * 它是<b>有界的</b>——每次 join 最多等这么久，两条流合计不超过 10 秒，
     * 相对子进程超时上限（{@link #DEFAULT_TIMEOUT_SECONDS} 秒）是可忽略的量级，
     * 因此「尽力 join 不会挂住」这句话有具体数字撑着，而不是断言。</p>
     */
    private static final long READER_JOIN_MILLIS = 5000L;

    /**
     * 关流后等待读取线程收尾的宽限（毫秒）。
     *
     * <p>关流是<b>旁路</b>做的（见 {@link #closeAsync(InputStream)}），主线程不等它。
     * 这段宽限给的是「关流刚好把读取线程唤醒了」的那一小段时间：
     * 能被唤醒了却没在这段时间里退出，就说明它真的停不下来，如实报出来。</p>
     */
    private static final long READER_WAKE_MILLIS = 200L;

    /**
     * 旁路关流线程的<b>硬上限</b>（进程级累计创建数）。
     *
     * <p>为什么需要上限：{@code close()} 在 JDK 进程流上可能<b>永久阻塞</b>（见
     * {@link #closeAsync(InputStream)}），一次阻塞就留下一条永不退出的线程，
     * 而那条线程还持有对应的 {@link InputStream}。没有上限时，线程与流的滞留量
     * 随「关流次数」线性增长，最坏情况下是「每次关流都永久卡住」——
     * 资源占用没有上界。</p>
     *
     * <p>取 8 的依据：一次 {@link #runProgram()} 最多发起 2 次旁路关流
     * （stdout 与 stderr 各一次；超时、中断、读取线程未收尾三条路径互斥），
     * 4 轮运行即达 8。因此 8 足以覆盖<b>正常的多轮</b>运行，
     * 而真正的失控场景（每次关流都卡死）会在第 5 轮之前被上限挡住，
     * 滞留的线程与流因此有界。</p>
     */
    private static final int MAX_ASYNC_CLOSERS = 8;

    /** 进程级的旁路关流配额（累计创建数，硬上限 {@link #MAX_ASYNC_CLOSERS}）。 */
    private static final CloserBudget ASYNC_CLOSERS = new CloserBudget(MAX_ASYNC_CLOSERS);

    /** 日志行时间戳前缀（logback pattern 的 {@code %d{HH:mm:ss.SSS}}）。 */
    private static final Pattern LOG_TIMESTAMP = Pattern.compile("^\\d{2}:\\d{2}:\\d{2}\\.\\d{3} ");

    /** 版本标识行的稳定前缀：banner 文案的前半段，只有版本号允许变。 */
    private static final String VERSION_BANNER_PREFIX = "whaleAudit 真实场景验证 · 被测版本 ";

    /**
     * 版本标识行：稳定前缀 + 版本号（行尾可有空白）。
     *
     * <p>前缀被 {@link Pattern#quote} 钉死，是为了让豁免范围<b>不可被放宽</b>：
     * 若只匹配「任意含『被测版本』且以单个词结尾的行」，那么 banner 改名之后，
     * 另一行恰好长成那个样子就会被误当成版本标识行，banner 的改动就此漏检。</p>
     */
    private static final Pattern VERSION_BANNER = Pattern.compile(
            "^(\\s*" + Pattern.quote(VERSION_BANNER_PREFIX) + ")(\\S+)(\\s*)$");

    /** 版本占位符（归一化后写入基线）。 */
    private static final String VERSION_PLACEHOLDER = "<VERSION>";

    /** 时间戳占位符（归一化后写入基线）。 */
    static final String TIMESTAMP_PLACEHOLDER = "HH:mm:ss.SSS ";

    /** 采样漏斗计数块：缩进 + 名称 + 数值。 */
    private static final Pattern FUNNEL_COUNTER_LINE = Pattern.compile(
            "^\\s*(Submitted|Eligible|Sampled|Succeeded|CacheHits|CacheMisses|Failed|Dropped"
                    + "|RateLimited|UnsupportedDialect|SqlUnavailable)\\s+(\\d+)\\s*$");

    /**
     * 采样线程调度相关的计数。
     *
     * <p>这几个值的取值时刻是「采样线程处理请求时」，而阈值判定读的是<b>当时</b>的
     * 指纹累计数（{@code ExplainSidecar.process}）。队列一旦滞后，比阈值更早提交的
     * 请求也会看到「累计已过阈值」，于是 Eligible/Sampled（以及 CacheHits/CacheMisses
     * 的拆分）随机器快慢漂移。其余计数由固定数据集决定，仍逐字比对。</p>
     */
    private static final Set<String> TIMING_DEPENDENT_COUNTERS = new HashSet<String>(
            Arrays.asList("Eligible", "Sampled", "CacheHits", "CacheMisses"));

    /** 汇总行里的漏斗计数（{@code Eligible=6, Sampled=6} 这种单行形式）。 */
    private static final Pattern FUNNEL_INLINE = Pattern.compile(
            "\\b(Eligible|Sampled|CacheHits|CacheMisses)\\s*=\\s*(\\d+)");

    /** 汇总行的锚点：只有这一行内的 `Eligible=` 等才是可漂移的漏斗计数。 */
    private static final String FUNNEL_INLINE_ANCHOR = "执行计划采集链路";

    /** 固定数据集下应产出的成功采样次数：同一 SQL 执行 15 次，首次越过阈值 10 后只采一次。 */
    private static final long EXPECTED_SUCCEEDED_SAMPLES = 1L;

    private MySqlReportBaseline() {
    }

    /**
     * 跑一遍 MySQL 模式验证程序，取归一化后的 stdout。
     *
     * @return 归一化后的报告文本
     */
    static String currentReport() throws IOException, InterruptedException {
        return reportOf(runProgram());
    }

    /**
     * 从一次运行结果取归一化后的报告；退出码非 0 时判失败。
     *
     * <p>拆出来是为了让「退出码非 0」这条分支可被单测覆盖——它与比对逻辑同样重要，
     * 但在真跑里只能靠程序出错才触发。</p>
     *
     * @param result 一次子进程运行的结果
     * @return 归一化后的报告文本
     */
    static String reportOf(RunResult result) {
        if (result.exitCode != 0) {
            throw new IllegalStateException("e2e MySQL 模式退出码非 0（期望 0，实际 " + result.exitCode
                    + "）。程序自身结论已是失败，报告比对无意义。stderr 已落盘到 " + dumpStderr(result.stderr)
                    + "（不在此复述：stderr 可能含 SQL 文本，复述会把它带进构建日志，违反 HC-4）。");
        }
        return normalize(result.stdout);
    }

    /**
     * 把 stderr 落盘，返回落盘路径。
     *
     * <p>为什么要落盘而不是直接拼进异常消息：HC-4 要求证据/日志不得含 SQL 文本。
     * 子进程失败时 H2 之类的驱动会把出错的那条 SQL 打进 stderr，把它原样复述进
     * 异常消息，就等于把它抄进了构建日志。落盘到构建产物目录（不进版本库、
     * 不进日志）既保住了排查所需的原文，又不让它流到日志里。</p>
     *
     * @param stderr 子进程 stderr 文本
     * @return 落盘路径；落盘失败时返回一个说明性的占位串
     */
    private static String dumpStderr(String stderr) {
        try {
            Path dir = Paths.get("target");
            Files.createDirectories(dir);
            // 文件名带上时刻与对象标识：固定的文件名会被后一次失败覆盖，
            // 排查时拿到的是上一次的 stderr，诊断结论会建立在别人的错误上。
            // 用 nanoTime 而非 ProcessHandle：模块按 Java 8 字节码编译，ProcessHandle 是 9+ 的 API。
            String stamp = System.currentTimeMillis() + "-" + System.nanoTime()
                    + "-" + Integer.toHexString(System.identityHashCode(stderr));
            Path file = dir.resolve("e2e-mysql-stderr-" + stamp + ".log");
            Files.write(file, (stderr == null ? "" : stderr).getBytes(StandardCharsets.UTF_8));
            return file.toAbsolutePath().toString();
        } catch (IOException e) {
            return "<落盘失败：" + e + ">";
        }
    }

    /**
     * 读出已提交的基线快照。
     *
     * <p><b>UTF-8 BOM 会被剥掉</b>：Windows 上的编辑器保存文本文件时可能带上 BOM，
     * 而 BOM 会让首行的版本标识行匹配不上 {@link #VERSION_BANNER}——失败信息会变成
     * 「版本标识行命中数必须恰好为 1（实际 0）」，把一个字符的事故说成
     * 「banner 被删或改名」，排查方向完全跑偏。剥掉它，基线文件用哪个编辑器改过都一样。</p>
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
            byte[] chunk = new byte[8192];
            int n = in.read(chunk);
            while (n >= 0) {
                buf.write(chunk, 0, n);
                n = in.read(chunk);
            }
            return stripBom(new String(buf.toByteArray(), StandardCharsets.UTF_8));
        }
    }

    /** UTF-8 BOM 的 Unicode 码位。 */
    private static final char BOM_CODE_POINT = 0xFEFF;

    /** 剥掉文本开头的 UTF-8 BOM；没有 BOM 时原样返回。 */
    static String stripBom(String text) {
        return text != null && !text.isEmpty() && text.charAt(0) == BOM_CODE_POINT
                ? text.substring(1)
                : text;
    }

    /**
     * 把基线写到指定路径（重新生成用）。
     *
     * @param target 目标文件
     * @param report 归一化后的报告文本
     * @return 实际写入的路径（相对路径已按仓库根解析）
     */
    static Path writeBaseline(Path target, String report) throws IOException {
        Path resolved = resolveAgainstRepoRoot(target);
        Path parent = resolved.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Files.write(resolved, report.getBytes(StandardCharsets.UTF_8));
        return resolved;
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
     * <p>找不到仓库根时<b>直接失败</b>，不静默回退到当前目录：回退会把基线写到别处，
     * 而测试仍然「通过」——这正是要避免的假绿。</p>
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
            if (looksLikeRepoRoot(dir)) {
                return dir.resolve(target);
            }
            dir = dir.getParent();
        }
        throw new IllegalStateException("找不到仓库根（需同时含 e2e-verify 与 whaleaudit-core 两个模块目录，"
                + "且各自带 pom.xml），无法把相对路径 " + target + " 解析到仓库根；请改用绝对路径。");
    }

    /**
     * 仓库根的判定条件：两个模块目录存在<b>且各自带 pom.xml</b>。
     *
     * <p>只看目录名会被同名目录骗过去：在别的工程里恰好有 {@code e2e-verify/} 与
     * {@code whaleaudit-core/} 两个同名空目录时，基线就会被写到那个工程的树里——
     * 一次「生成成功」却什么也没提交到本仓库。补上 pom.xml 这一层，判定的是
     * 「真是这两个 Maven 模块」，而不是「名字碰巧一样」。</p>
     *
     * @param dir 待判定的目录
     * @return 是否为仓库根
     */
    static boolean looksLikeRepoRoot(Path dir) {
        return Files.isDirectory(dir.resolve("e2e-verify"))
                && Files.isRegularFile(dir.resolve("e2e-verify").resolve("pom.xml"))
                && Files.isDirectory(dir.resolve("whaleaudit-core"))
                && Files.isRegularFile(dir.resolve("whaleaudit-core").resolve("pom.xml"));
    }

    /**
     * 归一化：行尾 + 日志时间戳 + 版本标识行 + 末尾换行原样保留。
     *
     * @param raw 原始 stdout 文本
     * @return 归一化后的文本
     */
    static String normalize(String raw) {
        if (raw == null) {
            throw new IllegalStateException("待归一化的文本为 null；"
                    + "正常路径下 stdout 不会是 null（子进程已退出且读到了 EOF），出现 null 说明取输出的环节出了问题。");
        }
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
                normalized.add(banner.group(1) + VERSION_PLACEHOLDER + banner.group(3));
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

    /**
     * 拼回文本：行间用换行分隔，末尾换行<b>按原样保留</b>。
     *
     * <p>这里曾多补一个换行（有尾换行时先逐行补 {@code \n}、再额外补一个），
     * 结果是归一化<b>不幂等</b>：以换行结尾的输入归一化后多出一个空行，
     * 再归一化一次又变一次；基线文件正是归一化的产物，于是「重新生成基线」这件事
     * 本身会改变下一次比对的结论。现在逐行补换行与末尾换行<b>只由输入决定一次</b>，
     * 归一化因此幂等。</p>
     */
    private static String joinLines(List<String> lines, boolean endsWithNewline) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lines.size(); i++) {
            if (i > 0) {
                sb.append('\n');
            }
            sb.append(lines.get(i));
        }
        if (endsWithNewline) {
            sb.append('\n');
        }
        return sb.toString();
    }

    /** 版本标识行命中数不符时的失败说明。 */
    private static String versionBannerError(int hits) {
        return "版本标识行命中数必须恰好为 1（实际 " + hits
                + "）。命中 0 次说明 banner 被删或改名；命中多次说明豁免范围被放宽——"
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
        List<String> diffs = new ArrayList<String>();
        int total = collectLineDiffs(e, a, diffs);
        int expectedLines = contentLineCount(e.length, endsWithNewline(expected));
        int actualLines = contentLineCount(a.length, endsWithNewline(actual));
        if (expectedLines != actualLines) {
            diffs.add("行数不同：基线 " + expectedLines + " 行，实际 " + actualLines + " 行");
        }
        if (total > MAX_SHOWN_DIFFS) {
            // 这条必须排在最后：它是「后面还有多少」的说明，
            // 排在行数摘要前面会让读者先看到一条省略说明、再看到一条摘要，
            // 而两者都不是差异本身。读者是先看差异、最后才需要知道省略了多少。
            diffs.add("其余 " + (total - MAX_SHOWN_DIFFS) + " 处差异已省略（最多展示 " + MAX_SHOWN_DIFFS + " 处）");
        }
        return diffs;
    }

    /** 文本是否以换行结尾。 */
    private static boolean endsWithNewline(String text) {
        return text.endsWith("\n");
    }

    /**
     * 逐行比对，最多展示 {@link #MAX_SHOWN_DIFFS} 处差异。
     *
     * @param e 基线各行
     * @param a 实际各行
     * @param diffs 差异描述的收集器
     * @return 差异总数（含未展示的）
     */
    private static int collectLineDiffs(String[] e, String[] a, List<String> diffs) {
        int shown = 0;
        int total = 0;
        int n = Math.max(e.length, a.length);
        for (int i = 0; i < n; i++) {
            String le = lineAt(e, i, "<基线无此行>");
            String la = lineAt(a, i, "<实际无此行>");
            if (!linesEquivalent(le, la)) {
                total++;
                if (shown < MAX_SHOWN_DIFFS) {
                    shown++;
                    addDiffBlock(diffs, i + 1, le, la);
                }
            }
        }
        return total;
    }

    /**
     * 两行是否等价：逐字相等，或同为「随采样线程调度波动」的计数行且标签相同。
     *
     * <p>只放过标签相同的同一条计数行；标签被改、行被删或被挪位仍然判差异。
     * 汇总行只在双方都含 {@link #FUNNEL_INLINE_ANCHOR} 时掩码比较，避免把任意
     * 含 {@code Eligible=} 字样的行都按等价放过。取值本身另有
     * {@link #assertPlanFunnelConsistent(String)} 约束，不是放任不管。</p>
     */
    static boolean linesEquivalent(String expected, String actual) {
        if (expected.equals(actual)) {
            return true;
        }
        Matcher em = FUNNEL_COUNTER_LINE.matcher(expected);
        Matcher am = FUNNEL_COUNTER_LINE.matcher(actual);
        if (em.matches() && am.matches()) {
            return em.group(1).equals(am.group(1))
                    && TIMING_DEPENDENT_COUNTERS.contains(em.group(1));
        }
        return expected.contains(FUNNEL_INLINE_ANCHOR)
                && actual.contains(FUNNEL_INLINE_ANCHOR)
                && maskInlineFunnel(expected).equals(maskInlineFunnel(actual));
    }

    /** 把汇总行里的 Eligible/Sampled 取值替换为占位符，其余数字保持原样。 */
    private static String maskInlineFunnel(String line) {
        return FUNNEL_INLINE.matcher(line).replaceAll("$1=<COUNT>");
    }

    /**
     * 断言采样漏斗自洽（取值可以漂，关系不能破）。
     *
     * <p>逐条约束：{@code Submitted ≥ Eligible ≥ Sampled ≥ Succeeded}；
     * 缓存拆分必须回到 Sampled（{@code CacheHits + CacheMisses == Sampled}）；
     * 失败/丢弃/限流/方言不支持/SQL 不可用全为 0；本用例的固定数据集下
     * {@code Succeeded == }{@link #EXPECTED_SUCCEEDED_SAMPLES}。汇总行若出现，
     * 逐项必须与计数块一致。计数块只允许一块：出现重复标签说明报告结构已变成
     * 多块（如多 DataSource），此时直接失败而不是只校验最后一块。</p>
     *
     * @param report 归一化后的报告
     */
    static void assertPlanFunnelConsistent(String report) {
        Map<String, Long> counts = parseFunnelCounters(report);
        requireCounter(counts, "Submitted");
        long submitted = counts.get("Submitted");
        long eligible = counts.get("Eligible");
        long sampled = counts.get("Sampled");
        long succeeded = counts.get("Succeeded");
        if (!(submitted >= eligible && eligible >= sampled && sampled >= succeeded)) {
            throw new IllegalStateException("采样漏斗不满足 Submitted ≥ Eligible ≥ Sampled ≥ Succeeded："
                    + funnelText(counts));
        }
        if (counts.get("CacheHits") + counts.get("CacheMisses") != sampled) {
            throw new IllegalStateException("缓存拆分必须回到 Sampled（CacheHits + CacheMisses）："
                    + funnelText(counts));
        }
        for (String zero : Arrays.asList("Failed", "Dropped", "RateLimited",
                "UnsupportedDialect", "SqlUnavailable")) {
            if (counts.get(zero) != 0L) {
                throw new IllegalStateException(zero + " 必须为 0：" + funnelText(counts));
            }
        }
        if (succeeded != EXPECTED_SUCCEEDED_SAMPLES) {
            throw new IllegalStateException("固定数据集下 Succeeded 必须为 "
                    + EXPECTED_SUCCEEDED_SAMPLES + "：" + funnelText(counts));
        }
        assertInlineFunnelMatchesBlock(report, counts);
    }

    /** 汇总行的计数必须与计数块一致（同一份 JMX 快照的两个呈现）。 */
    private static void assertInlineFunnelMatchesBlock(String report, Map<String, Long> counts) {
        for (String line : report.split("\n", -1)) {
            if (!line.contains("执行计划采集链路")) {
                continue;
            }
            Matcher m = FUNNEL_INLINE.matcher(line);
            while (m.find()) {
                long inline = Long.parseLong(m.group(2));
                long block = counts.get(m.group(1));
                if (inline != block) {
                    throw new IllegalStateException("汇总行的 " + m.group(1) + "=" + inline
                            + " 与计数块 " + block + " 不一致");
                }
            }
        }
    }

    /** 解析计数块；缺项时判失败，返回值的键一定是完整集合。 */
    private static Map<String, Long> parseFunnelCounters(String report) {
        Map<String, Long> counts = new LinkedHashMap<String, Long>();
        for (String line : report.split("\n", -1)) {
            Matcher m = FUNNEL_COUNTER_LINE.matcher(line);
            if (m.matches() && counts.put(m.group(1), Long.valueOf(m.group(2))) != null) {
                throw new IllegalStateException("报告出现多个采样漏斗计数块（" + m.group(1)
                        + " 重复）；本断言按单块建模，多数据源/多块报告需先扩展解析");
            }
        }
        for (String label : Arrays.asList("Submitted", "Eligible", "Sampled", "Succeeded",
                "CacheHits", "CacheMisses", "Failed", "Dropped", "RateLimited",
                "UnsupportedDialect", "SqlUnavailable")) {
            requireCounter(counts, label);
        }
        return counts;
    }

    /** 计数缺项时给出明确错误，而不是让后续拆箱抛 NPE。 */
    private static void requireCounter(Map<String, Long> counts, String label) {
        if (!counts.containsKey(label)) {
            throw new IllegalStateException("报告缺少采样漏斗计数 " + label + "；"
                    + "报告结构变了，基线断言必须同步更新而不是静默跳过");
        }
    }

    /** 漏斗计数的可读形式（只含计数，不含 SQL 文本）。 */
    private static String funnelText(Map<String, Long> counts) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, Long> entry : counts.entrySet()) {
            if (sb.length() > 0) {
                sb.append(", ");
            }
            sb.append(entry.getKey()).append('=').append(entry.getValue());
        }
        return sb.toString();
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
     * <p>stdout 与 stderr <b>各自一个线程同时读</b>：两个流都走管道，若只读其中一个，
     * 另一个写满管道缓冲后子进程会阻塞，主线程则卡在等 EOF 上——子进程不退出、
     * 超时也救不了（{@code waitFor} 的超时判断在读流之后才轮得到）。
     * 两个流同时读干，这个死锁窗口就不存在了。</p>
     *
     * @return 退出码 + stdout + stderr
     */
    @SuppressFBWarnings(value = "COMMAND_INJECTION",
            justification = "命令表由 JVM 系统属性拼成（java.home + surefire 暴露的 classpath），无外部输入")
    private static RunResult runProgram() throws IOException, InterruptedException {
        final Process process = new ProcessBuilder(command()).start();
        final ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        final ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        final AtomicReference<String> readFailure = new AtomicReference<String>();
        Thread outReader = readerThread(process.getInputStream(), outBuf, readFailure);
        Thread errReader = readerThread(process.getErrorStream(), errBuf, readFailure);
        outReader.start();
        errReader.start();

        int timeout = timeoutSeconds();
        boolean exited;
        try {
            exited = process.waitFor(timeout, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            // 中断：调用方已要求中止。先把子进程与读取线程收拾干净，再把中断原样抛回去。
            // 不收拾的后果是子进程继续跑、两个读取线程一直阻塞在读上：
            // 它们都是守护线程，不会阻止 JVM 退出，但会一直占着管道与文件描述符。
            // 恢复中断位再收拾，是为了让 stopReaders 走「中断即短路」那条路：
            // 中止的时候不该再花 10 秒去等两个读取线程。
            Thread.currentThread().interrupt();
            process.destroyForcibly();
            stopReaders(process, outReader, errReader);
            throw e;
        }
        if (!exited) {
            process.destroyForcibly();
            // 强杀之后必须再等一次，确认进程真的退出了：
            // 否则子进程可能还在跑（占着端口、写同一个输出文件），
            // 下一个用例启动时它还在，症状会跑到别处去。
            if (!process.waitFor(READER_JOIN_MILLIS, TimeUnit.MILLISECONDS)) {
                throw new IllegalStateException("e2e MySQL 模式超时后强制终止仍未在 "
                        + READER_JOIN_MILLIS + "ms 内退出（进程标识 "
                        + Integer.toHexString(System.identityHashCode(process))
                        + "）；进程可能仍在运行，不能确认它已经停干净，故判失败。");
            }
            // 进程已死，它自己那侧的管道写端随之关闭，读取线程通常会读到 EOF 后自行结束。
            // 但「通常」不够：孙进程可能仍持有继承来的写端，这时读取线程收不到 EOF，
            // 会一直阻塞在读上——而且关流也救不了它（见 stopReaders 的说明）。
            //
            // 这里<b>有意不检查</b> readFailure：关流会把阻塞中的读取唤醒成一次读失败，
            // 而超时的根因是超时、读失败是它的下游现象。报出「超时」才是可执行的那条结论，
            // 把读失败混进来只会让人去查一个不存在的第二故障。
            //
            // 缓冲也不读：这条路径直接抛异常，缓冲里的内容不会被拿去做比对，
            // 因此读取线程之后还在往里写不会造成内容层面的不一致。
            String alive = stopReaders(process, outReader, errReader);
            throw new IllegalStateException(timeoutMessage(timeout, alive,
                    ASYNC_CLOSERS.created(), ASYNC_CLOSERS.refused()));
        }
        outReader.join(READER_JOIN_MILLIS);
        errReader.join(READER_JOIN_MILLIS);
        if (outReader.isAlive() || errReader.isAlive()) {
            // 读取线程在 join 时限内没结束：尽力关流，再给一段短宽限，
            // 让「能被唤醒的线程」真正退出，之后如实报告哪些还没停。
            // 关流<b>不在主线程上做</b>：关流可能永不返回（进程流上 close() 与另一线程
            // 阻塞中的 read() 可能互锁），因此放在主线程上关流，
            // 等于把「读取线程没停」变成「主线程无限期挂住」。
            // 这条不依赖具体 JDK 的行为——「关流有可能不返回」在任何 JDK 上都成立。
            closeAsync(process.getInputStream());
            closeAsync(process.getErrorStream());
            joinQuietly(outReader, READER_WAKE_MILLIS);
            joinQuietly(errReader, READER_WAKE_MILLIS);
        }
        assertReadersFinished(outReader, errReader);
        assertNoReadFailure(readFailure);
        return new RunResult(process.exitValue(),
                text(outBuf),
                text(errBuf));
    }

    /**
     * 尽力让两个读取线程停止，返回仍在运行的流名（逗号分隔；空串表示都停了）。
     *
     * <p>「尽力」不等于「含糊」，这里有三个明确规则：</p>
     * <ul>
     *   <li><b>中断即短路</b>：调用方要求中止时，继续等另一个线程就是吞掉中断语义
     *       （被要求中止却还在等）。捕获 {@link InterruptedException} 后恢复中断位并直接返回，
     *       不再 join 第二个线程。</li>
     *   <li><b>关流不在主线程上做</b>：进程被杀不等于管道写端关闭——孙进程可能仍持有
     *       继承来的写端，此时读取线程收不到 EOF，会一直阻塞在读上。
     *       关流放到旁路线程去做（{@link #closeAsync(InputStream)}），主线程不等它。</li>
     *   <li><b>关流救不了它</b>：关流<b>不保证</b>唤醒读取线程——在进程流上，
     *       {@code close()} 可能一直阻塞到那次读返回，甚至永不返回；
     *       即便它返回了，阻塞中的读也不一定因此结束。
     *       所以「关流来唤醒读取线程」这个做法<b>不能作为前提</b>：
     *       读取线程能不能停下，取决于管道写端是否真的被关掉；
     *       停不下的就如实报出来，不靠关流去「解决」。
     *       （这条不依赖某个 JDK 的具体行为：「关流有可能救不了」在任何 JDK 上都成立，
     *       因此设计只能按「救不了」来安排。）</li>
     * </ul>
     *
     * <p>读失败通道（{@code readFailure}）在超时路径上<b>被有意忽略</b>，
     * 决定这件事的地方在 {@link #runProgram()} 的超时分支，那里有理由说明。</p>
     *
     * @param process 子进程（用于取到两条输入流）
     * @param outReader stdout 读取线程
     * @param errReader stderr 读取线程
     * @return 仍未停止的流名；空串表示两个线程都已停止
     */
    private static String stopReaders(Process process, Thread outReader, Thread errReader) {
        boolean outStopped = joinQuietly(outReader);
        boolean errStopped;
        if (Thread.currentThread().isInterrupted()) {
            errStopped = !errReader.isAlive();
        } else {
            errStopped = joinQuietly(errReader);
        }
        if (!outStopped) {
            closeAsync(process.getInputStream());
        }
        if (!errStopped) {
            closeAsync(process.getErrorStream());
        }
        StringBuilder alive = new StringBuilder();
        if (!outStopped) {
            alive.append("stdout");
        }
        if (!errStopped) {
            if (alive.length() > 0) {
                alive.append("、");
            }
            alive.append("stderr");
        }
        return alive.toString();
    }

    /**
     * 旁路关流：把关闭动作放到一个守护线程上做，主线程不等它。
     *
     * <p><b>为什么不能在主线程上直接关流</b>：关流有可能<b>永不返回</b>。
     * 在进程流上，{@code close()} 与另一线程中阻塞的 {@code read()} 之间可能互锁，
     * 而「是否互锁、互锁到什么程度」<b>不是本设计所依赖的前提</b>：
     * 本设计只依赖一条与 JDK 无关的事实——<b>关流可能不返回</b>。
     * 一旦它被放在主线程上，「读取线程在时限内没停下」就变成「主线程无限期挂住」：
     * 后者比前者糟得多，因为前者至少还给出一条可诊断的失败。</p>
     *
     * <p><b>设计对 JDK 的实际行为保持不变</b>：无论 {@code close()} 是立刻返回、
     * 阻塞到那次读返回、还是永不返回，本路径的<b>可观测结果完全相同</b>——
     * 调用方立即返回、关流线程是守护线程（不会阻止 JVM 退出）、
     * 读取线程停没停下来<b>如实上报</b>（停不下来就点名上报，不靠关流去「解决」）。
     * 换句话说：这里依赖的是「关流有可能不返回」这条<b>最坏情况</b>，
     * 而不是「某个 JDK 上它到底返不返回」这条<b>实测结论</b>。</p>
     *
     * <p>旁路线程是守护线程：它自己卡在 close() 里也不会阻止 JVM 退出。</p>
     *
     * <p><b>硬上限</b>：{@code close()} 可能<b>永久阻塞</b>，每一次阻塞都留下一条
     * 永不退出的线程，而那条线程还持有对应的流。创建线程前先过
     * {@link #MAX_ASYNC_CLOSERS}，超限则<b>不再创建</b>——宁可少关一个流，
     * 也不能让滞留的线程与流没有上界。被拒绝的次数会被记下来，
     * 并出现在失败理由里（见 {@link #asyncCloserCappedNote()}），
     * 因此上限不会变成一个静默的行为差异。</p>
     *
     * @param in 待关闭的流
     */
    private static void closeAsync(final InputStream in) {
        closeAsync(in, ASYNC_CLOSERS);
    }

    /**
     * 旁路关流（配额可指定）。
     *
     * <p>配额参数化的唯一目的是让上限<b>可被确定性地检验</b>：
     * 单测可以用一个小额度直接驱动它，观察「第 N+1 次请求被拒绝」，
     * 而不必真的把进程拖到上限、也不必靠等待真实线程来观察结果。</p>
     *
     * @param in 待关闭的流
     * @param budget 关流配额
     */
    static void closeAsync(final InputStream in, CloserBudget budget) {
        if (in == null) {
            return;
        }
        if (!budget.tryAcquire()) {
            return;
        }
        Thread closer = new Thread(new Runnable() {
            @Override
            public void run() {
                closeQuietly(in);
            }
        });
        closer.setDaemon(true);
        closer.start();
    }

    /**
     * 旁路关流因达到上限而被拒绝的情况（仅在发生过拒绝时才非空）。
     *
     * <p>拒绝意味着「有一个流没被尝试关闭」——这件事必须能被诊断到，
     * 否则上限就成了一个只在源码里看得见的隐性截断。</p>
     *
     * @return 可直接附加到失败理由后面的说明；没发生过拒绝时为空串
     */
    private static String asyncCloserCappedNote() {
        return cappedNote(ASYNC_CLOSERS.created(), ASYNC_CLOSERS.refused());
    }

    /**
     * 超时失败理由（抽成纯函数，好让「理由文本」本身可被单测钉住）。
     *
     * <p><b>为什么值得抽出来</b>：这段文本里带着三样只有失败时才看得到的事实——
     * 超时秒数、仍在运行的读取线程名、旁路关流的配额用量。
     * 此前它是一段内联拼接，只能靠「真的跑一次超时」才能观察到；
     * 而超时路径在正常 CI 里从不发生，于是这三种组合
     * （全空 / 有存活线程 / 有配额拒绝）<b>从未被验证过</b>：
     * 哪天少写一个括号、或把「守护线程不会阻止 JVM 退出」这句删掉，
     * 没有一条断言会红。</p>
     *
     * <p>抽成纯函数后，单测可以直接给定三种输入、检查输出文本；
     * 拼接收敛到一处，也就没有「两处各拼一半、改一处忘一处」的可能。</p>
     *
     * <p><b>文本保持逐字不变</b>：本方法只做搬运，不改写任何措辞——
     * 失败理由是排查者唯一的线索，改写它的收益远小于风险。</p>
     *
     * @param timeoutSeconds 超时阈值（秒）
     * @param aliveReaders   仍在运行的读取线程名（逗号分隔；空串表示都停了）
     * @param createdClosers 旁路关流线程累计创建数
     * @param refusedCloses  旁路关流被拒绝的次数
     * @return 可直接作为异常消息的失败理由
     */
    static String timeoutMessage(int timeoutSeconds, String aliveReaders,
            int createdClosers, int refusedCloses) {
        return "e2e MySQL 模式在 " + timeoutSeconds + " 秒内未结束，已强制终止"
                + (aliveReaders == null || aliveReaders.isEmpty() ? ""
                : "（输出读取线程仍未停止：" + aliveReaders
                        + "；读取线程是守护线程，不会阻止 JVM 退出）")
                + cappedNote(createdClosers, refusedCloses);
    }

    /**
     * 旁路关流配额用量的说明（仅在发生过拒绝时才非空）。
     *
     * <p>与 {@link #timeoutMessage(int, String, int, int)} 一样是纯函数：
     * 配额用量必须在失败理由里<b>看得见</b>，否则「上限截断了关流」这件事
     * 就成了只在源码里存在的隐性行为差异。</p>
     *
     * @param createdClosers 旁路关流线程累计创建数
     * @param refusedCloses  旁路关流被拒绝的次数
     * @return 可直接附加到失败理由后面的说明；没发生过拒绝时为空串
     */
    static String cappedNote(int createdClosers, int refusedCloses) {
        if (refusedCloses == 0) {
            return "";
        }
        return "；旁路关流线程已达硬上限 " + MAX_ASYNC_CLOSERS
                + "（进程累计创建 " + createdClosers + " 个），"
                + refusedCloses + " 次关流请求被拒绝";
    }

    /**
     * 进程级关流配额（仅供测试读取其上限；配额本身仍是进程级共享的）。
     *
     * @return 进程级关流配额
     */
    static CloserBudget asyncCloserBudget() {
        return ASYNC_CLOSERS;
    }

    /** 关闭一个流；关闭失败不改变失败理由（流已不可用正是我们想要的状态）。 */    private static void closeQuietly(InputStream in) {
        if (in == null) {
            return;
        }
        try {
            in.close();
        } catch (IOException e) {
            // 忽略：关流是兜底动作，它失败说明流已经不可用，正是想要的状态。
        }
    }

    /**
     * 读取流失败时判失败。
     *
     * <p>读失败的 stdout 是残缺的：拿它跟基线比对，得到的差异清单会把
     * 「没读全」说成「报告变了」。这类失败必须以<b>读失败</b>的名义报出来，
     * 而不是伪装成一次行为回归。</p>
     *
     * @param readFailure 读失败原因
     */
    static void assertNoReadFailure(AtomicReference<String> readFailure) {
        String failure = readFailure.get();
        if (failure == null) {
            return;
        }
        throw new IllegalStateException("e2e MySQL 模式的输出流读取失败（" + failure
                + "）。读到的 stdout 是残缺的，与基线比对没有意义，故判失败；"
                + "读失败必须以读失败的名义报出，不冒充内容差异。");
    }

    /**
     * 读取线程未在时限内结束就判失败。
     *
     * <p>截断的 stdout 与基线比对<b>没有意义</b>：差异清单会把「没读完」说成
     * 「报告变了」，把一次读取超时伪装成一次行为回归。宁可让构建红，
     * 也不要给出一个指错方向的失败理由。</p>
     *
     * @param outReader stdout 读取线程
     * @param errReader stderr 读取线程
     */
    static void assertReadersFinished(Thread outReader, Thread errReader) {
        StringBuilder pending = new StringBuilder();
        if (outReader.isAlive()) {
            pending.append("stdout");
        }
        if (errReader.isAlive()) {
            if (pending.length() > 0) {
                pending.append("、");
            }
            pending.append("stderr");
        }
        if (pending.length() == 0) {
            return;
        }
        throw new IllegalStateException("e2e MySQL 模式的输出读取未在 " + READER_JOIN_MILLIS
                + "ms 内结束（未读完：" + pending + "），输出可能被截断；"
                + "截断的输出与基线比对没有意义，故判失败。"
                + asyncCloserCappedNote());
    }

    /**
     * 尽力等待一个线程结束，不改变失败理由。
     *
     * <p>用于超时路径：那里的根因是超时，读取线程有没有跟上只是附带信息，
     * 不该把它变成另一条失败理由。等待本身带时限（{@link #READER_JOIN_MILLIS}），
     * 不会挂住。</p>
     *
     * <p><b>中断即返回</b>：捕获 {@link InterruptedException} 后恢复中断位并立刻返回，
     * 不吞掉中断语义——调用方已要求中止，此刻返回比继续等另一个线程更诚实。</p>
     *
     * @param thread 待等待的线程
     * @return 线程是否已结束
     */
    private static boolean joinQuietly(Thread thread) {
        return joinQuietly(thread, READER_JOIN_MILLIS);
    }

    /**
     * 尽力等待一个线程在给定时限内结束。
     *
     * <p><b>返回值的含义是「线程是否已结束」</b>，不是「join 是否成功」：
     * 中断导致 join 提前返回时，若线程其实已经结束，返回的仍是 true。
     * 调用方据此决定「还要不要收尾」，据实判断比据「join 成功与否」判断更准。</p>
     *
     * @param thread 待等待的线程
     * @param millis 时限（毫秒）
     * @return 线程是否已结束
     */
    private static boolean joinQuietly(Thread thread, long millis) {
        try {
            thread.join(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return !thread.isAlive();
    }

    /**
     * 起一个线程把流读干并写进缓冲。
     *
     * <p>读失败时<b>不</b>把原因写进目标缓冲：stdout 缓冲的内容要与基线逐字比对，
     * 往里塞一句 {@code [流读取失败] ...} 会让一次 I/O 故障变成一条「报告变了」的
     * 伪差异——把基础设施故障说成行为回归，方向完全反了。失败原因改走独立通道
     * （{@link #readFailure}），由主线程在读完流之后判失败。</p>
     *
     * @param in 输入流
     * @param sink 目标缓冲
     * @param readFailure 读失败原因的回传通道
     * @return 已就绪但未启动的线程
     */
    private static Thread readerThread(final InputStream in, final ByteArrayOutputStream sink,
            final AtomicReference<String> readFailure) {
        Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    byte[] data = copy(in);
                    sink.write(data, 0, data.length);
                } catch (IOException e) {
                    readFailure.compareAndSet(null, e.toString());
                }
            }
        });
        thread.setDaemon(true);
        return thread;
    }

    /**
     * 子进程超时秒数：默认 {@value #DEFAULT_TIMEOUT_SECONDS}，可用系统属性覆盖。
     *
     * @return 超时秒数
     */
    private static int timeoutSeconds() {
        String raw = System.getProperty(TIMEOUT_PROPERTY);
        if (raw == null || raw.trim().isEmpty()) {
            return DEFAULT_TIMEOUT_SECONDS;
        }
        int seconds;
        try {
            seconds = Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            // 不让它裸奔成 NumberFormatException：那是「值不对」的信号，
            // 而裸奔的异常栈不会告诉使用者是哪个系统属性写错了。
            throw new IllegalStateException(TIMEOUT_PROPERTY + " 必须是正整数，实际 " + raw, e);
        }
        if (seconds <= 0) {
            throw new IllegalStateException(TIMEOUT_PROPERTY + " 必须为正整数，实际 " + raw);
        }
        return seconds;
    }

    /**
     * 子进程命令行。
     *
     * <p>显式指定 UTF-8：不指定的话子进程的输出编码跟随平台（Windows 上是 GBK），
     * 基线文件就没法跨平台共用。</p>
     *
     * <p><b>stdout 与 stderr 都要钉</b>，且属性名要按 JDK 分写全：父进程用
     * {@link StandardCharsets#UTF_8} 解码两条流，子进程就必须以 UTF-8 发出两者的字节。
     * 只钉 stdout 时，JDK 9+ 的子进程 stderr 会退回平台编码（Windows 上是 GBK），
     * 父进程按 UTF-8 解出来是一片 {@code ?}——子进程失败时唯一能查的产物
     * （stderr 落盘文件）就变成了乱码。</p>
     *
     * <p>属性名的分工（本机 JDK 8 / JDK 21 实测，见 README「构建期编码」）：</p>
     * <ul>
     *   <li>{@code stdout.encoding} / {@code stderr.encoding}：JDK 19+ 认；JDK 8 会忽略（不报错）。</li>
     *   <li>{@code sun.stdout.encoding} / {@code sun.stderr.encoding}：JDK 8 认；JDK 19+ 仍认。</li>
     *   <li>{@code file.encoding}：两个代际都认；JDK 8 上它同时决定 {@code System.out/err} 的编码。</li>
     * </ul>
     * <p>三者并列为的是「哪一代 JDK 都至少有一条生效」，与 {@code .mvn/jvm.config} 用同一份清单。</p>
     *
     * @return 命令行参数
     */
    private static List<String> command() {
        List<String> cmd = new ArrayList<String>();
        cmd.add(javaBinary());
        cmd.addAll(encodingFlags());
        cmd.add("-cp");
        cmd.add(classpath());
        cmd.add("demo.VerifyMain");
        return cmd;
    }

    /**
     * 子进程 JVM 的编码属性清单。
     *
     * <p>抽成方法是为了让「实际发给子进程的属性」可被别处引用：断言只能对着
     * 真正发出去的那份属性检查，否则断言与实现各写一份清单，改一处忘一处，
     * 断言照样绿。</p>
     *
     * @return 编码属性（顺序即命令行顺序）
     */
    static List<String> encodingFlags() {
        List<String> flags = new ArrayList<String>();
        flags.add("-Dfile.encoding=UTF-8");
        flags.add("-Dstdout.encoding=UTF-8");
        flags.add("-Dstderr.encoding=UTF-8");
        flags.add("-Dsun.stdout.encoding=UTF-8");
        flags.add("-Dsun.stderr.encoding=UTF-8");
        return flags;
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
     * JVM 能据此解析出完整 classpath）。两者都拿不到时<b>直接判失败</b>：
     * 让子进程带着 {@code -cp null} 启动，失败会以「NoClassDefFoundError」的形式
     * 出现在子进程的 stderr 里，与真正的原因隔了三层。</p>
     *
     * @return classpath
     */
    static String classpath() {
        String real = System.getProperty("surefire.real.class.path");
        if (real != null && !real.trim().isEmpty()) {
            return real;
        }
        String fallback = System.getProperty("java.class.path");
        if (fallback == null || fallback.trim().isEmpty()) {
            throw new IllegalStateException("取不到子进程 classpath：surefire.real.class.path 与 "
                    + "java.class.path 均为空，子进程将以 -cp null 启动并晦涩失败，故此处直接判失败。");
        }
        return fallback;
    }

    /**
     * 读完一个流。
     *
     * @param in 输入流
     * @return 读到的字节
     */
    private static byte[] copy(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        int n;
        // 以 -1 为终止条件而不是「>= 0」：read(byte[]) 按契约只在 EOF 时返回 -1，
        // 返回 0 的唯一情形是入参长度为 0（此处恒为 8192），
        // 用「>= 0」写法的话，一旦读到 0 就会空转写 0 字节并立刻重读。
        while ((n = in.read(chunk)) != -1) {
            buf.write(chunk, 0, n);
        }
        return buf.toByteArray();
    }

    /** 缓冲转文本。 */
    private static String text(ByteArrayOutputStream buf) {
        return new String(buf.toByteArray(), StandardCharsets.UTF_8);
    }

    /**
     * 一次子进程运行的结果。
     */
    static final class RunResult {
        /** 进程退出码。 */
        final int exitCode;
        /** stdout 文本。 */
        final String stdout;
        /** stderr 文本（诊断用）。 */
        final String stderr;

        RunResult(int exitCode, String stdout, String stderr) {
            this.exitCode = exitCode;
            this.stdout = stdout;
            this.stderr = stderr;
        }
    }

    /**
     * 旁路关流线程的配额：累计已创建数 + 硬上限 + 被拒数。
     *
     * <p>把三件事收在一个对象里，是为了让「上限」成为一个<b>可被检验的事实</b>，
     * 而不是一个散落在代码里的数字：单测构造一个小额度的实例即可确定性地
     * 观察到「超出额度的那次请求被拒绝」，不需要真的把进程跑到上限。</p>
     */
    static final class CloserBudget {

        /** 硬上限：本预算最多放行多少条旁路关流线程。 */
        private final int limit;

        /** 已放行的线程数。 */
        private final AtomicInteger created = new AtomicInteger();

        /** 因超出上限而被拒绝的次数。 */
        private final AtomicInteger refused = new AtomicInteger();

        CloserBudget(int limit) {
            if (limit < 0) {
                throw new IllegalArgumentException("关流配额不得为负，实际 " + limit);
            }
            this.limit = limit;
        }

        /**
         * 申请一次关流配额。
         *
         * @return true 表示配额已获准（调用方应当创建线程）；false 表示已达上限
         */
        boolean tryAcquire() {
            while (true) {
                int current = created.get();
                if (current >= limit) {
                    refused.incrementAndGet();
                    return false;
                }
                if (created.compareAndSet(current, current + 1)) {
                    return true;
                }
            }
        }

        /** @return 硬上限 */
        int limit() {
            return limit;
        }

        /** @return 已放行的线程数 */
        int created() {
            return created.get();
        }

        /** @return 因超出上限而被拒绝的次数 */
        int refused() {
            return refused.get();
        }
    }
}
