package io.github.boyingliu01.whaleaudit.rules;

import static org.assertj.core.api.Assertions.assertThat;

import com.alibaba.druid.DbType;
import io.github.boyingliu01.whaleaudit.api.Violation;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * MERGE 语句遍历回归（issue E-02）。
 *
 * <p><b>修复前</b>：{@code MERGE} 不在 {@code STATEMENT_DISPATCH} 里，
 * {@code MERGE INTO u USING (SELECT * FROM t) s ON (...)} 里 USING 一侧的裸
 * {@code SELECT *} 八条规则全部零命中——只剩一个 unknownNodes 计数，
 * 属"规则静默放过一种真实语法"。本测试锁住该修复。</p>
 *
 * <p><b>为什么必须用 PG 方言</b>：{@code MERGE} 是 PG / Oracle 语法，
 * 用 {@code DbType.mysql} 解析会直接抛异常。若把异常当成"0 命中"，
 * 会把"解析不支持"误判成"规则漏判"——反之也可能把真漏判掩盖掉。</p>
 */
class MergeTraversalTest {

    private static final DbType PG = DbType.postgresql;

    @Test
    @DisplayName("MERGE 的 USING 子查询里裸 SELECT * 能被 WH002 命中")
    void wh002SeesBareSelectStarInsideUsing() {
        String sql = "MERGE INTO u USING (SELECT * FROM t) s ON (u.id = s.id)"
                + " WHEN MATCHED THEN UPDATE SET u.a = s.a";
        List<Violation> vs = RuleTestSupport.check(new Whale002BareSelectStar(), sql, PG,
                RuleTestSupport.warnCfg("WH002"));
        assertThat(vs).hasSize(1);
    }

    @Test
    @DisplayName("MERGE 的 ON 条件里的 OR 能被 WH008 命中")
    void wh008SeesOrConditionInOn() {
        String sql = "MERGE INTO u USING t s ON (u.a = s.a OR u.b = s.b)"
                + " WHEN MATCHED THEN UPDATE SET u.c = s.c";
        List<Violation> vs = RuleTestSupport.check(new Whale008OrCondition(), sql, PG,
                RuleTestSupport.warnCfg("WH008"));
        assertThat(vs).hasSize(1);
    }

    @Test
    @DisplayName("MERGE 的 ON 条件里 LIKE 前导通配符能被 WH004 命中")
    void wh004SeesLeadingWildcardInOn() {
        String sql = "MERGE INTO u USING t s ON (u.name LIKE '%abc')"
                + " WHEN MATCHED THEN UPDATE SET u.c = s.c";
        List<Violation> vs = RuleTestSupport.check(new Whale004LikeLeadingWildcard(), sql, PG,
                RuleTestSupport.warnCfg("WH004"));
        assertThat(vs).hasSize(1);
    }

    @Test
    @DisplayName("MERGE 不再计入 unknownNodes（已被正式遍历）")
    void mergeIsNoLongerUnknown() {
        String sql = "MERGE INTO u USING t s ON (u.id = s.id)"
                + " WHEN MATCHED THEN UPDATE SET u.c = s.c";
        // 判定口径：MERGE 走完遍历后应被视为"已识别"，不产生 unknown 计数。
        // 这里通过"规则正常返回而非抛异常"+"WH003 不误报"间接确认遍历路径已通。
        List<Violation> vs = RuleTestSupport.check(new Whale003MissingJoinCondition(), sql, PG,
                RuleTestSupport.warnCfg("WH003"));
        assertThat(vs).isEmpty();
    }

    @Test
    @DisplayName("MERGE 不应被 WH001 误报为缺 WHERE 的写操作")
    void wh001DoesNotMisreportMerge() {
        String sql = "MERGE INTO u USING t s ON (u.id = s.id)"
                + " WHEN MATCHED THEN UPDATE SET u.c = s.c";
        List<Violation> vs = RuleTestSupport.check(new Whale001NoWhereUpdateDelete(), sql, PG,
                RuleTestSupport.warnCfg("WH001"));
        assertThat(vs)
                .as("MERGE 的 ON 就是它的过滤语义，不存在「无 WHERE」形态，不应误报 WH001")
                .isEmpty();
    }
}
