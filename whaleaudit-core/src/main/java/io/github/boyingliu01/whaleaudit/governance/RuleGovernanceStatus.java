package io.github.boyingliu01.whaleaudit.governance;

import io.github.boyingliu01.whaleaudit.api.ViolationLevel;

/**
 * 单规则治理状态快照（REQ-G4 运营视图，不可变）。
 *
 * <p>{@code cleared} 三态：TRUE（已清零）/ FALSE（有新增）/ NULL（N/A——
 * enforced 规则或基线未拍，不参与 cleared 判定与 clearedCount 统计）。</p>
 */
public final class RuleGovernanceStatus {

    private final String ruleId;
    private final ViolationLevel configuredLevel;
    private final ViolationLevel effectiveLevel;
    private final String governancePhase;
    private final long currentWarn;
    private final long baselineWarn;
    private final boolean baselineCaptured;
    private final long incrementSinceBaseline;
    private final Boolean cleared;

    public RuleGovernanceStatus(String ruleId,
                                ViolationLevel configuredLevel,
                                ViolationLevel effectiveLevel,
                                String governancePhase,
                                long currentWarn,
                                long baselineWarn,
                                boolean baselineCaptured,
                                long incrementSinceBaseline,
                                Boolean cleared) {
        this.ruleId = ruleId;
        this.configuredLevel = configuredLevel;
        this.effectiveLevel = effectiveLevel;
        this.governancePhase = governancePhase;
        this.currentWarn = currentWarn;
        this.baselineWarn = baselineWarn;
        this.baselineCaptured = baselineCaptured;
        this.incrementSinceBaseline = incrementSinceBaseline;
        this.cleared = cleared;
    }

    public String getRuleId() {
        return ruleId;
    }

    public ViolationLevel getConfiguredLevel() {
        return configuredLevel;
    }

    public ViolationLevel getEffectiveLevel() {
        return effectiveLevel;
    }

    public String getGovernancePhase() {
        return governancePhase;
    }

    public long getCurrentWarn() {
        return currentWarn;
    }

    public long getBaselineWarn() {
        return baselineWarn;
    }

    public boolean isBaselineCaptured() {
        return baselineCaptured;
    }

    /** 统一公式 max(0, current − baseline)；基线未拍时为全部当前值 */
    public long getIncrementSinceBaseline() {
        return incrementSinceBaseline;
    }

    /** TRUE=已清零 / FALSE=有新增 / NULL=N/A（enforced 或基线未拍） */
    public Boolean getCleared() {
        return cleared;
    }

    @Override
    public String toString() {
        return ruleId + "|configured=" + configuredLevel + "|effective=" + effectiveLevel
                + "|phase=" + governancePhase + "|currentWarn=" + currentWarn
                + "|baseline=" + baselineWarn + "|increment=" + incrementSinceBaseline
                + "|cleared=" + cleared;
    }
}
