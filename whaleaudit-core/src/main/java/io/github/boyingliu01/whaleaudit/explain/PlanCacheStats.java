package io.github.boyingliu01.whaleaudit.explain;

/**
 * {@link PlanCache} 的<b>命中统计</b>：命中 / 未命中 / 写入 / 覆盖 / 淘汰 / 过期。
 *
 * <h3>为什么从 {@code PlanCache} 拆出来</h3>
 * <p>这六个数在 {@code PlanCache} 里是 6 个裸 {@code long} 字段 + 6 个 getter，
 * 与「TTL 判定、LRU 淘汰、键构造」这些真正的缓存逻辑混在同一个类体里。
 * 抽出来之后有两件具体的好处：</p>
 * <ol>
 *   <li><b>「缓存逻辑」与「缓存观测」的边界变得可见</b>：读 {@code PlanCache} 时，
 *       不再需要从 300 行里分辨哪些字段是状态、哪些只是计数器；</li>
 *   <li><b>并发安全的责任集中在一处</b>：这些字段原先由 {@code PlanCache} 的
 *       {@code synchronized} 方法间接保护（读 getter 也要拿缓存锁），
 *       容易在后续重构中漏掉锁。现在它们由本类自己的 {@code synchronized} 保护，
 *       与缓存锁无关 —— 读统计不会再和写缓存互相阻塞。</li>
 * </ol>
 *
 * <h3>为什么不用 AtomicLong</h3>
 * <p>这六个数的更新都发生在 {@code PlanCache} 的 {@code synchronized} 块内
 * （命中/未命中/写入/淘汰都是缓存的临界区决策），用 {@code AtomicLong} 只是把
 * 已经持有的锁再原子化一次，没有并发收益，却会让「更新发生在锁内」这个事实
 * 在代码里看不出来。这里刻意用普通 {@code long} + {@code synchronized}：
 * 写入方已经持锁，读取方只需与本类自己的锁互斥即可得到一致快照。</p>
 *
 * <h3>为什么 {@code refreshes} 是独立计数而不是由 {@code puts} 算出来</h3>
 * <p>{@code refreshes} 指的是<b>同键覆盖写入</b>次数，而 {@code puts - 新键数}
 * 只有在「键的集合不因淘汰而缩小」时才等价。一旦发生 LRU 淘汰或 TTL 过期，
 * 同一个键会再次被当作新键写入，{@code puts - size()} 就会把真正的覆盖
 * 数少算。独立累加是唯一准确的算法。</p>
 */
final class PlanCacheStats {

    private long hits;
    private long misses;
    private long puts;
    private long refreshes;
    private long evictions;
    private long expirations;

    synchronized void incHits() {
        hits++;
    }

    synchronized void incMisses() {
        misses++;
    }

    /** 一次写入；{@code refresh=true} 表示同键覆盖（同时计入 puts 与 refreshes）。 */
    synchronized void incPuts(boolean refresh) {
        puts++;
        if (refresh) {
            refreshes++;
        }
    }

    synchronized void incEvictions() {
        evictions++;
    }

    synchronized void incExpirations() {
        expirations++;
    }

    synchronized long hits() {
        return hits;
    }

    synchronized long misses() {
        return misses;
    }

    synchronized long puts() {
        return puts;
    }

    synchronized long refreshes() {
        return refreshes;
    }

    synchronized long evictions() {
        return evictions;
    }

    synchronized long expirations() {
        return expirations;
    }
}
