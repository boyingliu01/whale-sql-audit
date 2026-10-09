package io.github.boyingliu01.whaleaudit.rules;

import com.alibaba.druid.DbType;
import io.github.boyingliu01.whaleaudit.api.RuleConfig;
import io.github.boyingliu01.whaleaudit.api.Violation;
import io.github.boyingliu01.whaleaudit.api.ViolationLevel;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class Whale008OrConditionTest extends RuleTestSupport {

    private final Whale008OrCondition rule = new Whale008OrCondition();

    // ---------- 违规（规则显式启用时） ----------

    @Test
    void orConditionIsViolation() {
        List<Violation> vs = check(rule, "SELECT * FROM t WHERE a = 1 OR b = 2", DbType.mysql, warnCfg("WH008"));
        assertThat(vs).hasSize(1);
        assertThat(vs.get(0).getRuleId()).isEqualTo("WH008");
    }

    @Test
    void eachOrNodeCountsOnce() {
        // a OR b OR c 在 AST 中嵌套为两个 OR 节点：每节点计一处
        List<Violation> vs = check(rule, "SELECT * FROM t WHERE a = 1 OR b = 2 OR c = 3", DbType.mysql, warnCfg("WH008"));
        assertThat(vs).hasSize(2);
    }

    @Test
    void orInsideParenthesisIsViolation() {
        assertThat(check(rule, "SELECT * FROM t WHERE (a = 1 OR b = 2) AND c = 3", DbType.mysql, warnCfg("WH008"))).hasSize(1);
    }

    // ---------- 合规 ----------

    @Test
    void andConditionIsOk() {
        assertThat(check(rule, "SELECT * FROM t WHERE a = 1 AND b = 2", DbType.mysql, warnCfg("WH008"))).isEmpty();
    }

    @Test
    void simpleConditionIsOk() {
        assertThat(check(rule, "SELECT * FROM t WHERE a = 1", DbType.mysql, warnCfg("WH008"))).isEmpty();
    }

    // ---------- 默认 off 语义 ----------

    @Test
    void defaultLevelIsOff() {
        // 默认级别 OFF 由 RuleConfigLoader 的默认级别表保证（规则调度层据此跳过）
        RuleConfig cfg = new RuleConfig("WH008", ViolationLevel.OFF, false, true,
                java.util.Collections.<String>emptySet(), java.util.Collections.<String, String>emptyMap());
        List<Violation> vs = check(rule, "SELECT * FROM t WHERE a = 1 OR b = 2", DbType.mysql, cfg);
        assertThat(vs).hasSize(1);
        assertThat(vs.get(0).getLevel()).isEqualTo(ViolationLevel.OFF);
    }

    // ---------- 方言边界 ----------

    @Test
    void pgOrConditionIsViolation() {
        assertThat(check(rule, "SELECT * FROM t WHERE a = 1 OR b = 2", DbType.postgresql, warnCfg("WH008"))).hasSize(1);
    }

    @Test
    void oracleOrConditionIsViolation() {
        assertThat(check(rule, "SELECT * FROM t WHERE a = 1 OR b = 2", DbType.oracle, warnCfg("WH008"))).hasSize(1);
    }
}
