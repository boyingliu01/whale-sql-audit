package io.github.boyingliu01.whaleaudit.rules;

/*
 * ═══════════════════════════════════════════════════════════════════════════
 * 【形态门禁声明（G4 REQ-12 配套）】
 *
 * WH004 基于 Druid AST 结构形态检查：只判断 LIKE 模式串的"字面量形态"，
 * 绑定变量（? / #{param}）的实际值不参与检查，也不可能参与检查。
 * 因此 AST 检查是"形态门禁"，不是值级注入防护——
 * 值级注入风险由 wall 的注入检测（恒真/UNION/注释注入）与线下审查旁路承接。
 * ═══════════════════════════════════════════════════════════════════════════
 */

import com.alibaba.druid.DbType;
import io.github.boyingliu01.whaleaudit.api.Violation;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class Whale004LikeLeadingWildcardTest extends RuleTestSupport {

    private final Whale004LikeLeadingWildcard rule = new Whale004LikeLeadingWildcard();

    // ---------- 违规 ----------

    @Test
    void leadingPercentIsViolation() {
        List<Violation> vs = check(rule, "SELECT * FROM t WHERE name LIKE '%abc'", DbType.mysql, warnCfg("WH004"));
        assertThat(vs).hasSize(1);
        assertThat(vs.get(0).getRuleId()).isEqualTo("WH004");
    }

    @Test
    void leadingUnderscoreIsViolation() {
        assertThat(check(rule, "SELECT * FROM t WHERE name LIKE '_abc'", DbType.mysql, warnCfg("WH004"))).hasSize(1);
    }

    @Test
    void notLikeWithLeadingWildcardIsViolation() {
        assertThat(check(rule, "SELECT * FROM t WHERE name NOT LIKE '%abc'", DbType.mysql, warnCfg("WH004"))).hasSize(1);
    }

    // ---------- 合规 ----------

    @Test
    void trailingWildcardIsOk() {
        assertThat(check(rule, "SELECT * FROM t WHERE name LIKE 'abc%'", DbType.mysql, warnCfg("WH004"))).isEmpty();
    }

    @Test
    void noWildcardIsOk() {
        assertThat(check(rule, "SELECT * FROM t WHERE name LIKE 'abc'", DbType.mysql, warnCfg("WH004"))).isEmpty();
    }

    // ---------- 豁免边界 ----------

    @Test
    void placeholderPatternIsNotJudged() {
        // ? 占位符开头不判（绑定变量值不参与检查）
        assertThat(check(rule, "SELECT * FROM t WHERE name LIKE ?", DbType.mysql, warnCfg("WH004"))).isEmpty();
    }

    @Test
    void placeholderWithLeadingWildcardValueIsNotJudged() {
        // 形态门禁：'%' 拼进占位符值（CONCAT 或应用侧）同样无法被 AST 识别——这正是形态门禁的边界
        assertThat(check(rule, "SELECT * FROM t WHERE name LIKE CONCAT('%', ?)", DbType.mysql, warnCfg("WH004"))).isEmpty();
    }

    @Test
    void rlikeRegexIsNotJudged() {
        // RLIKE 是正则语义，% 不是通配符
        assertThat(check(rule, "SELECT * FROM t WHERE name RLIKE 'x.%'", DbType.mysql, warnCfg("WH004"))).isEmpty();
    }

    // ---------- 方言边界 ----------

    @Test
    void pgILikeWithLeadingWildcardIsViolation() {
        assertThat(check(rule, "SELECT * FROM t WHERE name ILIKE '%abc'", DbType.postgresql, warnCfg("WH004"))).hasSize(1);
    }

    @Test
    void oracleLikeWithLeadingWildcardIsViolation() {
        assertThat(check(rule, "SELECT * FROM t WHERE name LIKE '%abc'", DbType.oracle, warnCfg("WH004"))).hasSize(1);
    }

    @Test
    void oracleLikeWithPlaceholderIsOk() {
        assertThat(check(rule, "SELECT * FROM t WHERE name LIKE ?", DbType.oracle, warnCfg("WH004"))).isEmpty();
    }
}
