package io.github.boyingliu01.whaleaudit.rules;

import com.alibaba.druid.DbType;
import io.github.boyingliu01.whaleaudit.api.Violation;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class Whale006FunctionWrappedColumnTest extends RuleTestSupport {

    private final Whale006FunctionWrappedColumn rule = new Whale006FunctionWrappedColumn();

    // ---------- 违规 ----------

    @Test
    void functionWrappedColumnIsViolation() {
        List<Violation> vs = check(rule, "SELECT * FROM t WHERE DATE(create_time) = '2026-01-01'", DbType.mysql, warnCfg("WH006"));
        assertThat(vs).hasSize(1);
        assertThat(vs.get(0).getRuleId()).isEqualTo("WH006");
        assertThat(vs.get(0).getViolationDesc()).contains("DATE");
    }

    @Test
    void qualifiedFunctionWrappedColumnIsViolation() {
        assertThat(check(rule, "SELECT * FROM t WHERE DATE(t.create_time) = '2026-01-01'", DbType.mysql, warnCfg("WH006"))).hasSize(1);
    }

    @Test
    void nestedFunctionReportsOnlyDirectWrapper() {
        // IFNULL 的直接参数是函数不是列：只报最内层 DATE(x) 一处
        List<Violation> vs = check(rule, "SELECT * FROM t WHERE IFNULL(DATE(x), 'a') = 'b'", DbType.mysql, warnCfg("WH006"));
        assertThat(vs).hasSize(1);
        assertThat(vs.get(0).getViolationDesc()).contains("DATE");
    }

    // ---------- 合规 ----------

    @Test
    void plainColumnComparisonIsOk() {
        assertThat(check(rule, "SELECT * FROM t WHERE create_time > '2026-01-01'", DbType.mysql, warnCfg("WH006"))).isEmpty();
    }

    @Test
    void noArgFunctionIsOk() {
        // 无参函数不含列引用
        assertThat(check(rule, "SELECT * FROM t WHERE id = UNIX_TIMESTAMP()", DbType.mysql, warnCfg("WH006"))).isEmpty();
    }

    // ---------- 豁免边界 ----------

    @Test
    void castIsNotJudged() {
        // CAST 形态非函数调用；显式转换问题归隐式类型转换规则（延后，DR-003）
        assertThat(check(rule, "SELECT * FROM t WHERE CAST(create_time AS DATE) > '2026-01-01'", DbType.mysql, warnCfg("WH006"))).isEmpty();
    }

    @Test
    void functionOnConstantSideIsOk() {
        // 函数包裹的是常量/系统值，不是列
        assertThat(check(rule, "SELECT * FROM t WHERE create_time = DATE('2026-01-01')", DbType.mysql, warnCfg("WH006"))).isEmpty();
    }

    // ---------- 方言边界（含 Oracle (+) 回归） ----------

    @Test
    void oracleTruncColumnIsViolation() {
        assertThat(check(rule, "SELECT * FROM t WHERE TRUNC(create_time) = '2026-01-01'", DbType.oracle, warnCfg("WH006"))).hasSize(1);
    }

    @Test
    void oracleSysdateWrappedIsOk() {
        // SYSDATE 解析为 OracleSysdateExpr（非列引用），TRUNC(SYSDATE) 不判
        assertThat(check(rule, "SELECT * FROM t WHERE TRUNC(SYSDATE) = create_time", DbType.oracle, warnCfg("WH006"))).isEmpty();
    }

    @Test
    void oraclePlusOuterJoinDoesNotFalsePositive() {
        // Oracle (+) 外连接回归：OracleOuterExpr 非函数包裹，不判；TRUNC(create_time) 仍判
        List<Violation> vs = check(rule,
                "SELECT * FROM t WHERE TRUNC(create_time) = TRUNC(SYSDATE) AND e.col(+) IS NOT NULL",
                DbType.oracle, warnCfg("WH006"));
        assertThat(vs).hasSize(1);
        assertThat(vs.get(0).getViolationDesc()).contains("TRUNC");
    }

    @Test
    void pgTypeCastIsNotJudged() {
        // PG :: cast 形态非函数调用
        assertThat(check(rule, "SELECT * FROM t WHERE create_time::date > '2026-01-01'", DbType.postgresql, warnCfg("WH006"))).isEmpty();
    }

    @Test
    void pgLowerFunctionIsViolation() {
        assertThat(check(rule, "SELECT * FROM t WHERE LOWER(name) = 'abc'", DbType.postgresql, warnCfg("WH006"))).hasSize(1);
    }

    // ---------- F4：越界上下文不再误报（仅 WHERE 上下文判定） ----------

    @Test
    void havingAggregateIsNotViolation() {
        // COUNT 是 SQLAggregateExpr（extends SQLMethodInvokeExpr），且位于 HAVING 上下文
        assertThat(check(rule, "SELECT a FROM t GROUP BY a HAVING COUNT(id) > 1", DbType.mysql, warnCfg("WH006"))).isEmpty();
    }

    @Test
    void joinOnFunctionIsNotViolation() {
        // JOIN ON 条件不在 WHERE 上下文
        assertThat(check(rule, "SELECT t.a FROM t JOIN u ON UPPER(u.b) = ?", DbType.mysql, warnCfg("WH006"))).isEmpty();
    }

    @Test
    void updateWhereFunctionStillIsViolation() {
        // UPDATE/DELETE 的 WHERE 同属 WHERE 上下文，仍判违规
        assertThat(check(rule, "UPDATE t SET a = 1 WHERE DATE(create_time) = '2026-01-01'", DbType.mysql, warnCfg("WH006"))).hasSize(1);
    }
}
