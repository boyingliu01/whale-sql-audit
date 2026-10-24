package io.github.boyingliu01.whaleaudit.metrics;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 覆盖盲区计数器：审计<b>没看到</b>的东西。
 *
 * <h3>为什么这组必须与「违规数」彻底分开</h3>
 * <p>「有违规」= 审计在工作；「有盲区」= 审计在工作但漏了东西。两者<b>数值方向相同
 * 而含义相反</b>：一个盲区计数上涨的部署看起来"有数据"，其实正在失去有效性。
 * 放在同一个类里字段挨着字段，极易被同一个 Dashboard 面板混在一起展示，
 * 因此这里独立成 {@link AuditCoverageMXBean} 的计数后端。</p>
 *
 * <h3>为什么会用 {@code ConcurrentMap<String, AtomicLong>} 而不是 LongAdder 数组</h3>
 * <p>键是运行时才出现的字符串（未知节点类名、规则 ID），集合规模由代码/流量决定，
 * 无法预分配。{@code computeIfAbsent} 只在首次出现时付出分配代价，之后是纯 CAS；
 * 这与「节点类型集合很小、出现很频繁」的实际分布匹配。</p>
 */
final class AuditCoverageCounters {

    /** 回调覆盖盲区：取不到 SQL 的回调调用次数。 */
    private final AtomicLong callbackCoverageGapCount = new AtomicLong();

    /** 审计器内部异常次数（fail-open 计数）。 */
    private final AtomicLong internalErrorCount = new AtomicLong();

    /** dbType 探测不匹配次数。 */
    private final AtomicLong probeMismatchCount = new AtomicLong();

    /** 未知 AST 节点计数：键 = 节点简单类名。 */
    private final ConcurrentMap<String, AtomicLong> unknownNodeCounts =
            new ConcurrentHashMap<String, AtomicLong>();

    void incCallbackCoverageGap() {
        callbackCoverageGapCount.incrementAndGet();
    }

    void incInternalError() {
        internalErrorCount.incrementAndGet();
    }

    void incProbeMismatch() {
        probeMismatchCount.incrementAndGet();
    }

    /**
     * 记一次未知节点。
     *
     * @param nodeType 节点简单类名（调用方保证非 null；null 会让 ConcurrentHashMap 抛 NPE，
     *                 在审计主路径上抛异常会触发 fail-open，见 {@code RuleAuditHook}）
     */
    void onUnknownNode(String nodeType) {
        AtomicLong counter = unknownNodeCounts.get(nodeType);
        if (counter == null) {
            counter = unknownNodeCounts.computeIfAbsent(nodeType, k -> new AtomicLong());
        }
        counter.incrementAndGet();
    }

    long callbackCoverageGapCount() {
        return callbackCoverageGapCount.get();
    }

    long internalErrorCount() {
        return internalErrorCount.get();
    }

    long probeMismatchCount() {
        return probeMismatchCount.get();
    }

    /**
     * 未知节点计数的快照。
     *
     * @return 新的不可变 Map（JMX 客户端可能在别的线程遍历，不能暴露内部容器）
     */
    Map<String, Long> unknownNodeCountsSnapshot() {
        ConcurrentMap<String, Long> snapshot = new ConcurrentHashMap<String, Long>();
        for (Map.Entry<String, AtomicLong> e : unknownNodeCounts.entrySet()) {
            snapshot.put(e.getKey(), e.getValue().get());
        }
        return snapshot;
    }
}
