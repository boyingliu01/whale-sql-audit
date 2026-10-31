package io.github.boyingliu01.whaleaudit.explain;

import java.sql.ResultSet;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;

/**
 * PG {@code EXPLAIN (FORMAT JSON)} 的结果集解析器（包私有）。
 *
 * <h3>一、形状：根是数组，数组第一项的 {@code Plan} 才是计划树</h3>
 * <p>PG 的 {@code EXPLAIN (FORMAT JSON)} 返回<b>数组</b>（即便只查一条语句），
 * 数组元素是 {@code {"Plan": {...}, "Planning Time": ..., "Execution Time": ...}}。
 * 因此取值链是固定的四层：<b>根数组 → [0] 对象 → {@code Plan} 对象 → 计划树</b>。
 * 缺任意一层都是「没有计划证据」。</p>
 *
 * <h3>二、为什么失败一律映射成 {@link PlanResult#unknown()}</h3>
 * <p>本解析器处在<b>旁路采集链路</b>上（HC-1 fail-open）：
 * 「读不出计划」的正确后果是<b>保全</b> WH006 / WH009 的原判定，
 * 而不是「报一个解析错误」或「把计划当成全表扫」。后者会把「没有证据」
 * 变成「有证据说明没走索引」——那是凭空造证据，方向完全错了。</p>
 * <p>因此这里的每一个失败出口都收敛到同一个值：{@code unknown() =
 * (UNKNOWN, NONE, null, null, 0, null)}。它对下游的含义唯一且明确：
 * <b>没有计划证据</b>。</p>
 *
 * <h3>三、替换边界（ADR-003）</h3>
 * <p>本类是「JDBC 边界」层：它只做「取第一列文本 → 交给 JSON 解析器 → 取 {@code Plan}
 * → 交给归一化器」这一段搬运。JSON 词法/结构由 {@link PgPlanJsonParser} 负责，
 * 语义映射由 {@link PostgresPlanNormalizer} 负责。将来若换用成熟 JSON 库，
 * <b>只需替换 {@link PgPlanJsonParser}</b>，本类与下游契约不变。</p>
 *
 * <h3>四、行定位由采集层负责（与设计 §5.2 的一处偏离）</h3>
 * <p>设计 §5.2 写的是「本类自己调 {@code rs.next()}，为 false 则 unknown」。
 * 但 {@link PlanCollector#readPlan} 已经先行做过一次 {@code next()}，
 * 若本类再调一次就会<b>跳过第一行</b>：PG 的 {@code EXPLAIN (FORMAT JSON)}
 * 结果集只有一行（整棵计划树放在第一列），跳过它意味着永远读到「无行」→
 * 恒定 unknown，PG 佐证能力整体失效。</p>
 * <p>因此行定位统一留在采集层（{@code next()} 的一次调用与「无行 → unknown」的判定都在那里），
 * 实现方只读<b>当前行</b>。可观测行为与设计描述一致：没有行时同样是 unknown。</p>
 *
 * <p>本类无状态、线程安全，可全进程共享一个实例。</p>
 */
final class PostgresExplainPlanParser implements PlanParser {

    /** 根数组中计划对象所在的下标。 */
    private static final int PLAN_ELEMENT_INDEX = 0;

    /** {@code Plan} 成员名。 */
    private static final String FIELD_PLAN = "Plan";

    @Override
    @SuppressFBWarnings(value = "REC_CATCH_EXCEPTION",
            justification = "REC_CATCH_EXCEPTION 捕获宽异常正是本方法的契约：解析是旁路只读动作，"
                    + "驱动层可能抛 SQLException 也可能抛 IllegalStateException（已关闭的 ResultSet），"
                    + "两类都必须收敛为 unknown() 才满足 HC-1 fail-open")
    public PlanResult parse(ResultSet rs) {
        if (rs == null) {
            return PlanResult.unknown();
        }
        try {
            return parseText(rs.getString(1));
        } catch (Exception e) {
            // fail-open（HC-1）：任何读取侧的意外都不得外溢给采集线程，更不得影响业务 SQL。
            // 刻意用 Exception 而非 SQLException：部分驱动对已关闭的 ResultSet 抛
            // IllegalStateException/NullPointerException（非 SQLException），只 catch SQLException 会漏掉。
            return PlanResult.unknown();
        }
    }

    /**
     * 文本 → 计划结论。
     *
     * @param text EXPLAIN 第一列的 JSON 文本
     * @return 计划结果；任一环节失败返回 {@link PlanResult#unknown()}
     */
    PlanResult parseText(String text) {
        if (text == null || text.trim().isEmpty()) {
            return PlanResult.unknown();
        }
        PgJsonValue root = PgPlanJsonParser.parse(text);
        if (root == null || !root.isArray()) {
            return PlanResult.unknown();
        }
        if (root.items().size() <= PLAN_ELEMENT_INDEX) {
            return PlanResult.unknown();
        }
        PgJsonValue element = root.items().get(PLAN_ELEMENT_INDEX);
        if (!element.isObject()) {
            return PlanResult.unknown();
        }
        PgJsonValue plan = element.member(FIELD_PLAN);
        if (plan == null || !plan.isObject()) {
            return PlanResult.unknown();
        }
        PlanResult result = PostgresPlanNormalizer.normalize(plan);
        return result == null ? PlanResult.unknown() : result;
    }
}
