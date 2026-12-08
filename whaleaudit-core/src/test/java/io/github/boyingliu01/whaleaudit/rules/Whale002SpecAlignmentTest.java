package io.github.boyingliu01.whaleaudit.rules;

import com.alibaba.druid.DbType;
import io.github.boyingliu01.whaleaudit.api.Violation;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * WH002 规范对齐用例（设计 §5 C1–C16）。
 *
 * <p><b>依据</b>：Oracle 4061 §4.4/§4.19、PostgreSQL 121316、MySQL 4064 三份原文。
 * 三方言（oracle/mysql/postgresql）结论必须一致——这是本规则"方言无关"的契约。</p>
 *
 * <p><b>为什么每条都断言精确条数</b>：WH002 的漏报与误报都不会抛异常，只会让数字悄悄变化。
 * 断言"有违规"或"无违规"抓不到"3 条变 2 条"这种漂移，因此一律用 hasSize(n)。</p>
 */
class Whale002SpecAlignmentTest extends RuleTestSupport {

    private final Whale002BareSelectStar rule = new Whale002BareSelectStar();

    private static final DbType[] DIALECTS =
            {DbType.oracle, DbType.mysql, DbType.postgresql};

    /** 三方言逐一断言期望条数 */
    private void assertAllDialects(String sql, int expected) {
        assertAllDialects(sql, expected, null);
    }

    /** 三方言逐一断言；skipUnparsable=true 时跳过该方言解析失败的用例（少数方言专属语法）。 */
    private void assertAllDialects(java.util.function.UnaryOperator<String> marker, String sql, int expected) {
        assertAllDialects(sql, expected, Boolean.TRUE);
    }

    private void assertAllDialects(String sql, int expected, Boolean skipUnparsable) {
        for (DbType db : DIALECTS) {
            List<Violation> vs;
            try {
                vs = check(rule, sql, db, warnCfg("WH002"));
            } catch (RuntimeException parseFailure) {
                if (Boolean.TRUE.equals(skipUnparsable)) {
                    continue;
                }
                throw parseFailure;
            }
            assertThat(vs)
                    .as("方言 %s 下 [%s] 应命中 %d 条", db, sql, expected)
                    .hasSize(expected);
        }
    }

    // ---------- C1/C2：规范原文反例（4061 §4.4） ----------

    @Test
    void c1_bareStarOnRealTableIsViolation() {
        assertAllDialects("SELECT * FROM CUST WHERE CUST_ID = 1", 1);
    }

    @Test
    void c2_qualifiedStarOnRealTableIsViolation() {
        // DR-009：真实表的 t.* 等价于 SELECT *，规范要求"列出所有字段名"
        assertAllDialects("SELECT t.* FROM CUST t", 1);
    }

    // ---------- C3：规范分页正例必须零命中（4061 §4.19） ----------

    @Test
    void c3_specPaginationPositiveExampleIsExempt() {
        assertAllDialects(
                "SELECT * FROM (SELECT A.*, ROWNUM RN FROM "
                        + "(SELECT OWNER, CREATED, OBJECT_ID, OBJECT_TYPE FROM T1 "
                        + "WHERE OWNER = 'SYS' ORDER BY OBJECT_ID DESC) A "
                        + "WHERE ROWNUM <= 20) WHERE RN > 10", 0);
    }

    // ---------- C4/C5：子查询列名可控性 ----------

    @Test
    void c4_bareStarInSubqueryWithoutColumnsIsViolation() {
        // 外层：A 无列名（含裸*）⇒ 不豁免；内层：裸* + 裸表 ⇒ 违规
        assertAllDialects("SELECT * FROM (SELECT * FROM T1) A", 2);
    }

    @Test
    void c5_bareStarAfterExplicitColumnSubqueryIsExempt() {
        assertAllDialects("SELECT * FROM (SELECT a, b FROM T1) A", 0);
    }

    // ---------- C6/C7：JOIN 与 UNION ----------

    @Test
    void c6_joinWithNonExplicitSubqueryIsViolation() {
        // 外层含真实表 a（列名不受控）⇒ 违规；b 内层裸* ⇒ 违规
        assertAllDialects(
                "SELECT * FROM T1 a JOIN (SELECT * FROM T2) b ON a.id = b.id", 2);
    }

    @Test
    void c7_unionBranchesWithoutColumnsAreViolations() {
        // 外层：两分支均无列名 ⇒ 1；两分支各自裸* ⇒ 2；合计 3
        assertAllDialects(
                "SELECT * FROM (SELECT * FROM A UNION SELECT * FROM B) z", 3);
    }

    // ---------- C8–C11：DML / CTE / IN / 逗号 JOIN ----------

    @Test
    void c8_insertSelectStarIsViolation() {
        assertAllDialects("INSERT INTO T SELECT * FROM SRC", 1);
    }

    @Test
    void c9_cteBodyBareStarIsViolation() {
        assertAllDialects("WITH x AS (SELECT * FROM T) SELECT id FROM x", 1);
    }

    @Test
    void c10_inSubqueryBareStarIsViolation() {
        assertAllDialects("SELECT id FROM T WHERE id IN (SELECT * FROM U)", 1);
    }

    @Test
    void c11_commaJoinRealTablesIsViolation() {
        assertAllDialects("SELECT * FROM T1 a, T2 b WHERE a.id = b.id", 1);
    }

    // ---------- C12：F1 投影中的标量子查询（此前的漏报） ----------

    @Test
    void c12_scalarSubqueryInSelectListIsViolation() {
        // 修复前为 0：handleSelectQueryBlock 从不遍历投影列表
        assertAllDialects("SELECT (SELECT * FROM E) FROM T", 1);
    }

    // ---------- C14/C15/C16：DR-006 / DR-007 / DR-009 边界 ----------

    @Test
    void c14_constantProjectionCountsAsExplicit() {
        // DR-007 宽松口径：常量投影无裸* ⇒ 视为有列名 ⇒ 外层豁免
        assertAllDialects("SELECT * FROM (SELECT 1 FROM T) A", 0);
    }

    @Test
    void c16_qualifiedStarOnSubqueryAliasIsExempt() {
        // DR-009：指向子查询别名的 t.* 保留豁免（否则会打 4061 §4.19 正例）
        assertAllDialects("SELECT A.* FROM (SELECT id FROM T) A", 0);
    }

    // ---------- C17–C19：R2 走查发现的缺陷回归 ----------

    @Test
    void c17_mixedJoinRealTableWithSubqueryIsViolation() {
        // AR-01：子查询有列名，但真实表 t 的全部列仍经 * 流出，不受内层控制
        assertAllDialects("SELECT * FROM t, (SELECT a FROM x) s", 1);
    }

    @Test
    void c18_qualifiedStarOnCteAliasIsExempt() {
        // FC-03：Druid 把 FROM c 解析成 SQLExprTableSource，与真实表同型；
        // 若不排除 CTE 名会把 c.* 误判为真实表。CTE 列名由 CTE 体决定，属规范豁免范畴。
        assertAllDialects("WITH c AS (SELECT id FROM t) SELECT c.* FROM c", 0);
    }

    @Test
    void c19_unionOrderBySubqueryIsViolation() {
        // FC-02：UNION 自身 ORDER BY 中的子查询此前不被遍历。
        // 仅断言 MySQL/PG：实测 Druid 1.2.28 的 **Oracle 方言会丢弃** UNION 的 ORDER BY
        // （getOrderBy()==null，子查询在 AST 中根本不存在），属解析器限制而非遍历缺口，
        // 故 Oracle 侧无从判定，不纳入断言（已在设计文档"已知边界"登记）。
        String sql = "SELECT id FROM t UNION SELECT id FROM u ORDER BY (SELECT * FROM w)";
        for (DbType db : new DbType[]{DbType.mysql, DbType.postgresql}) {
            assertThat(check(rule, sql, db, warnCfg("WH002")))
                    .as("方言 %s 下 UNION ORDER BY 子查询应命中 1 条", db)
                    .hasSize(1);
        }
    }

    @Test
    void c20_dmlWithCteAliasIsExempt() {
        // TC-01：DML 上的 WITH 也须收集 CTE 名（WITH 挂在 DML 语句根，不是 SQLSelect 上）。
        // 该语句无星号，断言 0 即为"CTE 未被误判为真实表"的反证：若漏收，UPDATE ... SET 中
        // 若出现 c.* 之类形态会被误报。此处以最直接的形态锁定收集行为。
        // 仅断言 MySQL/PG：实测 Druid 1.2.28 的 Oracle 方言把 "WITH ... UPDATE" 解析成 2 条语句
        // （首条为 SQLSelectStatement），走 parseSingleStatement 会失败，属解析器限制。
        String sql = "WITH c AS (SELECT id FROM t) UPDATE u SET x = 1 WHERE id IN (SELECT id FROM c)";
        for (DbType db : new DbType[]{DbType.mysql, DbType.postgresql}) {
            assertThat(check(rule, sql, db, warnCfg("WH002")))
                    .as("方言 %s 下带 WITH 的 DML 不应产生 WH002", db)
                    .isEmpty();
        }
    }

    // ---------- C13：事故 SQL 端到端 ----------

    @Test
    void c13_incidentSqlYieldsFourViolations() {
        String sql = incidentSql();
        for (DbType db : DIALECTS) {
            List<Violation> vs = check(rule, sql, db, warnCfg("WH002"));
            assertThat(vs)
                    .as("事故 SQL 在方言 %s 下应命中 4 条（e.*/x.* 指向真实表 + 两处裸表 SELECT *）", db)
                    .hasSize(4);
        }
    }

    /** 从测试资源读取事故 SQL 夹具（真实换行，避免与 SQL 单行字面量混淆） */
    private static String incidentSql() {
        try {
            Path p = Paths.get("src/test/resources/regression/wh002-incident-cursor-exhaustion.sql");
            return new String(Files.readAllBytes(p), StandardCharsets.UTF_8).trim();
        } catch (Exception e) {
            throw new IllegalStateException("无法读取事故 SQL 夹具", e);
        }
    }
}
