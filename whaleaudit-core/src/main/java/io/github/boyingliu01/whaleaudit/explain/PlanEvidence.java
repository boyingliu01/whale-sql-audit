package io.github.boyingliu01.whaleaudit.explain;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 缓存的计划证据：一条 {@link PlanResult} 加上「它是什么时候、对哪段 SQL、采了几次」的元数据，
 * 全部字段不可变（REQ-E3 / SF-1：任何基于计划的结论都必须携带采样证据）。
 *
 * <h3>一、为什么时间戳是「单调纳秒」而不是墙钟</h3>
 * <p>{@link #observedAtNanos()} 与 {@link PlanCache} 的 TTL 判定同源（见 {@link NanoClock}），
 * 目的是让「这条证据有多旧」与「还能不能命中」由<b>同一个时间轴</b>回答。
 * 代价是它对人不可读；对外的可读时间（{@code sampledAt}）由 filter 层的证据展示补齐 ——
 * 本类不保存墙钟，避免出现「缓存已过期而记忆未过期」这类由两套时钟引起的分歧（设计 §5.1.1 FC-03）。</p>
 *
 * <h3>二、为什么冗余存一份 {@code sqlDigest}</h3>
 * <p>键（{@code planKey}）是四段拼接的复合键，无法反解出 SQL 身份。排查时需要回答
 * 「这条证据对应哪段 SQL」，若只能看键就得靠人肉拆串，且 {@code schemaVersion}/
 * {@code configVersion} 里出现分隔符时会拆错。冗余一份摘要让诊断不依赖键的格式（见 {@link #toString()}）。</p>
 *
 * <h3>三、为什么 {@code sampleCount} 在构造期被规整</h3>
 * <p>它表达「该指纹累计采样了多少次」（SF-1：观察次数是证据的一部分）。
 * 0 或负数在语义上不成立（「采样 0 次」却拿到了计划），若放行会让证据自相矛盾；
 * 收敛为 1 表达「至少采样过一次」，既不撒谎也不抛异常 ——
 * 证据构造不应成为旁路采集的失败点（HC-1 fail-open）。</p>
 *
 * <p>本类不可变、线程安全。</p>
 */
public final class PlanEvidence {

    /**
     * TTL 秒数的上界（约 292 年）：保证 {@link TimeUnit#SECONDS#toNanos(long)} 不会溢出。
     * 取 {@code Long.MAX_VALUE / 1_000_000_000L} 即可，写成常量是为了让「这里做过上界保护」可见。
     */
    static final long MAX_TTL_SECONDS = Long.MAX_VALUE / 1_000_000_000L;

    /**
     * 单行化需要转义的字符表（CR/LF/TAB → 可见转义序列）。
     *
     * <p>为什么只转义这三个：{@code toString()} 的用途是打日志/进证据，
     * 换行会让一条日志断成多行、TAB 会打乱对齐；其余控制字符极少出现在
     * {@code sqlDigest}（本身就是 {@code sha256:<hex>}）中，无需处理。</p>
     */
    private static final Map<Character, String> ONE_LINE_ESCAPES;
    /** 单行转义时按原长预留的余量：常见转义序列（\n / \t / \"）每处最多多 1 个字符。 */
    private static final int ESCAPE_HEADROOM = 8;
    /** 单行转义表条目数：map 按「表项数 / 0.75」建初始容量可以免扩容。 */
    private static final int ONE_LINE_ESCAPE_COUNT = 4;

    static {
        Map<Character, String> m = new HashMap<Character, String>(ONE_LINE_ESCAPE_COUNT);
        m.put('\r', "\\r");
        m.put('\n', "\\n");
        m.put('\t', "\\t");
        ONE_LINE_ESCAPES = Collections.unmodifiableMap(m);
    }

    private final PlanResult plan;
    private final long observedAtNanos;
    private final String sqlDigest;
    private final int sampleCount;

    /**
     * 全字段构造器。
     *
     * <p>参数个数只有 4，属正常的数据载体，故不做 Builder（与 {@link PlanResult} 同理：
     * 值对象一次给全，Builder 只会让 <b>不可变</b> 这件事变得不明显）。</p>
     *
     * @param plan         解析结果，null 视为 {@link PlanResult#unknown()}（= 没有计划证据）
     * @param observedAtNanos 单调时钟观测点，由 {@link NanoClock} 提供
     * @param sqlDigest    SQL 摘要（见 {@link PlanCache#sqlDigest(String)}），可为 null
     * @param sampleCount  该指纹累计采样次数，&lt; 1 一律收敛为 1
     */
    public PlanEvidence(PlanResult plan, long observedAtNanos, String sqlDigest, int sampleCount) {
        this.plan = plan == null ? PlanResult.unknown() : plan;
        this.observedAtNanos = observedAtNanos;
        this.sqlDigest = sqlDigest;
        this.sampleCount = sampleCount > 0 ? sampleCount : 1;
    }

    /**
     * 用「当前时刻」新建一条首采证据（{@code sampleCount = 1}）。
     *
     * <p>把时钟取值的动作收敛到工厂方法里，是为了避免调用方各自写
     * {@code new PlanEvidence(plan, System.nanoTime(), ...)} —— 那样就绕过了
     * 可注入时钟的约定，测试将无法通过推进假时钟验证 TTL。</p>
     *
     * @param plan     解析结果，null 视为 {@link PlanResult#unknown()}
     * @param sqlDigest SQL 摘要
     * @param clock    单调时钟，不可为 null
     * @return 新证据实例
     */
    static PlanEvidence of(PlanResult plan, String sqlDigest, NanoClock clock) {
        return new PlanEvidence(plan, clock.nanoTime(), sqlDigest, 1);
    }

    /** 解析结果，永不为 null（无证据时为 {@link PlanResult#unknown()}）。 */
    public PlanResult plan() {
        return plan;
    }

    /**
     * 观测时刻的单调纳秒读数。
     *
     * <p><b>只能用于做差</b>（判断新鲜度），绝对值没有外部含义，不可当时间戳展示或跨进程比较。</p>
     */
    public long observedAtNanos() {
        return observedAtNanos;
    }

    /** SQL 摘要（{@code sha256:...}），可为 null。 */
    public String sqlDigest() {
        return sqlDigest;
    }

    /** 该指纹累计采样次数，恒 &gt;= 1。 */
    public int sampleCount() {
        return sampleCount;
    }

    /**
     * 换一份计划：返回<b>新实例</b>，时间戳与采样数不变。
     *
     * <p>用于「同一键重新解析出不同计划」的场景：`put` 前可以保留原证据的采样计数，
     * 不必为了换个 plan 而丢掉累计观测次数。</p>
     *
     * @param newPlan 新计划，null 视为 {@link PlanResult#unknown()}
     * @return 新实例（本实例不变）
     */
    public PlanEvidence withPlan(PlanResult newPlan) {
        return new PlanEvidence(newPlan, observedAtNanos, sqlDigest, sampleCount);
    }

    /**
     * 换一个采样计数：返回<b>新实例</b>，计划与时间戳不变。
     *
     * @param newSampleCount 新采样数，&lt; 1 一律收敛为 1
     * @return 新实例（本实例不变）
     */
    public PlanEvidence withSampleCount(int newSampleCount) {
        return new PlanEvidence(plan, observedAtNanos, sqlDigest, newSampleCount);
    }

    /**
     * 诊断输出：把 {@code sqlDigest} 中的 CR/LF 转义，避免证据进入日志时构成换行注入面
     * （与仓库既有的 {@code CRLF_INJECTION_LOGS} 处置口径一致）。
     */
    @Override
    public String toString() {
        return "PlanEvidence{plan=" + plan + ", observedAtNanos=" + observedAtNanos
                + ", sqlDigest='" + escapeOneLine(sqlDigest) + "', sampleCount=" + sampleCount + '}';
    }

    /**
     * 把 CR/LF/TAB 转成可见转义序列；null 保持 null。
     *
     * <p>用查表代替 if/else 链：需要转义的字符只有 CR/LF/TAB 三个，
     * 查表既让「转义集合」一目了然，也把环复杂度留在门禁阈值内。</p>
     */
    private static String escapeOneLine(String raw) {
        if (raw == null) {
            return null;
        }
        StringBuilder sb = new StringBuilder(raw.length() + ESCAPE_HEADROOM);
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            String escaped = ONE_LINE_ESCAPES.get(c);
            sb.append(escaped == null ? String.valueOf(c) : escaped);
        }
        return sb.toString();
    }

    /**
     * 把秒换算为纳秒，并对上界做保护（{@code seconds * 1_000_000_000L} 在 long 下会溢出）。
     *
     * <p>为什么放在本类而不是各个 TTL 使用者里：{@link PlanCache} 与
     * {@link NegativePlanMemory} 的 TTL 都要走这一步，复制两份换算就等于给
     * 「两套时间轴算出不同的过期时刻」留了口子 —— 而 SF-3 的
     * 「记忆 TTL &gt; 缓存 TTL」正是靠两者在同一时间轴上比较才成立的。</p>
     *
     * @param seconds 秒数（&lt;= 0 视为 0）
     * @return 纳秒数，恒 &lt;= {@link Long#MAX_VALUE}（秒数超过约 292 年时按上限截断）
     */
    static long toNanos(long seconds) {
        if (seconds <= 0L) {
            return 0L;
        }
        return TimeUnit.SECONDS.toNanos(Math.min(seconds, MAX_TTL_SECONDS));
    }
}
