package io.github.boyingliu01.whaleaudit.explain;

/**
 * WH009 全表扫描判定（REQ-003）：把"执行计划确认全表扫描且扫描行数超阈值"变成一条可上报的结论。
 *
 * <h3>它回答的问题</h3>
 * <blockquote>「这条 SELECT 的执行计划，能否证明它在大表上做了全表扫描？」</blockquote>
 *
 * <h3>为什么放在 {@code explain} 层、而不是一条 {@code WhaleRule}</h3>
 * <p>WH009 依赖<b>执行计划</b>，而 {@code rules} 层是"纯 AST、零 DB 依赖"（架构硬约束）。
 * 因此判定逻辑放在本层（纯判定：输入 {@link PlanEvidence} + 阈值，输出 {@link Decision}），
 * 由 {@code filter} 层在处置阶段调用——与 {@link PlanCorroborator} 同构。
 * {@code ruleId=WH009} 仅用于配置/治理/计数身份，不进入 AST 规则循环。</p>
 *
 * <h3>判定分支（fail-open，绝无误报）</h3>
 * <table border="1">
 *   <caption>判定</caption>
 *   <tr><th>condition</th><th>violated?</th><th>理由</th></tr>
 *   <tr><td>未启用</td><td>否</td><td>关闭即零行为</td></tr>
 *   <tr><td>无证据 / plan 为 null</td><td>否</td><td>没证据不推断</td></tr>
 *   <tr><td>{@code accessType != ALL}</td><td>否</td><td>只有 ALL 才是全表扫；UNKNOWN/RANGE 等一律不报</td></tr>
 *   <tr><td>{@code estimatedRows < threshold}</td><td>否</td><td>小表全扫可接受</td></tr>
 *   <tr><td>{@code ALL} 且 {@code rows >= threshold}</td><td><b>是</b></td><td>大表全表扫描</td></tr>
 * </table>
 *
 * <p><b>为什么用 {@code accessType==ALL} 而不是 {@code indexUsage==NONE}</b>：
 * {@code IndexUsage.NONE} 也包含"解析失败/UNKNOWN"这类无结论的情形。若据此报警，
 * H2 或任何解析不完整的计划都会被误报成全表扫。{@code accessType==ALL} 是 MySQL 明确的
 * 全表扫描取值，语义精确。这也是 spike §8.1「判定面最小化」的延续。</p>
 *
 * <p><b>estimatedRows 的来源</b>：MySQL 表格式 {@code rows} 列（优化器估算）。
 * 解析器按列名取值、缺失为 0；0 不会达到阈值（阈值恒 &gt; 0），因此"没拿到估算"天然保守不报。</p>
 *
 * <p>本类无状态、线程安全。</p>
 */
public final class PlanRuleEvaluator {

    /** 规则 ID（配置/治理/计数身份）。不进入 {@code WhaleRules.defaults()} 的 AST 循环。 */
    public static final String RULE_ID = "WH009";

    /** 判定为违规时证据串的初始容量：通常 &lt; 128 字符，64 起步够用。 */
    private static final int REPORT_INITIAL_CAPACITY = 64;

    /** 规则是否启用（由 {@code whale.audit.rule.WH009.level != off} 且 explain 启用推导）。 */
    private final boolean ruleEnabled;

    /** 全表扫描行数阈值（{@code whale.audit.explain.rule.full-scan-rows-threshold}）。 */
    private final long rowsThreshold;

    /**
     * @param ruleEnabled   是否启用 WH009 判定
     * @param rowsThreshold 全表扫描告警行数阈值；&lt;= 0 时收敛为 1（保证 0 行永不误报）
     */
    public PlanRuleEvaluator(boolean ruleEnabled, long rowsThreshold) {
        this.ruleEnabled = ruleEnabled;
        this.rowsThreshold = rowsThreshold > 0L ? rowsThreshold : 1L;
    }

    /**
     * 恒启用的便捷构造：最终是否产出由调用方（{@code filter} 层）按<b>实时</b>规则配置
     * （{@code whale.audit.rule.WH009.level}）判定 —— 这样 WH009 开关可随配置热加载生效，
     * 无需重建本对象。
     *
     * @param rowsThreshold 全表扫描告警行数阈值
     */
    public PlanRuleEvaluator(long rowsThreshold) {
        this(true, rowsThreshold);
    }

    /**
     * 判定一条计划证据是否构成 WH009 违规。
     *
     * @param evidence 计划证据，可为 null
     * @return 判定结果，<b>永不返回 null、永不抛异常</b>
     */
    public Decision evaluate(PlanEvidence evidence) {
        if (!ruleEnabled) {
            return new Decision(false, "WH009 未启用（level=off），不做全表扫描判定");
        }
        if (evidence == null || evidence.plan() == null) {
            return new Decision(false, "无计划证据，不做全表扫描判定");
        }
        PlanResult plan = evidence.plan();
        if (plan.accessType() != PlanResult.AccessType.ALL) {
            // 只有 MySQL 明确的 type=ALL 才是全表扫描；UNKNOWN/RANGE/... 一律不报
            return new Decision(false, "计划非全表扫描（type=" + plan.accessType().name() + "）");
        }
        if (plan.estimatedRows() < rowsThreshold) {
            return new Decision(false, "全表扫描但估算行数 " + plan.estimatedRows()
                    + " < 阈值 " + rowsThreshold + "，不告警");
        }
        return new Decision(true, describe(plan, evidence));
    }

    /**
     * 构造脱敏证据摘要。
     *
     * <p><b>刻意只取元数据</b>：{@code type}/{@code rows}/{@code possibleKeys}/{@code samples}
     * 都是计划自身的结构性信息，不含 SQL 文本或任何字面量（与 {@link PlanCorroborator} 同口径）。</p>
     */
    private static String describe(PlanResult plan, PlanEvidence evidence) {
        StringBuilder sb = new StringBuilder(REPORT_INITIAL_CAPACITY);
        sb.append("执行计划显示全表扫描: type=").append(plan.accessType().name())
                .append(", rows=").append(plan.estimatedRows());
        if (plan.possibleKeys() != null && !plan.possibleKeys().isEmpty()) {
            sb.append(", possibleKeys=").append(plan.possibleKeys());
        }
        sb.append(", samples=").append(evidence.sampleCount());
        return sb.toString();
    }

    /**
     * 判定结果（不可变）。
     *
     * <p>与 {@link PlanCorroborator.Decision} 同理，刻意不缓存静态实例
     * （避免 SpotBugs {@code SING_SINGLETON_*} 误判）。</p>
     */
    public static final class Decision {

        private final boolean violated;
        private final String evidenceText;

        Decision(boolean violated, String evidenceText) {
            this.violated = violated;
            this.evidenceText = evidenceText;
        }

        /** 是否构成 WH009 违规。 */
        public boolean violated() {
            return violated;
        }

        /**
         * 脱敏证据摘要（无论是否违规都会给出理由，便于人工复核）。
         *
         * <p><b>脱敏契约</b>：只允许出现访问类型、扫描行数、候选索引、采样次数；
         * 绝不包含原始 SQL 文本或任何字面量。</p>
         */
        public String evidenceText() {
            return evidenceText;
        }
    }
}
