package io.github.boyingliu01.whaleaudit.api;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ViolationTest {

    @Test
    void builderSetsAllFields() {
        Violation v = Violation.builder()
                .ruleId("WH001")
                .level(ViolationLevel.ERROR)
                .sqlFingerprint("UPDATE t SET a = ?")
                .dbType("mysql")
                .tables(Arrays.asList("t"))
                .violationDesc("UPDATE 缺少 WHERE")
                .timestamp(1234567890L)
                .build();

        assertThat(v.getRuleId()).isEqualTo("WH001");
        assertThat(v.getLevel()).isEqualTo(ViolationLevel.ERROR);
        assertThat(v.getSqlFingerprint()).isEqualTo("UPDATE t SET a = ?");
        assertThat(v.getDbType()).isEqualTo("mysql");
        assertThat(v.getTables()).containsExactly("t");
        assertThat(v.getViolationDesc()).isEqualTo("UPDATE 缺少 WHERE");
        assertThat(v.getTimestamp()).isEqualTo(1234567890L);
    }

    @Test
    void timestampDefaultsToNow() {
        long before = System.currentTimeMillis();
        Violation v = Violation.builder()
                .ruleId("WH002")
                .level(ViolationLevel.WARN)
                .build();
        long after = System.currentTimeMillis();
        assertThat(v.getTimestamp()).isBetween(before, after);
    }

    @Test
    void tablesAreImmutable() {
        List<String> mutable = new ArrayList<String>();
        mutable.add("t1");
        Violation v = Violation.builder()
                .ruleId("WH001")
                .level(ViolationLevel.WARN)
                .tables(mutable)
                .build();

        // 外部修改原列表不影响 Violation
        mutable.add("t2");
        assertThat(v.getTables()).containsExactly("t1");

        // 返回的列表不可变
        assertThatThrownBy(() -> v.getTables().add("t3"))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void nullTablesBecomesEmpty() {
        Violation v = Violation.builder()
                .ruleId("WH001")
                .level(ViolationLevel.WARN)
                .tables(null)
                .build();
        assertThat(v.getTables()).isEmpty();
    }

    @Test
    void builderFailsFastOnMissingRuleId() {
        assertThatThrownBy(() -> Violation.builder().level(ViolationLevel.WARN).build())
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void builderFailsFastOnMissingLevel() {
        assertThatThrownBy(() -> Violation.builder().ruleId("WH001").build())
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void druidDbTypeOverloadConvertsToString() {
        Violation v = Violation.builder()
                .ruleId("WH001")
                .level(ViolationLevel.WARN)
                .dbType(com.alibaba.druid.DbType.oracle)
                .build();
        assertThat(v.getDbType()).isEqualTo("oracle");
    }
}
