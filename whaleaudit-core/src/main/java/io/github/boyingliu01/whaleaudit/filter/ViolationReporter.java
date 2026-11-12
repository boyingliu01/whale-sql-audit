package io.github.boyingliu01.whaleaudit.filter;

import io.github.boyingliu01.whaleaudit.api.Violation;
import io.github.boyingliu01.whaleaudit.api.ViolationLevel;
import io.github.boyingliu01.whaleaudit.cache.NegativeCache;
import io.github.boyingliu01.whaleaudit.config.ExemptionEntry;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;

/**
 * 违规/解析失败限流上报（设计 §3.5）。
 *
 * <ul>
 *   <li>违规 → {@code whale.audit.violation} logger（WARN 级）：首见详报（结构化单行，
 *       含 ruleId/level/fingerprint/dbType/tables/desc）；同模板后续命中 5 分钟窗口
 *       限流 1 条 + 抑制计数，窗口过期后下一命中重新输出并携带上一窗口抑制数；</li>
 *   <li>解析失败 → {@code whale.audit.parse} logger（WARN 级，避免触发应用侧错误
 *       告警联动），同样按 SQL 哈希限流。</li>
 * </ul>
 *
 * <p>限流键口径：与模板缓存键同源——模板 = 参数化指纹；再叠加 ruleId/dbType 维度
 * （同一模板不同规则的违规互不抑制）。</p>
 *
 * <p><b>并发口径</b>：所有状态访问 synchronized 在 reporter 实例上。理由：上报发生在
 * 违规/解析失败路径，QPS 低（正常流量不触发），实例级互斥的锁开销可忽略；不引入
 * ConcurrentHashMap 复杂度，保持 core 零依赖。窗口计数最终一致即可（日志限流口径）。</p>
 */
public class ViolationReporter {

    /** LRU 缓存的初始容量：写出常量而非字面量 16，表明显式选择而非随手抄默认值。 */
    private static final int INITIAL_CAPACITY = 16;

    /** 负载因子：0.75 是 JDK 默认值，显式写出便于与容量一起审视。 */
    private static final float LOAD_FACTOR = 0.75f;

    /** 限流窗口：5 分钟 */
    public static final long WINDOW_MILLIS = 300_000L;

    private static final Logger VIOLATION_LOG = LoggerFactory.getLogger("whale.audit.violation");
    private static final Logger PARSE_LOG = LoggerFactory.getLogger("whale.audit.parse");

    /**
     * 例外命中留痕（INFO，独立 logger，设计 Fork 4A / DR-007）。
     *
     * <p><b>为什么不复用 {@code whale.audit.violation}</b>：豁免是经审批的预期正常路径，
     * 不是违规。混入 violation 流会污染「规则命中且阻断」类取证断言（e2e 的 ViolationCapture
     * 只挂 violation，独立 waived 流保证它<b>看不见</b>豁免，违规取证不回归）。级别定 INFO：
     * 豁免不该触发应用侧 WARN 告警联动。</p>
     */
    private static final Logger WAIVED_LOG = LoggerFactory.getLogger("whale.audit.waived");

    /**
     * 例外过期告警（WARN，独立 logger）。
     *
     * <p>过期 = 失效回阻断，是需要运维续期的信号，故用 WARN。但<b>绝不</b>放 waived 流：
     * 过期的违规并未被豁免（它重新被阻断），若混入 waived 会被 WaivedCapture 误提取成「已豁免」。
     * 违规本身仍照常走 violation 流，本告警只额外说明「它本可豁免、但例外已到期」。</p>
     */
    private static final Logger EXEMPTION_LOG = LoggerFactory.getLogger("whale.audit.exemption");

    /**
     * 降级违规的日志格式（比常规违规多一个 {@code planEvidence} 字段）。
     *
     * <p>提为常量而非内联：INFO 与 WARN 两条退路输出<b>同一份格式</b>，
     * 重复写两份字符串迟早会漂移，而这两条路是运维排查降级行为的唯一依据。</p>
     */
    private static final String DOWNGRADED_PATTERN = "whaleAudit violation | ruleId={} | level={} "
            + "| fingerprint=\"{}\" | dbType={} | tables={} | desc=\"{}\" "
            + "| planEvidence=\"{}\" | suppressedBefore={}";

    /** 常规违规日志格式（无归因时使用，与加入归因前的输出逐字一致）。 */
    private static final String PLAIN_PATTERN = "whaleAudit violation | ruleId={} | level={} "
            + "| fingerprint=\"{}\" | dbType={} | tables={} | desc=\"{}\" | suppressedBefore={}";

    /**
     * 常规违规日志格式（带归因）。
     *
     * <p>只<b>追加</b> {@code attribution} 片段，既有字段顺序与格式一个字符都不动 ——
     * 既有的日志解析规则、告警正则、看板都依赖原有格式，改动它们就是把
     * 「加一个字段」变成「破坏一批下游」。
     *
     * <p>位置选在 {@code desc} 之后、{@code suppressedBefore} 之前：
     * 归因与 {@code desc} 同属「这条违规是什么」的内容，而 {@code suppressedBefore}
     * 是限流元信息，放最后更自然。
     */
    private static final String ATTRIBUTED_PATTERN = "whaleAudit violation | ruleId={} | level={} "
            + "| fingerprint=\"{}\" | dbType={} | tables={} | desc=\"{}\" "
            + "| attribution=\"{}\" | suppressedBefore={}";

    /** 降级违规日志格式（带归因）：在 planEvidence 之后追加 attribution。 */
    private static final String DOWNGRADED_ATTRIBUTED_PATTERN = "whaleAudit violation | ruleId={} | level={} "
            + "| fingerprint=\"{}\" | dbType={} | tables={} | desc=\"{}\" "
            + "| planEvidence=\"{}\" | attribution=\"{}\" | suppressedBefore={}";

    /**
     * 例外命中留痕格式（INFO）。
     *
     * <p>{@code ruleId={}} 的形态与 violation 流一致，保证 e2e 取证正则 {@code ruleId=(WH\d{3})}
     * 能原样提取（AC-004-06）。含 id/reason/指纹/ruleId/dbType（AC-004-01）+ owner/reviewBy/归因
     * （§3.9 复用 dispose 整批已算的归因，与 violation 同源）。豁免是预期正常路径，<b>不限流</b>：
     * 每次放行都留痕，审批问责需要完整轨迹（INFO 级不触发 WARN 告警）。</p>
     */
    private static final String WAIVED_PATTERN = "whaleAudit waived | ruleId={} | fingerprint=\"{}\" "
            + "| dbType={} | exemptionId={} | reason=\"{}\" | owner={} | reviewBy={} | attribution=\"{}\"";

    /** 例外过期告警格式（WARN）：失效回阻断，提示运维续期；按 entry 级去重（见 reportExemptionExpired）。 */
    private static final String EXPIRED_PATTERN = "whaleAudit exemption-expired | ruleId={} | fingerprint=\"{}\" "
            + "| dbType={} | exemptionId={} | reviewBy={} | owner={} | reason=\"{}\" | action=失效回阻断";

    /** 解析失败样例 SQL 截断长度（避免日志超长） */
    private static final int SAMPLE_SQL_MAX_LEN = 200;

    /** 窗口表默认容量上限（防指纹基数爆炸时无界增长） */
    public static final int DEFAULT_MAX_WINDOWS = 5000;

    /**
     * 限流窗口表：LinkedHashMap(accessOrder=true) LRU 有界。
     * 超上限时先惰性清理已过期窗口，仍超则淘汰最旧（最久未访问）窗口。
     */
    private final Map<String, Window> windows =
            new LinkedHashMap<String, Window>(INITIAL_CAPACITY, LOAD_FACTOR, true);
    private final int maxWindows;
    private final LongSupplier clock;

    private long evictions;

    /**
     * 过期告警去重集（entry 级，AC-004-05）：键 = {@code id|reviewBy}。
     *
     * <p>reporter 是<b>长生命周期</b>对象（Filter 持 volatile 字段），而 disposer 每条 SQL 新建，
     * 故去重状态必须落在这里而非 disposer。键含 reviewBy：条目续期后再次过期视为新的过期事件，
     * 允许再告警一次（避免「续期→再过期」静默）。同一过期条目的高频命中只 WARN 一次，
     * 但 ExemptionExpired 指标在 disposer 侧逐次累加，持续可观测。</p>
     */
    private final Set<String> expiredWarned = new HashSet<String>();

    @SuppressFBWarnings(value = "CT_CONSTRUCTOR_THROW", justification = "构造期 fail-fast 校验，属设计意图")
    public ViolationReporter() {
        this(DEFAULT_MAX_WINDOWS, System::currentTimeMillis);
    }

    @SuppressFBWarnings(value = "CT_CONSTRUCTOR_THROW", justification = "构造期 fail-fast 校验，属设计意图")
    public ViolationReporter(int maxWindows) {
        this(maxWindows, System::currentTimeMillis);
    }

    /** 测试可注入时钟 */
    @SuppressFBWarnings(value = "CT_CONSTRUCTOR_THROW", justification = "构造期 fail-fast 校验，属设计意图")
    public ViolationReporter(LongSupplier clock) {
        this(DEFAULT_MAX_WINDOWS, clock);
    }

    /** 容量上限可配 + 测试可注入时钟 */
    @SuppressFBWarnings(value = "CT_CONSTRUCTOR_THROW", justification = "构造期 fail-fast 校验，属设计意图")
    public ViolationReporter(int maxWindows, LongSupplier clock) {
        if (maxWindows <= 0) {
            throw new IllegalArgumentException("maxWindows 必须为正整数: " + maxWindows);
        }
        this.maxWindows = maxWindows;
        this.clock = clock;
    }

    /**
     * 上报一条违规。
     *
     * @return true=实际输出日志（首见或窗口过期后的新首条）；false=窗口内被限流抑制
     */
    @SuppressFBWarnings(value = "CRLF_INJECTION_LOGS", justification = "CRLF_INJECTION_LOGS 日志实参为内部状态/配置值/异常消息，非外部不可信输入，无日志注入面")
    public synchronized boolean report(Violation v) {
        String key = v.getRuleId() + '|' + v.getDbType() + '|' + v.getSqlFingerprint();
        Window prev = windows.get(key);
        Window w = rollIfExpired(prev);
        if (w != null) {
            w.suppressed++;
            return false;
        }
        // 走到这里：key 无窗口，或已有窗口刚过期（rollIfExpired 对过期窗口返回 null）。
        // suppressedBefore 结转上一窗口的抑制数，对齐 javadoc/README 承诺的限流语义
        Window fresh = new Window();
        fresh.start = now();
        fresh.lastSuppressed = prev == null ? 0 : prev.suppressed;
        windows.put(key, fresh);
        enforceCapacity();

        logViolation(v, fresh.lastSuppressed);
        return true;
    }

    /**
     * 按级别输出违规日志（抽出来是为了让 {@link #report} 保持低复杂度）。
     *
     * <h3>INFO 分支为什么必须用 {@code isInfoEnabled()}</h3>
     * <p>降级违规用 INFO 级日志，目标是让它退出应用的 WARN 告警规则。若门禁用
     * {@code isWarnEnabled()}，当应用把 {@code whale.audit.violation} 配成 WARN 时
     * 门禁为真、{@code info()} 却被丢弃 —— 违规就真的消失了，正是「只降不删」要避免的结果。
     * 所以 INFO 分支先看 {@code isInfoEnabled()}，被关掉时退回 WARN 输出：
     * 宁可违背降级本意，也不能让违规凭空消失（漏报代价远大于告警吵一点）。</p>
     *
     * @param v                违规
     * @param suppressedBefore 上一窗口结转的抑制数
     */
    private static void logViolation(Violation v, long suppressedBefore) {
        if (v.getLevel() == ViolationLevel.INFO) {
            logDowngraded(v, suppressedBefore);
            return;
        }
        if (!VIOLATION_LOG.isWarnEnabled()) {
            return;
        }
        logWarnAt(v, suppressedBefore);
    }

    /** WARN 级输出：按有无归因选择两条格式之一（四条消息参数完全相同，只差 attribution 一项）。 */
    private static void logWarnAt(Violation v, long suppressedBefore) {
        String attribution = v.getAttribution();
        if (attribution == null) {
            VIOLATION_LOG.warn(PLAIN_PATTERN, // NOPMD GuardLogStatement 守卫在调用方 isWarnEnabled 判断中
                    v.getRuleId(), v.getLevel(), v.getSqlFingerprint(), v.getDbType(),
                    v.getTables(), v.getViolationDesc(), suppressedBefore);
            return;
        }
        VIOLATION_LOG.warn(ATTRIBUTED_PATTERN, // NOPMD GuardLogStatement 守卫在调用方 isWarnEnabled 判断中
                v.getRuleId(), v.getLevel(), v.getSqlFingerprint(), v.getDbType(),
                v.getTables(), v.getViolationDesc(), attribution, suppressedBefore);
    }

    /** 降级违规的日志输出（INFO 优先，INFO 被关闭时退回 WARN）。 */
    private static void logDowngraded(Violation v, long suppressedBefore) {
        if (VIOLATION_LOG.isInfoEnabled()) {
            logDowngradedAt(v, suppressedBefore, true);
            return;
        }
        if (VIOLATION_LOG.isWarnEnabled()) {
            logDowngradedAt(v, suppressedBefore, false);
        }
    }

    /**
     * 降级日志的实际输出（抽出来避免 INFO/WARN 两条路各写一份分派逻辑）。
     *
     * @param asInfo true=用 INFO 级输出，false=退回 WARN
     */
    private static void logDowngradedAt(Violation v, long suppressedBefore, boolean asInfo) {
        String attribution = v.getAttribution();
        if (asInfo) {
            if (attribution == null) {
                VIOLATION_LOG.info(DOWNGRADED_PATTERN, // NOPMD GuardLogStatement 守卫在调用方 isInfoEnabled 判断中
                        v.getRuleId(), v.getLevel(), v.getSqlFingerprint(), v.getDbType(),
                        v.getTables(), v.getViolationDesc(), v.getPlanEvidence(), suppressedBefore);
                return;
            }
            VIOLATION_LOG.info(DOWNGRADED_ATTRIBUTED_PATTERN, // NOPMD GuardLogStatement 守卫在调用方 isInfoEnabled 判断中
                    v.getRuleId(), v.getLevel(), v.getSqlFingerprint(), v.getDbType(),
                    v.getTables(), v.getViolationDesc(), v.getPlanEvidence(), attribution, suppressedBefore);
            return;
        }
        if (attribution == null) {
            VIOLATION_LOG.warn(DOWNGRADED_PATTERN, // NOPMD GuardLogStatement 守卫在调用方 isWarnEnabled 判断中
                    v.getRuleId(), v.getLevel(), v.getSqlFingerprint(), v.getDbType(),
                    v.getTables(), v.getViolationDesc(), v.getPlanEvidence(), suppressedBefore);
            return;
        }
        VIOLATION_LOG.warn(DOWNGRADED_ATTRIBUTED_PATTERN, // NOPMD GuardLogStatement 守卫在调用方 isWarnEnabled 判断中
                v.getRuleId(), v.getLevel(), v.getSqlFingerprint(), v.getDbType(),
                v.getTables(), v.getViolationDesc(), v.getPlanEvidence(), attribution, suppressedBefore);
    }

    /**
     * 上报一次解析失败（WARN 级，按原始 SQL 哈希限流）。
     *
     * @return true=实际输出日志；false=窗口内被限流抑制
     */
    @SuppressFBWarnings(value = "CRLF_INJECTION_LOGS", justification = "CRLF_INJECTION_LOGS 日志实参为内部状态/配置值/异常消息，非外部不可信输入，无日志注入面")
    public synchronized boolean reportParseFailure(String sql, String reason) {
        String key = NegativeCache.keyOf(sql);
        Window prev = windows.get(key);
        Window w = rollIfExpired(prev);
        if (w != null) {
            w.suppressed++;
            return false;
        }
        // 同 report()：suppressedBefore 结转上一窗口的抑制数
        Window fresh = new Window();
        fresh.start = now();
        fresh.lastSuppressed = prev == null ? 0 : prev.suppressed;
        windows.put(key, fresh);
        enforceCapacity();

        if (PARSE_LOG.isWarnEnabled()) {
            String sample = sql.length() > SAMPLE_SQL_MAX_LEN
                    ? sql.substring(0, SAMPLE_SQL_MAX_LEN) + "..." : sql;
            PARSE_LOG.warn("whaleAudit parse-fail | reason=\"{}\" | sample=\"{}\" | suppressedBefore={}",
                    reason, sample.replace('\n', ' '), fresh.lastSuppressed);
        }
        return true;
    }

    /**
     * 例外命中留痕（INFO，独立 {@code whale.audit.waived} 流，<b>不限流</b>）。
     *
     * <p>纯日志、无共享状态，故不 synchronized（slf4j Logger 本身线程安全），与 violation
     * 限流窗口表无关。豁免是经审批的预期正常路径，每次放行都留痕以保审批问责完整；
     * INFO 级不触发应用侧 WARN 告警。即便 INFO 被关闭，豁免<b>决策</b>不受影响（SQL 照常放行），
     * 只是不留痕——这与「降级违规绝不能消失」不同，故无需 WARN 退路。</p>
     *
     * @param entry       命中的例外条目（提供 id/reason/owner/reviewBy）
     * @param violation   被豁免的违规（提供 ruleId/dbType）
     * @param fingerprint 匹配用的参数化指纹（= parameterize 输出）
     * @param attribution 归因文本（dispose 整批已算，与 violation 同源，可为 null）
     */
    @SuppressFBWarnings(value = "CRLF_INJECTION_LOGS", justification = "CRLF_INJECTION_LOGS 日志实参为内部状态/配置值/审批台账字段，非外部不可信输入，无日志注入面")
    public void reportWaived(ExemptionEntry entry, Violation violation, String fingerprint, String attribution) {
        if (!WAIVED_LOG.isInfoEnabled()) {
            return;
        }
        WAIVED_LOG.info(WAIVED_PATTERN, // NOPMD GuardLogStatement 守卫在本方法 isInfoEnabled 判断中
                violation.getRuleId(), fingerprint, violation.getDbType(),
                entry.id(), entry.reason(), entry.owner(), entry.reviewBy(), attribution);
    }

    /**
     * 例外过期告警（WARN，独立 {@code whale.audit.exemption} 流，entry 级去重）。
     *
     * <p>过期 = 失效回阻断：违规本身仍由 dispose 照常计数/上报/阻断，本方法只额外发出
     * 「例外已到期、需续期」的运维信号。同一 entry（{@code id|reviewBy}）进程内至多 WARN 一次，
     * 避免高频命中刷屏；{@code ExemptionExpired} 指标由 disposer 逐次累加，不受本去重影响
     * （AC-004-05）。键含 reviewBy：续期后再次过期是新事件，允许再告警。</p>
     *
     * @return true=本次实际输出告警；false=该 entry 已告警过（去重抑制）
     */
    @SuppressFBWarnings(value = "CRLF_INJECTION_LOGS", justification = "CRLF_INJECTION_LOGS 日志实参为内部状态/配置值/审批台账字段，非外部不可信输入，无日志注入面")
    public synchronized boolean reportExemptionExpired(ExemptionEntry entry, Violation violation, String fingerprint) {
        String dedupKey = entry.id() + "|" + entry.reviewBy();
        if (!expiredWarned.add(dedupKey)) {
            return false;
        }
        if (EXEMPTION_LOG.isWarnEnabled()) {
            EXEMPTION_LOG.warn(EXPIRED_PATTERN, // NOPMD GuardLogStatement 守卫在本方法 isWarnEnabled 判断中
                    violation.getRuleId(), fingerprint, violation.getDbType(),
                    entry.id(), entry.reviewBy(), entry.owner(), entry.reason());
        }
        return true;
    }

    /** 窗口存在且未过期返回它（调用方抑制计数）；否则返回 null（调用方新建窗口） */
    private Window rollIfExpired(Window w) {
        if (w != null && now() - w.start < WINDOW_MILLIS) {
            return w;
        }
        return null;
    }

    /**
     * 容量守卫（F2）：超上限时先清理全部已过期窗口（不计淘汰），仍超则淘汰最旧
     * （accessOrder 下迭代序 = 最久未访问优先）。调用方持有实例锁，无需额外同步。
     */
    private void enforceCapacity() {
        if (windows.size() <= maxWindows) {
            return;
        }
        long now = now();
        Iterator<Map.Entry<String, Window>> it = windows.entrySet().iterator();
        while (it.hasNext()) {
            if (now - it.next().getValue().start >= WINDOW_MILLIS) {
                it.remove(); // 过期窗口：惰性清理，不算淘汰
            }
        }
        while (windows.size() > maxWindows) {
            Iterator<Map.Entry<String, Window>> eldest = windows.entrySet().iterator();
            eldest.next();
            eldest.remove();
            evictions++;
        }
    }

    /** 当前窗口数（观测/测试用） */
    public synchronized int windowCount() {
        return windows.size();
    }

    /** 容量上限 */
    public int getMaxWindows() {
        return maxWindows;
    }

    /** 淘汰计数：超上限且惰性清理后仍超时被移出的窗口数 */
    public synchronized long getEvictions() {
        return evictions;
    }

    private long now() {
        return clock.getAsLong();
    }

    /** 限流窗口：窗口起点 + 窗口内抑制计数 */
    private static final class Window {
        long start;
        long suppressed;
        long lastSuppressed;
    }
}