package io.github.boyingliu01.whaleaudit.explain;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 负向计划记忆（SF-3）：记录「某指纹<b>曾经</b>观测到不走索引」这一事实，
 * 命中期间<b>不允许</b> WH006 降级（取最坏情况）。
 *
 * <h3>一、核心语义：只做「加悲观」，不做「减悲观」</h3>
 * <p>{@link #recordIndexed(String)} 只更新计数与时间戳，<b>绝不删除</b>负向记忆。
 * 理由（设计 §5.1.1 MC-02 答复）：记忆的语义是「该指纹曾经出现过不利计划」，
 * 这是一个关于 SQL 的<b>事实</b>，不是关于时间窗的猜测。一次采样恰好走了索引，
 * 可能只是这次参数选择性好（spike §5 实测同一 SQL 不同参数计划不同）。
 * 用「这次好了」清掉「曾坏过」，等于让最乐观的一次采样推翻最悲观的一次 ——
 * 正是风险 R1（纠正误报 → 造成漏报）要防的那条路。</p>
 * <p>清除只有两条合法路径：<b>TTL 到期</b>、<b>手动 {@link #clear()}</b>（JMX 兜底）。
 * 代价是「少降级」（最坏结果只是没享受到降级），而不是「错降级」。</p>
 *
 * <h3>二、TTL 必须严格大于 {@link PlanCache} 的 TTL（构造期硬校验）</h3>
 * <p>这是本类最重要的不变量，用数量关系而不是实现巧合来保证：</p>
 * <ul>
 *   <li>若记忆比缓存短：缓存里的计划还活着时会话可能刚把记忆「放过期」，
 *       于是同一份缓存计划时而降级时而不降级（运维会看到 WH006 在 WARN/INFO 之间闪烁）；</li>
 *   <li>更糟的是「正向过期 → 重新采样 → 偶发 EFFECTIVE → 用这次成功把状态洗白」的漏洞，
 *       一旦记忆先死，这条路径就会重新打开。</li>
 * </ul>
 * <p>因此 {@link #NegativePlanMemory(ExplainConfig, NanoClock)} 在构造期
 * 直接拒绝 {@code negativeMemoryTtlSeconds <= cacheTtlSeconds}，而不是运行期「智能修正」——
 * 配置矛盾必须早失败，静默修正会让运维永远不知道自己的配置没生效。</p>
 *
 * <h3>三、为什么用单调时钟、且不存绝对截止时间</h3>
 * <p>见 {@link NanoClock}。本类只保存 {@code recordedAtNanos}，过期判定是
 * {@code now - recordedAt > ttlNanos}。用墙钟时 NTP 回拨会让条目「永不」过期
 * （抑制面无限扩大）或提前作废（抑制失效 → 错误降级），两个方向都不可接受。</p>
 *
 * <h3>四、为什么淘汰按批次（淘汰到容量的 90%）</h3>
 * <p>{@code maxTrackedFingerprints} 默认 10000。逐条淘汰会让「每次写入都触发一次淘汰」成为
 * 高负载下的常态抖动；整体 {@code clear()} 又会一次性丢掉全部「曾经坏过」的事实
 * （放大漏报）。折中：越界时淘汰到 {@code floor(capacity * 0.9)}，
 * 之后连续多次写入都不必再淘汰（NFR-4 / FC-02）。</p>
 *
 * <p>本类线程安全（所有状态由一个内置锁保护；访问频率是「每次计划写入一次」，无竞争压力）。</p>
 */
public final class NegativePlanMemory {

    /**
     * 淘汰后保留的比例（90%）。写成分母/分子常量而不是魔法数 {@code 0.9}：
     * 整除语义必须是「向下取整」，用浮点乘法在容量很大时会出现 +/-1 的边界漂移。
     */
    static final int RETAIN_NUMERATOR = 9;
    static final int RETAIN_DENOMINATOR = 10;

    private final long ttlNanos;
    private final int maxEntries;
    private final int retainEntries;
    private final NanoClock clock;
    private final Map<String, Entry> entries;

    private long negativeRecords;
    private long positiveRecords;
    private long suppressions;
    private long evictions;
    private long evictionRounds;
    private long expirations;
    /** {@link #touch} 真正延长了记忆窗口的次数（观测用：为 0 说明从未有坏记忆被续期）。 */
    private long touches;

    /**
     * 用配置构造（TTL = {@code negativeMemoryTtlSeconds}，容量 = {@code maxTrackedFingerprints}），
     * 时钟为系统单调时钟。
     *
     * @param config 配置，不可为 null
     * @throws IllegalArgumentException 配置矛盾（记忆 TTL 未严格大于缓存 TTL）或参数非法
     */
    public NegativePlanMemory(ExplainConfig config) {
        this(config, NanoClock.SYSTEM);
    }

    /**
     * 用配置 + 指定时钟构造（测试注入假时钟的唯一入口）。
     *
     * <p>为什么构造器只有 2 个参数：TTL 与容量的默认值在 {@link ExplainConfig} 里已经存在，
     * 这里接受裸 {@code (int, long)} 会制造第二处默认值真源，日后必然漂移。</p>
     *
     * @param config 配置，不可为 null
     * @param clock  单调时钟，不可为 null
     * @throws IllegalArgumentException 见类注释「二、TTL 必须严格大于缓存 TTL」
     */
    public NegativePlanMemory(ExplainConfig config, NanoClock clock) {
        validate(config, clock);
        this.ttlNanos = PlanEvidence.toNanos(config.getNegativeMemoryTtlSeconds());
        this.maxEntries = config.getMaxTrackedFingerprints();
        this.retainEntries = retainLevel(maxEntries);
        this.clock = clock;
        this.entries = new LinkedHashMap<String, Entry>(16, 0.75f, true);
    }

    /**
     * 构造期参数校验（与构造器分离：让构造器只做赋值，环复杂度保持在门禁阈值内，
     * 同时把「哪些配置非法、为什么非法」集中在一处便于审阅）。
     *
     * <p>非法配置一律抛 {@link IllegalArgumentException} 而非静默纠正 ——
     * 这些参数直接决定抑制窗口与追踪容量，静默纠正会掩盖部署错误。</p>
     */
    private static void validate(ExplainConfig config, NanoClock clock) {
        if (config == null) {
            throw new IllegalArgumentException("config 不得为 null");
        }
        if (clock == null) {
            throw new IllegalArgumentException("clock 不得为 null");
        }
        requirePositive(config.getCacheTtlSeconds(), "cacheTtlSeconds");
        requirePositive(config.getNegativeMemoryTtlSeconds(), "negativeMemoryTtlSeconds");
        requirePositive(config.getMaxTrackedFingerprints(), "maxTrackedFingerprints");
        requireLongerThanCacheTtl(config);
    }

    /** 数值配置必须为正 —— 抽成方法后每个字段的校验只需一行，避免 validate 的 if 链过长。 */
    private static void requirePositive(long value, String name) {
        if (value <= 0L) {
            throw new IllegalArgumentException(name + " 必须为正数: " + value);
        }
    }

    /**
     * 批量淘汰后的保留水位：{@code floor(capacity * 0.9)}，并做一次托底：
     * <b>至多 capacity - 1</b>（且不小于 0）。
     *
     * <p>为什么必须有上界：水位若等于容量，「已满则先淘汰到水位」的循环一次都不会执行，
     * 表会随写入<b>无界增长</b>（容量 1 这类退化配置下必现）。</p>
     * <p>为什么还要 {@code max(0, …)}：容量 1 时 {@code capacity - 1 = 0}，意味着每轮淘汰把表清空。
     * 这在数学上是「容量 1 本来就装不下两条」的必然结果，不是缺陷；
     * 正规容量（&ge; 2）下水位恒 &ge; 1，不会退化成「一 overflow 就全清」。</p>
     */
    private static int retainLevel(int capacity) {
        int target = (int) ((long) capacity * RETAIN_NUMERATOR / RETAIN_DENOMINATOR);
        return Math.max(0, Math.min(target, capacity - 1));
    }

    /**
     * SF-3 的构造期守卫：记忆 TTL 必须<b>严格</b>大于缓存 TTL。
     *
     * <p>单独成方法（而不是塞进主构造流程）：这套「拒绝 + 报错文案」是本类最重要的一条契约，
     * 把它写在一处便于将来被日志/指标复用，也不会把构造器的环复杂度顶到门禁阈值。</p>
     */
    private static void requireLongerThanCacheTtl(ExplainConfig config) {
        long cacheTtl = config.getCacheTtlSeconds();
        long memoryTtl = config.getNegativeMemoryTtlSeconds();
        if (memoryTtl > cacheTtl) {
            return;
        }
        throw new IllegalArgumentException("negativeMemoryTtlSeconds(" + memoryTtl
                + "s) 必须严格大于 cacheTtlSeconds(" + cacheTtl
                + "s)：负向记忆必须比正向缓存活得久，否则「缓存过期→重新采样→偶发 EFFECTIVE"
                + "→错误降级」的漏洞会重新打开（SF-3）");
    }

    // ------------------------------------------------------------------
    // 写入
    // ------------------------------------------------------------------

    /**
     * 记录一次「不走索引」的观测（{@link PlanResult.IndexUsage#NONE} 或
     * {@link PlanResult.IndexUsage#FULL_INDEX_SCAN}）。
     *
     * <p>重复记录<b>不刷新时间戳</b>：时间戳语义是「首次观测到不利计划的时间」，
     * 若每次不利观测都刷新，持续报错的 SQL 会永久留在记忆里。
     * 这样做是安全的：记忆只会因 TTL 过期而解除，而持续的不利观测本身就会让它
     * 在下一个 TTL 周期再次被写入。</p>
     *
     * @param sqlDigest 指纹，null 时忽略（fail-open，不抛异常）
     */
    public synchronized void recordNoIndex(String sqlDigest) {
        if (sqlDigest == null) {
            return;
        }
        negativeRecords++;
        Entry existing = entries.get(sqlDigest);
        if (existing == null) {
            makeRoomForNewEntry();
            entries.put(sqlDigest, new Entry(clock.nanoTime(), true, 1));
            return;
        }
        // 已存在：保持首次观测时间与「曾被抑制」这一事实，只累加观测次数
        entries.put(sqlDigest, existing.markNegative());
    }

    /**
     * 记录一次「走索引」的观测（{@link PlanResult.IndexUsage#EFFECTIVE}）。
     *
     * <p><b>本方法绝不删除负向记忆</b>（见类注释「一、核心语义」）。
     * 对已有不利记忆的指纹，它只累加观测次数、<b>不刷新时间戳</b> ——
     * 否则「不断采样成功」就能无限延长抑制窗口，
     * 而抑制窗口的长度必须只由 TTL 决定。</p>
     *
     * <p>对从未记录过的不利指纹，它会留下一条「已知但未抑制」的条目，
     * 用于把指纹表容量消耗与「真正的不利事实」区分开（指标
     * {@link #getNegativeRecords()} 与 {@link #getPositiveRecords()}）。</p>
     *
     * @param sqlDigest 指纹，null 时忽略
     */
    public synchronized void recordIndexed(String sqlDigest) {
        if (sqlDigest == null) {
            return;
        }
        positiveRecords++;
        Entry existing = entries.get(sqlDigest);
        if (existing == null) {
            makeRoomForNewEntry();
            entries.put(sqlDigest, new Entry(clock.nanoTime(), false, 1));
            return;
        }
        entries.put(sqlDigest, existing.markSampled());
    }

    /**
     * 计划被写入缓存后调用：若该指纹已有<b>不利</b>记忆，则把记忆时间戳刷新到「现在」。
     *
     * <h3>为什么必须有这个方法（S8 必验项，设计 §5.1.1）</h3>
     * <p>设计承诺「记忆 TTL(30min) &gt; 缓存 TTL(5min) ⇒ 同一份缓存计划不可能既抑制降级
     * 又允许降级」。但若记忆时间戳只在<b>首次观测到坏计划</b>时写入，这条承诺就有反例：</p>
     * <pre>
     *   t=0s     观测到无索引 → 记忆写入（到期 t=1800s）
     *   t=1700s  再次采样、写入缓存（缓存到期 t=2000s）
     *   t=1800s  记忆到期 → 开始允许降级
     *   t=1800~2000s 同一份缓存计划时而抑制、时而允许 ← 200s 的翻转窗口
     * </pre>
     * <p>把记忆时间戳对齐到「缓存写入」时刻，才能让「记忆比缓存活得久」成为因果关系，
     * 而不是巧合。</p>
     *
     * <h3>与既有不变量的关系（这里很容易理解错）</h3>
     * <ul>
     *   <li><b>不创建条目</b>：指纹不在记忆里就什么都不做。「从未坏过」不得因为「写了一次缓存」
     *       而变成有记录 —— 那会让记忆容量被正常 SQL 挤爆，反而挤掉真正的坏 SQL。</li>
     *   <li><b>不改变「已坏过」这一事实</b>：只动时间戳，{@code everFailed} 保持 true。</li>
     *   <li><b>不是 {@link #recordIndexed} 的替代</b>：{@code recordIndexed} 仍然<b>不得</b>
     *       刷新时间戳 —— 那条不变量禁止的是「<i>采样成功</i>延长抑制窗口」，
     *       而本方法表达的是「<i>该计划仍在使用</i>」，语义不同，因此不算撤销记忆。</li>
     * </ul>
     *
     * @param sqlDigest 指纹，null 或不存在时忽略（fail-open，不抛异常）
     */
    public synchronized void touch(String sqlDigest) {
        if (sqlDigest == null) {
            return;
        }
        Entry existing = entries.get(sqlDigest);
        if (existing == null || !existing.everFailed()) {
            // 不存在 或 从未坏过：不创建、不刷新。只有「真坏过」的记忆才有资格被延长
            return;
        }
        entries.put(sqlDigest, existing.touchAt(clock.nanoTime()));
        touches++;
    }

    // ------------------------------------------------------------------
    // 读取
    // ------------------------------------------------------------------

    /**
     * 该指纹是否应被抑制降级（= 曾经观测到不走索引，且记忆未过期）。
     *
     * <p>过期条目会被<b>立即移除</b>：记忆的容量同样是稀缺资源，
     * 过期条目继续占位会把真正新鲜的抑制挤出去（放大漏报）。</p>
     *
     * @param sqlDigest 指纹，null 返回 false
     * @return true 表示「曾见过更坏的计划」，不得降级
     */
    public synchronized boolean isSuppressed(String sqlDigest) {
        if (sqlDigest == null) {
            return false;
        }
        Entry entry = entries.get(sqlDigest);
        if (entry == null) {
            return false;
        }
        if (isExpired(entry)) {
            entries.remove(sqlDigest);
            expirations++;
            return false;
        }
        if (!entry.everFailed()) {
            return false;
        }
        suppressions++;
        return true;
    }

    /** 当前跟踪的指纹数（含未形成抑制的条目）。 */
    public synchronized int size() {
        return entries.size();
    }

    /** 容量上限（{@code maxTrackedFingerprints}）。 */
    public int getMaxEntries() {
        return maxEntries;
    }

    /** 批量淘汰后的保留水位（{@code floor(maxEntries * 0.9)}，至少为 1）。 */
    public int getRetainEntries() {
        return retainEntries;
    }

    /** 调用 {@link #isSuppressed} 且返回 true 的累计次数（S5 的 {@code planSuppressedByMemory}）。 */
    public synchronized long getSuppressions() {
        return suppressions;
    }

    /** {@link #recordNoIndex} 的累计调用次数。 */
    public synchronized long getNegativeRecords() {
        return negativeRecords;
    }

    /** {@link #recordIndexed} 的累计调用次数。 */
    public synchronized long getPositiveRecords() {
        return positiveRecords;
    }

    /** 因容量淘汰而丢弃的条目数（含被丢弃的负向记忆 —— 这是漏报方向的风险，需要可观测）。 */
    public synchronized long getEvictions() {
        return evictions;
    }

    /** 批次淘汰的<b>动作次数</b>（区别于 {@link #getEvictions()} 的条目数，用于验证批量语义）。 */
    public synchronized long getEvictionRounds() {
        return evictionRounds;
    }

    /** TTL 过期导致移除的次数。 */
    public synchronized long getExpirations() {
        return expirations;
    }

    /**
     * {@link #touch} 成功延长记忆窗口的累计次数。
     *
     * <p>运维含义：该值长期为 0 说明「从未有过坏记忆被缓存写入续期」，
     * 即 §5.1.1 的 TTL 对齐机制从未真正生效过（可能一直是好计划）。</p>
     */
    public synchronized long getTouches() {
        return touches;
    }

    // ------------------------------------------------------------------
    // 清除（唯一合法的两条「减悲观」路径之一）
    // ------------------------------------------------------------------

    /** 清空全部记忆（JMX {@code clearNegativePlanningMemory()} 的落点）。不清零计数器。 */
    public synchronized void clear() {
        entries.clear();
    }

    /**
     * 清除单个指纹的记忆（确认某条 SQL 的索引已修复后的定点兜底）。
     *
     * @param sqlDigest 指纹，null 时忽略
     */
    public synchronized void clear(String sqlDigest) {
        if (sqlDigest == null) {
            return;
        }
        entries.remove(sqlDigest);
    }

    // ------------------------------------------------------------------
    // 内部
    // ------------------------------------------------------------------

    /** 过期判定：单调时间差，不做绝对时刻比较（见类注释「三」）。 */
    private boolean isExpired(Entry entry) {
        return clock.nanoTime() - entry.recordedAtNanos > ttlNanos;
    }

    /**
     * 容量守卫：<b>写入新键之前</b>调用，若已满则先淘汰出一整批，再把名额让给新键。
     *
     * <p>为什么在写入前处理而不是写入后处理：写入后处理会让「先胀到 capacity+1 再压回 90%」
     * 成为每次越界的固定节奏 —— 每次越界都白扔掉 10 条，而其中只有 1 条是新键本可以放下的。
     * 写入前处理则把表<b>钉在最多 capacity 条</b>，每轮批次淘汰换来的 10 个空位能被后续 10 次
     * 新写入用完，批次动作频率从「每个新键一次」降到「每 10 个新键一次」。</p>
     *
     * <p>淘汰按 LRU 顺序（最久未被访问的先走）。淘汰负向记忆是<b>漏报方向</b>的代价，
     * 因此每一次批次淘汰都被计数（{@link #getEvictionRounds()} / {@link #getEvictions()}），
     * 可以据此发现「容量配小了」，而不是让它安静地发生。</p>
     */
    private void makeRoomForNewEntry() {
        if (entries.size() < maxEntries) {
            return;
        }
        evictionRounds++;
        while (entries.size() > retainEntries) {
            Iterator<String> it = entries.keySet().iterator();
            if (!it.hasNext()) {
                return;
            }
            it.next();
            it.remove();
            evictions++;
        }
    }

    /**
     * 单个指纹的记忆条目（不可变；每次更新都产生新实例，避免共享可变状态）。
     *
     * <p>放在类的最后：Checkstyle {@code InnerTypeLast} 要求内部类型声明在所有成员之后。</p>
     */
    private static final class Entry {

        private final long recordedAtNanos;
        private final boolean everFailed;
        private final int observations;

        private Entry(long recordedAtNanos, boolean everFailed, int observations) {
            this.recordedAtNanos = recordedAtNanos;
            this.everFailed = everFailed;
            this.observations = observations;
        }

        /** 已存在的条目再次观测到「不走索引」：事实保持为真，时间戳不动。 */
        private Entry markNegative() {
            return new Entry(recordedAtNanos, true, observations + 1);
        }

        /** 已存在的条目再次被采样（无论结果如何）：只累加观测次数，不改变事实与时间戳。 */
        private Entry markSampled() {
            return new Entry(recordedAtNanos, everFailed, observations + 1);
        }

        /**
         * 计划写入缓存：把时间戳对齐到「缓存写入」时刻（见 {@code touch} 的说明）。
         *
         * <p>只搬时间戳，「坏过」的事实与观测次数不变。</p>
         *
         * @param nowNanos 当前单调时钟
         * @return 时间戳刷新后的条目
         */
        private Entry touchAt(long nowNanos) {
            return new Entry(nowNanos, everFailed, observations);
        }

        private boolean everFailed() {
            return everFailed;
        }
    }
}
