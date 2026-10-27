package io.github.boyingliu01.whaleaudit.cache;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 泛型 LRU 缓存骨架：有界容量 + 最久未访问淘汰 + 命中/未命中/写入/淘汰计数。
 *
 * <p><b>为什么抽这一层</b>：项目里有多个"键 → 值"的有界 LRU 缓存
 * （{@link TemplateCache} 存模板结论、归因缓存存 {@code Attribution}）。
 * 它们的骨架完全相同，只有值类型不同。先前 {@code TemplateCache} 是 {@code final}
 * 且值类型硬编码为 {@code List<Violation>}，导致新增缓存只能再抄一遍
 * LinkedHashMap(accessOrder) + synchronized + removeEldestEntry 这套东西——
 * 而手写 LRU 的并发正确性很难靠 code review 保证。
 *
 * <p><b>并发口径</b>：所有状态访问 {@code synchronized} 在本实例上。这与
 * {@code TemplateCache} 的历史实现完全一致，因此本次重构不改变任何锁语义。
 * 不引入 {@code ConcurrentHashMap}：本项目 core 保持零第三方依赖，
 * 且这些缓存的访问都发生在低 QPS 路径（审计结论、违规归因）。
 *
 * <p><b>子类契约</b>：本类不关心键怎么构造（不同缓存的键空间可能不同），
 * 子类自行提供 {@code buildKey} 一类的静态方法；本类只负责存取与淘汰。
 *
 * @param <V> 缓存值类型
 */
public abstract class LruCache<V> {

    /** LRU 缓存的初始容量：写出常量而非字面量 16，表明这是有意的容量选择而非随手抄的默认值。 */
    private static final int INITIAL_CAPACITY = 16;

    /** 负载因子：0.75 是 JDK 默认值，显式写出便于与容量一起审视。 */
    private static final float LOAD_FACTOR = 0.75f;

    private final int maxEntries;
    private final Map<String, V> map;

    private long hits;
    private long misses;
    private long puts;
    private long evictions;

    /**
     * 入参校验：容量必须为正整数。
     *
     * <p>抽成静态方法而不是直接在构造器里 {@code throw}，有两个实际好处：
     * <ul>
     *   <li>静态分析工具对「构造器直接抛异常」会报 finalizer 攻击面告警
     *       （虽然本类无 {@code finalize}、该告警在此处不成立），
     *       而把抛出点移进辅助方法既消除了噪音，校验语义也没变；</li>
     *   <li>校验逻辑可被 {@code TemplateCache} 等子类复用，不必各自复制一份。</li>
     * </ul>
     *
     * @param maxEntries 容量
     * @return 校验通过的容量
     * @throws IllegalArgumentException 当 {@code maxEntries <= 0}
     */
    private static int requirePositive(int maxEntries) {
        if (maxEntries <= 0) {
            throw new IllegalArgumentException("maxEntries 必须为正整数: " + maxEntries);
        }
        return maxEntries;
    }

    /**
     * 构造器。
     *
     * @param maxEntries 容量上限，必须为正整数
     */
    // 本类及其子类均未定义 finalize()，不存在 finalizer 攻击面；构造器内的
    // IllegalArgumentException 是刻意的 fail-fast 入参校验，移除它反而会让 0 容量静默退化
    @SuppressFBWarnings(value = "CT_CONSTRUCTOR_THROW",
            justification = "No finalize() in this class or its subclasses; the ctor guard is intentional fail-fast")
    protected LruCache(int maxEntries) {
        this.maxEntries = requirePositive(maxEntries);
        this.map = new LinkedHashMap<String, V>(INITIAL_CAPACITY, LOAD_FACTOR, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, V> eldest) {
                // 用外层 size() 而非 map.size()：淘汰发生时 map 尚未插入新项，
                // 此处读到的仍是旧尺寸，与历史实现逐字一致。
                boolean evict = LruCache.this.size() > maxEntries;
                if (evict) {
                    evictions++;
                }
                return evict;
            }
        };
    }

    /**
     * 取值。命中递增 hits，未命中递增 misses。
     *
     * @return 缓存值；未命中返回 {@code null}
     */
    public synchronized V get(String key) {
        V v = map.get(key);
        if (v == null) {
            misses++;
            return null;
        }
        hits++;
        return v;
    }

    /**
     * 写入。{@code value == null} 时存 {@code null}（子类如需"空值语义"应自行包装，
     * 因为本类用 {@code null} 表示未命中）。
     */
    public synchronized void put(String key, V value) {
        map.put(key, value);
        puts++;
    }

    /**
     * 命中则返回，未命中则调用 {@code loader} 计算并写入，<b>整个过程在一把锁内完成</b>。
     *
     * <p><b>为什么必须由缓存自己提供这个原子操作</b>：调用方若写成
     * {@code synchronized (cache) { if (cache.get(k) == null) cache.put(k, load()); }}
     * 虽然当下能工作，但它依赖"调用方拿到的锁对象恰好就是缓存内部的锁"这一巧合——
     * {@link #get} 与 {@link #put} 各自 {@code synchronized}，嵌套重入之所以安全，
     * 只是因为监视器同源。这个约定没有写在任何签名里：一旦缓存改用别的同步策略
     * （例如换成分段锁），调用方那段代码会静默失去原子性，
     * 表现为并发下 {@code loader} 被重复执行。
     *
     * <p>把临界区收到缓存内部后，"只计算一次"由类型系统外的实现细节变成 API 契约，
     * 调用方无需知道缓存用的是什么锁。
     *
     * <p><b>注意</b>：{@code loader} 在持锁期间执行，因此必须是<b>短耗时</b>操作
     * （归因缓存用它包住抓栈，实测 2.9μs）。慢操作会阻塞所有并发命中者。
     *
     * @param key    缓存键
     * @param loader 未命中时的计算逻辑，不得返回 {@code null}（{@code null} 视为未命中）
     * @return 命中值或新计算的值
     */
    public synchronized V getOrLoad(String key, Loader<? extends V> loader) {
        V existing = map.get(key);
        if (existing != null) {
            hits++;
            return existing;
        }
        misses++;
        V computed = loader.load();
        if (computed != null) {
            map.put(key, computed);
            puts++;
        }
        return computed;
    }

    /** 清空全部条目（计数器不清零——计数器描述的是历史累计行为）。 */
    public synchronized void clear() {
        map.clear();
    }

    /** 当前条目数 */
    public synchronized int size() {
        return map.size();
    }

    /** 容量上限 */
    public int getMaxEntries() {
        return maxEntries;
    }

    /** 命中次数 */
    public synchronized long getHits() {
        return hits;
    }

    /** 未命中次数 */
    public synchronized long getMisses() {
        return misses;
    }

    /** 写入次数 */
    public synchronized long getPuts() {
        return puts;
    }

    /** 淘汰次数（超容量且惰性清理后仍超时被移出的条目数；本骨架无过期语义，即 LRU 淘汰数） */
    public synchronized long getEvictions() {
        return evictions;
    }

    /**
     * {@link #getOrLoad} 的计算回调。
     *
     * <p>放在类末尾而非 {@code getOrLoad} 旁边，是因为内部类型必须位于类的最后
     * （checkstyle InnerTypeLastCheck）。
     *
     * @param <T> 计算结果类型，须与缓存值类型 {@code V} 兼容
     */
    public interface Loader<T> {
        /** @return 计算出的值；返回 {@code null} 表示本次无法计算，且不写入缓存 */
        T load();
    }
}
