package io.github.boyingliu01.whaleaudit.api;

import org.junit.jupiter.api.Test;

import java.util.Collections;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link Violation} 的归因字段测试。
 *
 * <p>独立成文件而非并入 {@code ViolationTest}：既有测试代表「加归因之前的行为基线」，
 * 保持它们原样不动，才能证明这次改动是<b>纯追加</b>。新增能力单独验。
 */
class ViolationAttributionTest {

    private static Violation.Builder base() {
        return Violation.builder()
                .ruleId("WH001")
                .level(ViolationLevel.ERROR)
                .sqlFingerprint("UPDATE t SET a = ?")
                .dbType("mysql")
                .tables(Collections.singletonList("t"))
                .violationDesc("UPDATE 缺少 WHERE")
                .timestamp(1234567890L);
    }

    @Test
    void attributionDefaultsToNull() {
        assertThat(base().build().getAttribution()).isNull();
    }

    @Test
    void attributionIsSettable() {
        Violation v = base().attribution("com.x.OrderDao#findByUser").build();

        assertThat(v.getAttribution()).isEqualTo("com.x.OrderDao#findByUser");
    }

    @Test
    void settingNullAttributionIsAllowed() {
        Violation v = base().attribution(null).build();

        assertThat(v.getAttribution()).isNull();
    }

    // ---- toString：只追加，不改既有字段 ----

    @Test
    void toStringWithoutAttributionDoesNotMentionIt() {
        String s = base().build().toString();

        assertThat(s).doesNotContain("attribution");
        // 既有字段顺序与内容必须原样保留
        assertThat(s).startsWith("Violation{ruleId='WH001', level=ERROR");
        assertThat(s).contains("sqlFingerprint='UPDATE t SET a = ?'");
        assertThat(s).contains("dbType='mysql'");
        assertThat(s).contains("tables=[t]");
        assertThat(s).contains("violationDesc='UPDATE 缺少 WHERE'");
        assertThat(s).contains("timestamp=1234567890");
        assertThat(s).endsWith("}");
    }

    @Test
    void toStringWithAttributionAppendsIt() {
        String s = base().attribution("com.x.OrderDao#findByUser").build().toString();

        assertThat(s).contains("attribution='com.x.OrderDao#findByUser'");
        assertThat(s).endsWith("}");
    }

    @Test
    void toStringWithAttributionPreservesExistingFieldsBefore() {
        String withAttr = base().attribution("com.x.Dao#m").build().toString();
        String withoutAttr = base().build().toString();

        // 有归因的版本 = 无归因版本去掉结尾 "}" + 归因片段 + "}"
        String withoutClosing = withoutAttr.substring(0, withoutAttr.length() - 1);
        assertThat(withAttr).isEqualTo(withoutClosing + ", attribution='com.x.Dao#m'}");
    }

    @Test
    void toStringWithBothPlanEvidenceAndAttributionKeepsOrder() {
        Violation v = base()
                .level(ViolationLevel.INFO)
                .planEvidence("accessType=index")
                .attribution("com.x.Dao#m")
                .build();

        String s = v.toString();

        assertThat(s.indexOf("planEvidence")).isLessThan(s.indexOf("attribution"));
        assertThat(s).contains("planEvidence='accessType=index', attribution='com.x.Dao#m'");
    }

    @Test
    void attributionDoesNotAffectOtherAccessors() {
        Violation v = base().attribution("com.x.Dao#m").build();

        assertThat(v.getRuleId()).isEqualTo("WH001");
        assertThat(v.getLevel()).isEqualTo(ViolationLevel.ERROR);
        assertThat(v.getSqlFingerprint()).isEqualTo("UPDATE t SET a = ?");
        assertThat(v.getDbType()).isEqualTo("mysql");
        assertThat(v.getTables()).containsExactly("t");
        assertThat(v.getViolationDesc()).isEqualTo("UPDATE 缺少 WHERE");
        assertThat(v.getTimestamp()).isEqualTo(1234567890L);
    }
}
