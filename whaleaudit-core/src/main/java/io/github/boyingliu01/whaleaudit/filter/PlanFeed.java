package io.github.boyingliu01.whaleaudit.filter;

import com.alibaba.druid.DbType;

/**
 * 计划采集<b>供给</b>接口（{@code filter} 层，窄接口）：主路径把「这条 SQL 可以采样」这件事交给
 * 旁路，自己不等结果、不碰线程、不碰连接。
 *
 * <h3>为什么要这层窄接口</h3>
 * <p>{@code StatementEvaluator} 只需要「告诉旁路有这么一条 SQL」，不需要知道
 * {@code ExplainSidecar} 的存在，更不该自己构造 {@code PlanRequest}、算时间戳。
 * 用一个只含 {@link #isEnabled()} + {@link #submit} 的接口，让「主路径 → 采集」依赖最小化：</p>
 * <ul>
 *   <li>关闭态注入 {@link #noop()}：{@link #isEnabled()} 恒 false，主路径据此<b>连内容摘要都不算</b>
 *       （零额外开销）；{@link #submit} 是空方法；</li>
 *   <li>启用态注入 sidecar 适配实现：{@link #submit} 内部构造 {@code PlanRequest} + {@code sidecar.submit}，
 *       O(1) 入队、队列满丢弃，绝不阻塞业务线程。</li>
 * </ul>
 *
 * <p><b>契约</b>：实现方<b>绝不阻塞、绝不抛异常</b>；{@code rawSql} 为 null 时静默忽略。</p>
 */
interface PlanFeed {

    /**
     * 采集是否启用。主路径据此决定是否计算内容摘要 —— 关闭态必须零成本，
     * 若此处恒 true 会让关闭态也付 SHA-256 的代价。
     *
     * @return true 表示采集已启用（submit 会真正生效）
     */
    boolean isEnabled();

    /**
     * 提交一条可采样的 SQL（业务线程调用，O(1)、非阻塞、不抛异常）。
     *
     * @param rawSql        原始 SQL 原文（只用于 EXPLAIN，绝不进日志），可为 null
     * @param contentDigest 该 SQL 的内容摘要（{@code PlanCache.sqlDigest(rawSql)}），
     *                      与 {@code PlanEvidence} 同一命名空间；可为 null
     * @param dbType        方言，可为 null
     * @param configVersion 当前配置版本（拼 planKey 用），可为 null
     */
    void submit(String rawSql, String contentDigest, DbType dbType, String configVersion);

    /** 关闭态空实现：什么都不做（连摘要都不算）。 */
    static PlanFeed noop() {
        return NoopPlanFeed.INSTANCE;
    }
}
