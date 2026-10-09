package io.github.boyingliu01.whaleaudit.governance;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 治理运营视图汇总（REQ-G4，按类型归并告警总数；不可变快照）。
 */
public final class GovernanceRollup {

    private final List<RuleGovernanceStatus> statuses;
    private final Map<String, RuleGovernanceStatus> byRule;
    private final long totalWarn;
    private final int clearedCount;
    private final int enforcedCount;
    private final boolean baselineCaptured;

    public GovernanceRollup(List<RuleGovernanceStatus> statuses,
                            long totalWarn,
                            int clearedCount,
                            int enforcedCount,
                            boolean baselineCaptured) {
        this.statuses = Collections.unmodifiableList(statuses);
        Map<String, RuleGovernanceStatus> idx = new LinkedHashMap<String, RuleGovernanceStatus>();
        for (RuleGovernanceStatus s : statuses) {
            idx.put(s.getRuleId(), s);
        }
        this.byRule = Collections.unmodifiableMap(idx);
        this.totalWarn = totalWarn;
        this.clearedCount = clearedCount;
        this.enforcedCount = enforcedCount;
        this.baselineCaptured = baselineCaptured;
    }

    public List<RuleGovernanceStatus> getStatuses() {
        return statuses;
    }

    /** 按规则取状态；未知 ruleId 返回 null */
    public RuleGovernanceStatus getStatus(String ruleId) {
        return byRule.get(ruleId);
    }

    public long getTotalWarn() {
        return totalWarn;
    }

    /** 已清零规则数（仅统计 cleared=TRUE；enforced/未拍基线不计入） */
    public int getClearedCount() {
        return clearedCount;
    }

    public int getEnforcedCount() {
        return enforcedCount;
    }

    public boolean isBaselineCaptured() {
        return baselineCaptured;
    }
}
