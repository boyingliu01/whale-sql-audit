package io.github.boyingliu01.whaleaudit.rules;

import com.alibaba.druid.DbType;
import io.github.boyingliu01.whaleaudit.api.Violation;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class Whale003MissingJoinConditionTest extends RuleTestSupport {

    private final Whale003MissingJoinCondition rule = new Whale003MissingJoinCondition();

    // ---------- 违规 ----------

    @Test
    void innerJoinWithoutOnIsViolation() {
        List<Violation> vs = check(rule, "SELECT * FROM a INNER JOIN b", DbType.mysql, warnCfg("WH003"));
        assertThat(vs).hasSize(1);
        assertThat(vs.get(0).getRuleId()).isEqualTo("WH003");
    }

    @Test
    void leftJoinWithoutOnIsViolation() {
        assertThat(check(rule, "SELECT * FROM a LEFT JOIN b", DbType.mysql, warnCfg("WH003"))).hasSize(1);
    }

    @Test
    void chainedJoinOnlyMissingOnFlagged() {
        // b 有 ON、c 缺 ON：只报 c 一处
        List<Violation> vs = check(rule,
                "SELECT * FROM a JOIN b ON a.id = b.id JOIN c", DbType.mysql, warnCfg("WH003"));
        assertThat(vs).hasSize(1);
    }

    // ---------- 合规 ----------

    @Test
    void joinWithOnIsOk() {
        assertThat(check(rule, "SELECT * FROM a JOIN b ON a.id = b.id", DbType.mysql, warnCfg("WH003"))).isEmpty();
    }

    @Test
    void commaJoinIsExempt() {
        // 逗号连接豁免（FROM a, b 笛卡尔积暂免检，治理团队确认后的候选规则）
        assertThat(check(rule, "SELECT * FROM a, b WHERE a.id = b.id", DbType.mysql, warnCfg("WH003"))).isEmpty();
    }

    // ---------- 豁免边界 ----------

    @Test
    void naturalJoinIsExempt() {
        assertThat(check(rule, "SELECT * FROM a NATURAL JOIN b", DbType.mysql, warnCfg("WH003"))).isEmpty();
    }

    @Test
    void joinUsingIsExempt() {
        assertThat(check(rule, "SELECT * FROM a JOIN b USING (id)", DbType.mysql, warnCfg("WH003"))).isEmpty();
    }

    @Test
    void crossJoinIsExempt() {
        assertThat(check(rule, "SELECT * FROM a CROSS JOIN b", DbType.mysql, warnCfg("WH003"))).isEmpty();
    }

    @Test
    void straightJoinWithOnIsExempt() {
        assertThat(check(rule, "SELECT * FROM a STRAIGHT_JOIN b ON a.id = b.id", DbType.mysql, warnCfg("WH003"))).isEmpty();
    }

    // ---------- 方言边界 ----------

    @Test
    void postgresJoinWithoutOnIsViolation() {
        // 设计文档称 PG 解析即失败走放行，实测 Druid 1.2.25 可解析（cond=null）→ 判违规
        assertThat(check(rule, "SELECT * FROM a JOIN b", DbType.postgresql, warnCfg("WH003"))).hasSize(1);
    }

    @Test
    void oracleJoinWithoutOnIsViolation() {
        assertThat(check(rule, "SELECT * FROM a JOIN b", DbType.oracle, warnCfg("WH003"))).hasSize(1);
    }

    @Test
    void oraclePlusOuterJoinIsOk() {
        // Oracle (+) 外连接是 WHERE 条件形态，不走 JOIN ON 判定
        assertThat(check(rule, "SELECT * FROM emp e JOIN dept d ON e.dept_id = d.id(+) WHERE e.sal > 100",
                DbType.oracle, warnCfg("WH003"))).isEmpty();
    }
}
