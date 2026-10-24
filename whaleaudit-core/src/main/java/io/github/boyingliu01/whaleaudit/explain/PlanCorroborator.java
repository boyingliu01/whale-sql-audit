package io.github.boyingliu01.whaleaudit.explain;

/**
 * WH006 计划佐证（REQ-E7）：把「执行计划确认索引有效」作为降级依据。
 *
 * <h3>它做什么</h3>
 * <p>WH006 是纯 AST 静态规则：只要 WHERE 里出现「函数包裹列」就报 WARN。这在
 * MySQL/MariaDB 上确实存在误报 —— spike 实测 {@code DATE(created_at) = '常量'}
 * 会被优化器下推为 {@code type=range, key=idx_created}，索引<b>实际有效</b>，
 * 但 WH006 仍报 WARN。本类负责回答一个问题：</p>
 *
 * <blockquote>「这条 SQL 的执行计划，能否证明 WH006 这次是误报？」</blockquote>
 *
 * <h3>四个判定分支（设计 §5.1，REQ-E7）</h3>
 * <table border="1">
 *   <caption>降级判定</caption>
 *   <tr><th>计划形态</th><th>降级？</th><th>理由</th></tr>
 *   <tr><td>{@code EFFECTIVE}</td><td><b>是</b></td><td>索引确实被用于定位，WH006 判定失效不成立</td></tr>
 *   <tr><td>{@code FULL_INDEX_SCAN}</td><td>否</td><td>扫了整棵索引树，仍可能很慢；保守起见不降级</td></tr>
 *   <tr><td>{@code NONE}</td><td>否</td><td>确实没用索引，WH006 是对的</td></tr>
 *   <tr><td>无证据（未采样/缓存未命中/记忆抑制）</td><td>否</td><td>没有证据就不降级（fail-closed）</td></tr>
 * </table>
 *
 * <h3>为什么这是 fail-closed 的</h3>
 * <p>规则层（WH001–WH008）整体是 fail-closed 的，佐证只是「可选优化」：
 * 拿不到证据、解析不出结论、出现任何异常，一律<b>不降级</b>（保持原级别）。
 * 最坏结果是「少降级」，绝不会是「漏报」。</p>
 *
 * <h3>三条不可违反的不变量</h3>
 * <ol>
 *   <li><b>只降不删</b>：降级后的违规仍然上报、仍然计数，级别由 WARN 变 INFO；</li>
 *   <li><b>悲观记忆优先</b>：{@link MemoryProbe} 命中则<b>绝不</b>降级，
 *       一次成功采样不能清除悲观记忆（SF-3，见 {@link NegativePlanMemory}）；</li>
 *   <li><b>证据脱敏</b>：{@link Decision#evidence()} 不含原始 SQL、不含任何字面量。</li>
 * </ol>
 */
public final class PlanCorroborator {
    /** 佐证报告 StringBuilder 的初始容量：一轮佐证通常拼 1–2KB，64 起步避免频繁扩容。 */
    private static final int REPORT_INITIAL_CAPACITY = 64;

    /** 是否启用佐证（{@code explain.corroborate}，默认 false）。 */
    private final boolean enabled;

    /** 计划查询入口（由 sidecar 提供），可为 null（等价于无可信来源）。 */
    private final PlanLookup lookup;

    /**
     * 悲观记忆探头（SF-3）。命中则<b>绝不</b>降级，可为 null（视为无记忆约束）。
     *
     * <p>为什么佐证器自己必须查记忆，而不能指望调用方记得查：
     * 「记忆命中则不降级」是 REQ-E7 的硬约束，把它留给调用方就等于留了一个
     * 「谁忘了调谁就漏报」的口子。放在同一个判定里，才无法绕过。</p>
     */
    private final MemoryProbe memory;

    /**
     * 不带记忆约束构造（测试与「无记忆来源」场景用）。
     *
     * @param enabled 是否启用佐证；false 时 {@link #evaluate} 恒返回「不降级」
     * @param lookup  计划查询入口，可为 null
     */
    public PlanCorroborator(boolean enabled, PlanLookup lookup) {
        this(enabled, lookup, null);
    }

    /**
     * @param enabled 是否启用佐证
     * @param lookup  计划查询入口，可为 null
     * @param memory  悲观记忆探头，可为 null
     */
    public PlanCorroborator(boolean enabled, PlanLookup lookup, MemoryProbe memory) {
        this.enabled = enabled;
        this.lookup = lookup;
        this.memory = memory;
    }

    /**
     * 判定一条 WH006 违规能否降级。
     *
     * @param sqlDigest 违规对应的 SQL 指纹，null 直接不降级
     * @return 判定结果，<b>永不返回 null 也永不抛异常</b>
     */
    public Decision evaluate(String sqlDigest) {
        if (!enabled) {
            // 默认关闭：与 v0.3.4 行为完全一致，连证据都不查
            return new Decision(false, "计划佐证未启用（explain.corroborate=false），保持原级别");
        }
        if (sqlDigest == null || lookup == null) {
            return noEvidence();
        }
        // 记忆优先于证据：曾见过坏计划的 SQL，哪怕这次计划漂亮也不降级（SF-3 最保守样本）
        if (memory != null && memory.suppress(sqlDigest)) {
            return suppressed();
        }
        PlanEvidence evidence = lookup.find(sqlDigest);
        if (evidence == null) {
            return noEvidence();
        }
        return judge(evidence);
    }

    /**
     * 按计划结论判定（分支表见类注释）。
     *
     * <p>拆出来是为了让「纯判定」与「取证据」分离：判定逻辑可以脱离缓存单测，
     * 也便于将来加新的计划形态而不用动查询路径。</p>
     *
     * @param evidence 计划证据，可为 null
     * @return 判定结果
     */
    public Decision judge(PlanEvidence evidence) {
        if (evidence == null || evidence.plan() == null) {
            return noEvidence();
        }
        PlanResult plan = evidence.plan();
        if (plan.indexUsage() != PlanResult.IndexUsage.EFFECTIVE) {
            // NONE / FULL_INDEX_SCAN：证据表明索引确实没被用于定位，不得降级
            return new Decision(false, describe(plan, evidence, "计划未使用索引定位"));
        }
        return new Decision(true, describe(plan, evidence, "计划确认索引有效"));
    }

    /**
     * 构造脱敏证据摘要。
     *
     * <p><b>刻意只取元数据</b>：{@code accessType}、{@code usedKey}、{@code estimatedRows}、
     * {@code sampleCount} 都是计划自身的结构性信息，不含用户数据。
     * 这里不碰 {@code extra}，因为它可能回显 SQL 片段（MySQL 的 {@code Extra}
     * 通常只有 {@code Using where} 之类，但不值得赌）。</p>
     */
    private static String describe(PlanResult plan, PlanEvidence evidence, String conclusion) {
        StringBuilder sb = new StringBuilder(REPORT_INITIAL_CAPACITY);
        sb.append(conclusion)
                .append("：type=").append(plan.accessType().name())
                .append(", indexUsage=").append(plan.indexUsage().name());
        if (plan.usedKey() != null && !plan.usedKey().isEmpty()) {
            sb.append(", key=").append(plan.usedKey());
        }
        sb.append(", rows=").append(plan.estimatedRows())
                .append(", samples=").append(evidence.sampleCount());
        return sb.toString();
    }

    /** 「没有证据」的判定（fail-closed 的出口之一）。 */
    private static Decision noEvidence() {
        return new Decision(false, "无计划证据（未采样或缓存未命中），保持原级别");
    }

    /** 「悲观记忆命中」的判定（SF-3 的出口）。 */
    private static Decision suppressed() {
        return new Decision(false, "负向记忆命中：该 SQL 曾观测到未走索引的计划，保持原级别");
    }

    // ==================================================================
    // 内部类型（必须放在所有成员之后：Checkstyle InnerTypeLast）
    // ==================================================================

    /**
     * 降级判定结果。
     *
     * <p>刻意<b>不</b>缓存静态常量实例：曾用两个 {@code private static final Decision}
     * 复用「无证据」与「被抑制」两种结果，但 SpotBugs 的 {@code SING_SINGLETON_*}
     * 启发式会把「静态自实例 + 构造器」判成单例模式并报两条警告，
     * 而本项目要求静态检查 0 问题。这些对象每次判定只创建一两个、字段就两个 boolean/String，
     * 分配成本可忽略，不值得为它引入豁免登记。</p>
     */
    public static final class Decision {

        private final boolean downgradable;
        private final String evidence;

        Decision(boolean downgradable, String evidence) {
            this.downgradable = downgradable;
            this.evidence = evidence;
        }

        /** 是否允许降级到 INFO。 */
        public boolean downgradable() {
            return downgradable;
        }

        /**
         * 脱敏证据摘要 —— 无论是否降级都会给出理由，便于人工复核。
         *
         * <p><b>脱敏契约</b>：本字符串可能被下游落库/展示，因此只允许出现
         * 访问类型、索引名、估算行数、采样次数等元数据；
         * 绝不包含原始 SQL 文本或任何字面量（字符串/数字/日期常量）。</p>
         */
        public String evidence() {
            return evidence;
        }
    }

    /**
     * 悲观记忆探头：回答「该指纹是否曾观测到坏计划」。
     *
     * <p>抽成接口而非直接依赖 {@link NegativePlanMemory}：佐证器只需要这一个布尔判断，
     * 给它整个记忆对象会诱使后来者在这里调用 {@code recordXxx} ——
     * 那会让「判定」这一只读动作产生副作用。</p>
     */
    public interface MemoryProbe {

        /**
         * @param sqlDigest 指纹
         * @return true 表示曾观测到未走索引，不得降级
         */
        boolean suppress(String sqlDigest);
    }

    /**
     * 计划查询入口。
     *
     * <p>抽成接口是为了让佐证逻辑<b>不依赖</b> {@link ExplainSidecar} 的具体实现，
     * 从而可以独立单测；同时也避免 filter 层直接触碰缓存内部结构。</p>
     */
    public interface PlanLookup {

        /**
         * 查询该指纹的计划证据。
         *
         * @param sqlDigest 指纹
         * @return 证据；无证据返回 null
         */
        PlanEvidence find(String sqlDigest);
    }
}
