package io.github.boyingliu01.whaleaudit.rules;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.SQLUtils;
import com.alibaba.druid.sql.parser.ParserException;
import io.github.boyingliu01.whaleaudit.api.Violation;
import io.github.boyingliu01.whaleaudit.sql.SqlParser;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
     * DELETE 的 {@code RETURNING *}：Druid 1.2.25 对 DELETE 的 RETURNING 只接受裸
     * {@code *}（其余投影形态直接解析失败），且 {@code PGDeleteStatement} 只留
     * {@code isReturning()} 布尔位——据此判定裸 {@code *} 违规。
     */
    @Test
    void deleteReturningStarIsViolation() {
        List<Violation> vs = check(rule,
                "DELETE FROM t WHERE id = 1 RETURNING *", DbType.postgresql, warnCfg("WH002"));
        assertThat(vs).as("DELETE ... RETURNING * 判违规").hasSize(1);
        assertThat(vs.get(0).getRuleId()).isEqualTo("WH002");
    }

    /**
     * DELETE 的列清单 RETURNING（{@code RETURNING id} / {@code RETURNING t.*}）不判违规。
     *
     * <p>白盒口径：走生产解析入口 {@link SqlParser#parse}（含剥离恢复）。
     * {@code SQLUtils.parseSingleStatement} 在 Druid 1.2.25 上直接抛
     * {@code ParserException}，用直连 Druid 的写法根本测不到规则结论，
     * 只会得到一个解析异常——这正是只靠黑盒矩阵时容易漏掉的那一层。</p>
     */
    @Test
    void deleteReturningColumnsProduceNoViolation() throws Exception {
        String[] variants = {
            "DELETE FROM t WHERE id = 1 RETURNING id",
            "DELETE FROM t WHERE id = 1 RETURNING t.*",
            "DELETE FROM t WHERE id = 1 RETURNING id, name"
        };

        for (String sql : variants) {
            SqlParser.ParseResult pr = SqlParser.parse(sql, DbType.postgresql);
            assertThat(pr.isRecovered())
                    .as("%s 须走剥离恢复（Druid 解析不了 DELETE 的列清单 RETURNING）", sql).isTrue();
            List<Violation> vs = rule.check(pr.getStatements().get(0), DbType.postgresql, warnCfg("WH002"));
            assertThat(vs).as("列清单不是裸 *，不得判违规: %s", sql).isEmpty();
        }
    }

    /**
     * 判定口径的反证护栏：把「{@code isReturning()} 为 true ⟺ 源码里是裸 *}」的前提钉住。
     *
     * <p>规则对 DELETE 的 RETURNING 只有布尔位可读（{@code PGDeleteStatement} 无结构化投影
     * 访问器），因此按裸 {@code *} 构造占位投影。这个推断成立的前提是
     * Druid 对 DELETE 的 RETURNING <b>只接受</b>裸 {@code *}：一旦 Druid 支持了列清单，
     * {@code isReturning()} 仍为 true 而投影其实是 {@code id}，规则就会把
     * {@code RETURNING id} 误判成裸 {@code *}。因此这里断言「列清单必须解析失败、
     * 裸星必须解析成功」——前提漂移时本用例先红，而不是等到线上误报。</p>
     */
    @Test
    void deleteReturningInferencePremiseIsPinned() {
        assertThatThrownBy(() -> SQLUtils.parseSingleStatement(
                "DELETE FROM t WHERE id = 1 RETURNING id", DbType.postgresql))
                .as("前提：Druid 1.2.25 解析不了 DELETE 的列清单 RETURNING")
                .isInstanceOf(ParserException.class);

        assertThat(SQLUtils.parseSingleStatement(
                "DELETE FROM t WHERE id = 1 RETURNING *", DbType.postgresql))
                .as("前提：Druid 1.2.25 只接受裸 * 形态")
                .isNotNull();
    }
}
