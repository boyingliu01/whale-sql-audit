package io.github.boyingliu01.whaleaudit.rules;

import com.alibaba.druid.DbType;
import io.github.boyingliu01.whaleaudit.api.Violation;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class Whale002BareSelectStarTest extends RuleTestSupport {

    private final Whale002BareSelectStar rule = new Whale002BareSelectStar();

    // ---------- 违规 ----------

    @Test
    void bareStarIsViolation() {
        List<Violation> vs = check(rule, "SELECT * FROM t WHERE id > 1", DbType.mysql, warnCfg("WH002"));
        assertThat(vs).hasSize(1);
        assertThat(vs.get(0).getRuleId()).isEqualTo("WH002");
    }

    @Test
    void bareStarInsideSubqueryIsViolation() {
        List<Violation> vs = check(rule, "SELECT id FROM u WHERE id IN (SELECT * FROM t)", DbType.mysql, warnCfg("WH002"));
        assertThat(vs).hasSize(1);
    }

    @Test
    void insertSelectStarIsViolation() {
        List<Violation> vs = check(rule, "INSERT INTO x SELECT * FROM t", DbType.mysql, warnCfg("WH002"));
        assertThat(vs).hasSize(1);
    }

    // ---------- 合规 ----------

    @Test
    void explicitColumnsAreOk() {
        assertThat(check(rule, "SELECT id, name FROM t", DbType.mysql, warnCfg("WH002"))).isEmpty();
    }

    @Test
    void insertSelectExplicitColumnsIsOk() {
        assertThat(check(rule, "INSERT INTO x (a, b) SELECT a, b FROM t WHERE a > 1", DbType.mysql, warnCfg("WH002"))).isEmpty();
    }

    // ---------- 豁免边界 ----------

    // DR-009（2026-12-08 规范对齐）：限定星号按 owner 指向区分。
    // 指向真实表 = 等价于 SELECT *（规范 4061 §4.4 要求列出字段名）-> 违规；
    // 指向子查询别名 -> 豁免（否则误伤 4061 §4.19 分页正例）。详见 Whale002SpecAlignmentTest。
    @Test
    void qualifiedStarOnRealTableIsViolation() {
        assertThat(check(rule, "SELECT t.* FROM t", DbType.mysql, warnCfg("WH002"))).hasSize(1);
    }

    @Test
    void multipleQualifiedStarsOnRealTablesAreViolations() {
        assertThat(check(rule, "SELECT a.*, b.* FROM a JOIN b ON a.id = b.id", DbType.mysql, warnCfg("WH002"))).hasSize(2);
    }

    @Test
    void countStarIsExempt() {
        assertThat(check(rule, "SELECT COUNT(*) FROM t", DbType.mysql, warnCfg("WH002"))).isEmpty();
    }

    @Test
    void starWithCountAggregateStillFlagged() {
        // 裸 * 与 COUNT(*) 并存时，裸 * 仍判
        assertThat(check(rule, "SELECT *, COUNT(*) FROM t GROUP BY id", DbType.mysql, warnCfg("WH002"))).hasSize(1);
    }

    // ---------- 方言边界 ----------

    @Test
    void postgresBareStarIsViolation() {
        assertThat(check(rule, "SELECT * FROM t", DbType.postgresql, warnCfg("WH002"))).hasSize(1);
    }

    @Test
    void oracleBareStarIsViolation() {
        assertThat(check(rule, "SELECT * FROM t WHERE ROWNUM <= 10", DbType.oracle, warnCfg("WH002"))).hasSize(1);
    }

    @Test
    void oracleQualifiedStarOnRealTableIsViolation() {
        assertThat(check(rule, "SELECT t.* FROM t WHERE ROWNUM <= 10", DbType.oracle, warnCfg("WH002"))).hasSize(1);
    }
}
