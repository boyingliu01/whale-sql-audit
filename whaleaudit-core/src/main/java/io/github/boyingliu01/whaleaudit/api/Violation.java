package io.github.boyingliu01.whaleaudit.api;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 不可变违规值对象（面向后续对接审查平台，字段固定）。
 */
public final class Violation {

    private final String ruleId;
    private final ViolationLevel level;
    private final String sqlFingerprint;
    private final String dbType;
    private final List<String> tables;
    private final String violationDesc;
    private final long timestamp;
    /**
     * 降级依据（脱敏），非降级违规为 {@code null}。
     *
     * <p>为什么是 {@code String} 而不是结构化的证据对象：本类位于 {@code api} 层，
     * 而 {@code api} 层在 {@code architecture.yaml} 里是 {@code allowed_imports: []}
     * —— 它不能依赖 {@code explain} 层的 {@code PlanEvidence}。把证据压成一段
     * 已脱敏的描述文本，既让 {@code api} 保持零依赖，也保证证据<b>只能</b>以
     * 人可复核、机不可解析的形式出现（避免有人把原始 SQL 塞进结构化字段再被下游落库）。</p>
     *
     * <p>脱敏契约（REQ-E7）：<b>绝不含原始 SQL 文本、不含任何字面量</b>（字符串常量、
     * 数字、日期）。允许出现：规则 ID、数据库类型、访问类型、索引名、估算行数、
     * 采样次数、{@code sqlDigest}（SHA-256 摘要，不可逆）。</p>
     *
     * @see ViolationLevel#INFO
     */
    private final String planEvidence;

    private Violation(Builder b) {
        this.ruleId = b.ruleId;
        this.level = b.level;
        this.sqlFingerprint = b.sqlFingerprint;
        this.dbType = b.dbType;
        this.tables = Collections.unmodifiableList(new ArrayList<String>(b.tables));
        this.violationDesc = b.violationDesc;
        this.timestamp = b.timestamp;
        this.planEvidence = b.planEvidence;
    }

    public static Builder builder() {
        return new Builder();
    }

    public String getRuleId() {
        return ruleId;
    }

    public ViolationLevel getLevel() {
        return level;
    }

    public String getSqlFingerprint() {
        return sqlFingerprint;
    }

    public String getDbType() {
        return dbType;
    }

    /** 不可变表名列表 */
    public List<String> getTables() {
        return tables;
    }

    public String getViolationDesc() {
        return violationDesc;
    }

    public long getTimestamp() {
        return timestamp;
    }

    /**
     * 降级依据（脱敏）。非降级违规返回 {@code null}。
     *
     * <p>「为什么这条违规从 WARN 变成了 INFO」必须能在这里查到，否则降级就是
     * 不可审计的黑箱（REQ-E7：降级必须可追溯）。</p>
     *
     * @return 脱敏证据摘要；未降级时为 {@code null}
     */
    public String getPlanEvidence() {
        return planEvidence;
    }

    @Override
    public String toString() {
        return "Violation{ruleId='" + ruleId + "', level=" + level
                + ", sqlFingerprint='" + sqlFingerprint + "', dbType='" + dbType
                + "', tables=" + tables + ", violationDesc='" + violationDesc
                + "', timestamp=" + timestamp
                + planEvidenceSuffix() + '}';
    }

    /**
     * 降级依据片段：未降级时为空串（不污染既有 toString 输出）。
     *
     * <p>抽成方法而非内联三元表达式，是为了让 {@link #toString()} 保持无分支
     * （CCN=1）—— Gate 3 的 CCN ratchet 以函数为粒度，往 toString 里加一个条件
     * 就会把它的复杂度从 1 抬到 2，被判定为「比基线更差」。
     * 这里的分支是必要的（未降级时不输出该字段），所以只能挪出去。</p>
     */
    private String planEvidenceSuffix() {
        return planEvidence == null ? "" : ", planEvidence='" + planEvidence + "'";
    }

    public static final class Builder {
        private String ruleId;
        private ViolationLevel level;
        private String sqlFingerprint;
        private String dbType;
        private List<String> tables = Collections.emptyList();
        private String violationDesc;
        private long timestamp = System.currentTimeMillis();
        private String planEvidence;

        private Builder() {
        }

        public Builder ruleId(String ruleId) {
            this.ruleId = ruleId;
            return this;
        }

        public Builder level(ViolationLevel level) {
            this.level = level;
            return this;
        }

        public Builder sqlFingerprint(String sqlFingerprint) {
            this.sqlFingerprint = sqlFingerprint;
            return this;
        }

        public Builder dbType(String dbType) {
            this.dbType = dbType;
            return this;
        }

        public Builder dbType(com.alibaba.druid.DbType dbType) {
            this.dbType = dbType == null ? null : dbType.name();
            return this;
        }

        public Builder tables(List<String> tables) {
            this.tables = tables == null ? Collections.<String>emptyList() : tables;
            return this;
        }

        public Builder violationDesc(String violationDesc) {
            this.violationDesc = violationDesc;
            return this;
        }

        public Builder timestamp(long timestamp) {
            this.timestamp = timestamp;
            return this;
        }

        /**
         * 设置降级依据（脱敏）。调用方负责保证不含原始 SQL 与字面量。
         *
         * @param planEvidence 脱敏证据摘要
         * @return this
         */
        public Builder planEvidence(String planEvidence) {
            this.planEvidence = planEvidence;
            return this;
        }

        public Violation build() {
            if (ruleId == null || ruleId.isEmpty()) {
                throw new IllegalArgumentException("ruleId 不能为空");
            }
            if (level == null) {
                throw new IllegalArgumentException("level 不能为空");
            }
            return new Violation(this);
        }
    }
}
