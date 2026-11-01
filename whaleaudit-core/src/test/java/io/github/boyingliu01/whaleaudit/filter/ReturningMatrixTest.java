package io.github.boyingliu01.whaleaudit.filter;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.ast.SQLStatement;
import io.github.boyingliu01.whaleaudit.api.RuleConfig;
import io.github.boyingliu01.whaleaudit.api.Violation;
import io.github.boyingliu01.whaleaudit.api.ViolationLevel;
import io.github.boyingliu01.whaleaudit.api.WhaleRule;
import io.github.boyingliu01.whaleaudit.cache.NegativeCache;
import io.github.boyingliu01.whaleaudit.config.AuditConfig;
import io.github.boyingliu01.whaleaudit.metrics.AuditMetrics;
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
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * RETURNING 确定性矩阵（AC-006）：逐形态固定解析结局、计数与规则集合。
 *
 * <p><b>为什么单独固化 RETURNING</b>：它是 PG 方言里解析行为最不均匀的一块——
 * UPDATE/INSERT 的 RETURNING 直接可解析且结构化可见；DELETE 只有裸 {@code *} 能被
 * Druid 1.2.25 直接解析（其余投影形态直接解析失败，靠剥离恢复兜底）。
 * 这块一旦随 Druid 升级漂移，审计结论会静默变化，所以逐行钉死。</p>
 *
 * <p><b>断言口径</b>：精确规则集合（不做「包含某规则」的弱断言），解析失败与恢复
 * 两个结局的计数各自独立断言，任何形态都不得把异常抛到 Filter 调用方。</p>
 */
class ReturningMatrixTest {

    private static final DbType PG = DbType.postgresql;

    private static final List<Row> MATRIX = Collections.unmodifiableList(Arrays.asList(
            new Row("update-returning-star", "UPDATE t SET a = 1 WHERE id = 2 RETURNING *",
                    Outcome.PARSED, 0L, 0L, Collections.singletonList("WH002")),
            new Row("update-returning-columns", "UPDATE t SET a = 1 WHERE id = 2 RETURNING id",
                    Outcome.PARSED, 0L, 0L, Collections.<String>emptyList()),
            new Row("insert-returning-star", "INSERT INTO t (a) VALUES (1) RETURNING *",
                    Outcome.PARSED, 0L, 0L, Collections.singletonList("WH002")),
            new Row("insert-returning-columns", "INSERT INTO t (a) VALUES (1) RETURNING id",
                    Outcome.PARSED, 0L, 0L, Collections.<String>emptyList()),
            new Row("delete-returning-star", "DELETE FROM t WHERE id = 1 RETURNING *",
                    Outcome.PARSED, 0L, 0L, Collections.singletonList("WH002")),
            new Row("delete-returning-columns", "DELETE FROM t WHERE id = 1 RETURNING id",
                    Outcome.RECOVERED, 0L, 1L, Collections.<String>emptyList()),
            new Row("cte-delete-returning-columns", "WITH x AS (DELETE FROM t RETURNING id) SELECT * FROM x",
                    Outcome.FAILED, 1L, 0L, Collections.<String>emptyList())));

    static Stream<Row> matrix() {
        return MATRIX.stream();
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @MethodSource("matrix")
    void returningMatrixRowIsPinned(Row row) {
        AuditMetrics metrics = new AuditMetrics("pg-returning-" + row.name);
        SqlParseStage stage = new SqlParseStage(new NegativeCache(64, 60_000L),
                new ViolationReporter(), new AtomicBoolean(false), metrics);

        SqlParseStage.ParseOutcome outcome = stage.parse(row.sql, pgAllowConfig());

        assertThat((Object) outcome.block())
                .as("%s 不得把异常抛到 Filter 调用方", row.name).isNull();
        assertThat(metrics.getParseFailCount()).as("%s parseFail 计数", row.name).isEqualTo(row.parseFail);
        assertThat(metrics.getParseRecoveredCount()).as("%s parseRecovered 计数", row.name).isEqualTo(row.parseRecovered);

        if (row.outcome == Outcome.FAILED) {
            assertThat(outcome.isParsed()).as("%s 解析失败不应产出语句", row.name).isFalse();
            assertThat(ruleIds(outcome.statements()))
                    .as("%s 解析失败不产生任何规则结论（盲区：不审计）", row.name).isEmpty();
            return;
        }
        assertThat(outcome.isParsed()).as("%s 应产出语句", row.name).isTrue();
        assertThat(ruleIds(outcome.statements()))
                .as("%s 规则集合", row.name).containsExactlyInAnyOrderElementsOf(row.rules);
    }

    /**
     * DELETE 的 {@code RETURNING *} 告警文案必须指向 RETURNING 子句。
     *
     * <p>若沿用「SELECT 列表存在裸 *」的文案，运维看到告警会去找 SELECT 列表，
     * 而这条 SQL 里根本没有 SELECT——文案必须能指到真正的位置。</p>
     */
    @Test
    void deleteReturningStarMessagePointsAtReturningClause() {
        List<Violation> vs = checkWh002("DELETE FROM t WHERE id = 1 RETURNING *", PG);
        assertThat(vs).hasSize(1);
        assertThat(vs.get(0).getViolationDesc()).contains("RETURNING");
    }

    /**
     * MySQL 金样不变（AC-007）：裸 {@code *} 仍按原口径告警，文案仍是 SELECT 列表口径。
     *
     * <p>RETURNING 变体是新增路径，不得改动既有 SELECT 路径的判定与文案。</p>
     */
    @Test
    void mysqlBareStarKeepsGoldenMessage() {
        List<Violation> vs = checkWh002("SELECT * FROM t", DbType.mysql);
        assertThat(vs).hasSize(1);
        assertThat(vs.get(0).getViolationDesc()).contains("SELECT 列表存在裸 *");
    }

    /** MySQL 无 RETURNING 语法：解析失败且不进恢复路径（恢复仅 PG，见 SqlParserRecoveryTest）。 */
    @Test
    void mysqlReturningIsNotRecovered() {
        assertThatThrownBy(() -> SqlParser.parse("DELETE FROM t WHERE id = 1 RETURNING id", DbType.mysql))
                .as("MySQL 不支持 RETURNING，解析失败且不得进入 PG 专属恢复路径")
                .isInstanceOf(Exception.class);
    }

    /** 多语句由单语句入口拒绝（采集侧另行拒绝属 AC-011，M2 范围）。 */
    @Test
    void multiStatementIsRejectedBySingleStatementEntryPoint() throws Exception {
        SqlParser.ParseResult pr = SqlParser.parse("SELECT id FROM t; SELECT id FROM u", PG);
        assertThat(pr.getStatements()).as("解析层允许多语句").hasSize(2);
        assertThatThrownBy(() -> SqlParser.parseSingleStatement("SELECT id FROM t; SELECT id FROM u", PG))
                .as("单语句入口必须拒绝多语句").isInstanceOf(IllegalArgumentException.class);
    }

    // ---------- 工具 ----------

    private static List<Violation> checkWh002(String sql, DbType db) {
        WhaleRule rule = WhaleRules.byId("WH002");
        return rule.check(parseSingle(sql, db), db, warnCfg("WH002"));
    }

    private static SQLStatement parseSingle(String sql, DbType db) {
        try {
            return SqlParser.parseSingleStatement(sql, db);
        } catch (Exception e) {
            throw new AssertionError("解析失败: " + sql, e);
        }
    }

    /** 全部内置规则在给定语句上的违规规则 ID（语句为 null 时返回空集）。 */
    private static List<String> ruleIds(List<SQLStatement> statements) {
        List<String> ids = new ArrayList<String>();
        if (statements == null) {
            return ids;
        }
        for (SQLStatement stmt : statements) {
            for (WhaleRule rule : WhaleRules.defaults()) {
                for (Violation v : rule.check(stmt, PG, warnCfg(rule.id()))) {
                    ids.add(v.getRuleId());
                }
            }
        }
        return ids;
    }

    private static RuleConfig warnCfg(String ruleId) {
        return new RuleConfig(ruleId, ViolationLevel.WARN, false, true,
                Collections.<String>emptySet(), Collections.<String, String>emptyMap());
    }

    /** PG + fail-open 放行（dev、非 shadow、parseFailAction=ALLOW）。 */
    private static AuditConfig pgAllowConfig() {
        return new AuditConfig(true, false, AuditConfig.Env.DEV, PG,
                64, 8, 60, AuditConfig.ParseFailAction.ALLOW, 1L);
    }

    /** RETURNING 矩阵的一行。 */
    static final class Row {
        final String name;
        final String sql;
        final Outcome outcome;
        final long parseFail;
        final long parseRecovered;
        final List<String> rules;

        Row(String name, String sql, Outcome outcome, long parseFail, long parseRecovered, List<String> rules) {
            this.name = name;
            this.sql = sql;
            this.outcome = outcome;
            this.parseFail = parseFail;
            this.parseRecovered = parseRecovered;
            this.rules = rules;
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
