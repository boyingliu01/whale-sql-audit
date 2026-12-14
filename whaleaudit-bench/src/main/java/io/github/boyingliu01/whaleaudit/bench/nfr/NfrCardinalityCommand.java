package io.github.boyingliu01.whaleaudit.bench.nfr;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;

import javax.management.MBeanServer;
import javax.management.ObjectName;
import java.lang.management.ManagementFactory;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Collections;

/**
 * 高基数 SQL 下的缓存淘汰与内存抖动（R04）。
 *
 * <p>用 N 个互不相同的模板把结论缓存撑过上限，再看三件事：淘汰计数是否按容量工作、
 * 堆增量是否有界、以及命中路径的耗时是否稳定。模板靠表别名区分——
 * 别名是指纹的一部分，而字面量会被参数化，拿不到「不同模板」。</p>
 */
final class NfrCardinalityCommand {

    private static final int TEMPLATES = 20000;
    private static final int REPEATS = 2000;
    private static final int WARMUP = 100;
    private static final int CACHE_MAX = 1000;
    private static final long HEAP_BUDGET_BYTES = 64L * 1024L * 1024L;
    private static final int SCHEMA_ROWS = 200;

    private NfrCardinalityCommand() {
    }

    static int run(String[] args) throws Exception {
        NfrOptions options = NfrOptions.parse(args, 1);
        options.override("threads", "1");
        options.override("cache-max", String.valueOf(CACHE_MAX));
        NfrDb db = null;
        String dbVersion = "unknown";
        NfrOut.Case result;
        try {
            db = NfrDb.open(options, NfrDb.Mode.L2);
            dbVersion = db.databaseVersion();
            db.ensureSchema(SCHEMA_ROWS, false);
            long heapBefore = usedHeap();
            long scanNanos = distinctScan(db);
            long hitNanos = repeatedHits(db);
            long heapAfter = usedHeap();
            result = judge(db, heapAfter - heapBefore, scanNanos, hitNanos);
        } finally {
            close(db);
        }
        NfrJson json = new NfrJson().beginObject()
                .field("kind", "cache-cardinality")
                .raw("env", NfrEnv.fingerprint(options, dbVersion).toString())
                .raw("scenarios", NfrOut.cases(Collections.singletonList(result)).toString())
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

    private static NfrOut.Case judge(NfrDb db, long heapDelta, long scanNanos, long hitNanos) {
        long evictions = attribute(db.dataSourceId(), "CacheEvictions");
        long misses = attribute(db.dataSourceId(), "CacheMisses");
        long hits = attribute(db.dataSourceId(), "CacheHits");
        long errors = attribute(db.dataSourceId(), "InternalErrorCount");
        // 每个不同模板首次出现必然是 miss；缓存上限 CACHE_MAX 之外的模板只能靠淘汰腾位置。
        long expectedMisses = TEMPLATES;
        long expectedEvictions = (long) TEMPLATES - CACHE_MAX;
        long expectedHits = REPEATS - 1L; // 洪水后重复语句首次回填是 miss，其余走命中
        boolean cacheObserved = misses >= expectedMisses && hits >= expectedHits;
        boolean evicted = evictions >= expectedEvictions;
        boolean passed = cacheObserved && evicted && errors == 0 && heapDelta < HEAP_BUDGET_BYTES;
        NfrJson obs = new NfrJson().beginObject()
                .field("templates", TEMPLATES)
                .field("cacheMaxEntries", CACHE_MAX)
                .field("cacheMisses", misses)
                .field("expectedMisses", expectedMisses)
                .field("cacheHits", hits)
                .field("expectedHits", expectedHits)
                .field("cacheEvictions", evictions)
                .field("expectedEvictions", expectedEvictions)
                .field("internalErrors", errors)
                .field("heapDeltaBytes", heapDelta)
                .field("distinctScanAvgUs", scanNanos / 1000.0 / TEMPLATES)
                .field("hitAvgUs", hitNanos / 1000.0 / REPEATS)
                .endObject();
        return new NfrOut.Case("R04/cardinality", "淘汰生效、堆增量有界、无内部异常", passed,
                !cacheObserved ? "缓存计数没达到模板基数（淘汰或命中路径未按预期工作）"
                        : !evicted ? "淘汰次数低于理论上限差，缓存可能未按上限工作"
                                : passed ? "缓存按上限淘汰，堆增量在预算内"
                                        : "堆超预算或有内部异常", obs);
    }

    private static long distinctScan(NfrDb db) throws SQLException {
        long start = System.nanoTime();
        for (int i = 0; i < TEMPLATES; i++) {
            execute(db, "SELECT id FROM " + NfrDb.TABLE + " t" + i + " WHERE id = " + (i + 1));
        }
        return System.nanoTime() - start;
    }

    private static long repeatedHits(NfrDb db) throws SQLException {
        String sql = "SELECT id FROM " + NfrDb.TABLE + " WHERE id = 1";
        for (int i = 0; i < WARMUP; i++) {
            execute(db, sql);
        }
        long start = System.nanoTime();
        for (int i = 0; i < REPEATS; i++) {
            execute(db, sql);
        }
        return System.nanoTime() - start;
    }

    private static void execute(NfrDb db, String sql) throws SQLException {
        try (Connection connection = db.dataSource().getConnection();
             Statement statement = connection.createStatement()) {
            statement.executeQuery(sql);
        }
    }

    private static long attribute(String dsId, String name) {
        MBeanServer server = ManagementFactory.getPlatformMBeanServer();
        try {
            ObjectName objectName = new ObjectName("whale.audit:type=Metrics,ds=" + ObjectName.quote(dsId));
            Object value = server.getAttribute(objectName, name);
            return value instanceof Number ? ((Number) value).longValue() : -1L;
        } catch (Exception e) {
            return -1L;
        }
    }

    @SuppressFBWarnings(value = "DM_GC", justification = "堆基线必须先回收再采样，属基准测量的刻意行为")
    private static long usedHeap() {
        Runtime runtime = Runtime.getRuntime();
        System.gc(); // NOPMD DoNotCallGarbageCollectionExplicitly 基准测量需先回收再取基线
        return runtime.totalMemory() - runtime.freeMemory();
    }

    private static void close(NfrDb db) {
        if (db != null) {
            db.close();
        }
    }
}
