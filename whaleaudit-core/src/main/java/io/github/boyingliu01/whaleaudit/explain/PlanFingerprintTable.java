package io.github.boyingliu01.whaleaudit.explain;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;

/**
 * 指纹观测计数表：{@code sqlDigest → 累计出现次数}，<b>无锁、分批淘汰</b>
 * （设计 §3.3.2 / REQ-E4 第 2、3 条 / NFR-4）。
 *
 * <h3>一、为什么是 {@code ConcurrentHashMap<String, LongAdder>}，而不是 {@code AtomicLong} / 加锁</h3>
 * <p>本表在<b>业务主路径</b>上被高频调用（每次被审计的 SQL 一次）。设计 §4.3.1 要求
 * 「频次统计绝不能成为锁热点」：</p>
 * <ul>
 *   <li>{@code AtomicLong} 的值更新是单点 CAS，高并发下会形成缓存行争用（伪共享的经典形态）；</li>
 *   <li>{@code LongAdder} 内部分段 Cell，写操作分散到不同缓存行，天然缓解伪共享
 *       （FC-02 的结论：不引入 {@code @Contended}，靠 {@code LongAdder} 足够）；</li>
 *   <li>{@code computeIfAbsent} 只在<b>首次插入</b>某个键时走加锁路径，稳态下是纯读 + 一次自增。</li>
 * </ul>
 *
 * <h3>二、淘汰为什么用 {@code AtomicReference.getAndSet}，而不是「先遍历删除」</h3>
 * <p>朴素做法（遍历 map 删 25%）有三个问题：① 遍历期间主路径读到「边删边用」的中间态；
 * ② 删 25% 是 O(n) 且持锁/耗时长，正好卡在溢出这个最不想被卡的时刻（CPU 尖峰）；
 * ③ 并发下多个线程会同时进入淘汰，做重复功。</p>
 * <p>本类的做法是<b>整体原子换表</b>：</p>
 * <ol>
 *   <li>用 {@code AtomicBoolean} 的 {@code compareAndSet} 保证并发下<b>只有一个线程</b>进入淘汰，
 *       其余线程直接返回（不等待、不重试）；</li>
 *   <li>把 {@link AtomicReference} 指向的 map 原子地换成一个<b>新的空 map</b>
 *       （{@code getAndSet}），主路径读到的永远是「完整的 map」——要么全是旧计数，
 *       要么全是空的，不存在部分删除的中间态；</li>
 *   <li>旧 map 的清理是<b>就地清零</b>（把累计计数汇总上报后随引用一起被 GC 掉），
 *       不产生额外线程、不做 O(n) 的逐条删除。</li>
 * </ol>
 * <p>代价（设计已明确接受）：淘汰瞬间丢失一部分「已累计但未达阈值」的计数，
 * 最坏结果是<b>采样延后</b>（该指纹要再出现 N 次才会被采），不是错误结论。</p>
 *
 * <h3>三、淘汰水位为什么低于容量上限</h3>
 * <p>若「超过上限就换表」，那么在上限附近每个新键都会触发一次换表 —— 换表本身要分配一个
 * 新的 {@code ConcurrentHashMap}（默认桶数组 16，扩容后 2×size），高频换表会变成 GC 压力源。
 * 因此触发条件取 {@code size() > maxTracked}（严格大于，与设计 §3.3.2 一致），
 * 换表后表为 0 条，下一次触发至少需要再插入 {@code maxTracked + 1} 个新键，
 * 换表频率被压到「每 maxTracked 个新指纹一次」（默认 10000 次一次）。</p>
 *
 * <h3>四、线程安全</h3>
 * <p>无锁：所有操作都是 CAS / {@code LongAdder} 自增 / {@code ConcurrentHashMap} 的并发安全方法。
 * 计数器（{@link #getEvictions()} 等）用 {@link LongAdder}，因为它们只在旁路/淘汰路径被写，
 * 但会被 S5 指标与测试从其他线程读。</p>
 */
final class PlanFingerprintTable {

    /** 容量上限（默认来自 {@code maxTrackedFingerprints} = 10000）。 */
    private static final int DEFAULT_CAPACITY = ExplainConfig.DEFAULT_MAX_TRACKED_FINGERPRINTS;

    private final int maxTracked;
    private final AtomicReference<ConcurrentHashMap<String, LongAdder>> table; // NOPMD LooseCoupling 同上：原子切换要求具体类型而非 Map 接口
    private final AtomicBoolean evicting = new AtomicBoolean(false);

    private final LongAdder evictions = new LongAdder();
    private final LongAdder discardedCounts = new LongAdder();

    /** 用默认容量（10000）构造。 */
    PlanFingerprintTable() {
        this(DEFAULT_CAPACITY);
    }

    /**
     * 用指定容量构造。
     *
     * @param maxTracked 容量上限，必须为正；{@code <= 0} 时回落默认值
     *                   （本表是纯旁路计数器，构造它不该成为采集的失败点，与 HC-1 一致）
     */
    PlanFingerprintTable(int maxTracked) {
        this.maxTracked = maxTracked > 0 ? maxTracked : DEFAULT_CAPACITY;
        // 拆成局部变量再交给 AtomicReference：一是让「具体类型 ConcurrentHashMap」
        // 这个刻意选择（原子切换要求）有个能挂抑制标记的位置，二是避免
        // `new AtomicReference<...>(` 这种未闭合括号行挂注释触发 ParenPad 检查
        ConcurrentHashMap<String, LongAdder> initial = new ConcurrentHashMap<String, LongAdder>(); // NOPMD LooseCoupling 原子切换要求具体类型
        this.table = new AtomicReference<ConcurrentHashMap<String, LongAdder>>(initial); // NOPMD LooseCoupling 原子切换要求元素类型为具体类 ConcurrentHashMap
    }

    /**
     * 记一次观测并返回该指纹的累计次数（<b>主路径调用，必须 O(1) 且无阻塞</b>）。
     *
     * <p>null / 空白指纹直接返回 0 且不计数：「没有指纹」意味着这条 SQL 本来就不该参与
     * 采样阈值判定，为它建条目只会白占容量。</p>
     *
     * @param sqlDigest 指纹，可为 null
     * @return 该指纹的累计出现次数（{@code >= 1}）；入参非法时为 0
     */
    long observe(String sqlDigest) {
        if (sqlDigest == null || sqlDigest.isEmpty()) {
            return 0L;
        }
        ConcurrentHashMap<String, LongAdder> current = table.get(); // NOPMD LooseCoupling 同上：需与 AtomicReference<ConcurrentHashMap<..>> 的元素类型一致
        LongAdder counter = current.get(sqlDigest);
        if (counter == null) {
            // 首次插入走 computeIfAbsent（内部加锁，只在插入时发生）；重复 put 的结果按 first-wins
            counter = current.computeIfAbsent(sqlDigest, key -> new LongAdder());
        }
        counter.increment();
        // 阈值判定所需的「当前值」由 LongAdder.sum() 给出（最终一致；并发累加下可能略小，
        // 后果只是「阈值晚一次满足」，不是错误判定）
        long seen = counter.sum();
        evictIfOverflow();
        return seen;
    }

    /**
     * 容量守卫：超上限时原子换表。
     *
     * <p>返回值/异常一律不体现 —— 这是<b>纯旁路</b>动作，任何失败都只应导致
     * 「这次没换表、计数继续涨并下次再试」，绝不外溢到调用方（HC-1）。</p>
     */
    private void evictIfOverflow() {
        ConcurrentHashMap<String, LongAdder> current = table.get(); // NOPMD LooseCoupling AtomicReference 原子切换必须持有具体类型，Map 接口无法保证 getAndSet 的原子语义
        if (current.size() <= maxTracked) {
            return;
        }
        // CAS：并发下只有一个线程能进入换表，其余线程立即返回（不等待、不重试）
        if (!evicting.compareAndSet(false, true)) {
            return;
        }
        try {
            // 同样先落局部变量：给「具体类型」这个刻意选择挂抑制标记的位置，
            // 并避免在未闭合括号行上挂注释（ParenPad 会把 `(` 后空格判为违规）
            ConcurrentHashMap<String, LongAdder> empty = new ConcurrentHashMap<String, LongAdder>(); // NOPMD LooseCoupling 与 AtomicReference 元素类型一致
            ConcurrentHashMap<String, LongAdder> discarded = table.getAndSet(empty); // NOPMD LooseCoupling 与 AtomicReference 元素类型保持一致
            long lost = 0L;
            for (Map.Entry<String, LongAdder> e : discarded.entrySet()) {
                lost += e.getValue().sum();
            }
            evictions.increment();
            discardedCounts.add(lost);
        } finally {
            evicting.set(false);
        }
    }

    /**
     * 读取某指纹的累计次数（不产生条目、不计数）。
     *
     * @param sqlDigest 指纹，可为 null
     * @return 累计次数；不存在时为 0
     */
    long countOf(String sqlDigest) {
        if (sqlDigest == null) {
            return 0L;
        }
        LongAdder counter = table.get().get(sqlDigest);
        return counter == null ? 0L : counter.sum();
    }

    /** 当前跟踪的指纹数（换表后立即回落为 0）。 */
    int size() {
        return table.get().size();
    }

    /** 容量上限。 */
    int getMaxTracked() {
        return maxTracked;
    }

    /** 换表次数（NFR-4 的 {@code planFingerprintTableEvicted}）。 */
    long getEvictions() {
        return evictions.sum();
    }

    /** 换表时被丢弃的观测计数总和（淘汰规模的量化）。 */
    long getDiscardedCounts() {
        return discardedCounts.sum();
    }

    /** 清空全部计数（JMX 兜底入口；计数器不清零，理由同 {@link PlanCache#clear()}）。 */
    void clear() {
        table.set(new ConcurrentHashMap<String, LongAdder>());
    }
}
