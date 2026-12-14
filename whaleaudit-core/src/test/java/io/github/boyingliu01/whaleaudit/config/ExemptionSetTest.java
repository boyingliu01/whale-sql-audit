package io.github.boyingliu01.whaleaudit.config;

import com.alibaba.druid.DbType;
import io.github.boyingliu01.whaleaudit.fingerprint.SqlFingerprints;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.Arrays;
import java.util.Collections;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ExemptionSet 四元组匹配单测（REQ-001 / AC-001-01 / 02 / 04 / 06 / 07）。
 *
 * <p>覆盖：四元组全等才命中（任一维不等不命中）、parameterize 归一不变性（IN 个数/大小写/空白；用户注释入键）、
 * 比较键 trim+小写而指纹严格、WH005 模板级豁免所有绑定值、reviewBy 到期（当日 inclusive/次日失效）、
 * 指纹 null 不命中、空集合。</p>
 */
class ExemptionSetTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 11, 12);
    private static final String FP = "SELECT * FROM t WHERE id = ?";

    private ExemptionEntry entry(String rule, String fingerprint, LocalDate reviewBy) {
        return new ExemptionEntry("EX-1", "app", "mysql", rule, fingerprint, "reason", "owner", reviewBy);
    }

    private ExemptionSet setOf(ExemptionEntry... entries) {
        return ExemptionSet.of(Arrays.asList(entries));
    }

    // ---------- AC-001-01 四元组全等才命中 ----------

    @Test
    void hitsWhenAllFourDimensionsEqual() {
        ExemptionSet set = setOf(entry("WH001", FP, null));
        assertThat(set.match("app", FP, "WH001", "mysql", TODAY)).isPresent();
    }

    @Test
    void missesWhenAppNameDiffers() {
        ExemptionSet set = setOf(entry("WH001", FP, null));
        assertThat(set.match("other-app", FP, "WH001", "mysql", TODAY)).isEmpty();
    }

    @Test
    void missesWhenFingerprintDiffers() {
        ExemptionSet set = setOf(entry("WH001", FP, null));
        assertThat(set.match("app", "SELECT * FROM other WHERE id = ?", "WH001", "mysql", TODAY)).isEmpty();
    }

    @Test
    void missesWhenRuleDiffers() {
        ExemptionSet set = setOf(entry("WH001", FP, null));
        assertThat(set.match("app", FP, "WH002", "mysql", TODAY)).isEmpty();
    }

    @Test
    void missesWhenDbTypeDiffers() {
        ExemptionSet set = setOf(entry("WH001", FP, null));
        assertThat(set.match("app", FP, "WH001", "postgresql", TODAY)).isEmpty();
    }

    // ---------- AC-001-02 parameterize 归一不变性（用户注释入键） ----------

    @Test
    void inListElementCountNormalizesToSameKey() {
        String a = SqlFingerprints.parameterize("SELECT * FROM t WHERE id IN (1, 2, 3)", DbType.mysql);
        String b = SqlFingerprints.parameterize("SELECT * FROM t WHERE id IN (1,2,3,4,5)", DbType.mysql);
        assertThat(a).isNotNull().isEqualTo(b);
        ExemptionSet set = setOf(entry("WH001", a, null));
        assertThat(set.match("app", b, "WH001", "mysql", TODAY)).isPresent();
    }

    @Test
    void caseAndWhitespaceNormalizeToSameKey() {
        String a = SqlFingerprints.parameterize("SELECT * FROM t WHERE id = 1", DbType.mysql);
        String b = SqlFingerprints.parameterize("select   *   from t where id = 2", DbType.mysql);
        assertThat(a).isNotNull().isEqualTo(b);
        ExemptionSet set = setOf(entry("WH001", a, null));
        assertThat(set.match("app", b, "WH001", "mysql", TODAY)).isPresent();
    }

    @Test
    void userCommentIsPartOfFingerprintKey() {
        // Druid 1.2.28 保留用户注释（OwnMarkerStripper 只剥自有 whaleAudit 标记），故注释入键、注释不同则键不同。
        String noComment = SqlFingerprints.parameterize("SELECT * FROM t WHERE id = 1", DbType.mysql);
        String withComment = SqlFingerprints.parameterize("SELECT * FROM t WHERE id = 2 /* nightly */", DbType.mysql);
        assertThat(noComment).isNotNull().isNotEqualTo(withComment);
        assertThat(withComment).contains("/* nightly */");
        String sameCommentOtherValue = SqlFingerprints.parameterize("SELECT * FROM t WHERE id = 99 /* nightly */", DbType.mysql);
        assertThat(withComment).isEqualTo(sameCommentOtherValue);
        ExemptionSet set = setOf(entry("WH001", withComment, null));
        assertThat(set.match("app", withComment, "WH001", "mysql", TODAY)).isPresent();
        assertThat(set.match("app", noComment, "WH001", "mysql", TODAY)).isEmpty();
    }

    // ---------- AC-001-04 比较键 trim+小写，指纹严格 ----------

    @Test
    void comparisonKeysAreTrimmedAndLowercased() {
        ExemptionSet set = setOf(new ExemptionEntry("EX-1", "  App  ", "MySQL", "WH001", FP, "r", "o", null));
        assertThat(set.match("app", FP, "wh001", "mysql", TODAY)).isPresent();
        assertThat(set.match(" APP ", FP, "Wh001", "MYSQL", TODAY)).isPresent();
    }

    @Test
    void fingerprintIsStrictNotTrimmed() {
        ExemptionSet set = setOf(entry("WH001", FP, null));
        assertThat(set.match("app", FP + " ", "WH001", "mysql", TODAY)).isEmpty();
        assertThat(set.match("app", " " + FP, "WH001", "mysql", TODAY)).isEmpty();
    }

    // ---------- AC-001-06 WH005 模板级豁免所有绑定值 ----------

    @Test
    void wh005TemplateLevelWaivesAllBindValues() {
        String fpAlice = SqlFingerprints.parameterize("SELECT * FROM t WHERE name = 'alice'", DbType.mysql);
        String fpBob = SqlFingerprints.parameterize("SELECT * FROM t WHERE name = 'bob'", DbType.mysql);
        assertThat(fpAlice).isEqualTo(fpBob);
        ExemptionSet set = setOf(entry("WH005", fpAlice, null));
        assertThat(set.match("app", fpBob, "WH005", "mysql", TODAY)).isPresent();
    }

    // ---------- AC-001-07 到期 ----------

    @Test
    void nullReviewByNeverExpires() {
        ExemptionSet set = setOf(entry("WH001", FP, null));
        assertThat(set.match("app", FP, "WH001", "mysql", LocalDate.of(2999, 12, 31))).isPresent();
    }

    @Test
    void reviewByInclusiveOnTheDay() {
        ExemptionSet set = setOf(entry("WH001", FP, TODAY));
        assertThat(set.match("app", FP, "WH001", "mysql", TODAY)).isPresent();
    }

    @Test
    void reviewByExpiresNextDay() {
        ExemptionSet set = setOf(entry("WH001", FP, TODAY));
        assertThat(set.match("app", FP, "WH001", "mysql", TODAY.plusDays(1))).isEmpty();
    }

    // ---------- 指纹 null / 空集合 ----------

    @Test
    void nullFingerprintNeverMatches() {
        ExemptionSet set = setOf(entry("WH001", FP, null));
        assertThat(set.match("app", null, "WH001", "mysql", TODAY)).isEmpty();
    }

    @Test
    void emptySetMatchesNothing() {
        assertThat(ExemptionSet.empty().match("app", FP, "WH001", "mysql", TODAY)).isEmpty();
        assertThat(ExemptionSet.of(null).size()).isZero();
        assertThat(ExemptionSet.of(Collections.<ExemptionEntry>emptyList()).size()).isZero();
    }

    @Test
    void entriesAndSizeExposeImmutableSnapshot() {
        ExemptionSet set = setOf(entry("WH001", FP, null), entry("WH002", "FP2", null));
        assertThat(set.size()).isEqualTo(2);
        assertThat(set.entries()).hasSize(2);
    }

    // ---------- find：不判到期（供处置点区分「无条目」与「有但已过期」，REQ-004） ----------

    @Test
    void findReturnsExpiredEntryWhileMatchDoesNot() {
        ExemptionSet set = setOf(entry("WH001", FP, TODAY));
        // 次日：match 因到期塌缩成 empty，find 仍返回条目——处置点据此发过期 WARN + ExemptionExpired
        assertThat(set.match("app", FP, "WH001", "mysql", TODAY.plusDays(1))).isEmpty();
        assertThat(set.find("app", FP, "WH001", "mysql")).isPresent();
    }

    @Test
    void findIgnoresExpiryEntirely() {
        ExemptionSet set = setOf(entry("WH001", FP, LocalDate.of(2000, 1, 1)));
        assertThat(set.find("app", FP, "WH001", "mysql")).isPresent();
    }

    @Test
    void findIsNullSafeOnEveryKeyComponent() {
        ExemptionSet set = setOf(entry("WH001", FP, null));
        // 任一键分量 null（含 parameterize 失败的指纹 null）一律不命中：绝不因键缺失放行
        assertThat(set.find(null, FP, "WH001", "mysql")).isEmpty();
        assertThat(set.find("app", null, "WH001", "mysql")).isEmpty();
        assertThat(set.find("app", FP, null, "mysql")).isEmpty();
        assertThat(set.find("app", FP, "WH001", null)).isEmpty();
    }

    @Test
    void findMissesWhenAnyDimensionDiffers() {
        ExemptionSet set = setOf(entry("WH001", FP, null));
        assertThat(set.find("other", FP, "WH001", "mysql")).isEmpty();
        assertThat(set.find("app", "other-fp", "WH001", "mysql")).isEmpty();
        assertThat(set.find("app", FP, "WH002", "mysql")).isEmpty();
        assertThat(set.find("app", FP, "WH001", "postgresql")).isEmpty();
    }
}
