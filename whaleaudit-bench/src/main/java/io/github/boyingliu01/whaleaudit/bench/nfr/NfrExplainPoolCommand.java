package io.github.boyingliu01.whaleaudit.bench.nfr;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;

import javax.management.MBeanServer;
import javax.management.ObjectName;
import java.lang.management.ManagementFactory;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * EXPLAIN 旁路占用的连接比例（R07 / A-EXPLAIN-POOL）。
 *
 * <p>采样线程按固定间隔读 Druid 的 {@code activeCount}：业务线程数是已知常量（--threads），
 * 超出业务并发的那部分只能来自旁路。判据是「旁路峰值 / 池上限 ≤ 10%」且负载停止后
 * 连接必须回落到 0。</p>
 */
final class NfrExplainPoolCommand {

    private static final int OPS = 3000;
    private static final long SAMPLE_MILLIS = 2L;
    private static final int IDLE_WAIT_MILLIS = 30000;
    private static final int IDLE_POLL_MILLIS = 50;
    private static final int SCHEMA_ROWS = 10000;
    private static final double MAX_SHARE = 0.10;
    private static final String[] COLUMNS = {"id", "order_no", "customer_id", "status", "amount", "created_at"};
    private static final int COLUMN_SHAPES = 63;
    private static final int PREDICATE_SHAPES = 16;
    private static final int SHAPES = COLUMN_SHAPES * PREDICATE_SHAPES;

    private NfrExplainPoolCommand() {
    }

    static int run(String[] args) throws Exception {
        NfrOptions options = NfrOptions.parse(args, 1);
        int threads = options.getInt("threads", 8);
        if (threads <= 0) {
            throw new IllegalArgumentException("threads 必须为正整数: " + threads);
        }
        options.override("explain", "true");
        options.override("explain-threshold", "1");
        options.override("explain-rate", "1000");
        NfrDb db = null;
        String dbVersion = "unknown";
        NfrOut.Case result;
        try {
            db = NfrDb.open(options, NfrDb.Mode.L2);
            dbVersion = db.databaseVersion();
            db.ensureSchema(SCHEMA_ROWS, false);
            warmup(db);
            // 基线必须在 warmup 之后取：预热本身会触发 EXPLAIN，放在前面会让"可观测"判据
            // 被预热产生的计数满足，正控制就证明不了负载期间真的执行过旁路。
            long sampledBefore = sampledExplains(db);
            Load load = runLoad(db, threads);
            result = judge(db, threads, load, sampledExplains(db) - sampledBefore);
        } finally {
            close(db);
        }
        NfrJson json = new NfrJson().beginObject()
                .field("kind", "explain-pool")
                .raw("env", NfrEnv.fingerprint(options, dbVersion).toString())
                .raw("scenarios", NfrOut.cases(java.util.Collections.singletonList(result)).toString())
                .objectStart("summary")
                .field("total", 1)
                .field("passed", result.passed ? 1 : 0)
                .field("allPassed", result.passed)
                .endObject()
                .endObject();
        NfrOut.write(options, json.toString());
        NfrConsole.print(json.toString());
        return result.passed ? 0 : 2;
    }

    private static NfrOut.Case judge(NfrDb db, int threads, Load load, long sampledDelta) {
        int capacity = db.maxActive();
        double share = share(load.maxActive, threads, capacity);
        boolean passed = withinBudget(load, threads, capacity, sampledDelta);
        NfrJson obs = new NfrJson().beginObject()
                .field("businessThreads", threads)
                .field("maxActive", load.maxActive)
                .field("maxActiveShareOfPool", capacity > 0 ? load.maxActive / (double) capacity : -1.0)
                .field("sidecarShare", share)
                .field("explainSampled", sampledDelta)
                .field("idleActiveAfterLoad", load.idleActive)
                .field("idleWaitMillis", load.idleWaitMillis)
                .field("poolCapacity", capacity)
                .field("operations", load.completed.get())
                .field("errors", load.errors.get())
                .field("timedOut", load.timedOut)
                .endObject();
        return new NfrOut.Case("A-EXPLAIN-POOL", "旁路占用的连接比例 ≤ 10% 且负载后归零", passed,
                detail(capacity, sampledDelta, passed), obs);
    }

    private static boolean withinBudget(Load load, int threads, int capacity, long sampledDelta) {
        // 容量读不到时占比没有分母；没有 EXPLAIN 执行记录时"0 条旁路连接"也没有证明力
        boolean observable = capacity > 0 && sampledDelta > 0;
        return observable && load.maxActive > 0
                && share(load.maxActive, threads, capacity) <= MAX_SHARE
                && load.idleActive == 0 && load.completed.get() == OPS
                && load.errors.get() == 0 && !load.timedOut;
    }

    private static String detail(int capacity, long sampledDelta, boolean passed) {
        if (capacity <= 0) {
            return "读不到连接池上限，占比无法计算，用例无效";
        }
        if (sampledDelta <= 0) {
            return "未观测到 EXPLAIN 执行，用例无效";
        }
        return passed ? "旁路连接占比在预算内，负载停止后池空闲为 0" : "占比超预算或负载后仍有占用";
    }

    /** 从 PlanMetrics MBean 读累计 EXPLAIN 执行次数；不可观测时返回 -1。 */
    private static long sampledExplains(NfrDb db) {
        try {
            MBeanServer server = ManagementFactory.getPlatformMBeanServer();
            ObjectName name = new ObjectName("whale.audit:type=PlanMetrics,ds="
                    + ObjectName.quote(db.dataSourceId()));
            Object value = server.getAttribute(name, "Sampled");
            return value instanceof Number ? ((Number) value).longValue() : -1L;
        } catch (Exception e) {
            return -1L;
        }
    }

    /** 旁路连接占比 = (峰值活跃 - 业务线程) / 池容量；分母是池上限而不是峰值，否则分母随旁路自身膨胀。 */
    private static double share(int peakActive, int threads, int poolCapacity) {
        int extra = Math.max(0, peakActive - threads);
        // 容量未知时返回最坏值：判据已经在 capacityKnown 上单独把关，这里不能再返回 0 伪装成「没超」
        return poolCapacity <= 0 ? 1.0 : extra / (double) poolCapacity;
    }

    private static Load runLoad(NfrDb db, int threads) throws InterruptedException {
        Load load = new Load();
        AtomicBoolean running = new AtomicBoolean(true);
        Thread sampler = new Thread(new Sampler(db, load, running), "nfr-explain-sampler");
        sampler.setDaemon(true);
        sampler.start();
        ExecutorService pool = Executors.newFixedThreadPool(threads); // NOPMD CloseResource shutdown + awaitTermination 在下方收尾
        CountDownLatch done = new CountDownLatch(threads);
        int base = OPS / threads;
        int remainder = OPS % threads;
        int idStart = 1;
        for (int i = 0; i < threads; i++) {
            int ops = base + (i < remainder ? 1 : 0);
            pool.execute(new Worker(db, idStart, ops, load, done));
            idStart += ops;
        }
        boolean finished = done.await(120, TimeUnit.SECONDS);
        running.set(false);
        pool.shutdown();
        boolean terminated = pool.awaitTermination(30, TimeUnit.SECONDS);
        load.timedOut = !finished || !terminated;
        long waitStart = System.currentTimeMillis();
        while (System.currentTimeMillis() - waitStart < IDLE_WAIT_MILLIS) {
            if (db.activeCount() == 0) {
                break;
            }
            Thread.sleep(IDLE_POLL_MILLIS);
        }
        load.idleWaitMillis = System.currentTimeMillis() - waitStart;
        load.idleActive = db.activeCount();
        return load;
    }

    private static void warmup(NfrDb db) throws SQLException {
        for (int i = 0; i < 200; i++) {
            query(db, i, 0);
        }
    }

    /**
     * 每条语句用不同的列组合/谓词数构成不同指纹，避免计划缓存把旁路压成一次 EXPLAIN；
     * 否则采样只能碰到一次 1–2ms 的窗口，测出的 0% 是采样概率，不是真实占用。
     *
     * <p>这里必须把数值写进 SQL 文本、不能用占位符：EXPLAIN 旁路会把原 SQL 前缀拼成
     * {@code EXPLAIN ...} 后直接执行，未绑定的 {@code ?} 会被数据库判为语法错误，
     * 池占用测量就失效了。拼接项只有循环生成的 int 与常量列名，无外部输入。</p>
     */
    @SuppressFBWarnings(value = "SQL_INJECTION_JDBC",
            justification = "拼接项仅为循环生成的 int 与常量列名，无外部字符串；EXPLAIN 旁路要求 SQL 文本自带字面量")
    private static void query(NfrDb db, int id, int shape) throws SQLException {
        StringBuilder sql = new StringBuilder("SELECT ");
        int mask = shape % COLUMN_SHAPES + 1;
        boolean first = true;
        for (int i = 0; i < COLUMNS.length; i++) {
            if ((mask & (1 << i)) == 0) {
                continue;
            }
            if (!first) {
                sql.append(", ");
            }
            sql.append(COLUMNS[i]);
            first = false;
        }
        sql.append(" FROM ").append(NfrDb.TABLE).append(" WHERE id = ").append(id);
        int predicates = shape / COLUMN_SHAPES;
        for (int i = 0; i < predicates; i++) {
            sql.append(" AND status = ").append(i);
        }
        try (Connection connection = db.dataSource().getConnection();
             Statement statement = connection.createStatement()) {
            statement.executeQuery(sql.toString());
        }
    }

    private static void close(NfrDb db) {
        if (db != null) {
            db.close();
        }
    }

    /** 采样与计数容器。 */
    private static final class Load {
        final AtomicInteger completed = new AtomicInteger();
        final AtomicInteger errors = new AtomicInteger();
        volatile int maxActive;
        volatile int idleActive = -1;
        volatile long idleWaitMillis;
        volatile boolean timedOut;
    }

    private static final class Sampler implements Runnable {
        private final NfrDb db;
        private final Load load;
        private final AtomicBoolean running;

        Sampler(NfrDb db, Load load, AtomicBoolean running) {
            this.db = db;
            this.load = load;
            this.running = running;
        }

        @Override
        public void run() {
            while (running.get()) {
                int active = db.activeCount();
                if (active > load.maxActive) {
                    load.maxActive = active;
                }
                try {
                    Thread.sleep(SAMPLE_MILLIS);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }
    }

    private static final class Worker implements Runnable {
        private final NfrDb db;
        private final int idStart;
        private final int ops;
        private final Load load;
        private final CountDownLatch done;

        Worker(NfrDb db, int idStart, int ops, Load load, CountDownLatch done) {
            this.db = db;
            this.idStart = idStart;
            this.ops = ops;
            this.load = load;
            this.done = done;
        }

        @Override
        public void run() {
            try {
                for (int i = 0; i < ops; i++) {
                    int id = idStart + i;
                    query(db, id, id % SHAPES);
                    load.completed.incrementAndGet();
                }
            } catch (SQLException | RuntimeException e) {
                load.errors.incrementAndGet();
            } finally {
                done.countDown();
            }
        }
    }
}
