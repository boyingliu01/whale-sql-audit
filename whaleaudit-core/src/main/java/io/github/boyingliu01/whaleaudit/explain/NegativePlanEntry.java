package io.github.boyingliu01.whaleaudit.explain;

/**
 * {@link NegativePlanMemory} 的<b>单条记忆</b>：一个 SQL 指纹的「负面计划」事实与时间戳。
 *
 * <h3>为什么从 {@code NegativePlanMemory} 拆出来</h3>
 * <p>它原先是一个嵌套的 {@code private static final class}，紧跟在 400 多行的记忆表
 * 实现之后（Checkstyle 要求内部类型放最后，于是它与使用它的代码相隔很远）。
 * 抽成独立类之后：</p>
 * <ul>
 *   <li>它是<b>不可变值对象</b>（三个 final 字段，每个「修改」都返回新实例），
 *       与记忆表的并发/淘汰策略毫无耦合，可以单独审阅与测试；</li>
 *   <li>记忆表的读起来只剩「表操作」，不再被值对象的构造函数夹在中间。</li>
 * </ul>
 *
 * <h3>为什么是「不可变 + 返回新实例」</h3>
 * <p>记忆表对外提供的读取（{@code touch}、{@code recordXxx}）都是在
 * {@code synchronized} 块里「读—改—写」，但读者（{@code isSuppressed}）是并发进入的。
 * 让条目不可变，意味着任何线程拿到的引用在它的生命周期内<b>永远自洽</b>
 * —— 不会出现「读到 everFailed 的旧值但 observations 的新值」这种撕裂组合。
 * 这比用 volatile 逐字段发布既简单又更强。</p>
 *
 * <h3>为什么「时间戳不动」是有意的（{@link #markNegative()} / {@link #markSampled()}）</h3>
 * <p>{@code recordedAtNanos} 不是「最后更新时间」，而是<b>本条记忆的起算点</b>，
 * TTL 从它开始计。若每次再观测都刷新它，一条被反复看到的慢 SQL 会永远不过期，
 * 记忆就退化成了永久封禁 —— 那不是「记住它坏过」，而是「不许它再被采样」。</p>
 *
 * @see NegativePlanMemory
 */
final class NegativePlanEntry {

    private final long recordedAtNanos;
    private final boolean everFailed;
    private final int observations;

    /**
     * @param recordedAtNanos 本条记忆的起算时刻（单调时钟纳秒）
     * @param everFailed      是否曾经观测到「不走索引」
     * @param observations    累计观测次数
     */
    NegativePlanEntry(long recordedAtNanos, boolean everFailed, int observations) {
        this.recordedAtNanos = recordedAtNanos;
        this.everFailed = everFailed;
        this.observations = observations;
    }

    /**
     * 已存在的条目再次观测到「不走索引」：事实保持为真，时间戳不动（见类注释）。
     *
     * @return 观测次数 +1 的新条目
     */
    NegativePlanEntry markNegative() {
        return new NegativePlanEntry(recordedAtNanos, true, observations + 1);
    }

    /**
     * 已存在的条目再次被采样（无论结果如何）：只累加观测次数，不改变事实与时间戳。
     *
     * @return 观测次数 +1 的新条目
     */
    NegativePlanEntry markSampled() {
        return new NegativePlanEntry(recordedAtNanos, everFailed, observations + 1);
    }

    /**
     * 计划写入缓存：把时间戳对齐到「缓存写入」时刻（见 {@link NegativePlanMemory#touch} 的说明）。
     *
     * <p>只搬时间戳，「坏过」的事实与观测次数不变。</p>
     *
     * @param nowNanos 当前单调时钟
     * @return 时间戳刷新后的条目
     */
    NegativePlanEntry touchAt(long nowNanos) {
        return new NegativePlanEntry(nowNanos, everFailed, observations);
    }

    /**
     * 是否曾经观测到「不走索引」。
     *
     * @return true=坏过
     */
    boolean everFailed() {
        return everFailed;
    }

    /**
     * 本条记忆的起算时刻（TTL 从此计算）。
     *
     * @return 单调时钟纳秒
     */
    long recordedAtNanos() {
        return recordedAtNanos;
    }
}
