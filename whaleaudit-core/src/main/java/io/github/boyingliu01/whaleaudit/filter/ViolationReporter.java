package io.github.boyingliu01.whaleaudit.filter;

import io.github.boyingliu01.whaleaudit.api.Violation;
import io.github.boyingliu01.whaleaudit.api.ViolationLevel;
import io.github.boyingliu01.whaleaudit.cache.NegativeCache;
import io.github.boyingliu01.whaleaudit.config.ExemptionEntry;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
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
 * <p><b>并发口径</b>：限流窗口表（{@link #windows}）的所有访问 synchronized 在 reporter 实例上——
 * 上报发生在违规/解析失败路径，QPS 低（正常流量不触发），实例级互斥的锁开销可忽略，
 * 窗口计数最终一致即可（日志限流口径）。例外过期去重集（{@link #expiredWarned}）是例外：
 * 它可能在高频过期场景下并发触发，故用 {@link ConcurrentHashMap#newKeySet()} 有界并发集
 * 而非实例锁（tech-MC-01 / FC-M05），{@link #reportExemptionExpired} 不持实例锁。</p>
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
    /** 截断时追加的省略号长度（"..."）。 */
    private static final int ELLIPSIS_LEN = 3;

    /**
     * 解析失败样本的最大扫描长度。
     *
     * <p>样本最终只保留 200 字符，扫描整条 SQL 没有意义；而 {@code reportParseFailure}
     * 持有实例锁，恶意超长输入（数百 KB 的残缺语句）会把「扫描全量」变成持锁放大。
     * 4096 字符足以产出 200 字符样本，超出部分直接丢弃。</p>
     */
    private static final int SAMPLE_SCAN_MAX = 4096;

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
     * 过期告警去重集容量上限（FC-M05 / MN-02）：防台账频繁续期/增删时无界增长。
     * 超限整体清空（best-effort 去重，非安全闸）——清空后至多让已告警条目再告警一次，
     * 而 {@code ExemptionExpired} 指标在 disposer 侧逐次累加，持续可观测不受影响。
     */
    public static final int MAX_EXPIRED_WARNED = 4096;

    /**
     * 过期告警去重集（entry 级，AC-004-05）：键 = {@code id|reviewBy}。
     *
     * <p>reporter 是<b>长生命周期</b>对象（Filter 持 volatile 字段），而 disposer 每条 SQL 新建，
     * 故去重状态必须落在这里而非 disposer。键含 reviewBy：条目续期后再次过期视为新的过期事件，
     * 允许再告警一次（避免「续期→再过期」静默）。同一过期条目的高频命中只 WARN 一次，
     * 但 ExemptionExpired 指标在 disposer 侧逐次累加，持续可观测。</p>
     *
     * <p><b>并发与有界（FC-M05 / tech-MC-01 / MN-02）</b>：用 {@link ConcurrentHashMap#newKeySet()}
     * 而非 HashSet + 实例锁——过期告警可能在高频过期场景下并发触发，并发集消除锁竞争；
     * 容量超 {@link #MAX_EXPIRED_WARNED} 时整体清空，杜绝长生命周期无界增长。
     * 去重是 best-effort 日志口径（清空/并发竞态至多影响个别 WARN 次数），非安全判定。</p>
     */
    private final Set<String> expiredWarned = ConcurrentHashMap.newKeySet();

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
    @SuppressFBWarnings(value = "CRLF_INJECTION_LOGS", justification = "唯一可能携带 SQL 文本的参数是 fingerprint/tables/desc/attribution/planEvidence，均在 logViolation 内先经 flattenControls；ruleId/level/dbType/suppressedBefore 来自内部常量与枚举，不来自输入。SpotBugs 无法跟踪该方法的数据流")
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

    /** WARN 级输出：按有无归因选择两条格式之一（五条消息参数完全相同，只差 attribution 一项）。 */
    private static void logWarnAt(Violation v, long suppressedBefore) {
        String attribution = v.getAttribution();
        String fingerprint = flattenControls(v.getSqlFingerprint());
        String tables = flattenControls(String.valueOf(v.getTables()));
        String desc = flattenControls(v.getViolationDesc());
        if (attribution == null) {
            VIOLATION_LOG.warn(PLAIN_PATTERN, // NOPMD GuardLogStatement 守卫在调用方 isWarnEnabled 判断中
                    v.getRuleId(), v.getLevel(), fingerprint, v.getDbType(),
                    tables, desc, suppressedBefore);
            return;
        }
        VIOLATION_LOG.warn(ATTRIBUTED_PATTERN, // NOPMD GuardLogStatement 守卫在调用方 isWarnEnabled 判断中
                v.getRuleId(), v.getLevel(), fingerprint, v.getDbType(),
                tables, desc, flattenControls(attribution), suppressedBefore);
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
        String attribution = flattenControls(v.getAttribution());
        String fingerprint = flattenControls(v.getSqlFingerprint());
        String tables = flattenControls(String.valueOf(v.getTables()));
        String desc = flattenControls(v.getViolationDesc());
        String planEvidence = flattenControls(v.getPlanEvidence());
        if (asInfo) {
            if (attribution == null) {
                VIOLATION_LOG.info(DOWNGRADED_PATTERN, // NOPMD GuardLogStatement 守卫在调用方 isInfoEnabled 判断中
                        v.getRuleId(), v.getLevel(), fingerprint, v.getDbType(),
                        tables, desc, planEvidence, suppressedBefore);
                return;
            }
            VIOLATION_LOG.info(DOWNGRADED_ATTRIBUTED_PATTERN, // NOPMD GuardLogStatement 守卫在调用方 isInfoEnabled 判断中
                    v.getRuleId(), v.getLevel(), fingerprint, v.getDbType(),
                    tables, desc, planEvidence, attribution, suppressedBefore);
            return;
        }
        if (attribution == null) {
            VIOLATION_LOG.warn(DOWNGRADED_PATTERN, // NOPMD GuardLogStatement 守卫在调用方 isWarnEnabled 判断中
                    v.getRuleId(), v.getLevel(), fingerprint, v.getDbType(),
                    tables, desc, planEvidence, suppressedBefore);
            return;
        }
        VIOLATION_LOG.warn(DOWNGRADED_ATTRIBUTED_PATTERN, // NOPMD GuardLogStatement 守卫在调用方 isWarnEnabled 判断中
                v.getRuleId(), v.getLevel(), fingerprint, v.getDbType(),
                tables, desc, planEvidence, attribution, suppressedBefore);
    }

    /**
     * 上报一次解析失败（WARN 级，按原始 SQL 哈希限流）。
     *
     * @return true=实际输出日志；false=窗口内被限流抑制
     */
    @SuppressFBWarnings(value = "CRLF_INJECTION_LOGS", justification = "reason 经 flattenControls、sample 经 sanitizeSample 压平控制字符并掩码字面量；SpotBugs 无法跟踪该方法的数据流")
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
            PARSE_LOG.warn("whaleAudit parse-fail | reason=\"{}\" | sample=\"{}\" | suppressedBefore={}",
                    flattenControls(reason), sanitizeSample(sql), fresh.lastSuppressed);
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
     * <p>无实例锁：去重集为并发有界集（{@link #expiredWarned}），不触碰限流窗口表，
     * 故无需与 {@link #report} 互斥（tech-MC-01）。WARN 关闭时<b>不登记去重</b>（MN-01），
     * 使后续启用日志级仍能补发首次过期告警。</p>
     *
     * @return true=本次实际输出告警；false=WARN 关闭或该 entry 已告警过（去重抑制）
     */
    @SuppressFBWarnings(value = "CRLF_INJECTION_LOGS", justification = "CRLF_INJECTION_LOGS 日志实参为内部状态/配置值/审批台账字段，非外部不可信输入，无日志注入面")
    public boolean reportExemptionExpired(ExemptionEntry entry, Violation violation, String fingerprint) {
        // MN-01：先判日志级再登记去重——WARN 关闭时不占用去重槽，后续启用仍能补发首次过期告警
        if (!EXEMPTION_LOG.isWarnEnabled()) {
            return false;
        }
        String dedupKey = entry.id() + "|" + entry.reviewBy();
        // FC-M05 / MN-02：有界去重，超限整体清空（best-effort，竞态至多影响个别 WARN 次数）
        if (expiredWarned.size() >= MAX_EXPIRED_WARNED) {
            expiredWarned.clear();
        }
        if (!expiredWarned.add(dedupKey)) {
            return false;
        }
        EXEMPTION_LOG.warn(EXPIRED_PATTERN, // NOPMD GuardLogStatement 守卫在本方法 isWarnEnabled 判断中
                violation.getRuleId(), fingerprint, violation.getDbType(),
                entry.id(), entry.reviewBy(), entry.owner(), entry.reason());
        return true;
    }

    /**
     * 解析失败样本的脱敏：字符串字面量压成 {@code '?'}、独立数字字面量压成 {@code ?}，
     * 控制字符（CR/LF/TAB）压成空格，最后按 {@link #SAMPLE_SQL_MAX_LEN} 截断。
     *
     * <p>解析失败意味着拿不到 AST 指纹，样本里就是用户原样的 SQL；直接落盘等于把
     * 手机号、证件号、订单号写进日志。这里按词法形状抹掉字面量、保留语句结构，
     * 既能定位方言/语法问题，也不带出数据。</p>
     */
    static String sanitizeSample(String sql) {
        String scan = sql.length() > SAMPLE_SCAN_MAX ? sql.substring(0, SAMPLE_SCAN_MAX) : sql;
        StringBuilder out = new StringBuilder(Math.min(scan.length(), SAMPLE_SQL_MAX_LEN + ELLIPSIS_LEN));
        int i = 0;
        while (i < scan.length() && out.length() <= SAMPLE_SQL_MAX_LEN) {
            i = appendSanitized(scan, i, out);
        }
        return out.length() > SAMPLE_SQL_MAX_LEN
                ? out.substring(0, SAMPLE_SQL_MAX_LEN) + "..." : out.toString();
    }

    /** 追加当前位置的脱敏片段，返回下一个待扫描下标。 */
    private static int appendSanitized(String sql, int i, StringBuilder out) {
        char c = sql.charAt(i);
        if (c == '\'' || c == '"') {
            int end = skipQuoted(sql, i, c);
            out.append(c).append('?');
            if (end < 0) {
                return sql.length();
            }
            out.append(c);
            return end;
        }
        if (isDollarQuoteStart(sql, i)) {
            int afterTag = dollarTagEnd(sql, i);
            if (afterTag > 0) {
                return appendDollarQuoted(sql, i, afterTag, out);
            }
        }
        if (isNumberStart(sql, i)) {
            out.append('?');
            return skipNumber(sql, i);
        }
        out.append(isControl(c) ? ' ' : c);
        return i + 1;
    }

    /** 字面量起始边界：前一个字符不是标识符字符，避免把 {@code a$b} / {@code a1} 断开。 */
    private static boolean literalStart(String sql, int i) {
        return i == 0 || !isIdentifierChar(sql.charAt(i - 1));
    }

    private static boolean isDollarQuoteStart(String sql, int i) {
        return sql.charAt(i) == '$' && literalStart(sql, i);
    }

    private static boolean isNumberStart(String sql, int i) {
        return Character.isDigit(sql.charAt(i)) && literalStart(sql, i);
    }

    /**
     * 识别 PostgreSQL dollar-quoted 字面量开标记 {@code $tag$} / {@code $$}。
     *
     * <p>标签必须为空或以字母/下划线开头，因此位置参数 {@code $1} 不会被误判；
     * 返回开标记之后的索引，不是开标记时返回 -1。</p>
     */
    private static int dollarTagEnd(String sql, int start) {
        int i = start + 1;
        if (i < sql.length() && sql.charAt(i) == '$') {
            return i + 1;
        }
        if (i >= sql.length() || !isTagStart(sql.charAt(i))) {
            return -1;
        }
        // 不设标签长度上限：PG 自身限制标签为 63 字符，但这里面对的是已被判为解析失败的
        // 样本，超长标签同样可能是攻击者构造的「字面量外壳」，截断识别就会把内容原样带出。
        while (i < sql.length() && isTagChar(sql.charAt(i))) {
            i++;
        }
        return i < sql.length() && sql.charAt(i) == '$' ? i + 1 : -1;
    }

    /** 把 dollar-quoted 内容压成 {@code $tag$?$tag$}；未闭合时吞到样本末尾。 */
    private static int appendDollarQuoted(String sql, int start, int afterTag, StringBuilder out) {
        String delimiter = sql.substring(start, afterTag);
        int close = sql.indexOf(delimiter, afterTag);
        out.append(delimiter).append('?');
        if (close < 0) {
            return sql.length();
        }
        out.append(delimiter);
        return close + delimiter.length();
    }

    private static boolean isTagStart(char c) {
        return Character.isLetter(c) || c == '_';
    }

    private static boolean isTagChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_';
    }

    /**
     * 跳过一段引号包裹的内容。
     *
     * <p>未闭合时一直吞到样本末尾，而不是止于行尾：解析失败的输入本就是残缺的，
     * 半个引号之后的内容无法断定是不是字面量，宁可多抹一段，也不能把可能的数据漏出去。
     * 抹掉的只是日志样本；判定与阻断走的是 AST，不受影响。</p>
     */
    private static int skipQuoted(String sql, int start, char quote) {
        int i = start + 1;
        while (i < sql.length()) {
            char c = sql.charAt(i);
            if (c == '\\') {
                // 反斜杠在 MySQL 是转义、在 PostgreSQL 标准字符串里是普通字符；
                // 解析失败时方言未知，两种解释都会让后续文本可能逃出引号。
                // 无法判断真实边界时 fail-closed：截断到样本末尾，宁可少留结构也不泄漏字面量。
                return -1;
            } else if (c == quote) {
                if (i + 1 < sql.length() && sql.charAt(i + 1) == quote) {
                    i += 2; // 成对引号是转义，不结束字面量
                } else {
                    return i + 1;
                }
            } else {
                i++;
            }
        }
        return i;
    }

    /**
     * 跳过数字字面量：十进制小数、指数（{@code 1e10} / {@code 1.5E-3}）与十六进制
     * （{@code 0x1F}）整体掩码。标识符里的数字由调用方的前置字符判断挡掉。
     */
    private static int skipNumber(String sql, int start) {
        if (isHexPrefix(sql, start)) {
            return skipHex(sql, start + 2);
        }
        return skipExponent(sql, skipDigitsAndDot(sql, start));
    }

    private static boolean isHexPrefix(String sql, int start) {
        return start + 1 < sql.length() && sql.charAt(start) == '0'
                && (sql.charAt(start + 1) == 'x' || sql.charAt(start + 1) == 'X');
    }

    private static int skipHex(String sql, int i) {
        while (i < sql.length() && isHexDigit(sql.charAt(i))) {
            i++;
        }
        return i;
    }

    private static int skipDigitsAndDot(String sql, int i) {
        boolean dot = false;
        while (i < sql.length()) {
            char c = sql.charAt(i);
            if (Character.isDigit(c)) {
                i++;
            } else if (c == '.' && !dot) {
                dot = true;
                i++;
            } else {
                break;
            }
        }
        return i;
    }

    /** 只有 {@code e/E} 后跟（可带符号的）数字时才吞掉，避免把标识符 {@code e} 一起抹掉。 */
    private static int skipExponent(String sql, int i) {
        if (!startsExponent(sql, i)) {
            return i;
        }
        int digits = skipSign(sql, i + 1);
        if (!startsWithDigit(sql, digits)) {
            return i;
        }
        return skipDigits(sql, digits);
    }

    private static boolean startsExponent(String sql, int i) {
        return i < sql.length() && (sql.charAt(i) == 'e' || sql.charAt(i) == 'E');
    }

    private static int skipSign(String sql, int i) {
        return i < sql.length() && (sql.charAt(i) == '+' || sql.charAt(i) == '-') ? i + 1 : i;
    }

    private static boolean startsWithDigit(String sql, int i) {
        return i < sql.length() && Character.isDigit(sql.charAt(i));
    }

    private static int skipDigits(String sql, int i) {
        while (startsWithDigit(sql, i)) {
            i++;
        }
        return i;
    }

    private static boolean isHexDigit(char c) {
        return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
    }

    private static boolean isIdentifierChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '$';
    }

    /**
     * 日志展示用的控制字符：C0（{@code < 0x20}）、DEL/C1（{@code 0x7f–0x9f}，含 NEL
     * U+0085）、以及 Unicode 行/段分隔符 U+2028 / U+2029。
     *
     * <p>只压 ASCII 不够：不少日志收集器与终端会把 U+2028 / U+2029 当换行渲染，
     * 攻击者用它们同样能伪造出第二条日志行。</p>
     */
    private static boolean isControl(char c) {
        return c < 0x20 || (c >= 0x7f && c <= 0x9f) || c == 0x2028 || c == 0x2029;
    }

    /**
     * 日志展示用的控制字符压平。指纹/表名/描述/计划证据/归因/解析失败原因都可能
     * 间接携带来自 SQL 的文本，其中的 CR/LF（含 Unicode 行分隔符）能伪造整行日志，
     * 展示前必须换成空格；无控制字符时原样返回。
     */
    static String flattenControls(String value) {
        if (value == null) {
            return null;
        }
        int i = 0;
        while (i < value.length() && !isControl(value.charAt(i))) {
            i++;
        }
        if (i == value.length()) {
            return value;
        }
        StringBuilder out = new StringBuilder(value);
        for (int j = i; j < out.length(); j++) {
            if (isControl(out.charAt(j))) {
                out.setCharAt(j, ' ');
            }
        }
        return out.toString();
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

    /** 当前过期告警去重集大小（观测/测试用，验证有界）：并发集 size 为最终一致快照。 */
    public int expiredWarnedCount() {
        return expiredWarned.size();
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
