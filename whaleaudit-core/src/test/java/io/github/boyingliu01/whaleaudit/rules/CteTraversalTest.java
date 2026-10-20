package io.github.boyingliu01.whaleaudit.rules;

import com.alibaba.druid.DbType;
import io.github.boyingliu01.whaleaudit.api.Violation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CTE（{@code WITH ... AS (...)}）下钻回归（2026-10-20 全量扫描确认的 P0 盲区）。
 *
 * <p>背景：Druid 把 WITH 子句挂在 {@code SQLSelect.getWithSubQuery()}，而
 * {@code SQLSelectQuery} 一侧看不到它。遍历骨架原先只走 {@code select.getQuery()}，
 * 导致 CTE 体既不被任何规则判定、也不产生 unknownNodes 计数——静默漏判。
 * {@code RuleSupport.walkWithSubQuery} 修复后，以下用例必须能命中对应规则。</p>
 *
 * <p>本类同时锁住「不得因下钻而重复计数」：CTE 体内的裸 SELECT * 只应报一次。</p>
 */
class CteTraversalTest extends RuleTestSupport {

    private final Whale002BareSelectStar wh002 = new Whale002BareSelectStar();
    private final Whale001NoWhereUpdateDelete wh001 = new Whale001NoWhereUpdateDelete();
    private final Whale008OrCondition wh008 = new Whale008OrCondition();

    // ---------- 核心：CTE 体内的违规必须被判定 ----------

    @Test
    void bareStarInsideCteIsViolation() {
        List<Violation> vs = check(wh002,
                "WITH x AS (SELECT * FROM t) SELECT id FROM x", DbType.postgresql, warnCfg("WH002"));
        assertThat(vs).hasSize(1);
        assertThat(vs.get(0).getRuleId()).isEqualTo("WH002");
    }

    @Test
    void bareStarInSecondCteIsViolation() {
        List<Violation> vs = check(wh002,
                "WITH x AS (SELECT id FROM t), y AS (SELECT * FROM u) SELECT x.id FROM x, y",
                DbType.postgresql, warnCfg("WH002"));
        assertThat(vs).hasSize(1);
    }

    @Test
    void nestedCteIsViolation() {
        List<Violation> vs = check(wh002,
                "WITH x AS (SELECT id FROM (SELECT * FROM t) y) SELECT id FROM x",
                DbType.postgresql, warnCfg("WH002"));
        assertThat(vs).hasSize(1);
    }

    @Test
    void cteInsideInsertSelectIsViolation() {
        List<Violation> vs = check(wh002,
                "INSERT INTO dst WITH x AS (SELECT * FROM t) SELECT id FROM x",
                DbType.postgresql, warnCfg("WH002"));
        assertThat(vs).hasSize(1);
    }

    /**
     * CTE 体内的无 WHERE 删除（PG {@code WITH ... DELETE} 数据修改 CTE）。
     *
     * <p><b>已知限制</b>：Druid 把这类 CTE 体放在
     * {@code Entry.getReturningStatement()}（不是 {@code getSubQuery()}），
     * {@code walkWithSubQuery} 已正确下钻该分支；但 WH001 是<b>语句根型规则</b>
     * （{@code check()} 里用 {@code root instanceof SQLDeleteStatement} 自行判定，
     * 不消费 Walker 回调），而数据修改 CTE 的语句根是 SELECT，故 WH001 仍然看不到它。
     * 修复需要让 DML 型节点回传给规则（架构改动），不在本次范围内。</p>
     *
     * <p>本测试锁定当前真实行为（不报），避免被误认为已修复；限制已写入
     * README「语法覆盖边界」。移除 @Disabled 式的假绿——这里显式断言"不报"。</p>
     */
    @Test
    void dataModifyingCteDeleteIsNotCheckedByRootScopedWh001() {
        List<Violation> vs = check(wh001,
                "WITH x AS (DELETE FROM t) SELECT id FROM u",
                DbType.postgresql, warnCfg("WH001"));
        assertThat(vs).as("已知限制：语句根型 WH001 看不到数据修改型 CTE").isEmpty();
    }

    @Test
    void orConditionInsideCteIsViolation() {
        List<Violation> vs = check(wh008,
                "WITH x AS (SELECT id FROM t WHERE a = 1 OR b = 2) SELECT id FROM x",
                DbType.postgresql, warnCfg("WH008"));
        assertThat(vs).hasSize(1);
    }

    // ---------- 四方言一致 ----------

    @ParameterizedTest
    @EnumSource(value = DbType.class, names = {"postgresql", "mysql", "oracle", "sqlserver"})
    void bareStarInsideCteIsViolationAcrossDialects(DbType db) {
        List<Violation> vs = check(wh002,
                "WITH x AS (SELECT * FROM t) SELECT id FROM x", db, warnCfg("WH002"));
        assertThat(vs).as("CTE 下钻应方言无关: %s", db).hasSize(1);
    }

    // ---------- 不重复计数 ----------

    @Test
    void cteStarPlusOuterStarCountsBothButOnce() {
        // CTE 内一次、外层一次，共 2 次（不多不少）
        List<Violation> vs = check(wh002,
                "WITH x AS (SELECT * FROM t) SELECT * FROM x", DbType.postgresql, warnCfg("WH002"));
        assertThat(vs).hasSize(2);
    }

    // ---------- 合规：CTE 但无违规 ----------

    @Test
    void cleanCteIsNotViolation() {
        assertThat(check(wh002,
                "WITH x AS (SELECT id, name FROM t WHERE id > 1) SELECT id FROM x",
                DbType.postgresql, warnCfg("WH002"))).isEmpty();
    }

    @Test
    void cteWithExplicitColumnsAndWhereIsClean() {
        assertThat(check(wh001,
                "WITH x AS (SELECT id FROM t) DELETE FROM d WHERE id IN (SELECT id FROM x)",
                DbType.postgresql, warnCfg("WH001"))).isEmpty();
    }
}
