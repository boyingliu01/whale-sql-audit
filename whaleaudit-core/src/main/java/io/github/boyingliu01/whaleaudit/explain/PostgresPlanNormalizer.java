package io.github.boyingliu01.whaleaudit.explain;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * PG 计划树 → {@link PlanResult} 的归一化器（包私有）。
 *
 * <h3>一、判定口径（设计 §5.3）</h3>
 * <table border="1">
 *   <caption>映射规则</caption>
 *   <tr><th>PG 节点</th><th>贡献</th></tr>
 *   <tr><td>{@code Seq Scan} / {@code Parallel Seq Scan}</td>
 *       <td>全表扫描；{@code estimatedRows} 取这些节点的 {@code Plan Rows} 最大值</td></tr>
 *   <tr><td>{@code Index Scan} / {@code Index Only Scan} / {@code Bitmap Index Scan}
 *       且有 {@code Index Name}</td><td>索引节点；记录索引名</td></tr>
 *   <tr><td>索引节点且有 {@code Index Cond}</td>
 *       <td>索引<b>有效</b>（能定位到具体行）；首个这样的节点名 → {@code usedKey}</td></tr>
 *   <tr><td>其余节点（容器与未知类型）</td><td>中性容器：只递归子节点，不贡献判定</td></tr>
 * </table>
 *
 * <h3>二、为什么「有 Seq Scan 就一律 NONE」是刻意的保守口径</h3>
 * <p>同一份计划里可能既有全表扫描又有带 {@code Index Cond} 的索引定位
 * （例如 Nested Loop 一侧全扫、另一侧索引定位）。此时按 REQ-007 判 {@code NONE}：
 * <ul>
 *   <li>WH006 的语境是「函数包裹列导致索引失效」—— 只要存在任意全表扫描路径，
 *       就不能断言「索引有效」，否则会把「没走索引」误降级成 INFO（漏报方向）；</li>
 *   <li>WH009 的语义是「存在全表扫描且表大」—— 必须触发。</li>
 * </ul>
 * <p>这条口径与方言无关：MySQL 侧「任一表全表扫即视为未走索引」也是同一个保守取向。</p>
 *
 * <h3>三、为什么类型不符就整份计划作废</h3>
 * <p>字段类型是 PG 的对外契约（{@code Node Type} 恒为字符串、{@code Plan Rows} 恒为整数）。
 * 一旦形状变了（例如未来 PG 改了字段类型），最安全的结论是「没有计划证据」
 * （→ unknown → 不降级、不告警），而不是猜一个值继续判。
 * 宁可少一条证据，也不要在形状未知时给出可能错误的结论。</p>
 *
 * <h3>四、证据里不出现的东西</h3>
 * <p>{@code Index Cond} 的<b>内容</b>不入证据（只判存在性），
 * {@code Relation Name} / 过滤条件 / 字面量一律不落库、不入证据串。
 * 证据串只含索引名与节点类型直方图。</p>
 */
final class PostgresPlanNormalizer {

    /** 索引名单项最大长度（截断保护）。 */
    static final int MAX_INDEX_NAME_LENGTH = 64;

    /** 候选索引名最多保留几个。 */
    static final int MAX_POSSIBLE_KEYS = 8;

    private static final String FIELD_NODE_TYPE = "Node Type";
    private static final String FIELD_PLAN_ROWS = "Plan Rows";
    private static final String FIELD_INDEX_NAME = "Index Name";
    private static final String FIELD_INDEX_COND = "Index Cond";
    private static final String FIELD_PLANS = "Plans";

    /** 全表扫描节点类型。 */
    private static final Set<String> SEQ_SCAN_TYPES;

    /** 索引节点类型。 */
    private static final Set<String> INDEX_NODE_TYPES;

    static {
        Set<String> seq = new LinkedHashSet<String>();
        seq.add("Seq Scan");
        seq.add("Parallel Seq Scan");
        SEQ_SCAN_TYPES = Collections.unmodifiableSet(seq);

        Set<String> idx = new LinkedHashSet<String>();
        idx.add("Index Scan");
        idx.add("Index Only Scan");
        idx.add("Bitmap Index Scan");
        INDEX_NODE_TYPES = Collections.unmodifiableSet(idx);
    }

    private PostgresPlanNormalizer() {
    }

    /**
     * 归一化一份 {@code Plan} 对象。
     *
     * @param plan {@code EXPLAIN (FORMAT JSON)} 结果里的 {@code Plan} 对象
     * @return 计划结果；形状不符（类型不匹配等）时返回 null，由调用方转成 unknown
     */
    static PlanResult normalize(PgJsonValue plan) {
        if (plan == null || !plan.isObject()) {
            return null;
        }
        NormalizationContext context = new NormalizationContext();
        if (!collect(plan, context)) {
            return null;
        }
        return toPlanResult(context);
    }

    /**
     * 前序深度优先遍历整棵计划树，累计判定所需事实。
     *
     * @return false=遇到类型不符的字段（整份计划作废）
     */
    private static boolean collect(PgJsonValue root, NormalizationContext context) {
        Deque<PgJsonValue> stack = new ArrayDeque<PgJsonValue>();
        stack.push(root);
        while (!stack.isEmpty()) {
            PgJsonValue node = stack.pop();
            if (!collectNode(node, context)) {
                return false;
            }
            pushChildren(node, stack);
        }
        return true;
    }

    /**
     * 子节点按文档顺序压栈（逆序压入 → 出栈时恢复文档顺序）。
     *
     * <p>子节点藏在 {@code Plans} <b>成员</b>里（它是一个数组），不是节点自身的数组元素 ——
     * 计划树是「对象里的对象」，不是「数组里的数组」。</p>
     */
    private static void pushChildren(PgJsonValue node, Deque<PgJsonValue> stack) {
        PgJsonValue plans = node.member(FIELD_PLANS);
        if (plans == null || !plans.isArray()) {
            return;
        }
        List<PgJsonValue> children = plans.items();
        for (int i = children.size() - 1; i >= 0; i--) {
            stack.push(children.get(i));
        }
    }

    /** 处理单个节点；返回 false 表示字段类型不符。 */
    private static boolean collectNode(PgJsonValue node, NormalizationContext context) {
        PgJsonValue typeValue = node.member(FIELD_NODE_TYPE);
        if (typeValue == null || !typeValue.isString()) {
            return false;
        }
        String nodeType = typeValue.text();
        long rows = readRows(node);
        if (rows < 0L) {
            return false;
        }
        String indexName = readIndexName(node);
        if (indexName == null && hasNonStringIndexName(node)) {
            // Index Name 类型不符（设计 §5.2「类型不符 → 整个计划 unknown」）
            return false;
        }
        boolean hasIndexCond = readIndexCond(node);
        if (hasNonStringIndexCond(node)) {
            // Index Cond 类型不符（设计 §5.2「类型不符 → 整个计划 unknown」）
            return false;
        }
        if (!hasArrayPlans(node)) {
            // Plans 非数组 → 形状变了，整份计划作废
            return false;
        }
        context.countNodeType(nodeType);
        accumulate(nodeType, rows, indexName, hasIndexCond, context);
        return true;
    }

    /** {@code Index Name} 存在但不是字符串（用于区分「类型不符」与「缺失」）。 */
    private static boolean hasNonStringIndexName(PgJsonValue node) {
        PgJsonValue value = node.member(FIELD_INDEX_NAME);
        return value != null && !value.isString();
    }

    /** {@code Index Cond} 存在但不是字符串（用于区分「类型不符」与「缺失」）。 */
    private static boolean hasNonStringIndexCond(PgJsonValue node) {
        PgJsonValue value = node.member(FIELD_INDEX_COND);
        return value != null && !value.isString();
    }

    /** {@code Plans} 成员存在时必须是数组。 */
    private static boolean hasArrayPlans(PgJsonValue node) {
        PgJsonValue value = node.member(FIELD_PLANS);
        return value == null || value.isArray();
    }

    /** 按节点类型累计事实。 */
    private static void accumulate(String nodeType, long rows, String indexName,
                                   boolean hasIndexCond, NormalizationContext context) {
        if (SEQ_SCAN_TYPES.contains(nodeType)) {
            context.markSeqScan(rows);
            return;
        }
        if (INDEX_NODE_TYPES.contains(nodeType) && indexName != null) {
            context.markIndexNode(indexName, hasIndexCond);
        }
    }

    /**
     * 读 {@code Plan Rows}。
     *
     * @return 行数；缺失返回 0；类型不符或数值越界返回 -1（调用方据此整份计划作废）
     */
    private static long readRows(PgJsonValue node) {
        PgJsonValue value = node.member(FIELD_PLAN_ROWS);
        if (value == null) {
            return 0L;
        }
        if (!value.isNumber() || !value.isIntegerNumber()) {
            return -1L;
        }
        Long rows = value.asLongOrNull();
        // 越界的整数不是「0 行」，而是「读不出来」——按类型不符处理（整份计划作废）
        return rows == null ? -1L : rows.longValue();
    }

    /** 读 {@code Index Name}；缺失或空白返回 null（等同没有索引名）。 */
    private static String readIndexName(PgJsonValue node) {
        PgJsonValue value = node.member(FIELD_INDEX_NAME);
        if (value == null || !value.isString()) {
            return null;
        }
        String name = value.text();
        if (name == null) {
            return null;
        }
        String trimmed = name.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /**
     * {@code Index Cond} 是否存在（只判存在性，内容不入证据）。
     *
     * <p>「存在但类型不符」由 {@link #hasNonStringIndexCond} 单独识别，
     * 并让整份计划作废（类注释「三」）；本方法只处理类型正确的取值。</p>
     *
     * @return true=存在
     */
    private static boolean readIndexCond(PgJsonValue node) {
        PgJsonValue value = node.member(FIELD_INDEX_COND);
        if (value == null || !value.isString()) {
            return false;
        }
        return !value.text().trim().isEmpty();
    }

    /** 汇总事实 → {@link PlanResult}。 */
    private static PlanResult toPlanResult(NormalizationContext context) {
        PlanResult.AccessType accessType = context.hasSeqScan
                ? PlanResult.AccessType.ALL
                : PlanResult.AccessType.UNKNOWN;
        return PlanResult.of(accessType, resolveIndexUsage(context), context.usedKey(),
                joinPossibleKeys(context.indexNames), context.maxRows, context.histogram());
    }

    /** 索引有效性三值判定（顺序即优先级，见类注释「二」）。 */
    private static PlanResult.IndexUsage resolveIndexUsage(NormalizationContext context) {
        if (context.hasSeqScan) {
            return PlanResult.IndexUsage.NONE;
        }
        if (context.hasEffectiveIndex) {
            return PlanResult.IndexUsage.EFFECTIVE;
        }
        if (context.hasIndexNode) {
            return PlanResult.IndexUsage.FULL_INDEX_SCAN;
        }
        return PlanResult.IndexUsage.NONE;
    }

    /**
     * 候选索引名：遍历顺序收集 → 单项截断 64 → 去重（保留首次）→ 取前 8 → 逗号连接。
     *
     * <p>截断只用于<b>证据聚合与长度保护</b>，不用于精确定位；
     * 排查完整索引名时以数据库目录/真实计划为准。</p>
     */
    private static String joinPossibleKeys(List<String> indexNames) {
        if (indexNames.isEmpty()) {
            return null;
        }
        Set<String> unique = new LinkedHashSet<String>(indexNames);
        StringBuilder sb = new StringBuilder();
        int count = 0;
        for (String name : unique) {
            if (count >= MAX_POSSIBLE_KEYS) {
                break;
            }
            if (count > 0) {
                sb.append(',');
            }
            sb.append(name);
            count++;
        }
        return sb.toString();
    }

    // ==================================================================
    // 内部类型（必须置于所有成员之后，满足 InnerTypeLastCheck）
    // ==================================================================

    /** 遍历过程中累计的事实。 */
    private static final class NormalizationContext {

        private boolean hasSeqScan;
        private boolean hasIndexNode;
        private boolean hasEffectiveIndex;
        private String usedKey;
        private long maxRows;
        private final List<String> indexNames = new ArrayList<String>();
        private final Map<String, Integer> nodeTypeCounts = new LinkedHashMap<String, Integer>();

        void markSeqScan(long rows) {
            hasSeqScan = true;
            if (rows > maxRows) {
                maxRows = rows;
            }
        }

        void markIndexNode(String indexName, boolean hasIndexCond) {
            hasIndexNode = true;
            indexNames.add(truncate(indexName));
            if (hasIndexCond && !hasEffectiveIndex) {
                hasEffectiveIndex = true;
                usedKey = truncate(indexName);
            }
        }

        void countNodeType(String nodeType) {
            Integer current = nodeTypeCounts.get(nodeType);
            nodeTypeCounts.put(nodeType, current == null ? 1 : current + 1);
        }

        /** 首个有效索引节点的索引名；无有效索引时为 null。 */
        String usedKey() {
            return usedKey;
        }

        /** 节点类型直方图：{@code NodeType xN; NodeType xM}（按首次出现顺序）。 */
        String histogram() {
            if (nodeTypeCounts.isEmpty()) {
                return null;
            }
            StringBuilder sb = new StringBuilder();
            for (Map.Entry<String, Integer> entry : nodeTypeCounts.entrySet()) {
                if (sb.length() > 0) {
                    sb.append("; ");
                }
                sb.append(entry.getKey()).append(" x").append(entry.getValue());
            }
            return sb.toString();
        }

        /** 索引名单项截断（保留前 {@value #MAX_INDEX_NAME_LENGTH} 字符，不加省略号）。 */
        private static String truncate(String name) {
            if (name == null || name.length() <= MAX_INDEX_NAME_LENGTH) {
                return name;
            }
            return name.substring(0, MAX_INDEX_NAME_LENGTH);
        }
    }
}
