package io.github.boyingliu01.whaleaudit.rules;

import com.alibaba.druid.DbType;
import io.github.boyingliu01.whaleaudit.api.Violation;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code RETURNING *} 投影检查回归（2026-10-20 全量扫描确认的 P1 缺口）。
 *
 * <p>背景：{@code RETURNING *} 的投影挂在 DML 语句根上，不产生 {@code SQLSelectQueryBlock}，
 * 因此 WH002 的 {@code onQueryBlock} 回调看不到它，{@code UPDATE ... RETURNING *} 此前完全静默。
 * 实测 Druid 1.2.25 能正常解析并保留该列表（{@code recovered=false}），所以这是可检的。</p>
 *
 * <p>覆盖差异（实测 API 形态不一致）：UPDATE 的 returning 是列表、INSERT 是单表达式、
 * DELETE 无结构化访问器——DELETE 的 {@code RETURNING *} 仍是已知限制，见最后一个用例。</p>
 */
class ReturningStarTest extends RuleTestSupport {

    private final Whale002BareSelectStar rule = new Whale002BareSelectStar();

    @Test
    void updateReturningStarIsViolation() {
        List<Violation> vs = check(rule,
                "UPDATE u SET a = 1 WHERE id = 2 RETURNING *", DbType.postgresql, warnCfg("WH002"));
        assertThat(vs).hasSize(1);
        assertThat(vs.get(0).getRuleId()).isEqualTo("WH002");
    }

    @Test
    void insertReturningStarIsViolation() {
        List<Violation> vs = check(rule,
                "INSERT INTO t (a) VALUES (1) RETURNING *", DbType.postgresql, warnCfg("WH002"));
        assertThat(vs).hasSize(1);
    }

    @Test
    void updateReturningExplicitColumnsIsClean() {
        assertThat(check(rule,
                "UPDATE u SET a = 1 WHERE id = 2 RETURNING id, a", DbType.postgresql, warnCfg("WH002"))).isEmpty();
    }

    @Test
    void updateReturningQualifiedStarIsClean() {
        // t.* 明确了表，属于显式指定，不判违规（与 SELECT 侧口径一致）
        assertThat(check(rule,
                "UPDATE u SET a = 1 WHERE id = 2 RETURNING u.*", DbType.postgresql, warnCfg("WH002"))).isEmpty();
    }

    @Test
    void updateWithoutReturningIsClean() {
        assertThat(check(rule,
                "UPDATE u SET a = 1 WHERE id = 2", DbType.postgresql, warnCfg("WH002"))).isEmpty();
    }

    /**
     * 已知限制：PG DELETE 的 RETURNING 在 AST 上有保留（toString 可见）但无结构化访问器，
     * 因此 {@code DELETE ... RETURNING *} 目前仍不被告警。锁定当前行为，防止误认为已修复。
     */
    @Test
    void deleteReturningStarRemainsUncheckedKnownLimit() {
        List<Violation> vs = check(rule,
                "DELETE FROM t WHERE id = 1 RETURNING *", DbType.postgresql, warnCfg("WH002"));
        assertThat(vs).as("已知限制：PGDeleteStatement 无 getReturning() 结构化访问点").isEmpty();
    }
}
