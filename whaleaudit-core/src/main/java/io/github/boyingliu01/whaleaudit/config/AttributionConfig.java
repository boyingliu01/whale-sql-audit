package io.github.boyingliu01.whaleaudit.config;

import com.alibaba.druid.DbType;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 归因与染色配置（不可变）。
 *
 * <p><b>为什么独立成一个类而不并进 {@link AuditConfig}</b>：
 * {@code AuditConfig} 已经有 11 个构造参数，再塞进 8 个归因参数会让它彻底不可读，
 * 且每次新增一个开关都要动所有构造器重载。归因/染色是一个<b>内聚的子领域</b>，
 * 单独成类后 {@code AuditConfig} 只需组合一个字段即可。
 *
 * <p><b>两个开关是独立的</b>：
 * <ul>
 *   <li>{@code enabled}（默认 <b>true</b>）——归因<b>只写日志</b>，不改 SQL，几乎无风险，
 *       所以默认开；</li>
 *   <li>{@code enabled} 下的 {@code markingEnabled}（默认 <b>false</b>）——染色<b>改写业务 SQL</b>，
 *       有破坏语法的风险，所以默认关。</li>
 * </ul>
 * 合并这两者会迫使用户「为了看到归因信息而接受改 SQL 的风险」，那是错误的产品决策。
 */
public final class AttributionConfig {

    /** 默认归因开关 */
    public static final boolean DEFAULT_ENABLED = true;
    /** 默认染色开关（关闭） */
    public static final boolean DEFAULT_MARKING_ENABLED = false;
    /** 默认归因缓存容量 */
    public static final int DEFAULT_CACHE_MAX_ENTRIES = 2000;
    /** 默认最大栈深度 */
    public static final int DEFAULT_MAX_STACK_DEPTH = 64;
    /** 默认归因文本最大长度 */
    public static final int DEFAULT_MAX_LENGTH = 200;
    /** 默认允许染色的方言（仅 mysql） */
    public static final List<DbType> DEFAULT_MARKING_DIALECTS =
            Collections.unmodifiableList(Collections.singletonList(DbType.mysql));
    /** 默认是否允许对非 SELECT 语句染色 */
    public static final boolean DEFAULT_MARKING_ALLOW_NON_SELECT = false;

    /**
     * 锚点语义的默认方言集：**只有 PostgreSQL**（issue #15）。
     *
     * <p>锚点语义把标记插在尾分号之前 / 尾部注释之前，标记在数据库侧可见；
     * 但它会**逐字改变下发的 SQL 文本**。因此 MySQL 不在默认集合里——
     * 既有用户升级后输出必须一字不变，需要显式配置
     * {@code whale.audit.attribution.marking.anchor-dialects} 才会获得该修复。</p>
     */
    public static final List<DbType> DEFAULT_ANCHOR_DIALECTS =
            Collections.unmodifiableList(Collections.singletonList(DbType.postgresql));

    private final boolean enabled;
    private final int cacheMaxEntries;
    private final int maxStackDepth;
    private final List<String> skipPackages;
    private final boolean markingEnabled;
    private final List<DbType> markingDialects;
    private final int maxLength;
    private final boolean markingAllowNonSelect;
    /**
     * 走「锚点语义」染色的方言（issue #15）。
     *
     * <p>锚点语义把标记插在<b>尾分号之前 / 尾部注释之前</b>，而不是拼在文本末尾。
     * 前者让标记在数据库侧可见（末尾追加会被尾行注释吞掉、落在分号之后），
     * 但它会<b>逐字改变下发的 SQL 文本</b>——因此按方言灰度，而不是一次性全局切换。</p>
     *
     * <p>默认只有 {@code postgresql}：这是 0.7.0.0 起的既有行为，升级不改变任何输出。
     * MySQL 用户需显式加进 {@code attribution.marking.anchor-dialects} 才会获得修复。</p>
     */
    private final List<DbType> anchorDialects;

    /** 全默认配置 */
    public AttributionConfig() {
        this(DEFAULT_ENABLED, DEFAULT_CACHE_MAX_ENTRIES, DEFAULT_MAX_STACK_DEPTH,
                Collections.<String>emptyList(), DEFAULT_MARKING_ENABLED,
                DEFAULT_MARKING_DIALECTS, DEFAULT_MAX_LENGTH, DEFAULT_MARKING_ALLOW_NON_SELECT);
    }

    /**
     * 全参数构造，非法值 fail-fast。
     *
     * <p>为什么不「静默纠正」非法值：把 {@code cacheMaxEntries=-1} 悄悄改成默认值，
     * 用户会以为自己配的生效了，直到某天发现缓存行为和预期不符却找不到原因。
     * 启动即报错虽然不友善，但它把问题暴露在最早、最便宜的时机。
     *
     * @throws IllegalArgumentException 任一数值参数非法时
     */
    public AttributionConfig(boolean enabled,
                             int cacheMaxEntries,
                             int maxStackDepth,
                             List<String> skipPackages,
                             boolean markingEnabled,
                             List<DbType> markingDialects,
                             int maxLength,
                             boolean markingAllowNonSelect) {
        this(enabled, cacheMaxEntries, maxStackDepth, skipPackages, markingEnabled,
                markingDialects, maxLength, markingAllowNonSelect, DEFAULT_ANCHOR_DIALECTS);
    }

    /**
     * 全参数构造（含锚点方言集，issue #15）。
     *
     * @param anchorDialects 走锚点语义的方言；null 或空时回落 {@link #DEFAULT_ANCHOR_DIALECTS}
     */
    public AttributionConfig(boolean enabled,
                             int cacheMaxEntries,
                             int maxStackDepth,
                             List<String> skipPackages,
                             boolean markingEnabled,
                             List<DbType> markingDialects,
                             int maxLength,
                             boolean markingAllowNonSelect,
                             List<DbType> anchorDialects) {
        if (cacheMaxEntries <= 0) {
            throw new IllegalArgumentException("attribution.cacheMaxEntries 必须为正整数: " + cacheMaxEntries);
        }
        if (maxStackDepth <= 0) {
            throw new IllegalArgumentException("attribution.maxStackDepth 必须为正整数: " + maxStackDepth);
        }
        if (maxLength <= 0) {
            throw new IllegalArgumentException("attribution.marking.maxLength 必须为正整数: " + maxLength);
        }
        this.enabled = enabled;
        this.cacheMaxEntries = cacheMaxEntries;
        this.maxStackDepth = maxStackDepth;
        this.skipPackages = immutableCopy(skipPackages);
        this.markingEnabled = markingEnabled;
        this.markingDialects = (markingDialects == null || markingDialects.isEmpty())
                ? DEFAULT_MARKING_DIALECTS
                : Collections.unmodifiableList(new ArrayList<DbType>(markingDialects));
        this.maxLength = maxLength;
        this.markingAllowNonSelect = markingAllowNonSelect;
        this.anchorDialects = (anchorDialects == null || anchorDialects.isEmpty())
                ? DEFAULT_ANCHOR_DIALECTS
                : Collections.unmodifiableList(new ArrayList<DbType>(anchorDialects));
    }

    private static List<String> immutableCopy(List<String> src) {
        if (src == null || src.isEmpty()) {
            return Collections.emptyList();
        }
        return Collections.unmodifiableList(new ArrayList<String>(src));
    }

    /** 归因总开关（默认开） */
    public boolean isEnabled() {
        return enabled;
    }

    /** 归因缓存容量 */
    public int getCacheMaxEntries() {
        return cacheMaxEntries;
    }

    /** 抓栈最大深度 */
    public int getMaxStackDepth() {
        return maxStackDepth;
    }

    /** 追加的框架跳过前缀（只加不减：默认前缀永远生效） */
    public List<String> getSkipPackages() {
        return skipPackages;
    }

    /** 染色开关（默认关） */
    public boolean isMarkingEnabled() {
        return markingEnabled;
    }

    /** 允许染色的方言白名单 */
    /** 走锚点语义的方言集（issue #15）。 */
    public List<DbType> getAnchorDialects() {
        return anchorDialects;
    }

    public List<DbType> getMarkingDialects() {
        return markingDialects;
    }

    /** 归因文本最大长度 */
    public int getMaxLength() {
        return maxLength;
    }

    /** 是否允许对非 SELECT 语句染色 */
    public boolean isMarkingAllowNonSelect() {
        return markingAllowNonSelect;
    }

    /**
     * 染色是否<b>实际生效</b>：总开关与染色开关同时打开才算。
     *
     * <p>抽成方法而不是让调用方写 {@code isEnabled() && isMarkingEnabled()}：
     * 这个组合判断在多个地方要用，写错了就会出现「归因关了但还在染色」这种
     * 既不符合直觉、也很难排查的状态。
     */
    public boolean isMarkingEffective() {
        return enabled && markingEnabled;
    }

    @Override
    public String toString() {
        return "AttributionConfig{enabled=" + enabled
                + ", cacheMaxEntries=" + cacheMaxEntries
                + ", maxStackDepth=" + maxStackDepth
                + ", skipPackages=" + skipPackages
                + ", markingEnabled=" + markingEnabled
                + ", markingDialects=" + markingDialects
                + ", maxLength=" + maxLength
                + ", markingAllowNonSelect=" + markingAllowNonSelect + '}';
    }
}
