package io.github.boyingliu01.whaleaudit.rules;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.SQLUtils;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.parser.ParserException;
import io.github.boyingliu01.whaleaudit.api.RuleConfig;
import io.github.boyingliu01.whaleaudit.api.Violation;
import io.github.boyingliu01.whaleaudit.api.ViolationLevel;
import io.github.boyingliu01.whaleaudit.api.WhaleRule;
import io.github.boyingliu01.whaleaudit.sql.SqlParser;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * MySQL 判定结论基线：把「MySQL 零回归」从口头约束变成机器化护栏。
 *
 * <p><b>基线从哪来</b>：不是凭印象写的期望值，而是<b>逐条实测 0.6.1.0</b>
 * （{@code main @ 1b0dba9}）的判定结果——同一批 SQL 分别喂给 0.6.1.0 与本分支的
 * 规则引擎，逐条比对命中的规则 ID 集合，完全一致才落成下表的期望值。</p>
 *
 * <p><b>为什么需要这张表</b>：本分支为 PostgreSQL 补齐了多处遍历下钻点
 * （DML 上的 WITH 子句、UPDATE 的 SET 值表达式等）。这些下钻点一旦对所有方言
 * 一并打开，就会改变 MySQL 的判定结论——实测曾出现
 * {@code WITH c AS (SELECT * FROM t) UPDATE t SET ...} 多出一条 WH002、
 * {@code SET c = (SELECT * FROM x)} 多出一条 WH002 的差异。
 * 现在这些下钻点按方言为门（只对 PG 开放），本表则负责在未来任何一次改动后
 * 把这类漂移立刻暴露出来，而不是等到运维发现「MySQL 上凭空多了告警」。</p>
 *
 * <p><b>基线的有意更新记录</b>：DR-009（2026-12-08）将「真实表的 {@code t.*}」由豁免改为违规，
 * 对齐规范 4061 §4.4，本表相应条目已同步更新并就地标注；除该条外，本表其余条目仍为 0.6.1.0 实测值。</p>
 *
 * <p><b>覆盖范围</b>：DML 基础形态、多表 UPDATE/DELETE、CTE 的全部挂载位置、
 * 8 条规则各自的触发面，以及 PG 专属语法在 MySQL 方言下的退化形态
 * （{@code ::} 类型转换、{@code ARRAY} 字面量）。</p>
 */
class MySqlBehaviourBaselineTest {

    private static final DbType MYSQL = DbType.mysql;

    /** 构造一条基线（方法名不叫 {@code case}：那是 Java 关键字）。 */
    private static Baseline baseline(String sql, String expectedRuleIds) {
        return new Baseline(sql, expectedRuleIds, false);
    }

    /** 构造一条「MySQL 方言下必须解析失败」的基线（PG 专属语法的退化形态）。 */
    private static Baseline parseFail(String sql) {
        return new Baseline(sql, "", true);
    }

    private static final List<Baseline> BASELINES = Arrays.asList(
            baseline("UPDATE orders SET status = 1", "WH001"),
                    baseline("UPDATE orders SET status = 1 WHERE id = 2", ""),
                    baseline("DELETE FROM orders", "WH001"),
                    baseline("DELETE FROM orders WHERE id = 2", ""),
                    baseline("INSERT INTO orders (id) VALUES (1)", ""),
                    baseline("UPDATE orders SET status = LOWER(name) WHERE id = 2", ""),
                    baseline("UPDATE orders SET status = 1 WHERE id = (SELECT MAX(id) FROM orders2)", ""),
                    baseline("UPDATE orders SET status = (SELECT MAX(id) FROM orders2) WHERE id = 2", ""),
                    baseline("UPDATE orders SET memo = CONCAT(a, '-', b) WHERE id = 2", ""),
                    baseline("UPDATE t1, t2 SET t1.c = t2.c WHERE t1.id = t2.id", ""),
                    baseline("UPDATE t1 JOIN t2 ON t1.id = t2.id SET t1.c = t2.c", "WH001"),
                    baseline("DELETE t1 FROM t1 JOIN t2 ON t1.id = t2.id", "WH001"),
                    baseline("DELETE t1, t2 FROM t1, t2 WHERE t1.id = t2.id", ""),
                    baseline("WITH cte AS (SELECT * FROM orders) SELECT * FROM cte", "WH002"),
                    baseline("WITH cte AS (SELECT id FROM orders) SELECT * FROM cte", "WH002"),
                    baseline("WITH cte AS (SELECT * FROM orders) UPDATE orders SET status = 1", "WH001"),
                    baseline("WITH cte AS (SELECT * FROM orders) INSERT INTO t (a) SELECT * FROM cte", "WH002"),
                    baseline("WITH cte AS (SELECT id FROM orders) INSERT INTO t (a) SELECT id FROM cte", ""),
                    baseline("WITH cte AS (SELECT * FROM orders) SELECT id FROM cte WHERE id IN (SELECT id FROM cte)", "WH002,WH007"),
                    baseline("SELECT * FROM a JOIN b ON a.id = b.id", "WH002"),
                    // DR-009（2026-12-08 规范对齐）：a.* 指向真实表 a，等价于 SELECT *。
                    // 0.6.1.0 实测值为 ""（旧口径），规范 4061 §4.4 要求列出字段名，故基线更新为 WH002。
                    baseline("SELECT a.* FROM a JOIN b ON a.id = b.id WHERE a.x = 1", "WH002"),
                    baseline("SELECT * FROM a JOIN b", "WH002,WH003"),
                    baseline("SELECT * FROM a, b", "WH002"),
                    baseline("SELECT id FROM t WHERE name LIKE '%x%'", "WH004"),
                    baseline("SELECT id FROM t WHERE name LIKE ?", ""),
                    baseline("SELECT id FROM t LIMIT 20 OFFSET 10001", "WH005"),
                    baseline("SELECT id FROM t WHERE LOWER(name) = ?", "WH006"),
                    baseline("SELECT id FROM t WHERE id IN (SELECT id FROM t2)", "WH007"),
                    baseline("SELECT id FROM t WHERE a = 1 OR b = 2", "WH008"),
                    baseline("SELECT id FROM t WHERE id = ANY (SELECT id FROM t2)", "WH007"),
                    baseline("INSERT INTO t (a) SELECT * FROM y", "WH002"),
                    baseline("INSERT INTO t (a) SELECT id FROM y WHERE LOWER(n) = 'x'", "WH006"),
                    baseline("DELETE FROM t WHERE id IN (SELECT id FROM t2)", "WH007"),
                    baseline("SELECT ARRAY[1,2,3]", ""),
                    baseline("SELECT id FROM t WHERE ts > NOW() - INTERVAL '1' DAY", ""),
                    baseline("SELECT id FROM t WHERE x = CAST(y AS CHAR)", ""),
                    parseFail("SELECT id FROM t WHERE x = ?::int"),
                    baseline("UPDATE t SET c = (SELECT id FROM x WHERE y IN (SELECT z FROM w))", "WH001"),
                    baseline("UPDATE t SET c = (SELECT * FROM x)", "WH001"),
                    baseline("UPDATE t SET c = (SELECT id FROM x) WHERE id = 1", ""),
                    baseline("UPDATE t SET c = LOWER(d) WHERE id = 1", ""),
                    baseline("INSERT INTO t (a) VALUES ((SELECT id FROM x))", ""),
                    baseline("UPDATE t SET c = 1 WHERE id IN (SELECT id FROM y)", "WH007"),
                    baseline("UPDATE t SET c = (SELECT id FROM x WHERE LOWER(n) = 'z')", "WH001"),
                    baseline("DELETE FROM t WHERE id IN (SELECT id FROM y WHERE LOWER(n) = 'z')", "WH006,WH007"),
                    baseline("UPDATE t SET c = 1 WHERE id = 2", "")
    );

    @Test
    void mysqlRuleConclusionsMatchBaseline() {
        for (Baseline baseline : BASELINES) {
            if (baseline.expectParseFail) {
                assertThatThrownBy(() -> SqlParser.parse(baseline.sql, MYSQL))
                        .as("MySQL 基线：PG 专属语法必须解析失败（退化形态）: %s", baseline.sql)
                        .isInstanceOf(ParserException.class);
                continue;
            }
            assertThat(ruleIds(baseline.sql))
                    .as("MySQL 基线判定（0.6.1.0 实测值）：%s", baseline.sql)
                    .containsExactlyInAnyOrderElementsOf(expectedIds(baseline.expectedRuleIds));
        }
    }

    /** 跑一遍 8 条内置规则，取命中的规则 ID 集合（去重、升序）。 */
    private static List<String> ruleIds(String sql) {
        SQLStatement stmt = SQLUtils.parseSingleStatement(sql, MYSQL);
        List<String> ids = new ArrayList<String>();
        for (WhaleRule rule : WhaleRules.defaults()) {
            RuleConfig cfg = new RuleConfig(rule.id(), ViolationLevel.WARN, false, true,
                    Collections.<String>emptySet(), Collections.<String, String>emptyMap());
            for (Violation violation : rule.check(stmt, MYSQL, cfg)) {
                if (!ids.contains(violation.getRuleId())) {
                    ids.add(violation.getRuleId());
                }
            }
        }
        Collections.sort(ids);
        return ids;
    }

    /** 基线里的规则 ID 是逗号分隔的字符串；空串表示不期望任何违规。 */
    private static List<String> expectedIds(String csv) {
        if (csv.isEmpty()) {
            return Collections.emptyList();
        }
        return Arrays.asList(csv.split(","));
    }

    // ---------- 内部类型（置于最后：Checkstyle InnerTypeLastCheck） ----------

    /** 一条基线：SQL 文本 + 期望命中的规则 ID（逗号分隔，空串表示无违规）。 */
    private static final class Baseline {
        private final String sql;
        private final String expectedRuleIds;
        private final boolean expectParseFail;

        Baseline(String sql, String expectedRuleIds, boolean expectParseFail) {
            this.sql = sql;
            this.expectedRuleIds = expectedRuleIds;
            this.expectParseFail = expectParseFail;
        }
    }
}
