package io.github.boyingliu01.whaleaudit.explain;

/**
 * 单调时钟抽象：计划缓存与负向计划记忆的<b>唯一</b>时间来源。
 *
 * <h3>为什么不用 {@code System.currentTimeMillis()}</h3>
 * <p>本包的 TTL 是<b>安全参数</b>，不是单纯的性能参数：</p>
 * <ul>
 *   <li>{@link NegativePlanMemory} 的安全方向是「宁可多抑制降级，也不要漏抑制」。
 *       墙钟被 NTP 回拨时，「已过期」的条目会重新变成「未过期」（抑制面无限扩大），
 *       或未过期条目提前作废（抑制失效 → 错误降级）。</li>
 *   <li>{@link PlanCache} 与 {@link NegativePlanMemory} 必须对「时间流逝了多少」有
 *       <b>一致</b>的理解，否则「记忆一定比缓存活得久」这个约束会因两套时钟的偏差而失效。
 *       设计 §5.1.1（R2 评审 FC-03 采纳）明确要求两者统一用单调时钟。</li>
 * </ul>
 * <p>{@link System#nanoTime()} 单调非降，且 JDK 保证「同一 JVM 内两次取值的差」有意义
 * （允许回绕，用减法比较仍正确），因此本包内部只保存<b>相对时间</b>，
 * 从不保存绝对截止时刻。</p>
 *
 * <h3>为什么抽成接口</h3>
 * <p>不是为了「可替换实现」这种泛化，而是为了<b>可测</b>：TTL 是几百秒到半小时的单元，
 * 若直接调用 {@code System.nanoTime()}，测试只能 {@code Thread.sleep}（慢、且在高负载 CI 上不稳定）。
 * 注入时钟后，测试用「假时钟推进」代替真实等待，几百秒的过期路径在微秒内可验证。</p>
 *
 * <p>实现必须<b>无状态且线程安全</b>：缓存本身是多线程共享的，时钟若是可变对象会成为新的竞态点。</p>
 */
public interface NanoClock {

    /**
     * 系统单调时钟（默认实现）。
     *
     * <p>写成 {@code static final} 字段而不是工厂方法 {@code system()}：
     * 它是无状态的单例常量，工厂方法会让调用方误以为「每次调用拿到的是不同实例」。
     * 仓库里 4 处 {@code A_FieldDef} 的既有写法也统一为静态常量。</p>
     */
    NanoClock SYSTEM = new SystemNanoClock();

    /**
     * 当前单调时间（纳秒）。
     *
     * <p>只保证「同一实现内两次取值的差」有意义，<b>绝对值没有任何外部含义</b>
     * （{@code System.nanoTime()} 的起点是任意值）。因此调用方只能做差，
     * 不能把它当成时间戳写入日志或做跨进程比较。</p>
     *
     * @return 纳秒时间读数
     */
    long nanoTime();
}

