package io.github.boyingliu01.whaleaudit.explain;

import java.sql.ResultSet;

/**
 * 执行计划解析器（包私有契约，设计 ADR-002）。
 *
 * <h3>为什么是包私有接口而不是 SPI</h3>
 * <p>本接口依赖 JDBC {@link ResultSet}，属<b>采集链路内部</b>的契约：
 * 调用方永远是 {@link PlanCollector}，它拿到的是「已经由驱动执行完 EXPLAIN 的结果集」。
 * 这不是宿主应用需要实现的扩展点，因此不进 {@code api} 包、不进 SPI 文档。</p>
 *
 * <h3>为什么抽这一层</h3>
 * <p>MySQL 与 PG 的 EXPLAIN 输出形态完全不同：前者是<b>表格式的列</b>
 * （{@code type} / {@code key} / {@code possible_keys} / {@code rows}），
 * 后者是<b>一棵 JSON 计划树</b>（{@code Node Type} / {@code Index Name} / {@code Index Cond} …）。
 * 若不抽接口，{@link PlanCollector} 里就得出现「按方言 if/else 分派解析」，
 * 每加一个方言都要改采集主流程——而采集主流程恰恰是最不该被方言污染的地方
 * （它管着 fail-open、熔断、连接生命周期这些与方言无关的硬约束）。</p>
 *
 * <h3>实现的硬约束</h3>
 * <ul>
 *   <li><b>绝不抛异常</b>：解析失败一律返回 {@link PlanResult#unknown()}，
 *       让「没有计划证据」成为唯一失败语义；</li>
 *   <li><b>只读当前行</b>：{@code next()} 的调用责任在采集层
 *       （MySQL 侧已按「只读第一行」语义实现），实现方不得自行 {@code next()} 跳过行。</li>
 * </ul>
 *
 * <p>本类无状态、线程安全，可全进程共享一个实例。</p>
 */
interface PlanParser {

    /**
     * 解析结果集<b>当前行</b>为一条计划结论。
     *
     * @param rs 结果集；可为 null
     * @return 计划结果，永不为 null；解析失败返回 {@link PlanResult#unknown()}
     */
    PlanResult parse(ResultSet rs);
}
