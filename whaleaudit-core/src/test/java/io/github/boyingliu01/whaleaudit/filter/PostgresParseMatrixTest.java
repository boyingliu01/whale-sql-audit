package io.github.boyingliu01.whaleaudit.filter;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.ast.SQLStatement;
import io.github.boyingliu01.whaleaudit.api.RuleConfig;
import io.github.boyingliu01.whaleaudit.api.ViolationLevel;
import io.github.boyingliu01.whaleaudit.api.WhaleRule;
import io.github.boyingliu01.whaleaudit.cache.NegativeCache;
import io.github.boyingliu01.whaleaudit.config.AuditConfig;
import io.github.boyingliu01.whaleaudit.metrics.AuditMetrics;
import io.github.boyingliu01.whaleaudit.rules.Whale002BareSelectStar;
import io.github.boyingliu01.whaleaudit.rules.WhaleRules;
import io.github.boyingliu01.whaleaudit.sql.SqlParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * PG 解析矩阵（AC-005）：37 例 PG 语料的解析结局逐条固化。
 *
 * <p><b>为什么放在 filter 包</b>：AC-005 要求失败例断言「不抛异常、fail-open 放行」，
 * 而 fail-open 的决策点在 {@link SqlParseStage}（包私有）。放在本包才能直接驱动
 * 解析阶段并观察计数，而不是只测 {@code SqlParser} 的抛异常行为。</p>
 *
 * <p><b>矩阵口径</b>（实测 2026-11-02，Druid 1.2.28）：
 * 31 例直接解析成功；1 例经 RETURNING 剥离恢复；5 例解析失败（已知盲区）。
 * 盲区 6 例（含恢复那 1 例）全部 fail-open 放行，不得把异常抛给 Filter 调用方。</p>
 *
 * <p><b>与 1.2.25 的差异</b>：数组切片（{@code arr[1:2]}）在 1.2.25 解析失败，
 * 1.2.28 已可解析，因此该行从盲区移入成功清单。矩阵中的其余形态在本次升级中
 * 结论不变；{@code FETCH FIRST} 缺 {@code ONLY}、{@code UPDATE ONLY} 等仍是盲区。</p>
 *
 * <p><b>与需求 §3.1 的一处差异</b>：需求把「FETCH FIRST」列为可解析，实测
 * Druid 1.2.25 要求 {@code FETCH FIRST n ROWS ONLY}——缺 {@code ONLY} 解析失败。
 * 矩阵的 FETCH 槽位因此取 {@code OFFSET … ROWS FETCH NEXT … ONLY} 形态，
 * 缺 {@code ONLY} 的形态由 {@link #fetchFirstWithoutOnlyIsBlindSpot()} 单独固化。</p>
 */
class PostgresParseMatrixTest {

    private static final DbType PG = DbType.postgresql;

    /** 31 例：PG 常见语法，Druid 1.2.28 可直接解析。 */
    private static final List<Row> PARSED_ROWS = Collections.unmodifiableList(Arrays.asList(
            new Row("update-from", "UPDATE t SET a = s.b FROM s WHERE s.id = t.id", Outcome.PARSED),
            new Row("update-from-subquery", "UPDATE t SET a = q.b FROM (SELECT b FROM s) q WHERE q.id = t.id", Outcome.PARSED),
            new Row("delete-using", "DELETE FROM t USING s WHERE s.id = t.id", Outcome.PARSED),
            new Row("delete-using-subquery", "DELETE FROM t USING (SELECT id FROM s) q WHERE q.id = t.id", Outcome.PARSED),
            new Row("insert-on-conflict-update", "INSERT INTO t(id, v) VALUES (1, 'a') ON CONFLICT (id) DO UPDATE SET v = EXCLUDED.v", Outcome.PARSED),
            new Row("insert-on-conflict-do-nothing", "INSERT INTO t(id, v) VALUES (1, 'a') ON CONFLICT DO NOTHING", Outcome.PARSED),
            new Row("join-lateral", "SELECT * FROM a JOIN LATERAL (SELECT id FROM b) x ON true", Outcome.PARSED),
            new Row("offset-fetch-next", "SELECT id FROM t ORDER BY id OFFSET 20000 ROWS FETCH NEXT 10 ROWS ONLY", Outcome.PARSED),
            new Row("fetch-first-only", "SELECT id FROM t ORDER BY id FETCH FIRST 5 ROWS ONLY", Outcome.PARSED),
            new Row("dollar-quote", "SELECT id FROM t WHERE name = $$abc$$", Outcome.PARSED),
            new Row("dollar-quote-tagged", "SELECT id FROM t WHERE name = $tag$abc$tag$", Outcome.PARSED),
            new Row("type-cast-json", "SELECT id FROM t WHERE data::json IS NOT NULL", Outcome.PARSED),
            new Row("json-operator", "SELECT id FROM t WHERE data->>'k' = 'v'", Outcome.PARSED),
            new Row("array-literal", "SELECT id FROM t WHERE tags = ARRAY['a','b']", Outcome.PARSED),
            new Row("ilike", "SELECT id FROM t WHERE name ILIKE 'a%'", Outcome.PARSED),
            new Row("quoted-identifier", "SELECT \"id\" FROM \"public\".\"t\"", Outcome.PARSED),
            new Row("delete-returning-star", "DELETE FROM t WHERE id = 1 RETURNING *", Outcome.PARSED),
            new Row("update-returning", "UPDATE t SET a = 1 WHERE id = 2 RETURNING id", Outcome.PARSED),
            new Row("insert-returning", "INSERT INTO t (a) VALUES (1) RETURNING id", Outcome.PARSED),
            new Row("unnest", "SELECT unnest(ARRAY[1,2])", Outcome.PARSED),
            new Row("merge", "MERGE INTO t USING s ON t.id = s.id WHEN MATCHED THEN UPDATE SET a = s.a", Outcome.PARSED),
            new Row("with-recursive", "WITH RECURSIVE x(n) AS (SELECT 1 UNION ALL SELECT n+1 FROM x WHERE n < 10) SELECT n FROM x", Outcome.PARSED),
            new Row("distinct-on", "SELECT DISTINCT ON (id) id FROM t", Outcome.PARSED),
            new Row("aggregate-filter", "SELECT count(*) FILTER (WHERE id > 1) FROM t", Outcome.PARSED),
            new Row("grouping-sets", "SELECT id, count(*) FROM t GROUP BY GROUPING SETS ((id), ())", Outcome.PARSED),
            new Row("is-distinct-from", "SELECT id FROM t WHERE a IS DISTINCT FROM b", Outcome.PARSED),
            new Row("nulls-last", "SELECT id FROM t ORDER BY id DESC NULLS LAST", Outcome.PARSED),
            new Row("limit-all", "SELECT id FROM t LIMIT ALL", Outcome.PARSED),
            new Row("insert-default-values", "INSERT INTO t DEFAULT VALUES", Outcome.PARSED),
            new Row("values-list", "VALUES (1, 'a'), (2, 'b')", Outcome.PARSED),
            new Row("array-slice", "SELECT arr[1:2] FROM t", Outcome.PARSED)));

    /**
     * 6 例已知盲区（需求 §3.1 的失败清单）：解析失败或只能靠 RETURNING 剥离恢复。
     *
     * <p>这份清单同时是文档「已知盲区」章节的唯一来源——文档必须逐条对应，
     * 因此新增一条盲区必须先改这里。</p>
     */
    private static final List<Row> BLIND_SPOT_ROWS = Collections.unmodifiableList(Arrays.asList(
            new Row("cross-join-lateral-function", "SELECT * FROM a CROSS JOIN LATERAL json_to_recordset('') AS x", Outcome.FAILED),
            new Row("cte-delete-returning", "WITH x AS (DELETE FROM t RETURNING id) SELECT * FROM x", Outcome.FAILED),
            new Row("delete-returning-columns", "DELETE FROM t WHERE id = 1 RETURNING id", Outcome.RECOVERED),
            new Row("at-time-zone", "SELECT ts AT TIME ZONE 'UTC' FROM t", Outcome.FAILED),
            new Row("between-symmetric", "SELECT id FROM t WHERE x BETWEEN SYMMETRIC 1 AND 10", Outcome.FAILED),
            new Row("update-only", "UPDATE ONLY t SET a = 1 WHERE id = 2", Outcome.FAILED)));

    static Stream<Row> matrix() {
        return Stream.concat(PARSED_ROWS.stream(), BLIND_SPOT_ROWS.stream());
    }

    static Stream<Row> blindSpots() {
        return BLIND_SPOT_ROWS.stream();
    }

    // ---------- 矩阵逐行 ----------

    @ParameterizedTest(name = "[{index}] {0}")
    @MethodSource("matrix")
    void parseOutcomeMatchesMeasuredBehavior(Row row) throws Exception {
        if (row.outcome == Outcome.FAILED) {
            assertThatThrownBy(() -> SqlParser.parse(row.sql, PG))
                    .as("%s 应解析失败（已知盲区）", row.name).isInstanceOf(Exception.class);
            return;
        }
        SqlParser.ParseResult pr = SqlParser.parse(row.sql, PG);
        assertThat(pr.getStatements()).as("%s 应解析出至少一条语句", row.name).isNotEmpty();
        assertThat(pr.isRecovered()).as("%s 的恢复标记", row.name).isEqualTo(row.outcome == Outcome.RECOVERED);
    }

    /**
     * 盲区行在解析阶段必须 fail-open 放行。
     *
     * <p>审计是旁路：解析不了就放行并计数，绝不能把异常抛给 Filter 调用方打断业务 SQL。</p>
     */
    @ParameterizedTest(name = "[{index}] {0}")
    @MethodSource("blindSpots")
    void blindSpotRowsFailOpenWithoutLeakingException(Row row) {
        AuditMetrics metrics = new AuditMetrics("pg-matrix-" + row.name);
        SqlParseStage stage = new SqlParseStage(new NegativeCache(64, 60_000L),
                new ViolationReporter(), new AtomicBoolean(false), metrics);

        SqlParseStage.ParseOutcome outcome = stage.parse(row.sql, pgAllowConfig());

        assertThat((Object) outcome.block())
                .as("%s 必须 fail-open 放行，不得把异常抛给 Filter 调用方", row.name).isNull();
        if (row.outcome == Outcome.RECOVERED) {
            assertThat(outcome.isParsed()).as("%s 剥离恢复后应可审计", row.name).isTrue();
            assertThat(metrics.getParseRecoveredCount()).as("%s 恢复计数", row.name).isEqualTo(1L);
            assertThat(metrics.getParseFailCount()).as("%s 恢复与失败互斥", row.name).isZero();
        } else {
            assertThat(outcome.isParsed()).as("%s 解析失败不应产出语句", row.name).isFalse();
            assertThat(metrics.getParseFailCount()).as("%s 失败计数", row.name).isEqualTo(1L);
            assertThat(metrics.getParseRecoveredCount()).as("%s 恢复与失败互斥", row.name).isZero();
        }
    }

    // ---------- 矩阵规模与边界 ----------

    @Test
    void matrixHasThirtyOneParsedRowsAndSixBlindSpots() {
        List<Row> rows = new ArrayList<Row>();
        matrix().forEach(rows::add);

        assertThat(rows).as("矩阵规模固定为 37 例").hasSize(37);
        assertThat(count(rows, Outcome.PARSED)).as("直接解析成功").isEqualTo(31);
        assertThat(count(rows, Outcome.RECOVERED)).as("剥离恢复").isEqualTo(1);
        assertThat(count(rows, Outcome.FAILED)).as("解析失败").isEqualTo(5);
        assertThat(BLIND_SPOT_ROWS).as("已知盲区清单（含恢复那 1 例）").hasSize(6);
    }

    /** 盲区清单与矩阵的失败行必须一一对应，防止某行被悄悄移出盲区清单。 */
    @Test
    void blindSpotRegistryMatchesNonParsedRows() {
        List<String> registry = new ArrayList<String>();
        for (Row row : BLIND_SPOT_ROWS) {
            registry.add(row.sql);
        }
        List<String> nonParsed = new ArrayList<String>();
        for (Row row : matrix().collect(Collectors.toList())) {
            if (row.outcome != Outcome.PARSED) {
                nonParsed.add(row.sql);
            }
        }
        assertThat(nonParsed).as("矩阵中非直接解析的行必须全部登记为盲区").containsExactlyInAnyOrderElementsOf(registry);
    }

    /** 边界：普通下标与数组切片在 1.2.28 都可解析（切片在 1.2.25 是盲区）。 */
    @Test
    void plainArraySubscriptAndSliceParse() throws Exception {
        assertThat(SqlParser.parse("SELECT arr[1] FROM t", PG).getStatements()).hasSize(1);
        SqlParser.ParseResult slice = SqlParser.parse("SELECT arr[1:2] FROM t", PG);
        assertThat(slice.getStatements()).hasSize(1);
        assertThat(slice.isRecovered()).isFalse();
    }

    /**
     * 1.2.28 新可解析的形态会从「解析失败 fail-open」进入规则评估路径。
     * 必须证明它们不会带来新的规则命中——否则升级本身就是一次静默的判定口径变化。
     */
    @Test
    void newlyParseableFormsDoNotAddRuleHits() throws Exception {
        assertRuleHarnessDetectsKnownViolation();
        List<String> sqls = Arrays.asList(
                "SELECT arr[1:2] FROM t",
                "DELETE FROM t /* outer /* inner */ RETURNING x */ WHERE id = 1");
        for (String sql : sqls) {
            List<SQLStatement> statements = SqlParser.parseStatements(sql, PG);
            assertThat(statements).as("形态必须真的解析出语句: %s", sql).isNotEmpty();
            for (SQLStatement stmt : statements) {
                for (WhaleRule rule : WhaleRules.defaults()) {
                    assertThat(rule.check(stmt, PG, warnCfg(rule.id())))
                            .as("%s 在 1.2.28 新可解析形态上不应新增命中: %s", rule.id(), sql)
                            .isEmpty();
                }
            }
        }
    }

    /**
     * 对照断言：同一套 warnCfg + 规则集合必须命中 {@code SELECT *} 对应的具体规则，
     * 否则上面的「无新增命中」可被该规则未进入评估路径的事实掩盖。
     */
    private static void assertRuleHarnessDetectsKnownViolation() throws Exception {
        List<String> hitIds = new ArrayList<String>();
        for (SQLStatement stmt : SqlParser.parseStatements("SELECT * FROM t", PG)) {
            for (WhaleRule rule : WhaleRules.defaults()) {
                if (!rule.check(stmt, PG, warnCfg(rule.id())).isEmpty()) {
                    hitIds.add(rule.id());
                }
            }
        }
        assertThat(hitIds).as("对照组 SELECT * 必须命中 WH002").contains(Whale002BareSelectStar.ID);
    }

    private static RuleConfig warnCfg(String ruleId) {
        return new RuleConfig(ruleId, ViolationLevel.WARN, false, true,
                Collections.<String>emptySet(), Collections.<String, String>emptyMap());
    }

    /** 边界：CTE 内的 DELETE + RETURNING * 可解析，失败的只是列清单形态。 */
    @Test
    void cteDeleteReturningStarParses() throws Exception {
        SqlParser.ParseResult pr = SqlParser.parse("WITH x AS (DELETE FROM t RETURNING *) SELECT * FROM x", PG);
        assertThat(pr.getStatements()).hasSize(1);
        assertThat(pr.isRecovered()).isFalse();
    }

    /** 边界：CROSS JOIN LATERAL 的子查询形态可解析，失败的只是函数调用形态。 */
    @Test
    void crossJoinLateralSubqueryParses() throws Exception {
        SqlParser.ParseResult pr = SqlParser.parse(
                "SELECT * FROM a CROSS JOIN LATERAL (SELECT id FROM b) x ON true", PG);
        assertThat(pr.getStatements()).hasSize(1);
        assertThat(pr.isRecovered()).isFalse();
    }

    /** 边界：FETCH FIRST 缺 ONLY 是盲区（矩阵 37 例之外补充固化的一形态，1.2.28 仍如此）。 */
    @Test
    void fetchFirstWithoutOnlyIsBlindSpot() {
        assertThatThrownBy(() -> SqlParser.parse("SELECT id FROM t FETCH FIRST 5 ROWS", PG))
                .as("Druid 1.2.28 仍要求 FETCH FIRST n ROWS ONLY，缺 ONLY 解析失败")
                .isInstanceOf(Exception.class);
    }

    // ---------- 工具 ----------

    private static int count(List<Row> rows, Outcome outcome) {
        int n = 0;
        for (Row row : rows) {
            if (row.outcome == outcome) {
                n++;
            }
        }
        return n;
    }

    /** PG + fail-open 放行（dev、非 shadow、parseFailAction=ALLOW）。 */
    private static AuditConfig pgAllowConfig() {
        return new AuditConfig(true, false, AuditConfig.Env.DEV, PG,
                64, 8, 60, AuditConfig.ParseFailAction.ALLOW, 1L);
    }

    /** 矩阵的一行。 */
    static final class Row {
        final String name;
        final String sql;
        final Outcome outcome;

        Row(String name, String sql, Outcome outcome) {
            this.name = name;
            this.sql = sql;
            this.outcome = outcome;
        }

        @Override
        public String toString() {
            return name;
        }
    }

    /** 解析结局。 */
    enum Outcome {
        /** 直接解析成功。 */
        PARSED,
        /** 直接解析失败、剥离顶层 RETURNING 后重试成功。 */
        RECOVERED,
        /** 解析失败（已知盲区）。 */
        FAILED
    }
}
