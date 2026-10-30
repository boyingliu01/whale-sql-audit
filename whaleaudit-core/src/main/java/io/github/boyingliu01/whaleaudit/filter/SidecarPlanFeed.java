package io.github.boyingliu01.whaleaudit.filter;

import com.alibaba.druid.DbType;

import io.github.boyingliu01.whaleaudit.explain.ExplainSidecar;
import io.github.boyingliu01.whaleaudit.explain.PlanRequest;

/**
 * {@link PlanFeed} 的<b>旁路适配</b>：把主路径传来的 SQL 组装成 {@link PlanRequest} 交给
 * {@link ExplainSidecar}。
 *
 * <h3>为什么适配在 {@code filter} 层、而不是让 {@code explain} 直接实现 {@code PlanFeed}</h3>
 * <p>{@link ExplainSidecar} 的 {@code submit} 接收的是一个<b>字段齐备的 {@link PlanRequest}</b>
 * （含 schemaVersion / configVersion / 时间戳）。这些「拼装知识」属于调用方语境，不该反向
 * 塞进 explain 层（那会让 sidecar 依赖 {@code DbType} 与 {@code configVersion} 的来源）。
 * 本类把这段拼装集中在一处，sidecar 保持「只认 PlanRequest」的干净契约。</p>
 *
 * <p><b>契约</b>：{@link #submit} 绝不阻塞（{@code sidecar.submit} 本身 O(1) 入队、队列满丢弃）、
 * 绝不抛异常；{@code rawSql}/{@code contentDigest} 任一为 null 时静默忽略。</p>
 */
final class SidecarPlanFeed implements PlanFeed {

    /** planKey 的 schemaVersion 段：本版本不追踪库结构版本，统一用空串（与交付时口径一致）。 */
    private static final String SCHEMA_VERSION = "";

    private final ExplainSidecar sidecar;

    SidecarPlanFeed(ExplainSidecar sidecar) {
        this.sidecar = sidecar;
    }

    @Override
    public boolean isEnabled() {
        return sidecar.getConfig().isEnabled();
    }

    @Override
    public void submit(String rawSql, String contentDigest, DbType dbType, String configVersion) {
        if (rawSql == null || contentDigest == null) {
            // 没有原文或没有摘要，采样侧无从 EXPLAIN / 无从入键，直接忽略（不产生虚假 dropped）
            return;
        }
        sidecar.submit(new PlanRequest(contentDigest,
                dbType == null ? null : dbType.name(),
                SCHEMA_VERSION, configVersion, rawSql, System.nanoTime()));
    }
}
