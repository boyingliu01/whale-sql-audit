package io.github.boyingliu01.whaleaudit.explain;

import java.util.concurrent.TimeUnit;

/**
 * 计划采集限流器：<b>固定窗口计数器</b>，每秒最多放行 N 次（NFR-2 / 设计 §3.1）。
 *
 * <h3>一、为什么是固定窗口而不是令牌桶</h3>
 * <p>设计文档两处表述不一致：§3.1 的表格写「令牌桶（默认 10 次/秒）」，
 * §6 的配置项表只写「每秒最大 EXPLAIN 次数」。本类选<b>固定窗口</b>，理由：</p>
 * <ul>
 *   <li>要守的约束是「<b>对目标库的持续负载</b> &le; 3.9ms/秒」（NFR-2），
 *       它是个长期平均量，固定窗口的长期平均与令牌桶相同（都是每秒 N 次）；</li>
 *   <li>固定窗口只有 2 个状态（窗口起点 + 窗口内计数），是 3 行代码；
 *       令牌桶要维护令牌数与上次补充时刻并做浮点/整数换算，代码量与出错面都更大，
 *       而本类<b>不提供</b>「允许突发」这个令牌桶的核心好处 —— 采集本来就是低频旁路，
 *       突发能力对它是负价值（Burst 越大，瞬时压力越大）；</li>
 *   <li>固定窗口的已知缺陷是「跨窗口边界双倍突发」（窗口末尾 N 次 + 下一窗口开头 N 次）。
 *       在 N=10/s 的量级下，最坏瞬时是 2N=20 次/秒 —— 折算成服务端成本 &le; 7.8ms/秒，
 *       仍远低于 NFR-2 的 3.9ms/秒对应的 10 次（实际是它的两倍，但绝对值依然是「可忽略」区间，
 *       见设计 §3.1.1 的量化：100 次/秒也仅 0.039 核）。</li>
 * </ul>
 * <p><b>这是一处有据偏离文档措辞的实现选择，已在切片报告里显式声明。</b></p>
 *
 * <h3>二、为什么用「窗口对齐」而不是「首次调用后 1 秒」</h3>
 * <p>{@code now / windowNanos} 取整得到窗口序号：窗口按单调时钟的绝对刻度对齐，
 * 不依赖「第一次调用发生在何时」。好处是行为完全确定（给定时钟读数即可预测），
 * 测试里不需要「先构造一个起点」这种状态。</p>
 *
 * <h3>三、时间源</h3>
 * <p>复用包内统一的 {@link NanoClock}（单调、可注入）。绝不能用
 * {@code System.currentTimeMillis()}：墙钟回拨会让窗口序号倒退，
 * 限流器会把「已经用掉的配额」当成新的，造成短时超额放行。</p>
 *
 * <h3>四、线程安全</h3>
 * <p>只有 {@link ExplainSidecar} 的<b>单个采样线程</b>会调用 {@link #tryAcquire()}，
 * 因此不需要同步 —— 这里显式声明「不保证多线程正确」是为了避免后来者
 * 把它当通用限流器复用到多线程场景（那样窗口序号与计数的读改写会丢更新）。
 * 若将来确需多线程，改为 {@code synchronized} 即可，不影响调用方语义。</p>
 */
final class PlanRateLimiter {

    /** 窗口长度：1 秒（配置项语义就是「每秒 N 次」）。 */
    private static final long WINDOW_NANOS = TimeUnit.SECONDS.toNanos(1L);

    private final int permitsPerWindow;
    private final NanoClock clock;

    /** 当前窗口序号（{@code nanoTime / WINDOW_NANOS}）。 */
    private long currentWindow = Long.MIN_VALUE;

    /** 当前窗口内已放行的次数。 */
    private int usedInWindow;

    /** 累计被限流拒绝的次数（指标 {@code planRateLimited}）。 */
    private long limitedCount;

    /**
     * @param permitsPerWindow 每窗口放行次数，必须为正（{@code <= 0} 会让采集永久停摆，
     *                         属配置错误而非「关闭」；调用方须保证配置合法）
     * @param clock            单调时钟，不可为 null
     * @throws IllegalArgumentException 参数非法（构造期 fail-fast：限流器配额算错等于护栏失效）
     */
    PlanRateLimiter(int permitsPerWindow, NanoClock clock) {
        if (clock == null) {
            throw new IllegalArgumentException("clock 不得为 null");
        }
        if (permitsPerWindow <= 0) {
            throw new IllegalArgumentException("permitsPerWindow 必须为正整数: " + permitsPerWindow);
        }
        this.permitsPerWindow = permitsPerWindow;
        this.clock = clock;
    }

    /**
     * 尝试获取一次采集配额。
     *
     * @return true=允许执行一次 EXPLAIN；false=本窗口配额已用尽（调用方计数后跳过）
     */
    boolean tryAcquire() {
        long window = clock.nanoTime() / WINDOW_NANOS;
        if (window != currentWindow) {
            // 进入新窗口：重置配额。用「窗口序号不等」而非「时间差 >= 1s」判定，
            // 保证窗口严格对齐，不出现「永远差一点点」的漂移累积
            currentWindow = window;
            usedInWindow = 0;
        }
        if (usedInWindow >= permitsPerWindow) {
            limitedCount++;
            return false;
        }
        usedInWindow++;
        return true;
    }

    /** 累计被限流拒绝的次数（指标 {@code planRateLimited} 的来源）。 */
    long getLimitedCount() {
        return limitedCount;
    }

    /** 每窗口放行次数（= {@code rateLimitPerSecond}）。 */
    int getPermitsPerWindow() {
        return permitsPerWindow;
    }
}
