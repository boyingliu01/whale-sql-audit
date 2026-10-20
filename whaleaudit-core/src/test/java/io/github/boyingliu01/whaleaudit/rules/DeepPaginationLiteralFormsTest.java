package io.github.boyingliu01.whaleaudit.rules;

import com.alibaba.druid.DbType;
import io.github.boyingliu01.whaleaudit.api.Violation;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * WH005 深分页的等价字面量形态回归（2026-10-20 全量扫描确认的 P1 缺口）。
 *
 * <p>背景：{@code RuleSupport.literalValue} 原先只认裸 {@code SQLIntegerExpr}，
 * 于是 {@code OFFSET 20000::bigint} 这类 PG 类型转换包裹的字面量取不到值，
 * WH005 静默放过——而语义上它和 {@code OFFSET 20000} 完全等价。</p>
 */
class DeepPaginationLiteralFormsTest extends RuleTestSupport {

    private final Whale005DeepPagination rule = new Whale005DeepPagination();

    @Test
    void plainOffsetIsViolation() {
        List<Violation> vs = check(rule,
                "SELECT id FROM t LIMIT 10 OFFSET 20000", DbType.postgresql, warnCfg("WH005"));
        assertThat(vs).hasSize(1);
    }

    /** 括号形态：Druid 已自行规整，应与裸字面量同判 */
    @Test
    void parenthesizedOffsetIsViolation() {
        List<Violation> vs = check(rule,
                "SELECT id FROM t LIMIT 10 OFFSET (20000)", DbType.postgresql, warnCfg("WH005"));
        assertThat(vs).hasSize(1);
    }

    /** 核心修复：PG cast 包裹的字面量必须与裸字面量同判 */
    @Test
    void pgCastWrappedOffsetIsViolation() {
        List<Violation> vs = check(rule,
                "SELECT id FROM t LIMIT 10 OFFSET 20000::bigint", DbType.postgresql, warnCfg("WH005"));
        assertThat(vs).as("PGTypeCastExpr 包裹的 OFFSET 不应漏判").hasSize(1);
    }

    @Test
    void pgCastWrappedInt8OffsetIsViolation() {
        List<Violation> vs = check(rule,
                "SELECT id FROM t LIMIT 10 OFFSET 20000::int8", DbType.postgresql, warnCfg("WH005"));
        assertThat(vs).hasSize(1);
    }

    @Test
    void standardCastWrappedOffsetIsViolation() {
        List<Violation> vs = check(rule,
                "SELECT id FROM t LIMIT 10 OFFSET CAST(20000 AS BIGINT)", DbType.postgresql, warnCfg("WH005"));
        assertThat(vs).as("标准 CAST 包裹的 OFFSET 不应漏判").hasSize(1);
    }

    @Test
    void doubleCastWrappedOffsetIsViolation() {
        List<Violation> vs = check(rule,
                "SELECT id FROM t LIMIT 10 OFFSET 20000::bigint::int8", DbType.postgresql, warnCfg("WH005"));
        assertThat(vs).as("多重 cast 应逐层剥离").hasSize(1);
    }

    // ---------- 合规：cast 包裹但偏移量小 ----------

    @Test
    void smallCastWrappedOffsetIsClean() {
        assertThat(check(rule,
                "SELECT id FROM t LIMIT 10 OFFSET 5::bigint", DbType.postgresql, warnCfg("WH005"))).isEmpty();
    }

    /** 参数化 offset 是绑定变量，取不到字面量 → 不判（保持既有语义） */
    @Test
    void boundParameterOffsetIsClean() {
        assertThat(check(rule,
                "SELECT id FROM t LIMIT 10 OFFSET ?", DbType.postgresql, warnCfg("WH005"))).isEmpty();
    }
}
