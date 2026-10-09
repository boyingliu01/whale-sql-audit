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

    private Violation(Builder b) {
        this.ruleId = b.ruleId;
        this.level = b.level;
        this.sqlFingerprint = b.sqlFingerprint;
        this.dbType = b.dbType;
        this.tables = Collections.unmodifiableList(new ArrayList<String>(b.tables));
        this.violationDesc = b.violationDesc;
        this.timestamp = b.timestamp;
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

    @Override
    public String toString() {
        return "Violation{ruleId='" + ruleId + "', level=" + level
                + ", sqlFingerprint='" + sqlFingerprint + "', dbType='" + dbType
                + "', tables=" + tables + ", violationDesc='" + violationDesc
                + "', timestamp=" + timestamp + '}';
    }

    public static final class Builder {
        private String ruleId;
        private ViolationLevel level;
        private String sqlFingerprint;
        private String dbType;
        private List<String> tables = Collections.emptyList();
        private String violationDesc;
        private long timestamp = System.currentTimeMillis();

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
