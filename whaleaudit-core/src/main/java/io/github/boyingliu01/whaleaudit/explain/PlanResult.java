package io.github.boyingliu01.whaleaudit.explain;

/**
 * 一条 MySQL {@code EXPLAIN} 表格式计划行的结构化结果（不可变）。
 *
 * <p>字段划分严格按设计 §8.1 的「防御性解析原则」：
 * <b>判定只依赖 {@code type} / {@code key} / {@code possible_keys} 三列</b>，
 * {@code rows} / {@code Extra} <b>只作证据</b>，不参与任何有效性判定。
 * 这样跨版本兼容性由「判定面最小化」保证，而不是靠穷举 MySQL 5.7 / 8.0 / MariaDB 的差异。</p>
 *
 * <p><b>为什么保留三值 {@link IndexUsage} 而不是布尔 {@code usesIndex}</b>（设计 §4.2.1）：
 * 原设计只有布尔值，评审 MA-03 指出这会丢失信息。拆成三值后，
 * {@link IndexUsage#FULL_INDEX_SCAN}（{@code type=index} 全索引扫，或 key 为空但
 * possible_keys 非空）与 {@link IndexUsage#NONE}（{@code type=ALL} 全表扫）被区分开：
 * 前者对 WH006 的语义是「函数条件确实无法用索引定位」（因此不降级），
 * 但它比全表扫代价低，未来若引入「覆盖索引可接受」的独立规则，可直接复用本类字段，
 * 无需回头改解析器。</p>
 */
public final class PlanResult {

    /**
     * MySQL {@code EXPLAIN} 的 {@code type} 列取值。
     *
     * <p>{@link #UNKNOWN} 不是 MySQL 的取值，而是<b>解析器的容错出口</b>：
     * 列缺失、值为 null/空白、或出现本期未枚举的新取值（MySQL 8.x 会持续新增）时返回它。
     * 用 {@code UNKNOWN} 而不是抛异常，理由见 {@link ExplainPlanParser} 的类注释。</p>
     */
    public enum AccessType {
        ALL,
        INDEX,
        RANGE,
        REF,
        EQ_REF,
        CONST,
        SYSTEM,
        UNKNOWN
    }

    /**
     * 索引有效性的三值判定（设计 §4.2 / §4.2.1）。
     */
    public enum IndexUsage {
        /** {@code type} ∈ {ref, range, eq_ref, const, system} 且 {@code key} 非空 —— 唯一允许降级 WH006 的形态 */
        EFFECTIVE,
        /** {@code type=index}（全索引扫），或 {@code key} 为空但 {@code possible_keys} 非空 —— 不降级，但标注 */
        FULL_INDEX_SCAN,
        /** {@code type=ALL} 或证据不足 —— 不降级 */
        NONE
    }

    private final AccessType accessType;
    private final IndexUsage indexUsage;
    private final String usedKey;
    private final String possibleKeys;
    private final long estimatedRows;
    private final String extra;

    /**
     * 全字段构造器。参数超过 6 个属正常的数据载体，故不做 Builder
     * （这是值对象而非配置对象；调用方只有解析器与测试，且全部字段一次给全）。
     */
    PlanResult(AccessType accessType,
               IndexUsage indexUsage,
               String usedKey,
               String possibleKeys,
               long estimatedRows,
               String extra) {
        this.accessType = accessType == null ? AccessType.UNKNOWN : accessType;
        this.indexUsage = indexUsage == null ? IndexUsage.NONE : indexUsage;
        this.usedKey = usedKey;
        this.possibleKeys = possibleKeys;
        this.estimatedRows = estimatedRows;
        this.extra = extra;
    }

    /** 解析彻底失败时的降级结果：等价于「没有计划证据」，fail-open 侧据此保全原判定。 */
    static PlanResult unknown() {
        return new PlanResult(AccessType.UNKNOWN, IndexUsage.NONE, null, null, 0L, null);
    }

    /**
     * 公共工厂：由已知结论构造计划结果。
     *
     * <h3>为什么需要它</h3>
     * <p>构造器是包级可见的（正常情况下只有 {@link ExplainPlanParser} 该造计划）。
     * 但 {@code filter} 层的 {@link PlanCorroborator} 测试需要构造计划证据来验证
     * 「证据 → 降级 → 上报」这段接线 —— 测试环境只有 H2，它的 {@code EXPLAIN}
     * 返回单列文本树，解析结果恒为 {@code UNKNOWN}/{@code NONE}，
     * 从真实链路<b>永远走不到 EFFECTIVE 分支</b>。</p>
     *
     * <p>把它做成公共工厂而不是给测试开后门（反射/放宽构造器可见性）：
     * 前者是一个语义明确、可被生产代码复用的构造入口，后者会让「谁能造计划」
     * 这件事失去边界。真实数据库的计划仍只由解析器产出。</p>
     *
     * @param accessType    {@code type} 列结论，null 视为 {@link AccessType#UNKNOWN}
     * @param indexUsage    索引有效性判定，null 视为 {@link IndexUsage#NONE}
     * @param usedKey       命中的索引名，可为 null
     * @param possibleKeys  候选索引，可为 null
     * @param estimatedRows 估算扫描行数
     * @param extra         {@code Extra} 列原文，可为 null
     * @return 计划结果，永不为 null
     */
    public static PlanResult of(AccessType accessType, IndexUsage indexUsage, String usedKey,
                                String possibleKeys, long estimatedRows, String extra) {
        return new PlanResult(accessType, indexUsage, usedKey, possibleKeys, estimatedRows, extra);
    }

    /** {@code type} 列；缺失或未知取值时返回 {@link AccessType#UNKNOWN}，永不为 null。 */
    public AccessType accessType() {
        return accessType;
    }

    /** 索引有效性三值判定结果，永不为 null。 */
    public IndexUsage indexUsage() {
        return indexUsage;
    }

    /** 命中的索引名（{@code key} 列）；未使用索引时为 null。 */
    public String usedKey() {
        return usedKey;
    }

    /**
     * 候选索引（{@code possible_keys} 列），可能为 null。
     *
     * <p>保留它的价值：{@code key} 为空而 {@code possible_keys} 非空，是「索引候选存在却未被选用」
     * 的直接证据（spike §6.1 的 {@code YEAR(col)=常量} 场景），比 {@code possible_keys} 也为空
     * 时更强地说明索引失效。</p>
     */
    public String possibleKeys() {
        return possibleKeys;
    }

    /** {@code rows} 列的估算扫描行数；缺失或非法时为 0（仅作证据，不参与判定）。 */
    public long estimatedRows() {
        return estimatedRows;
    }

    /**
     * {@code Extra} 列原文（如 {@code Using index condition} / {@code Using filesort}）。
     *
     * <p><b>原样保留、不做枚举校验</b>：MySQL 8.x 会新增取值（如 {@code Using index for skip scan}），
     * 把它当作证据原样透出，既能供人工复核，也避免「未知取值导致解析失败」。
     * 缺失时为 null。</p>
     */
    public String extra() {
        return extra;
    }

    @Override
    public String toString() {
        return "PlanResult{accessType=" + accessType + ", indexUsage=" + indexUsage
                + ", usedKey='" + usedKey + "', possibleKeys='" + possibleKeys
                + "', estimatedRows=" + estimatedRows + ", extra='" + extra + "'}";
    }
}
