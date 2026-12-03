package io.github.boyingliu01.whaleaudit.explain;

import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;

/**
 * 计划采集熔断器（设计 §3.3.1 / R1 需求评审 MC-01 采纳）。
 *
 * <h3>一、为什么必须有熔断（被采纳的问题陈述）</h3>
 * <p>若目标库不可达或采集账号权限被回收，{@code ExplainConnectionProvider.borrow()}
 * 会<b>每次都失败</b>。没有熔断时，「限流 10 次/秒」会退化为
 * 「每秒 10 次无效连接尝试 + 10 条 WARN」—— 既放大日志风暴，又持续消耗连接池资源。
 * 而这一切收益为零：失败的原因不会因为多试几次而改变。</p>
 *
 * <h3>二、三态机（严格照设计 §3.3.1 的表格实现）</h3>
 * <table border="1">
 *   <caption>状态迁移</caption>
 *   <tr><th>状态</th><th>触发</th><th>行为</th></tr>
 *   <tr><td>{@link State#CLOSED}</td><td>初始 / 探测成功</td><td>正常采样；连续失败计数清零</td></tr>
 *   <tr><td>{@link State#OPEN}</td><td>连续 N={@value #FAILURE_THRESHOLD} 次失败</td>
 *       <td>暂停 {@code backoff}（默认 30s，指数翻倍至上限 5min）；期间
 *       <b>不再尝试连接、不再打日志</b>，只累加 {@code planCircuitOpen}</td></tr>
 *   <tr><td>{@link State#HALF_OPEN}</td><td>backoff 到期</td>
 *       <td>放行<b>一次</b>探测：成功 → CLOSED 且清零；失败 → OPEN 且 backoff 翻倍</td></tr>
 * </table>
 *
 * <h3>三、「日志一次化」是怎么做到的</h3>
 * <p>设计原文：「同一错误在 OPEN 期间只记 1 条（"采集已熔断，30s 后重试：&lt;原因&gt;"），
 * 恢复时记 1 条（"采集已恢复"）」。</p>
 * <p>本类的实现口径是<b>按状态迁移打点</b>，而不是按时间窗口：</p>
 * <ul>
 *   <li>进入 OPEN 时打 <b>1 条 WARN</b>（含原因与本次要等多久）；</li>
 *   <li>从 OPEN 回到 CLOSED（即 HALF_OPEN 探测成功）时打 <b>1 条 INFO</b>；</li>
 *   <li>{@link #allowRequest()} 在 OPEN 期间被高频调用（每个排队请求一次），
 *       但<b>它只累加计数、不写日志</b> —— 这是「OPEN 期间不再打日志」的落地方式；</li>
 *   <li>HALF_OPEN 探测再失败 → 回 OPEN，<b>不再重复打 WARN</b>：对运维而言
 *       「又失败了」不构成新信息，反复打反而把首次那条淹掉。真正需要新信息的情况是
 *       「它又恢复了一次」——那一次会重新打 WARN/INFO 对。</li>
 * </ul>
 * <p>这样做的额外好处：日志条数与「熔断周期数」成正比，而不是与流量成正比，
 * 与流量解耦后日志量上界可预测。</p>
 *
 * <h3>四、为什么时间源必须注入（{@link NanoClock}）</h3>
 * <p>backoff 是 30s 起的量级。若直接 {@code System.nanoTime()}，单测要么
 * {@code Thread.sleep(30_000)}（慢且 CI 上不稳），要么退化成「只测状态字段不测迁移」。
 * 注入时钟后，30s / 60s / 5min 的整条退避曲线在微秒内可验证（沿用 S2/S3 的口径：
 * <b>测试里不出现 sleep</b>）。</p>
 *
 * <h3>五、线程安全</h3>
 * <p>状态迁移用实例锁（{@code synchronized}）：迁移本身极低频（每个熔断周期数次），
 * 而 {@link #allowRequest()} 内部读状态 + 可能在等待期后迁移，必须原子，
 * 否则并发下会有多个线程同时被判为「HALF_OPEN 放行者」，一次探测变成多次连接尝试 ——
 * 恰好是熔断要避免的事。用 {@code AtomicBoolean} 也能表达「只放行一个探测」，
 * 但要同时维护 {@code sinceNanos} / {@code consecutiveFailures} / {@code backoffNanos}
 * 三者的一致性，显式锁比多字段 CAS 更易读、更难写错。</p>
 */
public final class PlanCollectionCircuitBreaker {

    /** 连续失败多少次进入 OPEN（设计 §3.3.1：N=5）。 */
    public static final int FAILURE_THRESHOLD = 5;

    /** 首次退避（设计 §3.3.1：默认 30s）。 */
    public static final long DEFAULT_INITIAL_BACKOFF_MILLIS = 30_000L;

    /** 退避上限（设计 §3.3.1：5min）。 */
    public static final long DEFAULT_MAX_BACKOFF_MILLIS = 300_000L;

    private static final org.slf4j.Logger LOG =
            org.slf4j.LoggerFactory.getLogger(PlanCollectionCircuitBreaker.class);

    private final NanoClock clock;
    private final long initialBackoffNanos;
    private final long maxBackoffNanos;
    /** 连续失败阈值（issue #65：可由 ExplainConfig 覆盖，默认沿用 FAILURE_THRESHOLD）。 */
    private final int failureThreshold;

    /** 当前状态（由实例锁保护；volatile 只为了让 {@link #state()} 无锁读）。 */
    private volatile State state = State.CLOSED;

    /** 连续失败计数（CLOSED 期间累加；探测成功或进入 CLOSED 时清零）。 */
    private int consecutiveFailures;

    /** 进入 OPEN 的时刻（单调纳秒），用于判定 backoff 是否到期。 */
    private long openedAtNanos;

    /** 当前退避时长（每次进入 OPEN 时按 2 倍增长，封顶 {@link #maxBackoffNanos}）。 */
    private long currentBackoffNanos;

    /** 防止「HALF_OPEN 探测中」被第二个线程重复放行（值语义而非状态枚举，便于回滚）。 */
    private final AtomicBoolean probeInFlight = new AtomicBoolean(false);

    /** 进入 OPEN 的累计次数（每次 CLOSED → OPEN 记 1，含 HALF_OPEN 探测失败回 OPEN）。 */
    private long openCount;

    /** 累计放行次数（含 CLOSED 期间的正常放行与 HALF_OPEN 的探测放行）。 */
    private long allowedCount;

    /** 因 OPEN/探测中而被拒绝的次数（对应指标 {@code planCircuitOpen}）。 */
    private long rejectedCount;

    /** 用默认退避参数（30s 起、5min 封顶）与系统单调时钟构造。 */
    public PlanCollectionCircuitBreaker() {
        this(NanoClock.SYSTEM, DEFAULT_INITIAL_BACKOFF_MILLIS, DEFAULT_MAX_BACKOFF_MILLIS);
    }

    /**
     * 测试用构造器：注入时钟与退避参数。
     *
     * <p>为什么把退避参数也开放：设计只固定了「默认 30s / 上限 5min」，
     * 但「退避曲线」本身（30 → 60 → 120 → 240 → 300 封顶）才是需要被断言的行为。
     * 用默认值测这条曲线要推进 5 分钟假时钟，虽然可行（假时钟不花真实时间），
     * 但断言里会出现一堆与语义无关的大数字；用 1s/4s 的小参数能让断言直接对着
     * 「翻倍 / 封顶」两件事写。</p>
     *
     * @param clock               单调时钟，不可为 null
     * @param initialBackoffMillis 首次退避毫秒数，必须为正
     * @param maxBackoffMillis    退避上限毫秒数，必须 {@code >= initialBackoffMillis}
     * @throws IllegalArgumentException 参数非法（构造期 fail-fast：熔断参数配错会让护栏失效）
     */
    @SuppressFBWarnings(value = "CT_CONSTRUCTOR_THROW",
            justification = "构造期 fail-fast 校验，属设计意图：退避参数非法必须当场失败，"
                    + "否则熔断退化成「每请求一次无效连接」的噪音源")
    /**
     * 全参构造器（issue #65）：阈值与退避都可注入。
     *
     * @param failureThreshold 连续失败多少次进入 OPEN；非正数时回落默认值，
     *                         避免「0 次失败即熔断」这种配置笔误把采集全关掉
     */
    public PlanCollectionCircuitBreaker(NanoClock clock, long initialBackoffMillis,
                                        long maxBackoffMillis, int failureThreshold) {
        if (clock == null) {
            throw new IllegalArgumentException("clock 不得为 null");
        }
        requirePositive(initialBackoffMillis, "initialBackoffMillis");
        requirePositive(maxBackoffMillis, "maxBackoffMillis");
        if (maxBackoffMillis < initialBackoffMillis) {
            throw new IllegalArgumentException("maxBackoffMillis(" + maxBackoffMillis
                    + ") 不得小于 initialBackoffMillis(" + initialBackoffMillis + ")");
        }
        this.failureThreshold = failureThreshold > 0 ? failureThreshold : FAILURE_THRESHOLD;
        this.clock = clock;
        this.initialBackoffNanos = TimeUnit.MILLISECONDS.toNanos(initialBackoffMillis);
        this.maxBackoffNanos = TimeUnit.MILLISECONDS.toNanos(maxBackoffMillis);
        this.currentBackoffNanos = this.initialBackoffNanos;
    }

    public PlanCollectionCircuitBreaker(NanoClock clock, long initialBackoffMillis, long maxBackoffMillis) {
        this(clock, initialBackoffMillis, maxBackoffMillis, FAILURE_THRESHOLD);
    }

    private static void requirePositive(long value, String name) {
        if (value <= 0L) {
            throw new IllegalArgumentException(name + " 必须为正数: " + value);
        }
    }

    /**
     * 是否允许本次请求尝试采集（<b>采样侧每个请求调用一次</b>）。
     *
     * <p>语义逐态：</p>
     * <ul>
     *   <li>{@link State#CLOSED} → true（正常采样）；</li>
     *   <li>{@link State#OPEN} 且 backoff 未到期 → false，累加 {@code rejectedCount}
     *       （<b>不写日志</b>，见类注释「三」）；</li>
     *   <li>{@link State#OPEN} 且 backoff 已到期 → 原子地迁移到 {@link State#HALF_OPEN}
     *       并<b>只放行一个</b>探测（并发调用中其余线程看到探测中标志即为 false）。</li>
     * </ul>
     *
     * @return true 表示调用方可以借连接执行 EXPLAIN；<b>拿到 true 后必须</b>用
     *         {@link #recordSuccess()} 或 {@link #recordFailure(Throwable)} 回报结果，
     *         否则 HALF_OPEN 的「探测中」标志会一直挂着，熔断器再无探测机会
     */
    @SuppressFBWarnings(value = "CRLF_INJECTION_LOGS",
            justification = "CRLF_INJECTION_LOGS 日志实参为熔断状态机自身的计数/退避秒数/异常消息，"
                    + "内部生成，非外部不可信输入，无日志注入面")
    public synchronized boolean allowRequest() {
        if (state == State.CLOSED) {
            allowedCount++;
            return true;
        }
        if (state == State.HALF_OPEN) {
            // 已有一次探测在飞：其余线程不得再发起（否则「放行 1 次」变成放行 N 次）
            if (probeInFlight.compareAndSet(false, true)) {
                allowedCount++;
                return true;
            }
            rejectedCount++;
            return false;
        }
        return allowFromOpen();
    }

    /**
     * OPEN 态的放行判定（从 {@link #allowRequest()} 抽出：让主流程只留一条 3 分支的骨架，
     * 环复杂度留在门禁阈值内）。
     */
    private boolean allowFromOpen() {
        if (clock.nanoTime() - openedAtNanos < currentBackoffNanos) {
            rejectedCount++;
            return false;
        }
        state = State.HALF_OPEN;
        if (probeInFlight.compareAndSet(false, true)) {
            allowedCount++;
            if (LOG.isInfoEnabled()) {
                LOG.info("whaleAudit 计划采集熔断退避到期，放行 1 次探测（half-open）");
            }
            return true;
        }
        rejectedCount++;
        return false;
    }

    /**
     * 记录一次探测/采样成功。
     *
     * <p>语义：连续失败计数清零；若此前处于 HALF_OPEN（探测中）则回到 CLOSED，
     * 退避时长重置为初始值，并打<b>一条 INFO</b>（设计 §3.3.1 的「恢复时记 1 条」）。
     * CLOSED 状态下的成功是常见路径，<b>不打日志</b>（否则就是每采样一次一条日志）。</p>
     */
    public synchronized void recordSuccess() {
        consecutiveFailures = 0;
        probeInFlight.set(false);
        if (state != State.HALF_OPEN) {
            return;
        }
        state = State.CLOSED;
        currentBackoffNanos = initialBackoffNanos;
        if (LOG.isInfoEnabled()) {
            LOG.info("whaleAudit 计划采集已恢复（half-open 探测成功），退避重置为 {}s",
                    TimeUnit.NANOSECONDS.toSeconds(initialBackoffNanos));
        }
    }

    /**
     * 记录一次失败。
     *
     * <p>语义分两态：</p>
     * <ul>
     *   <li>CLOSED：连续失败计数 +1；达到 {@value #FAILURE_THRESHOLD} 次则进入 OPEN
     *       并打<b>一条 WARN</b>（含原因与重试间隔）；</li>
     *   <li>HALF_OPEN（探测失败）：回到 OPEN，<b>退避翻倍</b>（封顶），
     *       并且<b>不再重复打 WARN</b>（见类注释「三」）。</li>
     * </ul>
     *
     * @param cause 失败原因，可为 null（不代表失败原因缺失，只代表调用方没拿到具体异常）
     */
    @SuppressFBWarnings(value = "CRLF_INJECTION_LOGS",
            justification = "CRLF_INJECTION_LOGS 日志实参为熔断状态机自身的计数/退避秒数/异常消息，"
                    + "内部生成，非外部不可信输入，无日志注入面")
    public synchronized void recordFailure(Throwable cause) {
        probeInFlight.set(false);
        if (state == State.HALF_OPEN) {
            // 探测失败：回 OPEN 并翻倍退避。日志一次化：这里刻意不打 WARN（见类注释「三」）
            currentBackoffNanos = Math.min(currentBackoffNanos * 2L, maxBackoffNanos);
            enterOpen(false, cause);
            return;
        }
        consecutiveFailures++;
        if (consecutiveFailures < failureThreshold) {
            return;
        }
        currentBackoffNanos = state == State.OPEN ? currentBackoffNanos : initialBackoffNanos;
        enterOpen(true, cause);
    }

    /**
     * 迁移到 OPEN（唯一入口，保证 {@code openedAtNanos}/{@code openCount}/日志三处一致）。
     *
     * @param logWarn true=打 WARN（首次进入 OPEN）；false=静默（HALF_OPEN 探测再失败）
     */
    private void enterOpen(boolean logWarn, Throwable cause) {
        state = State.OPEN;
        openedAtNanos = clock.nanoTime();
        openCount++;
        if (!logWarn || !LOG.isWarnEnabled()) {
            return;
        }
        LOG.warn("whaleAudit 计划采集已熔断（连续 {} 次采集失败），{}s 后重试：{}", // NOPMD GuardLogStatement 已在本方法开头判过 LOG.isWarnEnabled()（第 265 行），此处无需重复守卫
                failureThreshold, TimeUnit.NANOSECONDS.toSeconds(currentBackoffNanos), reasonOf(cause));
    }

    /**
     * 取失败原因的可读文本（<b>不带堆栈</b>，也不含 SQL / 口令）。
     *
     * <p>用「简单类名 + 消息」而不是 {@code throwable.toString()}：后者对部分驱动会把
     * 连接串（含口令）拼进消息。这里只透传驱动消息，且调用方传入的异常本就不含口令
     * （NFR-10 由 {@link ExplainConnectionProvider} 实现方保证）。</p>
     */
    private static String reasonOf(Throwable cause) {
        if (cause == null) {
            return "unknown";
        }
        String message = cause.getMessage();
        String type = cause.getClass().getSimpleName().toLowerCase(Locale.ROOT);
        return message == null || message.isEmpty() ? type : type + ": " + message;
    }

    /** 当前状态（无锁读；用于指标与测试，不驱动任何业务分支）。 */
    public State state() {
        return state;
    }

    /** 进入 OPEN 的累计次数（每次 CLOSED → OPEN 记 1，含探测失败回 OPEN）。 */
    public synchronized long getOpenCount() {
        return openCount;
    }

    /** 累计放行次数。 */
    public synchronized long getAllowedCount() {
        return allowedCount;
    }

    /** 因 OPEN/探测中而被拒绝的次数（指标 {@code planCircuitOpen} 的来源）。 */
    public synchronized long getRejectedCount() {
        return rejectedCount;
    }

    /** 当前退避时长（秒），用于运维观测与测试断言退避曲线。 */
    public synchronized long getCurrentBackoffSeconds() {
        return TimeUnit.NANOSECONDS.toSeconds(currentBackoffNanos);
    }

    /** 当前连续失败计数。 */
    public synchronized int getConsecutiveFailures() {
        return consecutiveFailures;
    }

    /**
     * 熔断状态。
     *
     * <p>放在类末尾：Checkstyle {@code InnerTypeLast} 要求内部类型声明在所有成员之后
     * （S3 就是在这条上吃了 35 个 error）。</p>
     */
    public enum State {
        /** 正常采样。 */
        CLOSED,
        /** 熔断中：不借连接、不打日志、只计数。 */
        OPEN,
        /** 退避到期：放行 1 次探测。 */
        HALF_OPEN
    }
}
