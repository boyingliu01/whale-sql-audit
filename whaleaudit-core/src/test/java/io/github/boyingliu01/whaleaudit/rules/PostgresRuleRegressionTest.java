package io.github.boyingliu01.whaleaudit.rules;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.SQLUtils;
import com.alibaba.druid.sql.ast.SQLExpr;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.ast.expr.SQLBooleanExpr;
import com.alibaba.druid.sql.ast.expr.SQLMethodInvokeExpr;
import com.alibaba.druid.sql.ast.statement.SQLExprTableSource;
import com.alibaba.druid.sql.ast.statement.SQLJoinTableSource;
import com.alibaba.druid.sql.ast.statement.SQLSelectQueryBlock;
import com.alibaba.druid.sql.ast.statement.SQLSelectStatement;
import io.github.boyingliu01.whaleaudit.api.Violation;
import io.github.boyingliu01.whaleaudit.api.WhaleRule;
import io.github.boyingliu01.whaleaudit.sql.SqlParser;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * PG 回归语料（M1-B / AC-003）：逐条断言<b>精确规则集合</b>。
 *
 * <p>语料与需求 AC-003 的用例表一一对应（含 LATERAL 形状回归）。断言用规则 ID 列表
 * 精确比对（顺序无关），这样「漏判」与「多报」都会显式失败——不做"包含某规则"
 * 的弱断言，否则新增误报不会暴露。</p>
 *
 * <p>注意：测试覆盖的是规则层（不经过 {@code WhaleAuditFilter} 的开关与缓存），
 * 配置统一为「启用 + WARN + 无白名单 + 无参数」，WH005 使用默认阈值 10000。</p>
 */
class PostgresRuleRegressionTest extends RuleTestSupport {

    private static final DbType PG = DbType.postgresql;

    @Test
    void updateFromWithWhereIsClean() {
        assertThat(ruleIds("UPDATE t SET a=s.b FROM s WHERE s.id=t.id", PG)).isEmpty();
    }

    @Test
    void updateFromWithoutWhereHitsWh001() {
        assertThat(ruleIds("UPDATE t SET a=1 FROM s", PG)).containsExactly("WH001");
    }

    @Test
    void updateFromSubQuerySeesBareStarAndFunctionWrappedColumn() {
        // 外层 UPDATE 无 WHERE（WH001）+ 子查询裸 *（WH002）+ 子查询 WHERE 里 lower(x)（WH006）
        assertThat(ruleIds("UPDATE t SET a=1 FROM (SELECT * FROM s WHERE lower(x)='a') q", PG))
                .containsExactlyInAnyOrder("WH001", "WH002", "WH006");
    }

    @Test
    void deleteUsingWithWhereIsClean() {
        assertThat(ruleIds("DELETE FROM t USING s WHERE s.id=t.id", PG)).isEmpty();
    }

    @Test
    void deleteUsingWithoutWhereHitsWh001() {
        assertThat(ruleIds("DELETE FROM t USING s", PG)).containsExactly("WH001");
    }

    @Test
    void deleteUsingSubQuerySeesBareStar() {
        assertThat(ruleIds("DELETE FROM t USING (SELECT * FROM s) q WHERE q.id=t.id", PG))
                .containsExactly("WH002");
    }

    @Test
    void insertOnConflictUpdateWhereIsJudgedAsWhereContext() {
        assertThat(ruleIds("INSERT INTO t(id, v) VALUES (1, 'a')"
                + " ON CONFLICT (id) DO UPDATE SET v=EXCLUDED.v WHERE lower(t.v)='a'", PG))
                .containsExactly("WH006");
    }

    @Test
    void insertOnConflictDoNothingIsClean() {
        // target/items/where 均为 null（实测 1.2.25），NULL 守卫不得抛异常
        assertThat(ruleIds("INSERT INTO t(id, v) VALUES (1, 'a') ON CONFLICT DO NOTHING", PG)).isEmpty();
    }

    @Test
    void lateralJoinSeesBothBareStarsAndInnerFunction() {
        // 外层与内层 * 各一次；内层 WHERE lower；LATERAL 的 ON true 不判 WH003
        assertThat(ruleIds("SELECT * FROM a JOIN LATERAL"
                + " (SELECT * FROM b WHERE lower(b.name)='x') x ON true", PG))
                .containsExactlyInAnyOrder("WH002", "WH002", "WH006");
    }

    @Test
    void nonLateralJoinOnTrueStillHitsWh003() {
        // 回归保护：ON true 豁免严格限定在 LATERAL 精确形状
        assertThat(ruleIds("SELECT a.id FROM a JOIN b ON true", PG)).containsExactly("WH003");
    }

    @Test
    void offsetFetchNextHitsWh005() {
        assertThat(ruleIds("SELECT id FROM t ORDER BY id OFFSET 20000 ROWS FETCH NEXT 10 ROWS ONLY", PG))
                .containsExactly("WH005");
    }

    @Test
    void fetchFirstOnlyIsNotDeepPagination() {
        // limit=null（无 offset）：WH005 不适用
        assertThat(ruleIds("SELECT id FROM t ORDER BY id FETCH FIRST 5 ROWS ONLY", PG)).isEmpty();
    }

    @Test
    void dollarQuoteLikeLeadingWildcardIsVisibleAfterRewrite() {
        // 只有经 SqlParser 归一化（dollar-quote → 单引号字面量）后字面量才可见；
        // 直接 Druid 解析会把 $$%abc$$ 误解析为取模运算。
        SQLStatement stmt = parseViaSqlParser("SELECT id FROM t WHERE name LIKE $$%abc$$");
        assertThat(ruleIds(stmt, PG)).containsExactly("WH004");
    }

    @Test
    void ilikeWithCastAndQuotedIdentifierHitsWh006() {
        assertThat(ruleIds("SELECT id FROM t WHERE lower(\"name\") ILIKE ?::text", PG))
                .containsExactly("WH006");
    }

    @Test
    void anyOverArrayLiteralIsNotSubQueryPredicate() {
        // = ANY(ARRAY[...]) 是函数调用形态（非 SQLAnyExpr），WH007 天然不命中
        assertThat(ruleIds("SELECT id FROM t WHERE data->>'k' = ANY(ARRAY['a','b'])", PG)).isEmpty();
    }

    @Test
    void cteAttachedToUpdateIsWalked() {
        assertThat(ruleIds("WITH x AS (SELECT * FROM s)"
                + " UPDATE t SET a=1 FROM x WHERE x.id=t.id", PG)).containsExactly("WH002");
    }

    @Test
    void cteAttachedToInsertIsWalkedExactlyOnce() {
        // CTE 只挂在 INSERT 的 getWith() 上：遍历两处入口不得重复计数
        assertThat(ruleIds("WITH x AS (SELECT * FROM s) INSERT INTO t SELECT id FROM x", PG))
                .containsExactly("WH002");
    }

    /**
     * LATERAL 形状回归（Druid 升级时显式失败）。
     *
     * <p>形状口径（需求 §3.3）：右源 {@code SQLExprTableSource}，其 expr 为
     * {@code SQLMethodInvokeExpr(methodName="LATERAL")}，参数为 {@code SQLQueryExpr}，
     * ON 条件为 {@code SQLBooleanExpr(true)}。任一环节漂移都应在此处红灯，而不是
     * 静默退化成"WH003 又开始报 LATERAL"。</p>
     */
    @Test
    void lateralAstShapeIsPinned() {
        SQLSelectQueryBlock block = (SQLSelectQueryBlock) ((SQLSelectStatement) SQLUtils.parseSingleStatement(
                "SELECT * FROM a JOIN LATERAL (SELECT * FROM b) x ON true", PG)).getSelect().getQuery();
        SQLJoinTableSource join = (SQLJoinTableSource) block.getFrom();

        assertThat(join.getRight()).isInstanceOf(SQLExprTableSource.class);
        SQLExpr expr = ((SQLExprTableSource) join.getRight()).getExpr();
        assertThat(expr).isInstanceOf(SQLMethodInvokeExpr.class);
        assertThat(((SQLMethodInvokeExpr) expr).getMethodName()).isEqualTo("LATERAL");
        assertThat(((SQLMethodInvokeExpr) expr).getArguments()).hasSize(1);
        assertThat(join.getCondition()).isInstanceOf(SQLBooleanExpr.class);
        assertThat(((SQLBooleanExpr) join.getCondition()).getValue()).isTrue();
    }

    // ---------- 工具 ----------

    /** 全部内置规则在给定语句上的违规规则 ID（多违规按出现次数保留重复 ID） */
    private static List<String> ruleIds(String sql, DbType db) {
        return ruleIds(parse(sql, db), db);
    }

    private static List<String> ruleIds(SQLStatement stmt, DbType db) {
        List<String> ids = new ArrayList<String>();
        for (WhaleRule rule : WhaleRules.defaults()) {
            List<Violation> violations = rule.check(stmt, db, warnCfg(rule.id()));
            for (Violation v : violations) {
                ids.add(v.getRuleId());
            }
        }
        return ids;
    }

    /** 走生产解析入口（含 dollar-quote 归一化） */
    private static SQLStatement parseViaSqlParser(String sql) {
        try {
            return SqlParser.parse(sql, PG).getStatements().get(0);
        } catch (Exception e) {
            throw new AssertionError("SqlParser 解析失败: " + sql, e);
        }
    }
}
