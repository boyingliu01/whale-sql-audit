package io.github.boyingliu01.whaleaudit.explain;

import java.util.concurrent.atomic.AtomicLong;

/**
 * 采集<b>诊断</b>计数：跳过原因与降级护栏。
 *
 * <p>与 {@link PlanDiagnosticsMetricsSink} 分组一致。这些计数都是「不是成功、
 * 也不是失败」的第三类事实：采集<b>没有发生</b>（原因各不相同），
 * 或者采集的结果<b>反过来削弱了审计</b>（{@code downgraded}）。</p>
 *
 * <p>{@code downgraded} 单独留了一个明确的 {@code <= 0} 过滤：它是唯一一个
 * 「数值上涨意味着安全边界在收缩」的计数，负增量几乎必然是调用方的算术错误，
 * 记进去会让护栏的读数变得不可信。其余跳过计数保持 {@code addAndGet} 的
 * 直通语义（0 合法，负值由调用方保证不出现）。</p>
 */
final class PlanDiagnosticsCounters {

    private final AtomicLong circuitOpen = new AtomicLong();
    private final AtomicLong rateLimited = new AtomicLong();
    private final AtomicLong unsupportedDialect = new AtomicLong();
    private final AtomicLong nonSelectSkipped = new AtomicLong();
    private final AtomicLong multiStatementSkipped = new AtomicLong();
    private final AtomicLong sqlUnavailable = new AtomicLong();
    private final AtomicLong dialectMismatch = new AtomicLong();
    private final AtomicLong queryTimeoutInvalid = new AtomicLong();
    private final AtomicLong queryTimeoutGuardrailDisabled = new AtomicLong();
    private final AtomicLong downgraded = new AtomicLong();
    private final AtomicLong ruleViolations = new AtomicLong();

    void addCircuitOpen(long delta) {
        circuitOpen.addAndGet(delta);
    }

    void addRateLimited(long delta) {
        rateLimited.addAndGet(delta);
    }

    void addUnsupportedDialect(long delta) {
        unsupportedDialect.addAndGet(delta);
    }

    void addNonSelectSkipped(long delta) {
        nonSelectSkipped.addAndGet(delta);
    }

    void addMultiStatementSkipped(long delta) {
        multiStatementSkipped.addAndGet(delta);
    }

    void addSqlUnavailable(long delta) {
        sqlUnavailable.addAndGet(delta);
    }

    void addDialectMismatch(long delta) {
        dialectMismatch.addAndGet(delta);
    }

    void addQueryTimeoutInvalid(long delta) {
        queryTimeoutInvalid.addAndGet(delta);
    }

    /**
     * 记「查询超时护栏没能生效」的次数。
     *
     * <p>与 {@link #addQueryTimeoutInvalid(long)} 是<b>两件事</b>：那个说
     * 「运维把超时秒数写错了」（配置非法，已回落为驱动默认），这个说
     * 「配置是对的，但驱动不接受 {@code setQueryTimeout}」（护栏真的没装上）。
     * 后者更危险：EXPLAIN 可能长时间跑，占住采样线程。</p>
     *
     * @param delta 增量
     */
    void addQueryTimeoutGuardrailDisabled(long delta) {
        queryTimeoutGuardrailDisabled.addAndGet(delta);
    }

    /**
     * 记 WH006 降级次数（REQ-E7 护栏）。
     *
     * @param delta 增量；{@code <= 0} 时忽略（见类注释）
     */
    void addDowngraded(long delta) {
        if (delta > 0L) {
            downgraded.addAndGet(delta);
        }
    }

    long circuitOpen() {
        return circuitOpen.get();
    }

    long rateLimited() {
        return rateLimited.get();
    }

    long unsupportedDialect() {
        return unsupportedDialect.get();
    }

    long nonSelectSkipped() {
        return nonSelectSkipped.get();
    }

    long multiStatementSkipped() {
        return multiStatementSkipped.get();
    }

    long sqlUnavailable() {
        return sqlUnavailable.get();
    }

    long dialectMismatch() {
        return dialectMismatch.get();
    }

    long queryTimeoutInvalid() {
        return queryTimeoutInvalid.get();
    }

    long queryTimeoutGuardrailDisabled() {
        return queryTimeoutGuardrailDisabled.get();
    }

    long downgraded() {
        return downgraded.get();
    }

    /**
     * 记 WH009 全表扫描告警命中次数（REQ-005）。
     *
     * @param delta 增量；{@code <= 0} 时忽略（与 {@link #addDowngraded(long)} 同口径）
     */
    void addRuleViolations(long delta) {
        if (delta > 0L) {
            ruleViolations.addAndGet(delta);
        }
    }

    long ruleViolations() {
        return ruleViolations.get();
    }
}
