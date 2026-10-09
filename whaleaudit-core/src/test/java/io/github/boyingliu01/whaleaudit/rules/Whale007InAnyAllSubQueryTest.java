package io.github.boyingliu01.whaleaudit.rules;

import com.alibaba.druid.DbType;
import io.github.boyingliu01.whaleaudit.api.Violation;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class Whale007InAnyAllSubQueryTest extends RuleTestSupport {

    private final Whale007InAnyAllSubQuery rule = new Whale007InAnyAllSubQuery();

    // ---------- 违规 ----------

    @Test
    void inSubQueryIsViolation() {
        List<Violation> vs = check(rule, "SELECT * FROM t WHERE id IN (SELECT id FROM u)", DbType.mysql, warnCfg("WH007"));
        assertThat(vs).hasSize(1);
        assertThat(vs.get(0).getRuleId()).isEqualTo("WH007");
    }

    @Test
    void notInSubQueryIsViolation() {
        assertThat(check(rule, "SELECT * FROM t WHERE id NOT IN (SELECT id FROM u)", DbType.mysql, warnCfg("WH007"))).hasSize(1);
    }

    @Test
    void updateWithInSubQueryIsViolation() {
        assertThat(check(rule, "UPDATE t SET a = 1 WHERE id IN (SELECT id FROM u)", DbType.mysql, warnCfg("WH007"))).hasSize(1);
    }

    // ---------- 合规 ----------

    @Test
    void inValueListIsOk() {
        assertThat(check(rule, "SELECT * FROM t WHERE id IN (1, 2, 3)", DbType.mysql, warnCfg("WH007"))).isEmpty();
    }

    @Test
    void existsIsExcluded() {
        assertThat(check(rule, "SELECT * FROM t WHERE EXISTS (SELECT 1 FROM u WHERE u.id = t.id)", DbType.mysql, warnCfg("WH007"))).isEmpty();
    }

    @Test
    void notExistsIsExcluded() {
        assertThat(check(rule, "SELECT * FROM t WHERE NOT EXISTS (SELECT 1 FROM u WHERE u.id = t.id)", DbType.mysql, warnCfg("WH007"))).isEmpty();
    }

    // ---------- 豁免边界 ----------

    @Test
    void pgAnyWithArrayLiteralIsOk() {
        // = ANY(数组字面量) 在 Druid 解析为普通函数调用，非子查询
        assertThat(check(rule, "SELECT * FROM t WHERE id = ANY (ARRAY[1,2])", DbType.postgresql, warnCfg("WH007"))).isEmpty();
    }

    // ---------- 方言边界 ----------

    @Test
    void pgAnySubQueryIsViolation() {
        List<Violation> vs = check(rule, "SELECT * FROM t WHERE id = ANY (SELECT id FROM u)", DbType.postgresql, warnCfg("WH007"));
        assertThat(vs).hasSize(1);
        assertThat(vs.get(0).getViolationDesc()).contains("ANY");
    }

    @Test
    void pgAllSubQueryIsViolation() {
        List<Violation> vs = check(rule, "SELECT * FROM t WHERE id <> ALL (SELECT id FROM u)", DbType.postgresql, warnCfg("WH007"));
        assertThat(vs).hasSize(1);
        assertThat(vs.get(0).getViolationDesc()).contains("ALL");
    }

    @Test
    void oracleDeleteWithInSubQueryIsViolation() {
        assertThat(check(rule, "DELETE FROM t WHERE id IN (SELECT id FROM u)", DbType.oracle, warnCfg("WH007"))).hasSize(1);
    }

    @Test
    void oracleDeleteWithValueListIsOk() {
        assertThat(check(rule, "DELETE FROM t WHERE id IN (1, 2)", DbType.oracle, warnCfg("WH007"))).isEmpty();
    }
}
