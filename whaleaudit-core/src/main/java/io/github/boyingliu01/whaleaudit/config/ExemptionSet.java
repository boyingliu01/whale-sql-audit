package io.github.boyingliu01.whaleaudit.config;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;

/**
 * 不可变例外集合 + 四元组 O(1) 索引（REQ-001 / Fork5A）。
 *
 * <p>构建时一次性把条目按 {@link ExemptionEntry#comparisonKey()} 建 {@link HashMap} 索引，
 * 处置热路径 {@link #match} 单次 O(1) 查询（数百万次/日成本可忽略）。集合不可变
 * （final 字段 + unmodifiable 视图 + 防御性拷贝），随 {@code RuleConfigLoader} 的 volatile 引用
 * 原子发布，无 torn read（REQ-002 / AC-002-04）。</p>
 *
 * <p>{@link #match} 是纯查询：不修改任何状态，到期判定委托 {@link ExemptionEntry#isEffectiveOn}。
 * 指纹为 {@code null}（parameterize 失败）直接不命中——绝不因指纹缺失放行（REQ-EX-03）。</p>
 */
@SuppressFBWarnings(value = "SING_SINGLETON_GETTER_NOT_SYNCHRONIZED",
        justification = "EMPTY 为 static final 不可变实例（final 字段 + unmodifiable 视图 + 防御性拷贝），"
                + "类加载期急切初始化，无懒加载竞态、无可变状态，empty()/of() 返回共享引用无需同步")
public final class ExemptionSet {

    private static final ExemptionSet EMPTY = new ExemptionSet(Collections.<ExemptionEntry>emptyList());

    private final List<ExemptionEntry> entries;
    private final Map<String, ExemptionEntry> index;

    private ExemptionSet(List<ExemptionEntry> entries) {
        this.entries = Collections.unmodifiableList(new ArrayList<ExemptionEntry>(entries));
        Map<String, ExemptionEntry> m = new HashMap<String, ExemptionEntry>();
        for (ExemptionEntry e : this.entries) {
            m.put(e.comparisonKey(), e);
        }
        this.index = Collections.unmodifiableMap(m);
    }

    /** 空台账（首次解析失败 / 未配置台账路径时的 fail-closed 缺省）。 */
    public static ExemptionSet empty() {
        return EMPTY;
    }

    /** 由已解析（且去重）的条目列表构建；null / 空列表返回共享空实例。 */
    public static ExemptionSet of(List<ExemptionEntry> entries) {
        if (entries == null || entries.isEmpty()) {
            return EMPTY;
        }
        return new ExemptionSet(entries);
    }

    /**
     * 四元组精确匹配 + 到期判定（纯查询）。
     *
     * <p>比较键 appName / dbType / rule 经 trim + 小写归一，fingerprint 严格等于 parameterize 输出。
     * 命中且未到期返回条目；任一维不等、指纹为 null、或已到期均返回 {@link Optional#empty()}
     * （维持原处置 / 失效回阻断）。{@code appName / ruleId / dbType} 由处置点保证非 null。</p>
     *
     * @param today 处置点按注入 Clock 每批算一次的 UTC 当日
     */
    public Optional<ExemptionEntry> match(String appName, String fingerprint, String ruleId,
                                          String dbType, LocalDate today) {
        return find(appName, fingerprint, ruleId, dbType).filter(e -> e.isEffectiveOn(today));
    }

    /**
     * 四元组精确匹配，<b>不判到期</b>（纯查询）。
     *
     * <p>与 {@link #match} 的区别只在到期：本方法命中即返回条目（哪怕已过期），供处置点
     * 区分「台账里根本没有这条」（维持原处置）与「有但已到期」（失效回阻断 + WARN + 指标）——
     * 两者在 {@code match} 里都塌缩成 {@code empty}，无法分辨，而过期是需要单独留痕的运维信号。</p>
     *
     * <p>任一键分量为 {@code null}（含 parameterize 失败导致的指纹 null）一律不命中：
     * 绝不因键缺失而放行（fail-closed，REQ-EX-03）。</p>
     */
    public Optional<ExemptionEntry> find(String appName, String fingerprint, String ruleId, String dbType) {
        if (appName == null || fingerprint == null || ruleId == null || dbType == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(index.get(ExemptionEntry.keyOf(appName, dbType, ruleId, fingerprint)));
    }

    /** 全部条目（不可变视图）：供 reload 周期过期扫描（REQ-002 / AC-002-06）遍历。 */
    public List<ExemptionEntry> entries() {
        return entries;
    }

    public int size() {
        return entries.size();
    }
}
