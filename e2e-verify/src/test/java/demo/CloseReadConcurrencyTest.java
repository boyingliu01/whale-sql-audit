package demo;

// @no-test-required: 本文件自身即测试，无需配套测试类
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;

/**
 * 「关流」与「阻塞读取」的并发契约：<b>调用方永不被关流拖住</b>。
 *
 * <h3>一、它守的是什么</h3>
 * <p>{@link MySqlReportBaseline} 在超时路径上要关掉子进程的两条输出流。
 * 关流这件事本身可能<b>永不返回</b>：进程流上的 {@code close()} 与另一线程中
 * 阻塞的 {@code read()} 之间可能互锁。这条路径因此被安排成「旁路关流」——
 * 关流动作放到守护线程上，调用方不等它。</p>
 *
 * <p>此前这条并发约定只写在 javadoc 里（"实测 JDK 的进程流在另一线程阻塞读取期间，
 * close() 会一直阻塞到那次读返回"），没有任何可执行的断言守着它。
 * 文档里的一句话拦不住一次重构：把关流挪回调用线程、把守护线程改成普通线程，
 * 或者把「等关流线程」写成一句 {@code join()}，都不会有任何一条测试变红。
 * 而这些改动的后果是<b>构建挂死</b>——不是红，是永远不结束。</p>
 *
 * <h3>二、为什么断言不写死「close() 到底返不返回」</h3>
 * <p>本类刻意<b>不</b>把「某个 JDK 上 close() 的实际行为」写成断言：
 * 那条实测结论会随 JDK 版本漂移，写成断言就等于给未来埋一颗定时炸弹。
 * 本类断言的是与 JDK 无关的<b>设计不变式</b>：</p>
 * <ol>
 *   <li>关流永不返回时，<b>调用方</b>仍然立即返回（用一条 {@code close()} 永久阻塞的
 *       假流在<b>任何 JDK 上</b>确定性地复现最坏情况，不依赖真实进程流的行为）；</li>
 *   <li>那个卡死的关流线程是<b>守护线程</b>（它不会阻止 JVM 退出）；</li>
 *   <li>读取线程停不下来时，失败理由<b>如实点名</b>是哪个流没停。</li>
 * </ol>
 * <p>JDK 的实际行为改由一条<b>字符化观测</b>记录（见 §四），观测结果只进构建日志，
 * 不进断言——这样「换 JDK 后行为变了」会被日志看见，而不会把构建变红。</p>
 *
 * <h3>三、为什么「不靠关流去解决读取线程」也算不变式</h3>
 * <p>本类的第三条不变式与前两条同源：读取线程能不能停下，取决于管道写端是否真的被关掉。
 * 关流只是<b>尽力而为</b>，停不下来的必须如实上报——否则「读取线程没停」这件事
 * 就会从失败理由里消失，变成一次沉默的截断。</p>
 *
 * <h3>四、字符化观测落在哪里</h3>
 * <p>最后一条用例会起一个真实子进程，写一行后一直持有 stdout 不退出，
 * 在它阻塞读取的窗口里对进程流做一次关流，并记录：</p>
 * <ul>
 *   <li>关流是否在观测窗口内返回、耗时多少毫秒；</li>
 *   <li>关流之后读取线程有没有被唤醒。</li>
 * </ul>
 * <p>这两项以 {@code CLOSE-READ-CHARACTERIZATION:} 前缀打到标准输出，
 * 因此会出现在 surefire 的输出里（CI 日志可见），成为一份<b>可复核的实测记录</b>。
 * 它<b>不参与断言</b>：JDK 的行为不是本设计的前提。</p>
 */
@DisplayName("关流与阻塞读取的并发契约（调用方永不被拖住）")
class CloseReadConcurrencyTest { // NOPMD UseUtilityClass JUnit 测试类须可实例化且非 final，PMD 对测试类固有误报

    /** 字符化观测的输出前缀（便于在构建日志里检索）。 */
    private static final String OBSERVATION_PREFIX = "CLOSE-READ-CHARACTERIZATION:";

    /** 关流观测窗口（毫秒）：超过它仍未返回即记为「未返回」。 */
    private static final long CLOSE_WINDOW_MILLIS = 3000L;

    /** 子进程持有 stdout 的时长（毫秒）：足够让读取线程确定地阻塞在 read 上。 */
    private static final long HOLD_MILLIS = 30000L;

    /** 重新扫描线程栈的间隔。 */
    private static final long RESCAN_INTERVAL_MILLIS = 20L;

    /** 子进程写出的一行。 */
    private static final String PROBE_LINE = "close-read-probe";

    /**
     * 等待子进程首行的超时（秒），可用系统属性覆盖（issue #38）。
     *
     * <p>值的是「子进程 JVM 冷启动 + 首行输出」这段时间。低配 / 高负载的 CI 容器里
     * 冷启动超过默认值是可能的；此时用例会失败，但失败原因与被测行为
     * （关闭时的读取竞态）完全无关——是环境噪声。</p>
     *
     * <p>与 {@link MySqlReportBaseline#TIMEOUT_PROPERTY} 同一套路：
     * 默认值不变，受限环境可调高。</p>
     */
    static final String FIRST_LINE_TIMEOUT_PROPERTY = "whaleaudit.e2e.close-read.first-line.seconds";

    /** 等待子进程首行的默认超时（秒）。 */
    private static final int DEFAULT_FIRST_LINE_TIMEOUT_SECONDS = 30;

    /**
     * 关流永不返回时，调用方仍必须立即返回。
     *
     * <p>这是本类最核心的一条：一旦关流被挪回调用线程（或调用方开始等关流线程），
     * 「读取线程没停」就会变成「调用方无限期挂住」——
     * 后者不会让构建变红，只会让构建<b>永远不结束</b>。</p>
     */
    @Test
    @DisplayName("关流永不返回时，调用方仍立即返回（主线程不被拖住）")
    void blockingCloseNeverBlocksTheCallingThread() {
        BlockingCloseStream stream = new BlockingCloseStream(); // NOPMD CloseResource close() blocks forever by design
        MySqlReportBaseline.CloserBudget budget = new MySqlReportBaseline.CloserBudget(1);

        long startNanos = System.nanoTime();
        MySqlReportBaseline.closeAsync(stream, budget);
        long elapsedMillis = (System.nanoTime() - startNanos) / 1_000_000L;

        assertThat(elapsedMillis)
                .as("旁路关流必须立即返回：close() 永不返回时，调用方被拖住就等于主线程挂死")
                .isLessThan(1000L);
        assertThat(budget.created())
                .as("额度内的关流请求必须被放行")
                .isEqualTo(1);
        assertThat(budget.refused())
                .as("额度内的关流请求不得被拒绝")
                .isZero();
    }

    /**
     * 卡死的关流线程必须是守护线程。
     *
     * <p>守护线程的意义：它自己卡在 {@code close()} 里也不会阻止 JVM 退出。
     * 改成普通线程的后果不是「测试变红」，而是<b>整个测试 JVM 永远退不出</b>。</p>
     */
    @Test
    @DisplayName("关流线程是守护线程：它卡死也不会阻止 JVM 退出")
    void blockedCloserRunsOnADaemonThread() throws Exception {
        BlockingCloseStream stream = new BlockingCloseStream(); // NOPMD CloseResource close() blocks forever by design
        MySqlReportBaseline.closeAsync(stream, new MySqlReportBaseline.CloserBudget(1));

        Thread closer = awaitCloserThread();
        assertThat(closer)
                .as("关流线程必须被创建：额度已放行，线程就该存在")
                .isNotNull();
        assertThat(closer.isDaemon())
                .as("关流线程必须是守护线程：它可能永久卡在 close() 里")
                .isTrue();
    }

    /**
     * 读取线程停不下来时，失败理由必须点名是哪个流。
     *
     * <p>停不下来的读取线程意味着 stdout 可能被截断——截断的输出与基线比对没有意义。
     * 因此这条路径必须以「读失败」的名义报出，而失败理由里必须能看出
     * <b>是 stdout 还是 stderr 没停</b>：笼统的「读取线程没停」会让排查者无从下手。</p>
     */
    @Test
    @DisplayName("读取线程未结束时，失败理由点名到具体是哪个流")
    void notFinishedReadersAreNamedInTheFailureReason() throws Exception {
        CountDownLatch neverReleased = new CountDownLatch(1);
        Thread reader = new Thread(() -> {
            try {
                neverReleased.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        reader.setDaemon(true);
        reader.start();
        try {
            assertThatThrownBy(() -> MySqlReportBaseline.assertReadersFinished(reader, reader))
                    .as("未结束的读取线程必须在失败理由里被点名")
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("stdout")
                    .hasMessageContaining("stderr");
        } finally {
            neverReleased.countDown();
            reader.join(1000L);
        }
    }

    /**
     * 读取线程都结束时，不产生失败理由。
     *
     * <p>与上一条成对：上一条守「该报的要报」，这一条守「不该报的不报」。
     * 只有前者的话，把失败理由改成无条件抛出也能让测试全绿。</p>
     */
    @Test
    @DisplayName("读取线程都结束时，不产生失败理由")
    void finishedReadersProduceNoFailure() throws Exception {
        Thread reader = new Thread(() -> {
            // 空实现：立刻结束
        });
        reader.setDaemon(true);
        reader.start();
        reader.join(5000L);

        assertThat(reader.isAlive())
                .as("前置条件：读取线程必须已结束")
                .isFalse();
        assertThatCode(() -> MySqlReportBaseline.assertReadersFinished(reader, reader))
                .as("两个读取线程都已结束，截断读数的风险不存在，不该产生失败理由")
                .doesNotThrowAnyException();
    }

    /**
     * 字符化观测：真实进程流上，{@code close()} 与阻塞读取的并发表现。
     *
     * <p>观测对象是 JDK 的<b>实际行为</b>，因此结果只记录、不断言：
     * 观测窗口内关流返回了还是没返回、读取线程被唤醒了还是没被唤醒，
     * 都写进构建日志（{@code CLOSE-READ-CHARACTERIZATION:} 前缀）。</p>
     *
     * <p>断言的是与 JDK 无关的那一条：<b>调用方立即返回</b>。
     * 这条在真实进程流上再验一次，是因为上面几条用的是造出来的流——
     * 真实进程流的关流走的是完全不同的实现路径（JDK 内部），
     * 两处都成立才说明「旁路关流」这件事在真实路径上同样成立。</p>
     */
    @Test
    @DisplayName("字符化观测：进程流上 close() 与阻塞读取的并发表现（记录，不参与断言）")
    @SuppressFBWarnings(value = "COMMAND_INJECTION",
            justification = "命令表由 JVM 系统属性拼成（java.home 与 surefire 暴露的 classpath），无外部输入")
    void closeDuringBlockedReadIsCharacterized() throws Exception {
        Process process = new ProcessBuilder(probeCommand()).start();
        CountDownLatch firstLineRead = new CountDownLatch(1);
        AtomicLong bytesRead = new AtomicLong();
        Thread reader = new Thread(() -> {
            try (InputStream in = process.getInputStream()) {
                byte[] buf = new byte[256];
                int n = in.read(buf);
                if (n > 0) {
                    bytesRead.addAndGet(n);
                    firstLineRead.countDown();
                }
                while ((n = in.read(buf)) >= 0) {
                    bytesRead.addAndGet(n);
                }
            } catch (IOException e) {
                // 关流或 EOF 会走到这里；属于观测窗口内的正常结局
            }
        });
        reader.setDaemon(true);
        reader.start();

        try {
            int firstLineTimeoutSeconds = firstLineTimeoutSeconds();
            boolean firstLineArrived = firstLineRead.await(firstLineTimeoutSeconds, TimeUnit.SECONDS);
            assertThat(firstLineArrived)
                    .as("%s", firstLineTimeoutMessage(firstLineTimeoutSeconds, process))
                    .isTrue();
            assertThat(bytesRead.get())
                    .as("读取线程必须真的读到了数据，否则「阻塞在 read 上」这个前提不成立")
                    .isPositive();
            assertThat(reader.isAlive())
                    .as("子进程仍持有 stdout 写端，读取线程必然阻塞在 read 上（此时不可能读到 EOF）")
                    .isTrue();

            AtomicBoolean closeReturned = new AtomicBoolean(false);
            AtomicLong closeElapsedMillis = new AtomicLong(-1L);
            Thread closer = new Thread(() -> {
                long startNanos = System.nanoTime();
                try {
                    process.getInputStream().close();
                } catch (IOException e) {
                    // 关流失败不影响观测结论
                }
                closeElapsedMillis.set((System.nanoTime() - startNanos) / 1_000_000L);
                closeReturned.set(true);
            });
            closer.setDaemon(true);
            closer.start();
            closer.join(CLOSE_WINDOW_MILLIS);
            boolean readerWokenByClose = !reader.isAlive();

            // -@cs[RegexpSinglelineJava] test diagnostic output, records the observed JDK behaviour
            System.out.println(OBSERVATION_PREFIX + " jdk=" + System.getProperty("java.version")
                    + " closeReturnedWithinWindow=" + closeReturned.get()
                    + " closeElapsedMillis=" + closeElapsedMillis.get()
                    + " readerWokenByClose=" + readerWokenByClose);

            long startNanos = System.nanoTime();
            MySqlReportBaseline.closeAsync(process.getInputStream(), new MySqlReportBaseline.CloserBudget(1));
            long elapsedMillis = (System.nanoTime() - startNanos) / 1_000_000L;

            assertThat(elapsedMillis)
                    .as("旁路关流必须立即返回（观测：本次 close() 返回=%s，耗时 %dms，读线程被唤醒=%s）",
                            closeReturned.get(), closeElapsedMillis.get(), readerWokenByClose)
                    .isLessThan(1000L);
        } finally {
            process.destroyForcibly();
            process.waitFor(10, TimeUnit.SECONDS);
        }
    }

    /**
     * 找到正在执行 {@link BlockingCloseStream#close()} 的那个线程。
     *
     * <p>按<b>栈帧</b>找而不是按线程名找：关流线程没有专名，按名字找只能靠猜。</p>
     *
     * @return 关流线程；超时未出现时返回 null
     * @throws InterruptedException 等待被中断
     */
    private static Thread awaitCloserThread() throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5L);
        while (System.nanoTime() < deadline) {
            Thread found = findClosingThread();
            if (found != null) {
                return found;
            }
            Thread.sleep(RESCAN_INTERVAL_MILLIS);
        }
        return null;
    }

    /** 在全部线程里找一个正卡在 BlockingCloseStream.close() 的。 */
    private static Thread findClosingThread() {
        for (Thread candidate : Thread.getAllStackTraces().keySet()) {
            if (!candidate.equals(Thread.currentThread()) && isInsideClose(candidate)) {
                return candidate;
            }
        }
        return null;
    }

    /** 该线程的栈里是否有 BlockingCloseStream.close() 这一帧。 */
    private static boolean isInsideClose(Thread candidate) {
        for (StackTraceElement frame : candidate.getStackTrace()) {
            if (frame.getClassName().endsWith("BlockingCloseStream")
                    && "close".equals(frame.getMethodName())) {
                return true;
            }
        }
        return false;
    }

    /**
     * 子进程命令：起一个写一行后一直持有 stdout 的 JVM。
     *
     * @return 命令表
     */
    private static List<String> probeCommand() {
        List<String> cmd = new ArrayList<String>();
        cmd.add(Paths.get(System.getProperty("java.home"), "bin", "java").toString());
        cmd.add("-cp");
        cmd.add(MySqlReportBaseline.classpath());
        cmd.add("demo.CloseReadConcurrencyTest$Probe");
        return cmd;
    }

    /**
     * 探针程序：写一行到 stdout，然后一直持有 stdout 不退出。
     *
     * <p>「持有 stdout 不退出」是关键：只有子进程退出（或显式关闭 stdout），
     * 管道写端才会关闭，读取线程才可能读到 EOF。
     * 子进程一直不退，读取线程就必然阻塞在 {@code read()} 上——
     * 这正是要观测的状态。</p>
     */
    public static final class Probe {

        private Probe() {
        }

        /**
         * 探针入口。
         *
         * @param args 忽略
         * @throws InterruptedException 等待被中断
         */
        public static void main(String[] args) throws InterruptedException {
            // -@cs[RegexpSinglelineJava] the probe must write to the real stdout stream
            System.out.println(PROBE_LINE);
            System.out.flush();
            Thread.sleep(HOLD_MILLIS);
        }
    }

    /**
     * 关流永不返回的流：用来在<b>任何 JDK 上</b>确定性地复现最坏情况。
     *
     * <p>用真实进程流去构造「close() 永不返回」依赖具体 JDK 的行为；
     * 而本设计依赖的恰恰是<b>最坏情况</b>，所以这里直接造一条
     * {@code close()} 一辈子等不到的流：这样断言在任何 JDK、任何版本上都是同一条。</p>
     */
    private static final class BlockingCloseStream extends InputStream {

        /** 永不被释放的闸门：{@code close()} 在它上面一直等。 */
        private final CountDownLatch neverReleased = new CountDownLatch(1);

        @Override
        public int read() {
            return -1;
        }

        @Override
        public int read(byte[] buf, int off, int len) {
            return -1;
        }

        @Override
        public void close() throws IOException {
            try {
                neverReleased.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("关流等待被中断", e);
            }
        }
    }

    /**
     * 读取首行超时（秒）：系统属性可覆盖，默认 {@value #DEFAULT_FIRST_LINE_TIMEOUT_SECONDS}。
     *
     * @return 正整数秒数
     */
    private static int firstLineTimeoutSeconds() {
        String raw = System.getProperty(FIRST_LINE_TIMEOUT_PROPERTY);
        if (raw == null || raw.trim().isEmpty()) {
            return DEFAULT_FIRST_LINE_TIMEOUT_SECONDS;
        }
        int seconds;
        try {
            seconds = Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            // 不让它裸奔成 NumberFormatException：裸栈不会告诉使用者是哪个属性写错了
            throw new IllegalStateException(FIRST_LINE_TIMEOUT_PROPERTY + " 必须是正整数，实际 " + raw, e);
        }
        if (seconds <= 0) {
            throw new IllegalStateException(FIRST_LINE_TIMEOUT_PROPERTY + " 必须为正整数，实际 " + raw);
        }
        return seconds;
    }

    /**
     * 首行超时的断言消息：<b>区分「环境慢」与「被测行为不成立」</b>（issue #38 方案 2）。
     *
     * <p>只看「等不到首行」无法判断是子进程没起来还是被测契约坏了。这里把子进程的
     * 存活状态与退出码一并写出，并显式给出「先怀疑环境」的判据与调高办法。</p>
     *
     * <p>刻意<b>不</b>把子进程 stderr 贴进来：本测试的观测对象是字节流读取契约，
     * 子进程 stderr 可能含环境路径等信息，且它对本用例的判据没有贡献。</p>
     *
     * @param timeoutSeconds 本次使用的超时秒数
     * @param process        子进程
     * @return 断言消息
     */
    static String firstLineTimeoutMessage(int timeoutSeconds, Process process) {
        String alive;
        String exit;
        try {
            alive = String.valueOf(process.isAlive());
        } catch (RuntimeException e) {
            alive = "unknown(" + e.getClass().getSimpleName() + ")";
        }
        try {
            exit = process.isAlive() ? "n/a" : String.valueOf(process.exitValue());
        } catch (RuntimeException e) {
            exit = "unknown(" + e.getClass().getSimpleName() + ")";
        }
        return "子进程在 " + timeoutSeconds + " 秒内未写出首行（alive=" + alive + ", exitCode=" + exit + "）。\n"
                + "  · 若 alive=true：子进程还活着但没产出——优先怀疑环境慢（低配/高负载 CI、冷缓存、"
                + "首次运行无编译缓存、杀毒/索引服务抢占 IO），而非被测行为不成立。\n"
                + "  · 若 alive=false：子进程已退出，exitCode 非 0 说明探针自身没跑起来。\n"
                + "  · 调高办法：-D" + FIRST_LINE_TIMEOUT_PROPERTY + "=<秒数>（默认 "
                + DEFAULT_FIRST_LINE_TIMEOUT_SECONDS + "）。\n"
                + "  · 本用例测的是「关闭时读取线程不会拖住调用方」，与首行何时到达无关；"
                + "首行只是把观测窗口对齐到确定状态的前置条件。";
    }

    // ------------------------------------------------------------------
    // issue #38：首行超时可配置 + 失败可归因
    // ------------------------------------------------------------------

    @Test
    @DisplayName("issue #38：首行超时默认 30s，系统属性可调高")
    void firstLineTimeoutIsConfigurable() {
        String saved = System.getProperty(FIRST_LINE_TIMEOUT_PROPERTY);
        try {
            System.clearProperty(FIRST_LINE_TIMEOUT_PROPERTY);
            assertThat(firstLineTimeoutSeconds()).isEqualTo(DEFAULT_FIRST_LINE_TIMEOUT_SECONDS);

            System.setProperty(FIRST_LINE_TIMEOUT_PROPERTY, "120");
            assertThat(firstLineTimeoutSeconds()).as("受限 CI 可调高").isEqualTo(120);
        } finally {
            if (saved == null) {
                System.clearProperty(FIRST_LINE_TIMEOUT_PROPERTY);
            } else {
                System.setProperty(FIRST_LINE_TIMEOUT_PROPERTY, saved);
            }
        }
    }

    @Test
    @DisplayName("issue #38：非法超时值给出指名属性的错误，而不是裸 NumberFormatException")
    void invalidFirstLineTimeoutNamesTheProperty() {
        String saved = System.getProperty(FIRST_LINE_TIMEOUT_PROPERTY);
        try {
            System.setProperty(FIRST_LINE_TIMEOUT_PROPERTY, "abc");
            assertThatThrownBy(CloseReadConcurrencyTest::firstLineTimeoutSeconds)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining(FIRST_LINE_TIMEOUT_PROPERTY);

            System.setProperty(FIRST_LINE_TIMEOUT_PROPERTY, "0");
            assertThatThrownBy(CloseReadConcurrencyTest::firstLineTimeoutSeconds)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining(FIRST_LINE_TIMEOUT_PROPERTY);
        } finally {
            if (saved == null) {
                System.clearProperty(FIRST_LINE_TIMEOUT_PROPERTY);
            } else {
                System.setProperty(FIRST_LINE_TIMEOUT_PROPERTY, saved);
            }
        }
    }

    @Test
    @DisplayName("issue #38：超时消息能区分「环境慢」与「被测行为不成立」")
    void timeoutMessageDistinguishesEnvironmentFromBehaviour() throws IOException {
        Process alive = new ProcessBuilder(
                Paths.get(System.getProperty("java.home"), "bin", "java").toString(), "-version").start();
        try {
            String message = firstLineTimeoutMessage(7, alive);
            // 必须交代三件事：本次用的超时、子进程状态、以及「先怀疑环境」的判据与调高办法
            assertThat(message).contains("7 秒");
            assertThat(message).contains("alive=");
            assertThat(message).contains("exitCode=");
            assertThat(message).contains("优先怀疑环境慢");
            assertThat(message).contains(FIRST_LINE_TIMEOUT_PROPERTY);
        } finally {
            alive.destroyForcibly();
        }
    }
}
