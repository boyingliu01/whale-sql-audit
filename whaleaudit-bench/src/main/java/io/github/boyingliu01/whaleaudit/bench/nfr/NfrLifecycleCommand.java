package io.github.boyingliu01.whaleaudit.bench.nfr;

import javax.management.ObjectName;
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
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 资源生命周期（NFR-03 的 Phase B 部分）：反复启用/关闭连接池后，
 * 线程与 MBean 必须回到基线，连接池不得残留；destroy 必须秒级完成。
 * 72h 浸泡属于 Phase C，本命令只做「可重复启停 + 短稳态」证据。
 */
final class NfrLifecycleCommand {

    private NfrLifecycleCommand() {
    }

    static int run(String[] args) throws Exception {
        NfrOptions options = NfrOptions.parse(args, 1);
        options.override("threads", "2");
        System.clearProperty("whale.audit.config.path");

        int cycles = options.getInt("cycles", 10);
        int steadySeconds = options.getInt("steady", 30);

        Counts counts = new Counts();
        counts.threadsBefore = whaleThreads();
        counts.mbeansBefore = auditMBeans();
        String dbVersion = prepareSchema(options);
        List<Long> destroyMillis = new ArrayList<Long>();
        List<Integer> threadsDuring = new ArrayList<Integer>();
        List<Integer> mbeansDuring = new ArrayList<Integer>();

        NfrDb db = null;
        try {
            for (int i = 0; i < cycles; i++) {
                db = NfrDb.open(options, NfrDb.Mode.L2);
                if (!ensureFaultTableAndQuery(db)) {
                    counts.queryFailures++;
                }
                threadsDuring.add(whaleThreads());
                mbeansDuring.add(auditMBeans());
                long start = System.nanoTime();
                db.close();
                destroyMillis.add((System.nanoTime() - start) / 1_000_000L);
                db = null;
            }

            counts.threadsAfterCycles = whaleThreads();
            counts.mbeansAfterCycles = auditMBeans();

            List<Integer> steadyThreads = steadyLoad(options, steadySeconds,
                    threadsDuring, mbeansDuring);
            counts.threadsAfterSteady = whaleThreads();
            counts.mbeansAfterSteady = auditMBeans();
            counts.steadyMinThreads = steadyThreads.get(0);
            counts.steadyMaxThreads = steadyThreads.get(1);
            counts.measureDestroy(destroyMillis);

            NfrJson json = report(counts, options, dbVersion, cycles, steadySeconds,
                    steadyMBeans(mbeansDuring));
            write(options, json.toString());
            NfrConsole.print(json.toString());
            return counts.passed() ? 0 : 2;
        } finally {
            if (db != null) {
                db.close();
            }
        }
    }

    /** 观察结果 -> 证据 JSON。字段与历史归档逐字一致，判定逻辑集中在 {@link Counts}。 */
    private static NfrJson report(Counts counts, NfrOptions options, String dbVersion,
                                  int cycles, int steadySeconds, int maxMbeansDuringSteady) {
        return new NfrJson().beginObject()
                .field("kind", "resource-lifecycle")
                .raw("env", NfrEnv.fingerprint(options, dbVersion).toString())
                .objectStart("config")
                .field("cycles", cycles)
                .field("steadySeconds", steadySeconds)
                .endObject()
                .objectStart("observations")
                .field("threadsBefore", counts.threadsBefore)
                .field("threadsAfterCycles", counts.threadsAfterCycles)
                .field("threadsAfterSteady", counts.threadsAfterSteady)
                .field("mbeansBefore", counts.mbeansBefore)
                .field("mbeansAfterCycles", counts.mbeansAfterCycles)
                .field("mbeansAfterSteady", counts.mbeansAfterSteady)
                .field("maxThreadsDuringSteady", counts.steadyMaxThreads)
                .field("minThreadsDuringSteady", counts.steadyMinThreads)
                .field("maxMbeansDuringSteady", maxMbeansDuringSteady)
                .field("destroyMillisMax", counts.maxDestroyMillis)
                .field("destroyMillisAvg", counts.avgDestroyMillis)
                .field("queryFailures", counts.queryFailures)
                .endObject()
                .raw("invariants", new NfrJson().beginObject()
                        .field("threadsReturnToBaseline", counts.threadsReturnToBaseline())
                        .field("mbeansReturnToBaseline", counts.mbeansReturnToBaseline())
                        .field("destroyUnder1s", counts.maxDestroyMillis < 1000L)
                        .field("noThreadGrowthInSteady", counts.steadyThreadGrowth() <= 2)
                        .endObject().toString())
                .field("passed", counts.passed())
                .endObject();
    }

    private static List<Integer> steadyLoad(NfrOptions options, int seconds,
                                            List<Integer> threadsDuring, List<Integer> mbeansDuring)
            throws Exception {
        NfrDb db = NfrDb.open(options, NfrDb.Mode.L2);
        int minThreads = Integer.MAX_VALUE;
        int maxThreads = 0;
        int minMbeans = Integer.MAX_VALUE;
        int maxMbeans = 0;
        CountDownLatch stop = new CountDownLatch(1);
        List<Thread> workers = new ArrayList<Thread>();
        try {
            for (int i = 0; i < 2; i++) {
                Thread worker = new Thread(() -> {
                    try (Connection c = db.dataSource().getConnection();
                         Statement st = c.createStatement()) {
                        while (stop.getCount() > 0) {
                            try (ResultSet rs = st.executeQuery(
                                    "SELECT id FROM nfr_orders WHERE id = 1")) {
                                rs.next();
                            }
                            Thread.sleep(10L);
                        }
                    } catch (SQLException | InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }, "nfr-steady-" + i);
                worker.setDaemon(true);
                worker.start();
                workers.add(worker);
            }
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
            while (System.nanoTime() < deadline) {
                int threads = whaleThreads();
                int mbeans = auditMBeans();
                minThreads = Math.min(minThreads, threads);
                maxThreads = Math.max(maxThreads, threads);
                minMbeans = Math.min(minMbeans, mbeans);
                maxMbeans = Math.max(maxMbeans, mbeans);
                threadsDuring.add(threads);
                mbeansDuring.add(mbeans);
                Thread.sleep(5000L);
            }
        } finally {
            stop.countDown();
            for (Thread worker : workers) {
                worker.join(2000L);
            }
            db.close();
        }
        List<Integer> range = new ArrayList<Integer>();
        range.add(minThreads == Integer.MAX_VALUE ? 0 : minThreads);
        range.add(maxThreads);
        range.add(maxMbeans);
        range.add(minMbeans == Integer.MAX_VALUE ? 0 : minMbeans);
        return range;
    }

    private static int steadyMBeans(List<Integer> values) {
        int max = 0;
        for (Integer value : values) {
            max = Math.max(max, value);
        }
        return max;
    }

    private static boolean ensureFaultTableAndQuery(NfrDb db) throws SQLException {
        db.ensureFaultTable();
        return scalarEquals(db, "SELECT flag FROM nfr_fault WHERE id = 1", 0L);
    }

    private static boolean scalarEquals(NfrDb db, String sql, long expected) throws SQLException {
        try (Connection c = db.dataSource().getConnection();
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            return rs.next() && rs.getLong(1) == expected;
        }
    }

    private static int whaleThreads() {
        int count = 0;
        for (Thread thread : Thread.getAllStackTraces().keySet()) {
            if (thread.getName().startsWith("whale-")) {
                count++;
            }
        }
        return count;
    }

    private static int auditMBeans() {
        try {
            return ManagementFactory.getPlatformMBeanServer()
                    .queryNames(new ObjectName("whale.audit:*"), null).size();
        } catch (Exception e) {
            return -1;
        }
    }

    private static String prepareSchema(NfrOptions options) {
        NfrDb db = null;
        try {
            db = NfrDb.open(options, NfrDb.Mode.BASELINE);
            db.ensureSchema(options.getInt("rows", NfrDb.DEFAULT_ROWS), false);
            db.ensureFaultTable();
            return db.databaseVersion();
        } catch (SQLException e) {
            throw new IllegalStateException("准备压测表失败", e);
        } finally {
            if (db != null) {
                db.close();
            }
        }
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

    /**
     * 一次跑批观察到的全部计数。
     *
     * <p>判定与序列化都从这一份取：原实现把同一组差值在 {@code passed} 与
     * {@code invariants} 两处各算一遍，两处一旦改写就会互相矛盾，而证据 JSON
     * 只看后者、退出码只看前者。</p>
     */
    private static final class Counts {
        private int threadsBefore;
        private int mbeansBefore;
        private int threadsAfterCycles;
        private int mbeansAfterCycles;
        private int threadsAfterSteady;
        private int mbeansAfterSteady;
        private int steadyMinThreads;
        private int steadyMaxThreads;
        private long maxDestroyMillis;
        private long avgDestroyMillis;
        private int queryFailures;

        void measureDestroy(List<Long> millis) {
            long max = 0L;
            long sum = 0L;
            for (Long value : millis) {
                max = Math.max(max, value);
                sum += value;
            }
            maxDestroyMillis = max;
            avgDestroyMillis = millis.isEmpty() ? 0L : sum / millis.size();
        }

        boolean threadsReturnToBaseline() {
            return threadsAfterSteady - threadsBefore == 0;
        }

        boolean mbeansReturnToBaseline() {
            return mbeansAfterSteady - mbeansBefore == 0;
        }

        int steadyThreadGrowth() {
            return steadyMaxThreads - steadyMinThreads;
        }

        boolean passed() {
            return queryFailures == 0
                    && threadsAfterCycles - threadsBefore == 0
                    && mbeansAfterCycles - mbeansBefore == 0
                    && threadsReturnToBaseline()
                    && mbeansReturnToBaseline()
                    && maxDestroyMillis < 1000L
                    && steadyThreadGrowth() <= 2;
        }
    }
}
