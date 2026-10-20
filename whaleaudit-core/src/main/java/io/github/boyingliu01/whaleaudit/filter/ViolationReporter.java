package io.github.boyingliu01.whaleaudit.filter;

import io.github.boyingliu01.whaleaudit.api.Violation;
import io.github.boyingliu01.whaleaudit.cache.NegativeCache;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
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

    /** 限流窗口：5 分钟 */
    public static final long WINDOW_MILLIS = 300_000L;

    private static final Logger VIOLATION_LOG = LoggerFactory.getLogger("whale.audit.violation");
    private static final Logger PARSE_LOG = LoggerFactory.getLogger("whale.audit.parse");

    /** 解析失败样例 SQL 截断长度（避免日志超长） */
    private static final int SAMPLE_SQL_MAX_LEN = 200;

    /** 窗口表默认容量上限（防指纹基数爆炸时无界增长） */
    public static final int DEFAULT_MAX_WINDOWS = 5000;

    /**
     * 限流窗口表：LinkedHashMap(accessOrder=true) LRU 有界。
     * 超上限时先惰性清理已过期窗口，仍超则淘汰最旧（最久未访问）窗口。
     */
    private final Map<String, Window> windows =
            new LinkedHashMap<String, Window>(16, 0.75f, true);
    private final int maxWindows;
    private final LongSupplier clock;

    private long evictions;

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

        if (VIOLATION_LOG.isWarnEnabled()) {
            VIOLATION_LOG.warn("whaleAudit violation | ruleId={} | level={} | fingerprint=\"{}\" | dbType={} | tables={} | desc=\"{}\" | suppressedBefore={}",
                    v.getRuleId(), v.getLevel(), v.getSqlFingerprint(), v.getDbType(),
                    v.getTables(), v.getViolationDesc(), fresh.lastSuppressed);
        }
        return true;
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
