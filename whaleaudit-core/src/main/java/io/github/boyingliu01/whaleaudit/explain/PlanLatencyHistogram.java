package io.github.boyingliu01.whaleaudit.explain;

import java.util.concurrent.atomic.AtomicLong;

/**
 * EXPLAIN 采集耗时的有界直方图（{@link PlanMetrics} 的延迟子视图）。
 *
 * <h3>一、为什么要单独成类</h3>
 * <p>「计数」与「分布」是两件事：前者是十六个独立的 {@code AtomicLong}，
 * 后者是一组桶 + 三个聚合量（count / sum / last）外加 P95 的插值规则。
 * 把它们挤进同一个类会让 {@code PlanMetrics} 同时负责"记什么"和"怎么算分位数"，
 * 两种变更理由（新增指标 / 改分位数口径）因此耦合在一起。拆出来后：
 * <ul>
 *   <li>MBean 属性仍然从 {@code PlanMetrics} 暴露，对外契约不变；</li>
 *   <li>P95 的「桶上界即近似值」这一取舍只在一处实现、一处解释。</li>
 * </ul>
 *
 * <h3>二、为什么用固定桶而不是保留全部样本</h3>
 * <p>EXPLAIN 是高频旁路动作，若把所有耗时都存进 {@code List<Long>}，长期运行必然
 * 变成一个持续增长的泄漏点（而且它是观测数据，没有保留全部原值的必要）。
 * 这里用固定 20 个桶的直方图（对数量级刻度）近似 P95：内存恒定、无锁、
 * 误差界为「一个桶宽」，对「EXPLAIN 是否拖慢业务」这个判断完全够用。</p>
 *
 * <h3>三、为什么刻度在这里而不是调用方</h3>
 * <p>桶边界是 P95 语义的一部分：换一组边界等于换一种 P95。因此边界与
 * 「怎么定位桶」「怎么从桶推 P95」必须同处一个文件，否则读代码的人无法判断
 * 某个 P95 数字是按哪组刻度算出来的。</p>
 *
 * <p><b>线程安全</b>：全部字段为原子量或初始化后不再改动的数组，可被采集线程
 * 与 JMX 读线程并发访问。</p>
 */
final class PlanLatencyHistogram {

    /**
     * 延迟直方图上界（毫秒，升序）。
     *
     * <p>刻度选择依据 spike 实测：EXPLAIN 热路径 0.33–0.85 ms，冷启动首次可能到几十毫秒。
     * 因此 1ms 以下切得细（能看出是否有异常），1ms 以上逐步放宽（只关心数量级）。
     * 超过最后一档的一律计入溢出桶 —— 那已经是「业务可感知」的级别，
     * 具体秒数没有进一步区分价值。</p>
     */
    private static final long[] BUCKET_BOUNDS = {
            1L, 2L, 3L, 5L, 8L, 13L, 21L, 34L, 55L, 89L,
            144L, 233L, 377L, 610L, 987L, 1597L, 2584L, 4181L, 6765L, 1000L * 10
    };

    /** 覆盖 95% 样本的比例（P95 的定义）。 */
    private static final double P95_RATIO = 0.95d;

    /** 下标 = 桶位；最后一位是溢出桶（超出全部上界的样本）。 */
    private final AtomicLong[] buckets = newBuckets();

    private final AtomicLong count = new AtomicLong();
    private final AtomicLong sumMillis = new AtomicLong();
    private final AtomicLong lastMillis = new AtomicLong();

    private static AtomicLong[] newBuckets() {
        AtomicLong[] created = new AtomicLong[BUCKET_BOUNDS.length + 1];
        for (int i = 0; i < created.length; i++) {
            created[i] = new AtomicLong();
        }
        return created;
    }

    /**
     * 记录一次耗时。
     *
     * <p>负值按 0 记：{@code nanoTime} 差值理论上不会为负，但若调用方传入了负数，
     * 让它进直方图会污染 P95（下标越界或挤进第 0 桶都算「数据说谎」）。
     * 观测数据宁可按 0 处理也不要抛异常 —— 指标绝不能反向打断采集。</p>
     *
     * @param millis 耗时毫秒；负数按 0 记
     */
    void record(long millis) {
        long value = Math.max(millis, 0L);
        count.incrementAndGet();
        sumMillis.addAndGet(value);
        lastMillis.set(value);
        buckets[bucketOf(value)].incrementAndGet();
    }

    long count() {
        return count.get();
    }

    long lastMillis() {
        return lastMillis.get();
    }

    /** 平均耗时；无样本时为 0（而不是 NaN，避免 JMX 属性显示成怪值）。 */
    double averageMillis() {
        long samples = count.get();
        return samples == 0L ? 0.0 : (double) sumMillis.get() / samples;
    }

    /**
     * P95 近似值：从低桶累加到覆盖 95% 样本的第一个桶，返回该桶上界。
     *
     * <p>返回值是「桶上界」而非桶内均值：对「有没有长尾」这个判断而言，上界更保守
     * （不会低估）。溢出桶返回最后一档上界 —— 已知会被低估，但那一档已是 10s 量级，
     * 具体多少秒不影响处置决策，且真实数值可由 last 与 avg 侧面观察。</p>
     */
    long p95Millis() {
        long total = count.get();
        if (total == 0L) {
            return 0L;
        }
        long target = (long) Math.ceil(total * P95_RATIO);
        long cumulative = 0L;
        for (int i = 0; i < buckets.length; i++) {
            cumulative += buckets[i].get();
            if (cumulative >= target) {
                return topBoundOf(i);
            }
        }
        return topBoundOf(BUCKET_BOUNDS.length);
    }

    /** 桶位的上界：溢出桶（或其之后的任何位）一律返回最后一档上界。 */
    private static long topBoundOf(int bucketIndex) {
        return bucketIndex < BUCKET_BOUNDS.length
                ? BUCKET_BOUNDS[bucketIndex]
                : BUCKET_BOUNDS[BUCKET_BOUNDS.length - 1];
    }

    /** 定位耗时所属桶位：第一个「值 <= 上界」的桶，超出全部上界则归入溢出桶。 */
    private static int bucketOf(long millis) {
        for (int i = 0; i < BUCKET_BOUNDS.length; i++) {
            if (millis <= BUCKET_BOUNDS[i]) {
                return i;
            }
        }
        return BUCKET_BOUNDS.length;
    }
}
