package io.github.boyingliu01.whaleaudit.filter;

/**
 * 评估/处置链路的<b>内部上下文</b>（包内，不对外暴露）：把「同一条 SQL」在链路各阶段都要用到的
 * 几个派生值一次算好、透传给处置器，避免各处重复计算或口径漂移。
 *
 * <h3>为什么需要它（设计 §2.2 / §4.3）</h3>
 * <p>平台有<b>两套</b>截然不同的 SQL 派生物，过去被混用成一个 {@code fingerprint} 字符串，酿成一个
 * 静默失效的缺陷：</p>
 * <ul>
 *   <li><b>参数化指纹</b>（{@code SqlFingerprints.parameterize}）：把字面量替换成 {@code ?} 后的模板，
 *       用作<b>模板缓存键</b>与<b>归因缓存键</b>。字面量不同、模板相同的 SQL 共享同一条目。</li>
 *   <li><b>内容摘要</b>（{@code PlanCache.sqlDigest}，{@code sha256:} 前缀）：对<b>完整原文</b>做空白
 *       归一化后的 SHA-256，是计划缓存 {@code PlanCache} 与 {@code PlanEvidence} 的键。</li>
 * </ul>
 * <p>WH006 佐证原本拿参数化指纹去查计划缓存（按内容摘要存），命名空间不一致 → 恒 miss。
 * 本类把两者<b>分开命名</b>并一起透传，让「用哪个键查什么」在类型上无法混淆。</p>
 *
 * <h3>为什么是包内值对象、而非改公共 DTO</h3>
 * <p>它只在 {@code filter} 包内流转（{@code StatementEvaluator} → {@code ViolationDisposer}），
 * 不进入 {@code Violation} 等公开 API。这样既不破坏二进制兼容，也避免把「内部键的来龙去脉」
 * 泄漏给使用者。</p>
 *
 * <p>不可变；构造后只读。</p>
 */
final class SqlContext {

    /** 参数化指纹（模板缓存 / 归因键）；参数化失败时为 null。 */
    private final String parameterizedFingerprint;

    /** 内容摘要（计划查询键）；采集未启用或摘要不可得时为 null。 */
    private final String contentDigest;

    SqlContext(String parameterizedFingerprint, String contentDigest) {
        this.parameterizedFingerprint = parameterizedFingerprint;
        this.contentDigest = contentDigest;
    }

    /** 参数化指纹（模板/归因用），可为 null。 */
    String parameterizedFingerprint() {
        return parameterizedFingerprint;
    }

    /** 内容摘要（计划查询用），可为 null。 */
    String contentDigest() {
        return contentDigest;
    }
}
