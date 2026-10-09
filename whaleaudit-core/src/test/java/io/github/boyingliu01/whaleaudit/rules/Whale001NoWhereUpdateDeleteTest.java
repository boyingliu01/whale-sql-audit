package io.github.boyingliu01.whaleaudit.rules;

import com.alibaba.druid.DbType;
import io.github.boyingliu01.whaleaudit.api.RuleConfig;
import io.github.boyingliu01.whaleaudit.api.Violation;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class Whale001NoWhereUpdateDeleteTest extends RuleTestSupport {

    private final Whale001NoWhereUpdateDelete rule = new Whale001NoWhereUpdateDelete();

    // ---------- 违规 ----------

    @Test
    void updateWithoutWhereIsViolation() {
        List<Violation> vs = check(rule, "UPDATE t SET a = 1", DbType.mysql, warnCfg("WH001"));
        assertThat(vs).hasSize(1);
        assertThat(vs.get(0).getRuleId()).isEqualTo("WH001");
        assertThat(vs.get(0).getTables()).containsExactly("t");
    }

    @Test
    void deleteWithoutWhereIsViolation() {
        List<Violation> vs = check(rule, "DELETE FROM t", DbType.mysql, warnCfg("WH001"));
        assertThat(vs).hasSize(1);
        assertThat(vs.get(0).getViolationDesc()).contains("DELETE");
    }

    @Test
    void multiTableUpdateWithoutWhereIsViolation() {
        List<Violation> vs = check(rule, "UPDATE t1, t2 SET t1.a = 1", DbType.mysql, warnCfg("WH001"));
        assertThat(vs).hasSize(1);
        assertThat(vs.get(0).getTables()).containsExactlyInAnyOrder("t1", "t2");
    }

    // ---------- 合规 ----------

    @Test
    void updateWithWhereIsOk() {
        assertThat(check(rule, "UPDATE t SET a = 1 WHERE id = 1", DbType.mysql, warnCfg("WH001"))).isEmpty();
    }

    @Test
    void deleteWithWhereIsOk() {
        assertThat(check(rule, "DELETE FROM t WHERE id = 1", DbType.mysql, warnCfg("WH001"))).isEmpty();
    }

    @Test
    void selectStatementIsIgnored() {
        assertThat(check(rule, "SELECT * FROM t", DbType.mysql, warnCfg("WH001"))).isEmpty();
    }

    // ---------- 只判语句根（子查询/JOIN 内嵌 UPDATE-SELECT 场景） ----------

    @Test
    void subqueryInsideWhereDoesNotTrigger() {
        // 语句根有 WHERE，其内嵌子查询形态不参与 WH001 判定
        assertThat(check(rule, "DELETE FROM t WHERE id IN (SELECT id FROM u)", DbType.mysql, warnCfg("WH001"))).isEmpty();
    }

    @Test
    void scalarSubqueryInSetStillJudgesRoot() {
        // 根无 WHERE：即便 SET 中含子查询仍判违规
        List<Violation> vs = check(rule, "UPDATE t SET a = (SELECT MAX(x) FROM u)", DbType.mysql, warnCfg("WH001"));
        assertThat(vs).hasSize(1);
    }

    // ---------- 白名单逃生门 ----------

    @Test
    void whitelistedTableIsExempt() {
        RuleConfig cfg = warnCfgWithWhitelist("WH001", "t_log_history", "t_archive");
        assertThat(check(rule, "DELETE FROM t_log_history", DbType.mysql, cfg)).isEmpty();
        assertThat(check(rule, "UPDATE t_archive SET a = 1", DbType.mysql, cfg)).isEmpty();
        // 非白名单表仍判
        assertThat(check(rule, "DELETE FROM t_user", DbType.mysql, cfg)).hasSize(1);
    }

    @Test
    void whitelistIsCaseInsensitive() {
        RuleConfig cfg = warnCfgWithWhitelist("WH001", "t_log");
        assertThat(check(rule, "DELETE FROM T_LOG", DbType.mysql, cfg)).isEmpty();
        assertThat(check(rule, "DELETE FROM t_log", DbType.mysql, cfg)).isEmpty();
    }

    // ---------- 方言边界 ----------

    @Test
    void postgresUpdateWithoutWhereIsViolation() {
        assertThat(check(rule, "UPDATE t SET a = 1", DbType.postgresql, warnCfg("WH001"))).hasSize(1);
    }

    @Test
    void oracleDeleteWithoutWhereIsViolation() {
        assertThat(check(rule, "DELETE FROM t", DbType.oracle, warnCfg("WH001"))).hasSize(1);
    }

    @Test
    void oracleDeleteWithWhereIsOk() {
        assertThat(check(rule, "DELETE FROM t WHERE id = 1", DbType.oracle, warnCfg("WH001"))).isEmpty();
    }
}
