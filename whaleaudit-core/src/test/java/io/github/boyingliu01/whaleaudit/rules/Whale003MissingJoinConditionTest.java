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

    // ---------- ON true 恒真条件（2026-10-20 全量扫描 E-05 复核；2026-10-31 PG 支持修正 LATERAL 口径）----------

    /**
     * PG 最常见的 LATERAL 写法：{@code ON true} 占位。
     *
     * <p><b>口径变更（PG 支持 sprint，AC-003）</b>：此前的实现把 LATERAL 的
     * {@code ON true} 也判为 WH003。但 LATERAL 子查询的连接语义由子查询自身在
     * 外层 WHERE 里的相关引用承载，{@code ON true} 只是语法占位，不是"缺失连接条件"。
     * 现按需求口径豁免<b>精确 LATERAL 形状</b>下的 {@code ON true}；
     * 非 LATERAL 的 {@code JOIN b ON true} 仍命中（见 joinWithOnTrueIsViolation）。</p>
     */
    @Test
    void postgresJoinLateralWithOnTrueIsExempt() {
        assertThat(check(rule,
                "SELECT * FROM a JOIN LATERAL (SELECT * FROM b WHERE b.x = a.x) s ON true",
                DbType.postgresql, warnCfg("WH003"))).isEmpty();
    }

    @Test
    void joinWithOnTrueIsViolation() {
        assertThat(check(rule, "SELECT * FROM a JOIN b ON true", DbType.postgresql, warnCfg("WH003")))
                .hasSize(1);
    }

    /** 遇到真正的连接条件时不该误伤 */
    @Test
    void postgresJoinLateralWithRealConditionIsOk() {
        assertThat(check(rule,
                "SELECT * FROM a JOIN LATERAL (SELECT * FROM b) s ON (b.x = a.x)",
                DbType.postgresql, warnCfg("WH003"))).isEmpty();
    }

    // ---------- 方言 join 豁免口径（扫描报告 E-05 复核结论：本就应豁免）----------

    /** MySQL STRAIGHT_JOIN 是显式声明的连接顺序提示，设计 §4 明确豁免 */
    @Test
    void mysqlStraightJoinIsExempt() {
        assertThat(check(rule, "SELECT * FROM a STRAIGHT_JOIN b", DbType.mysql, warnCfg("WH003")))
                .as("STRAIGHT_JOIN 属设计文档豁免口径").isEmpty();
    }

    /** SQLServer CROSS APPLY 无 ON 概念，与 CROSS JOIN 同属豁免 */
    @Test
    void sqlserverCrossApplyIsExempt() {
        assertThat(check(rule, "SELECT * FROM a CROSS APPLY (SELECT * FROM b) s",
                DbType.sqlserver, warnCfg("WH003"))).isEmpty();
    }

    @Test
    void sqlserverOuterApplyIsExempt() {
        assertThat(check(rule, "SELECT * FROM a OUTER APPLY f(a.id) AS s",
                DbType.sqlserver, warnCfg("WH003"))).isEmpty();
    }
}
