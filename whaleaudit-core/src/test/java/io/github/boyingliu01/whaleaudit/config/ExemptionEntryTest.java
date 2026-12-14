package io.github.boyingliu01.whaleaudit.config;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ExemptionEntry 值对象单测（REQ-001 / AC-001-04 / AC-001-07 / AC-001-08）。
 *
 * <p>覆盖：8 字段 round-trip、reviewBy 到期纯函数（当日 inclusive / 次日失效 / null 长期有效）、
 * 四元组比较键归一（appName/dbType/rule trim+小写，fingerprint 严格）、toString 回显 UTC 失效日。</p>
 */
class ExemptionEntryTest {

    private static final LocalDate REVIEW_BY = LocalDate.of(2027, 10, 20);

    private ExemptionEntry entry(LocalDate reviewBy) {
        return new ExemptionEntry("EX-1", "nightly-job", "mysql", "WH001",
                "SELECT * FROM t WHERE id = ?", "夜间 job 合法全表扫描", "alice", reviewBy);
    }

    @Test
    void exposesAllEightFields() {
        ExemptionEntry e = entry(REVIEW_BY);
        assertThat(e.id()).isEqualTo("EX-1");
        assertThat(e.appName()).isEqualTo("nightly-job");
        assertThat(e.dbType()).isEqualTo("mysql");
        assertThat(e.rule()).isEqualTo("WH001");
        assertThat(e.fingerprint()).isEqualTo("SELECT * FROM t WHERE id = ?");
        assertThat(e.reason()).isEqualTo("夜间 job 合法全表扫描");
        assertThat(e.owner()).isEqualTo("alice");
        assertThat(e.reviewBy()).isEqualTo(REVIEW_BY);
    }

    @Test
    void nullReviewByIsLongValid() {
        ExemptionEntry e = entry(null);
        assertThat(e.reviewBy()).isNull();
        assertThat(e.isEffectiveOn(LocalDate.of(2000, 1, 1))).isTrue();
        assertThat(e.isEffectiveOn(LocalDate.of(2999, 12, 31))).isTrue();
    }

    @Test
    void reviewByIsInclusiveOnTheDayAndExpiresNextDay() {
        ExemptionEntry e = entry(REVIEW_BY);
        assertThat(e.isEffectiveOn(REVIEW_BY.minusDays(1))).isTrue();
        assertThat(e.isEffectiveOn(REVIEW_BY)).isTrue();
        assertThat(e.isEffectiveOn(REVIEW_BY.plusDays(1))).isFalse();
    }

    @Test
    void comparisonKeyNormalizesAppNameDbTypeRuleButNotFingerprint() {
        ExemptionEntry a = new ExemptionEntry("id", "  MyApp  ", "MySQL", "WH001", "FP", "r", "o", null);
        ExemptionEntry b = new ExemptionEntry("id", "myapp", "mysql", "wh001", "FP", "r", "o", null);
        assertThat(a.comparisonKey()).isEqualTo(b.comparisonKey());
    }

    @Test
    void comparisonKeyKeepsFingerprintStrict() {
        ExemptionEntry a = new ExemptionEntry("id", "app", "mysql", "WH001", "SELECT ?", "r", "o", null);
        ExemptionEntry b = new ExemptionEntry("id", "app", "mysql", "WH001", "SELECT ? ", "r", "o", null);
        assertThat(a.comparisonKey()).isNotEqualTo(b.comparisonKey());
    }

    @Test
    void toStringEchoesUtcExpiryDate() {
        assertThat(entry(REVIEW_BY).toString()).contains("2027-10-20").contains("UTC");
    }

    @Test
    void toStringMarksLongValidWhenReviewByAbsent() {
        assertThat(entry(null).toString()).contains("长期有效");
    }
}
