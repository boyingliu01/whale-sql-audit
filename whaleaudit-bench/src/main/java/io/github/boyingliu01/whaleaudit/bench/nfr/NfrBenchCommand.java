package io.github.boyingliu01.whaleaudit.bench.nfr;

import com.sun.management.OperatingSystemMXBean;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;

/**
 * 真库 A/B 开环压测。
 *
 * <p>协议见 {@code docs/nfr/nfr-budgets.yaml} 的 methodology：同机、随机顺序、3 轮中位数、
 * 开环恒定速率、HdrHistogram 记录「计划发起时刻 → 完成时刻」的延迟。
 * 每轮输出独立 JSON，由报告侧汇总，避免在本命令内做统计而掩盖单轮漂移。</p>
 */
final class NfrBenchCommand {

    /**
     * 一轮负载的全部参数。
     *
     * <p>2026-12-02：原先 work() 收 8 个位置参数（db, worker, threads, rate, seconds,
     * seed, rows, stats），调用处只能靠顺序对齐，改一个参数就得改所有调用点。
     * 收成一个对象后，work 只剩 (db, worker, load, stats)。
     */
    /** 一次测量阶段的全部产物，供报告与退出判定共用。 */
    static final class Sampling {
        final NfrStats overall;
        final NfrStats[] perOp;
        final NfrDb.AuditSnapshot before;
        final NfrDb.AuditSnapshot after;
        final NfrDb.PoolSnapshot pool;
        final long cpuDelta;

        Sampling(NfrStats overall, NfrStats[] perOp, NfrDb.AuditSnapshot before,
                 NfrDb.AuditSnapshot after, NfrDb.PoolSnapshot pool, long cpuDelta) {
            this.overall = overall;
            this.perOp = perOp;
            this.before = before;
            this.after = after;
            this.pool = pool;
            this.cpuDelta = cpuDelta;
        }
    }

    /** 本轮的运行参数（从 NfrOptions 解析一次，避免在 run 里反复读键）。 */
    static final class Config {
        final int rows;
        final int threads;
        final double rate;
        final int warmupSeconds;
        final int durationSeconds;
        final long seed;
        final long rttMillis;

        private Config(int rows, int threads, double rate, int warmupSeconds,
                       int durationSeconds, long seed, long rttMillis) {
            this.rows = rows;
            this.threads = threads;
            this.rate = rate;
            this.warmupSeconds = warmupSeconds;
            this.durationSeconds = durationSeconds;
            this.seed = seed;
            this.rttMillis = rttMillis;
        }

        static Config from(NfrOptions options) {
            return new Config(
                    options.getInt("rows", NfrDb.DEFAULT_ROWS),
                    options.getInt("threads", 8),
                    options.getDouble("rate", 200.0),
                    options.getInt("warmup", 60),
                    options.getInt("duration", 30),
                    options.getLong("seed", 20261102L),
                    options.getLong("rtt-ms", 0L));
        }
    }

    static final class Load {
        final int threads;
        final double rate;
        final int seconds;
        final long seed;
        final int rows;

        Load(int threads, double rate, int seconds, long seed, int rows) {
            this.threads = threads;
            this.rate = rate;
            this.seconds = seconds;
            this.seed = seed;
            this.rows = rows;
        }
    }

    private static final long LATE_THRESHOLD_NANOS = 1_000_000L;
    /**
     * 最后 200µs 自旋：Linux 的 parkNanos 精度足够，自旋只负责抹掉最后一点调度抖动；
     * 取值过大会把 CPU 增量算进被测进程，污染 L2-CPU-DELTA。
     */
    private static final long SPIN_THRESHOLD_NANOS = 200_000L;

    private NfrBenchCommand() {
    }

    static int run(String[] args) throws Exception {
        NfrOptions options = NfrOptions.parse(args, 1);
        NfrDb.Mode mode = parseMode(options.get("mode", "baseline"));
        Config cfg = Config.from(options);
        applyWorstCaseDefaults(options);

        NfrProxy proxy = null;
        NfrDb db = null;
        try {
            proxy = startProxyIfNeeded(options, cfg);
            db = NfrDb.open(options, mode);
            db.ensureSchema(cfg.rows, options.has("reset"));

            // 预热既让 JIT/连接池稳定，也让审计缓存进入稳态；不计入结果。
            runPhase(db, new Load(cfg.threads, cfg.rate, cfg.warmupSeconds, cfg.seed, cfg.rows), null);

            Sampling sampling = measure(db, cfg);
            NfrStats[] perOp = sampling.perOp;
            NfrStats overall = sampling.overall;

            NfrJson json = buildReport(options, cfg, mode, db, sampling);
            write(options, json.toString());
            NfrConsole.print(json.toString());
            return exitCode(overall, sampling.before, sampling.after, mode, sampling.pool);
        } finally {
            if (db != null) {
                db.close();
            }
            if (proxy != null) {
                proxy.close();
            }
        }
    }

    /** 测量阶段：预热后的正式一轮，记录审计快照、池快照与 CPU 增量。 */
    private static Sampling measure(NfrDb db, Config cfg) throws InterruptedException {
        NfrDb.AuditSnapshot before = db.auditSnapshot();
        NfrStats[] perOp = newStats(NfrWorkload.size());
        NfrStats overall = new NfrStats();
        overall.start();
        long cpuStart = processCpuNanos();
        runPhase(db, new Load(cfg.threads, cfg.rate, cfg.durationSeconds, cfg.seed + 1L, cfg.rows),
                new PhaseStats(overall, perOp));
        long cpuDelta = processCpuNanos() - cpuStart;
        return new Sampling(overall, perOp, before, db.auditSnapshot(), db.poolSnapshot(), cpuDelta);
    }

    /** 默认按「每次调用新建 PreparedStatement」的最坏形态测量：缓存命中会跳过 Filter 链。 */
    private static void applyWorstCaseDefaults(NfrOptions options) {
        if (!options.has("pool-ps")) {
            options.override("pool-ps", "false");
        }
    }

    /** 有 rtt-ms 时插一层延迟代理，并把 host/port 指过去。 */
    private static NfrProxy startProxyIfNeeded(NfrOptions options, Config cfg) throws IOException {
        if (cfg.rttMillis <= 0) {
            return null;
        }
        NfrProxy proxy = NfrProxy.start(options.get("host", NfrOptions.LOOPBACK),
                options.getInt("port", "mysql".equals(options.require("db")) ? 3308 : 5438),
                cfg.rttMillis);
        options.override("host", NfrOptions.LOOPBACK);
        options.override("port", String.valueOf(proxy.port()));
        return proxy;
    }

    /** 建好并启动每操作统计桶。 */
    private static NfrStats[] newStats(int size) {
        NfrStats[] perOp = new NfrStats[size];
        for (int i = 0; i < perOp.length; i++) {
            perOp[i] = new NfrStats();
            perOp[i].start();
        }
        return perOp;
    }

    /** 证据 JSON：字段与历史归档逐字一致。 */
    private static NfrJson buildReport(NfrOptions options, Config cfg, NfrDb.Mode mode, NfrDb db,
                                       Sampling sampling) {
        NfrJson json = new NfrJson().beginObject()
                .field("kind", "l2-ab")
                .field("mode", mode.name().toLowerCase())
                .raw("env", NfrEnv.fingerprint(options, db.databaseVersion()).toString())
                .objectStart("config")
                .field("threads", cfg.threads)
                .field("rateOpsPerSec", cfg.rate)
                .field("warmupSeconds", cfg.warmupSeconds)
                .field("durationSeconds", cfg.durationSeconds)
                .field("rows", cfg.rows)
                .field("seed", cfg.seed)
                .field("injectedRttMs", cfg.rttMillis)
                .field("poolMax", db.maxActive())
                .field("poolInitial", Math.min(options.getInt("pool-initial", cfg.threads), db.maxActive()))
                .field("poolWaitMs", options.getLong("pool-wait-ms", 10000L))
                .endObject()
                .raw("result", sampling.overall.toJson().toString())
                .objectStart("ops");
        for (int i = 0; i < sampling.perOp.length; i++) {
            json.raw(NfrWorkload.NAMES[i], sampling.perOp[i].toJson().toString());
        }
        json.endObject();
        json.raw("audit", auditJson(sampling.before, sampling.after, sampling.overall, mode).toString());
        json.raw("pool", poolJson(sampling.pool).toString());
        json.raw("cpu", cpuJson(sampling.cpuDelta, sampling.overall).toString());
        json.endObject();
        return json;
    }

    private static void runPhase(NfrDb db, Load load, PhaseStats stats) throws InterruptedException {
        final int threads = load.threads;
        final int seconds = load.seconds;
        if (seconds <= 0) {
            return;
        }
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        AtomicReference<Throwable> workerError = new AtomicReference<Throwable>();
        for (int i = 0; i < threads; i++) {
            final int worker = i;
            Thread thread = new Thread(() -> {
                try {
                    start.await();
                    work(db, worker, load, stats);
                } catch (Throwable t) { // NOPMD AvoidCatchingThrowable 工作线程异常必须回传主线程，否则会静默少一条并发
                    workerError.compareAndSet(null, t);
                } finally {
                    done.countDown();
                }
            }, "nfr-load-" + worker);
            thread.setDaemon(true);
            thread.start();
        }
        start.countDown();
        done.await();
        if (workerError.get() != null) {
            throw new IllegalStateException("压测线程失败", workerError.get());
        }
    }

    // 固定 seed 的 Random：同一 seed 下每轮取到的语句序列逐字节相同，A/B 才可归因于
    // 组件而不是负载漂移；这里要的是可复现，不是密码学随机。
    @SuppressFBWarnings(value = "PREDICTABLE_RANDOM", justification = "负载序列需可复现，seed 由 --seed 显式给定")
    private static void work(NfrDb db, int worker, Load load, PhaseStats stats) throws SQLException {
        final int threads = load.threads;
        final double rate = load.rate;
        final int seconds = load.seconds;
        final long seed = load.seed;
        final int rows = load.rows;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        double intervalNanos = rate > 0 ? 1_000_000_000.0 * threads / rate : 0.0;
        Random random = new Random(seed + worker);
        try (Connection connection = db.dataSource().getConnection();
             Statement statement = connection.createStatement()) {
            long next = System.nanoTime();
            int iteration = 0;
            boolean paced = intervalNanos > 0;
            while (System.nanoTime() < deadline) {
                long intended = awaitTurn(paced, next, intervalNanos);
                if (paced) {
                    next += (long) intervalNanos;
                }
                int op = (iteration + worker) % NfrWorkload.size();
                boolean late = paced && System.nanoTime() - intended > LATE_THRESHOLD_NANOS;
                runOnce(statement, op, rows, random, intended, late, stats);
                iteration++;
            }
        }
    }

    /**
     * 等到本轮该发的时刻，返回「应到时刻」用于算延迟。
     *
     * <p>不设速率时按闭环饱和跑：没有应到时刻，延迟从真实发起处计，
     * 否则 intended 停在起点会让 p99 等于整个测量窗口。</p>
     */
    private static long awaitTurn(boolean paced, long next, double intervalNanos) {
        if (!paced) {
            return System.nanoTime();
        }
        long wait = next - System.nanoTime();
        if (wait > SPIN_THRESHOLD_NANOS) {
            LockSupport.parkNanos(wait - SPIN_THRESHOLD_NANOS);
        }
        while (System.nanoTime() < next) {
            Thread.yield();
        }
        return next;
    }

    /** 执行一次压测语句并记账；单次失败只记失败数，不中断本轮。 */
    private static void runOnce(Statement statement, int op, int rows, Random random,
                                long intended, boolean late, PhaseStats stats) {
        try {
            execute(statement, NfrWorkload.render(op, rows, random), op);
            if (stats != null) {
                long latency = System.nanoTime() - intended;
                stats.overall.record(latency, late);
                stats.perOp[op].record(latency, late);
            }
        } catch (SQLException e) {
            if (stats != null) {
                stats.overall.recordFailure();
            }
        }
    }

    // sql 全部来自 NfrWorkload 的内置语句模板，唯一的外部输入是 --rows/--seed 这类数值；
    // 用 Statement 而非 PreparedStatement 是刻意的：默认不缓存 ps 才能测到每语句过 Filter 链的开销。
    @SuppressFBWarnings(value = "SQL_INJECTION_JDBC", justification = "语句为内置压测模板，无外部字符串进入 SQL")
    private static void execute(Statement statement, String sql, int op) throws SQLException {
        if (NfrWorkload.isUpdate(op)) {
            statement.executeUpdate(sql);
            return;
        }
        try (ResultSet resultSet = statement.executeQuery(sql)) {
            while (resultSet.next()) {
                resultSet.getLong(1);
            }
        }
    }

    private static NfrJson auditJson(NfrDb.AuditSnapshot before, NfrDb.AuditSnapshot after,
                                     NfrStats stats, NfrDb.Mode mode) {
        long evaluations = after.evaluations - before.evaluations;
        long blocked = after.blocked - before.blocked;
        long shadow = after.shadow - before.shadow;
        long internalErrors = after.internalErrors - before.internalErrors;
        return new NfrJson().beginObject()
                .field("auditEnabled", mode != NfrDb.Mode.BASELINE)
                .field("evaluationsBefore", before.evaluations)
                .field("evaluationsAfter", after.evaluations)
                .field("evaluationsDelta", evaluations)
                .field("blockedDelta", blocked)
                .field("shadowDelta", shadow)
                .field("internalErrorsDelta", internalErrors)
                .field("allEvaluated", mode == NfrDb.Mode.BASELINE || evaluations >= stats.completed())
                .field("noBlock", blocked == 0L)
                .field("noInternalError", internalErrors == 0L)
                .endObject();
    }

    private static NfrJson poolJson(NfrDb.PoolSnapshot pool) {
        return new NfrJson().beginObject()
                .field("active", pool.active)
                .field("pooling", pool.pooling)
                .field("maxActive", pool.maxActive)
                .field("waitingThreads", pool.waiting)
                .field("connectCount", pool.connectCount)
                .field("recycleCount", pool.recycleCount)
                .field("drained", pool.drained())
                .endObject();
    }

    private static NfrJson cpuJson(long cpuDeltaNanos, NfrStats stats) {
        double elapsedSeconds = stats.elapsedMillis() / 1000.0;
        double cpuSeconds = cpuDeltaNanos / 1_000_000_000.0;
        double cores = elapsedSeconds > 0 ? cpuSeconds / elapsedSeconds : 0.0;
        double microsPerOp = stats.completed() > 0
                ? cpuDeltaNanos / 1000.0 / stats.completed() : 0.0;
        return new NfrJson().beginObject()
                .field("cpuAvailable", cpuDeltaNanos > 0)
                .field("processCpuSeconds", cpuSeconds)
                .field("avgCoresUsed", cores)
                .field("cpuMicrosPerOp", microsPerOp)
                .endObject();
    }

    private static boolean invariantsHold(NfrDb.AuditSnapshot before, NfrDb.AuditSnapshot after,
                                          NfrStats stats, NfrDb.Mode mode) {
        if (mode == NfrDb.Mode.BASELINE) {
            return true;
        }
        // JMX 读取失败（-1）时无法证明「确实审计过」，按证据缺失作废，而不是当成 0 通过。
        if (before.evaluations < 0 || after.evaluations < 0
                || before.blocked < 0 || after.blocked < 0
                || before.internalErrors < 0 || after.internalErrors < 0) {
            return false;
        }
        return after.evaluations - before.evaluations >= stats.completed()
                && after.blocked - before.blocked == 0L
                && after.internalErrors - before.internalErrors == 0L;
    }

    /**
     * 跑批的进程退出码：0 只有三条判据同时成立才给——无失败请求、审计不变量成立、
     * 压测结束后连接池已排空。写进退出码而不是只写进 JSON，是为了让跑批脚本
     * 不可能把「泄漏了连接的一轮」当成成功证据归档。
     */
    private static int exitCode(NfrStats overall, NfrDb.AuditSnapshot before,
                                NfrDb.AuditSnapshot after, NfrDb.Mode mode,
                                NfrDb.PoolSnapshot pool) {
        return overall.failures() == 0
                && invariantsHold(before, after, overall, mode)
                && pool.drained() ? 0 : 2;
    }

    private static long processCpuNanos() {
        java.lang.management.OperatingSystemMXBean bean = ManagementFactory.getOperatingSystemMXBean();
        return bean instanceof OperatingSystemMXBean
                ? ((OperatingSystemMXBean) bean).getProcessCpuTime() : 0L;
    }

    private static NfrDb.Mode parseMode(String raw) {
        String value = raw.toLowerCase();
        if ("baseline".equals(value)) {
            return NfrDb.Mode.BASELINE;
        }
        if ("l2".equals(value)) {
            return NfrDb.Mode.L2;
        }
        if ("a".equals(value)) {
            return NfrDb.Mode.A;
        }
        throw new IllegalArgumentException("--mode 只支持 baseline/l2/a，收到: " + raw);
    }

    private static void write(NfrOptions options, String json) throws IOException {
        String out = options.get("out", "");
        if (out.isEmpty()) {
            return;
        }
        Path path = Paths.get(out);
        if (path.getParent() != null) {
            Files.createDirectories(path.getParent());
        }
        Files.write(path, json.getBytes(Charset.forName("UTF-8")));
    }

    /** 测量阶段的可选记录目标；为 null 表示预热，不计入结果。 */
    private static final class PhaseStats {
        final NfrStats overall;
        final NfrStats[] perOp;

        PhaseStats(NfrStats overall, NfrStats[] perOp) {
            this.overall = overall;
            this.perOp = perOp;
        }
    }
}
