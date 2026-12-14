package io.github.boyingliu01.whaleaudit.explain;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 计划缓存：{@code planKey → PlanEvidence}，<b>LRU 容量上限 + 单调时钟 TTL</b>
 * （REQ-E3 / 设计 §4.1、§5.2）。
 *
 * <h3>一、为什么必须与 {@code TemplateCache} 完全隔离（HC-3）</h3>
 * <p>{@code TemplateCache} 的键用 {@code SqlFingerprints} 的<b>参数化指纹</b>
 * （字面量被掩码成 {@code ?}）。参数化指纹适合「同一 SQL 形态的规则结论」复用，
 * 但<b>不适合</b>计划：spike §5 实测同一指纹下 {@code IN(1..15000)} 走全表扫、
 * {@code IN(999997..)} 走索引 —— 用参数化指纹做计划键会把两条计划完全不同的 SQL
 * 混成一个键，进而让 WH006 的降级判定取决于「谁先被采样到」。
 * 因此本类：
 * <ul>
 *   <li>键是 {@link #planKey} 拼出的四段复合键，{@code sqlDigest} 部分<b>不做字面量掩码</b>；</li>
 *   <li>存储、TTL、容量、计数器全部独立，不读写 {@code TemplateCache} 的任何状态。
 *       两者唯一的共同点是「都是 LRU + TTL」这个思路，代码不共享。</li>
 * </ul>
 *
 * <h3>二、为什么过期条目必须在 get 时物理移除</h3>
 * <p>「读成 miss 但不删」看似无害，实则是最隐蔽的容量泄漏：过期条目继续占着 LRU 名额，
 * 在高频指纹场景下会把<b>还有效</b>的条目挤出去，表现为「缓存明明没满却频繁 miss」。
 * 因此 {@link #get} 一旦判定过期就立刻 {@code remove}，并计一次
 * {@link #getExpirations()}（与「容量淘汰」{@link #getEvictions()} 分开统计，
 * 便于运维区分「TTL 太短」与「容量太小」两种容量问题）。</p>
 *
 * <h3>三、为什么除 hits/misses 外还要记 puts / refreshes / expirations</h3>
 * <p>{@link #getHits()} / {@link #getMisses()} 是 S5 指标 {@code planCacheHit} /
 * {@code planCacheMiss} 的唯一来源。{@code puts} 与 {@code refreshes} 的差值可以回答
 * 「新采到的计划有多少是真正的新指纹」；{@code expirations} 则量化「TTL 是否配得太短」。
 * 三个计数器合起来足以判断采样阈值与容量是否匹配，而不必等线上症状。</p>
 *
 * <h3>四、过期判定</h3>
 * <p>只做差：{@code now - observedAt > ttlNanos}（见 {@link NanoClock}）。
 * 不存绝对截止时间，因此墙钟回拨不会让条目永不失效。</p>
 *
 * <p>本类线程安全（所有状态由一个内置锁保护，与 {@code TemplateCache} 同口径：
 * 计划缓存的访问频率是「每秒数次 EXPLAIN」级别，不存在锁竞争压力）。</p>
 */
public final class PlanCache {

    /** LRU 缓存的初始容量：写出常量而非字面量 16，表明这是有意的容量选择而非随手抄的默认值。 */
    private static final int INITIAL_CAPACITY = 16;

    /** 负载因子：0.75 是 JDK 默认值，显式写出便于与容量一起审视。 */
    private static final float LOAD_FACTOR = 0.75f;

    /** {@code planKey} 的四段分隔符（REQ-E3：拼接规则确定可测）。 */
    static final char KEY_DELIMITER = '|';

    /** {@code sqlDigest} 的前缀。 */
    static final String DIGEST_PREFIX = "sha256:";

    private final long ttlNanos;
    private final int maxEntries;
    private final NanoClock clock;
    private final Map<String, PlanEvidence> map;

    /** 命中/写入/淘汰/过期统计（自持锁，与缓存锁解耦）。 */
    private final PlanCacheStats counters = new PlanCacheStats();

    /**
     * 用配置构造（TTL 与容量均取自 {@link ExplainConfig}），时钟为系统单调时钟。
     *
     * @param config 配置，不可为 null；{@code cacheTtlSeconds} 与 {@code cacheMaxEntries} 必须为正
     */
    public PlanCache(ExplainConfig config) {
        this(config, NanoClock.SYSTEM);
    }

    /**
     * 用配置 + 指定时钟构造（测试注入假时钟的唯一入口）。
     *
     * <p>为什么不做「(int maxEntries, long ttlSeconds)」这种裸参数构造器：
     * 那会让 {@link ExplainConfig} 的默认值在两处各写一遍，日后调默认值必然漏改一处。
     * 配置只有一处真源。</p>
     *
     * @param config 配置，不可为 null
     * @param clock  单调时钟，不可为 null
     * @throws IllegalArgumentException 配置为 null 或 TTL/容量非正
     */
    public PlanCache(ExplainConfig config, NanoClock clock) {
        if (config == null) {
            throw new IllegalArgumentException("config 不得为 null");
        }
        if (clock == null) {
            throw new IllegalArgumentException("clock 不得为 null");
        }
        if (config.getCacheTtlSeconds() <= 0L) {
            throw new IllegalArgumentException(
                    "cacheTtlSeconds 必须为正数: " + config.getCacheTtlSeconds());
        }
        if (config.getCacheMaxEntries() <= 0) {
            throw new IllegalArgumentException(
                    "cacheMaxEntries 必须为正整数: " + config.getCacheMaxEntries());
        }
        this.ttlNanos = PlanEvidence.toNanos(config.getCacheTtlSeconds());
        this.maxEntries = config.getCacheMaxEntries();
        this.clock = clock;
        this.map = new LinkedHashMap<String, PlanEvidence>(INITIAL_CAPACITY, LOAD_FACTOR, true);
    }

    // ------------------------------------------------------------------
    // 键构造（确定性，可单测）
    // ------------------------------------------------------------------

    /**
     * 拼 {@code planKey = dbType|sqlDigest|schemaVersion|configVersion}。
     *
     * <p>缺失段收敛为<b>空串</b>而不是字符串 {@code "null"}：后者会让
     * {@code (null, "x")} 与 {@code ("null", "x")} 撞成同一个键，而真实世界里
     * {@code "null"} 是个可能出现的字面标识。</p>
     *
     * @param dbType        库类型，如 {@code mysql}
     * @param sqlDigest     {@link #sqlDigest(String)} 的输出
     * @param schemaVersion 库结构版本（DDL 变更后递增）
     * @param configVersion 规则/配置版本（热加载后递增）
     * @return 永不为 null 的键
     */
    public static String planKey(String dbType, String sqlDigest, String schemaVersion, String configVersion) {
        return segment(dbType) + KEY_DELIMITER + segment(sqlDigest) + KEY_DELIMITER
                + segment(schemaVersion) + KEY_DELIMITER + segment(configVersion);
    }

    /**
     * SQL 摘要：{@code "sha256:" + hex(SHA-256(空白折叠后的完整文本))}。
     *
     * <p>转发到 {@link PlanSqlText#digest(String)}。之所以把实现挪到 {@link PlanSqlText}：
     * Checkstyle {@code InnerTypeLast} 要求内部类型只能出现在类的<b>最末尾</b>，
     * 而 4 个静态工具方法若留在本类就会占掉「方法区」的尾部位置，使内部类型无处置放。
     * 抽出去后本类只保留「状态 + 行为」，纯文本变换独立成组、可单测。</p>
     *
     * @param sql 原始 SQL，可为 null（返回空串的摘要，便于键仍然稳定可拼）
     * @return 带 {@code sha256:} 前缀的摘要，永不为 null
     */
    public static String sqlDigest(String sql) {
        return PlanSqlText.digest(sql);
    }

    private static String segment(String raw) {
        return raw == null ? "" : raw;
    }

    // ------------------------------------------------------------------
    // 读写
    // ------------------------------------------------------------------

    /**
     * 取一条未过期的证据。
     *
     * <p>命中会刷新 LRU 顺序（{@code LinkedHashMap(accessOrder=true)} 的 {@code get} 自带此语义）。
     * 过期条目<b>立即移除</b>并按 miss 计。</p>
     *
     * @param planKey 计划键，可为 null（直接 miss）
     * @return 证据；未命中/已过期返回 null
     */
    public synchronized PlanEvidence get(String planKey) {
        if (planKey == null) {
            counters.incMisses();
            return null;
        }
        PlanEvidence evidence = map.get(planKey);
        if (evidence == null) {
            counters.incMisses();
            return null;
        }
        if (isExpired(evidence)) {
            map.remove(planKey);
            counters.incExpirations();
            counters.incMisses();
            return null;
        }
        counters.incHits();
        return evidence;
    }

    /**
     * 按 {@code sqlDigest} 窥视最近一次未过期的证据（<b>不计数、不刷新 LRU</b>）。
     *
     * <h3>为什么需要"按指纹"而不是"按 key"</h3>
     * <p>缓存键是 {@code dbType|sqlDigest|schemaVersion|configVersion} 四元组，
     * 而降级佐证（REQ-E7）手里只有 {@code sqlDigest} —— 它来自 SQL 文本，
     * 不知道 schemaVersion / configVersion。若强行拼 key，任一元数据变化都会让
     * 佐证查不到计划，降级就静默失效了。</p>
     *
     * <h3>代价</h3>
     * <p>遍历整表，O(n)，n 上限 {@code cacheMaxEntries}（默认 2000）。这是可接受的：
     * 本方法只在该 SQL 命中 WH006 且 {@code corroborate=true} 时调用，
     * 不是每条 SQL 的必经路径。若将来观测到它成为热点，再引入 digest→keys 的二级索引；
     * 现在加索引属于为假想问题付真实的复杂度与一致性代价。</p>
     *
     * <p>同一 digest 可能对应多份证据（schema/config 不同），取<b>最后写入</b>的那份 ——
     * {@link LinkedHashMap} 的插入顺序即写入顺序，倒序遍历天然拿到最新。</p>
     *
     * @param sqlDigest 指纹，null 返回 null
     * @return 最新一份证据；无匹配/已过期返回 null
     */
    public synchronized PlanEvidence peekByDigest(String sqlDigest) {
        if (sqlDigest == null || map.isEmpty()) {
            return null;
        }
        String found = null;
        PlanEvidence foundEvidence = null;
        for (Map.Entry<String, PlanEvidence> e : map.entrySet()) {
            PlanEvidence candidate = e.getValue();
            if (candidate != null && sqlDigest.equals(candidate.sqlDigest())) {
                // 不 break：要拿到最后写入的那份（最新）
                found = e.getKey();
                foundEvidence = candidate;
            }
        }
        if (foundEvidence == null) {
            return null;
        }
        if (isExpired(foundEvidence)) {
            map.remove(found);
            return null;
        }
        return foundEvidence;
    }

    /**
     * 只读窥视一条未过期的证据：<b>不计数、不刷新 LRU</b>。
     *
     * <h3>为什么不能复用 {@link #get}</h3>
     * <p>{@code get} 会把命中率计入 {@code hits}/{@code misses}。而本方法服务于
     * <b>降级佐证</b>（REQ-E7）——那是业务 SQL 的调用路径，每条 WH006 违规都会查一次。
     * 若沿用 {@code get}，命中率指标反映的就成了「规则触发了几次」，而不再是
     * 「采集有多大比例被复用」，指标语义被污染。</p>
     *
     * <p>同理也不刷新 LRU 顺序：窥视者不该把条目顶到队列前端、挤掉真正在用的条目。</p>
     *
     * <p>过期条目<b>仍然会被移除</b>：留着只会占容量并让 {@link #get} 之后多走一次
     * 清理分支，没有理由为了「不计数」而连清理都不做（清理不计入 expirations）。</p>
     *
     * <h3>为什么用 entrySet 遍历而不是 {@code map.get()}</h3>
     * <p>底层 {@code LinkedHashMap} 是 {@code accessOrder=true} 的，<b>{@code get} 本身
     * 就会把条目移到队尾</b>。若这里写 {@code map.get(planKey)}，等于在读取的同时刷新了
     * LRU 顺序，与本方法「不刷新 LRU」的承诺矛盾。这个副作用在 {@code get} 的调用点
     * 完全看不出来，极易被漏掉（本方法的 LRU 顺序测试就是为了钉住它）。
     * 遍历 {@code entrySet()} 不改变访问顺序，因此改用它来取值。</p>
     *
     * @param planKey 计划键，可为 null
     * @return 证据；未命中/已过期返回 null
     */
    public synchronized PlanEvidence peek(String planKey) {
        if (planKey == null) {
            return null;
        }
        PlanEvidence evidence = findWithoutTouchingLru(planKey);
        if (evidence == null) {
            return null;
        }
        if (isExpired(evidence)) {
            map.remove(planKey);
            return null;
        }
        return evidence;
    }

    /**
     * 只读查找：不触发 {@code accessOrder} 的访问排序副作用。
     *
     * <p>{@code accessOrder=true} 的 {@code LinkedHashMap.get} 会重排条目，
     * 所以这里显式遍历而非直接 {@code get}。容量上限默认 2000，线性扫描的成本
     * 只在降级佐证路径上发生，可接受。</p>
     */
    private PlanEvidence findWithoutTouchingLru(String planKey) {
        for (Map.Entry<String, PlanEvidence> e : map.entrySet()) {
            if (planKey.equals(e.getKey())) {
                return e.getValue();
            }
        }
        return null;
    }

    /**
     * 写入一条证据（键或值为 null 时忽略）。
     *
     * <p>同键覆盖会刷新 TTL（缓存的是最新一次观测），并计一次 {@link #getRefreshes()}。
     * 容量溢出时由 LRU 淘汰最久未使用的条目并计 {@link #getEvictions()}。</p>
     *
     * @param planKey  计划键，null 时忽略
     * @param evidence 证据，null 时忽略
     */
    public synchronized void put(String planKey, PlanEvidence evidence) {
        if (planKey == null || evidence == null) {
            return;
        }
        if (map.put(planKey, evidence) != null) {
            counters.incPuts(true);
            return;
        }
        counters.incPuts(false);
        evictOverflow();
    }

    /**
     * 手动失效单个键（JMX「清掉这条计划」的落点）。
     *
     * @param planKey 计划键，null 时忽略
     */
    public synchronized void invalidate(String planKey) {
        if (planKey == null) {
            return;
        }
        map.remove(planKey);
    }

    /** 清空全部条目（不清零计数器：计数器反映的是累计行为，用于指标趋势）。 */
    public synchronized void clear() {
        map.clear();
    }

    /** 当前条目数（含尚未被惰性清理的过期条目，与 {@code size()} 的真实含义保持一致）。 */
    public synchronized int size() {
        return map.size();
    }

    /** 配置的容量上限（LRU 淘汰阈值）。 */
    public int getMaxEntries() {
        return maxEntries;
    }

    /** 配置的 TTL 秒数。 */
    public long getTtlSeconds() {
        return ttlNanos / 1_000_000_000L;
    }

    /** 命中次数。 */
    public synchronized long getHits() {
        return counters.hits();
    }

    /** 未命中次数（含过期导致的未命中）。 */
    public synchronized long getMisses() {
        return counters.misses();
    }

    /** 写入次数（含同键覆盖）。 */
    public synchronized long getPuts() {
        return counters.puts();
    }

    /** 同键覆盖写入的次数（= puts - 新键数）。 */
    public synchronized long getRefreshes() {
        return counters.refreshes();
    }

    /** 容量淘汰次数（与 TTL 过期分开统计）。 */
    public synchronized long getEvictions() {
        return counters.evictions();
    }

    /** TTL 过期导致的移除次数。 */
    public synchronized long getExpirations() {
        return counters.expirations();
    }

    /**
     * 是否过期：只做单调时间差比较（不做绝对时间比较）。
     *
     * <p>用 {@code >} 而非 {@code >=}：恰好等于 TTL 边界时仍算新鲜，
     * 让「TTL + 1 毫秒」在测试里有确定的边界语义。</p>
     */
    private boolean isExpired(PlanEvidence evidence) {
        return clock.nanoTime() - evidence.observedAtNanos() > ttlNanos;
    }

    /**
     * 超容量时淘汰最久未使用的条目。
     *
     * <p>与 {@code TemplateCache}（{@code removeEldestEntry} 每次只淘汰一条）不同，
     * 这里用显式 {@code Iterator.remove()}：`put` 一次最多只会越过上限 1 条，
     * 循环实际上只跑一轮；显式写法是为了让「淘汰」这个动作能在
     * {@link #getEvictions()} 上被单独、准确地计数（把计数塞进
     * {@code removeEldestEntry} 会让「淘汰」与「写入」两个计数器在语义上纠缠，
     * 日后接 S5 指标时难以对齐）。</p>
     */
    private void evictOverflow() {
        while (map.size() > maxEntries) {
            Iterator<String> it = map.keySet().iterator();
            if (!it.hasNext()) {
                return;
            }
            it.next();
            it.remove();
            counters.incEvictions();
        }
    }
}
