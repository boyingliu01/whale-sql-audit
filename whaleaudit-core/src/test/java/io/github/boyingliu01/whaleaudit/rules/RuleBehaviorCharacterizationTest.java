package io.github.boyingliu01.whaleaudit.rules;

import static org.assertj.core.api.Assertions.assertThat;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.SQLUtils;
import com.alibaba.druid.sql.ast.SQLStatement;
import io.github.boyingliu01.whaleaudit.api.RuleConfig;
import io.github.boyingliu01.whaleaudit.api.Violation;
import io.github.boyingliu01.whaleaudit.api.WhaleRule;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 规则行为基准测试（characterization / golden-master）。
 *
 * <p><b>为什么需要它</b>：WH001–WH008 八个规则类共享同一套骨架
 * （{@code nodeTypes()} 声明、{@code walkStatement} + Walker 匿名类、
 * {@code Violation.builder()...build()} 构建链）。对这些骨架做抽取重构时，
 * 各规则单测只能覆盖"想得到的"场景，无法证明<b>全部规则在全部语料上的输出</b>未漂移。</p>
 *
 * <p><b>做法</b>：对每条规则 × 每条 SQL 语料，记录
 * {@code ruleId|level|dbType|violationDesc} 的规范化输出，落成黄金快照。
 * 任何重构后必须逐字节一致。</p>
 *
 * <p><b>快照更新</b>：仅在「有意改变行为」时更新，且需在提交信息说明原因。</p>
 */
class RuleBehaviorCharacterizationTest {

    private static final String GOLDEN_RELATIVE =
            "whaleaudit-core/src/test/resources/rule-behavior-golden.txt";

    /** 语料：覆盖 8 条规则各自的命中与不命中形态、边界、以及跨规则交织。 */
    private static final String[] CORPUS = {
        // WH001：无 WHERE 的 UPDATE / DELETE
        "UPDATE t SET a = 1",
        "UPDATE t SET a = 1 WHERE id = 1",
        "DELETE FROM t",
        "DELETE FROM t WHERE id = 1",
        "UPDATE t SET a = 1 WHERE 1 = 1",
        // WH002：裸 SELECT *
        "SELECT * FROM t",
        "SELECT id FROM t",
        "SELECT * FROM t WHERE id = 1",
        "SELECT t.* FROM t",
        "SELECT * FROM t LIMIT 10",
        // WH003：缺失连接条件
        "SELECT a.id FROM a, b",
        "SELECT a.id FROM a, b WHERE a.id = b.id",
        "SELECT a.id FROM a JOIN b ON a.id = b.id",
        "SELECT a.id FROM a CROSS JOIN b",
        // WH004：LIKE 前置通配符
        "SELECT id FROM t WHERE name LIKE '%abc'",
        "SELECT id FROM t WHERE name LIKE 'abc%'",
        "SELECT id FROM t WHERE name LIKE ?",
        "SELECT id FROM t WHERE name NOT LIKE '_x'",
        "SELECT id FROM t WHERE name ILIKE '%x'",
        "SELECT id FROM t WHERE name RLIKE '%x'",
        // WH005：深分页
        "SELECT id FROM t LIMIT 10",
        "SELECT id FROM t LIMIT 10 OFFSET 100000",
        "SELECT id FROM t LIMIT 10 OFFSET 100",
        "SELECT id FROM t LIMIT 100001",
        // WH006：函数包裹列
        "SELECT id FROM t WHERE DATE(create_time) = '2026-01-01'",
        "SELECT id FROM t WHERE create_time = '2026-01-01'",
        "SELECT id FROM t WHERE UPPER(name) = 'X'",
        "SELECT id FROM t HAVING COUNT(id) > 1",
        // WH007：IN / ANY / ALL 子查询
        "SELECT id FROM t WHERE id IN (SELECT id FROM u)",
        "SELECT id FROM t WHERE id IN (1, 2, 3)",
        "SELECT id FROM t WHERE id = ANY (SELECT id FROM u)",
        "SELECT id FROM t WHERE id > ALL (SELECT id FROM u)",
        "SELECT id FROM t WHERE EXISTS (SELECT 1 FROM u)",
        // WH008：OR 条件
        "SELECT id FROM t WHERE a = 1 OR b = 2",
        "SELECT id FROM t WHERE a = 1 AND b = 2",
        "SELECT id FROM t WHERE a = 1 OR b = 2 OR c = 3",
        "SELECT id FROM t WHERE (a = 1 OR b = 2) AND c = 3",
        // 交织 / 复合形态
        "DELETE FROM t WHERE name LIKE '%x' OR id IN (SELECT id FROM u)",
        "UPDATE t SET a = 1 WHERE DATE(c) = '2026-01-01' OR b = 2",
        "SELECT * FROM a, b WHERE a.x LIKE '_y'",
        "SELECT id FROM t LIMIT 10 OFFSET 200000",
        // 边界
        "",
        "   ",
        "SELECT 1",
        "SELECT id FROM t WHERE name LIKE ''",
        "SELECT id FROM t WHERE name LIKE '%'",
        "DELETE FROM t;",
        "UPDATE t SET a = 1 WHERE id = 1;",
    };

    /** 8 条内置规则（按 ID 顺序）。 */
    private static List<WhaleRule> allRules() {
        List<WhaleRule> rules = new ArrayList<WhaleRule>();
        rules.add(new Whale001NoWhereUpdateDelete());
        rules.add(new Whale002BareSelectStar());
        rules.add(new Whale003MissingJoinCondition());
        rules.add(new Whale004LikeLeadingWildcard());
        rules.add(new Whale005DeepPagination());
        rules.add(new Whale006FunctionWrappedColumn());
        rules.add(new Whale007InAnyAllSubQuery());
        rules.add(new Whale008OrCondition());
        return rules;
    }

    @Test
    @DisplayName("全部规则在全部语料上的输出与黄金快照逐字节一致")
    void matchesGoldenSnapshot() throws IOException {
        StringBuilder sb = new StringBuilder();
        for (String sql : CORPUS) {
            sb.append("SQL : ").append(escape(sql)).append('\n');
            List<SQLStatement> stmts = parseQuietly(sql);
            for (WhaleRule rule : allRules()) {
                sb.append("  ").append(rule.id()).append(" : ");
                if (stmts.isEmpty()) {
                    sb.append("<parse-error>");
                } else {
                    sb.append(render(rule, stmts));
                }
                sb.append('\n');
            }
            sb.append('\n');
        }

        Path golden = repoRoot().resolve(GOLDEN_RELATIVE);
        assertThat(golden)
                .as("黄金快照缺失：%s（首次生成请用 -DupdateGolden=true 运行）", GOLDEN_RELATIVE)
                .exists();

        String expected = new String(Files.readAllBytes(golden), StandardCharsets.UTF_8)
                .replace("\r\n", "\n");
        String actual = sb.toString();

        if (Boolean.getBoolean("updateGolden")) {
            Files.write(golden, actual.getBytes(StandardCharsets.UTF_8));
            return;
        }

        assertThat(actual)
                .as("规则行为发生漂移！重构必须保持输出逐字节一致")
                .isEqualTo(expected);
    }

    /** 逐规则渲染：形如 {@code 2 条[WH004|warn|mysql|desc; ...]} 或 {@code 0 条}。 */
    private static String render(WhaleRule rule, List<SQLStatement> stmts) {
        RuleConfig cfg = RuleTestSupport.warnCfg(rule.id());
        List<Violation> all = new ArrayList<Violation>();
        for (SQLStatement st : stmts) {
            all.addAll(rule.check(st, DbType.mysql, cfg));
        }
        if (all.isEmpty()) {
            return "0 条";
        }
        StringBuilder sb = new StringBuilder();
        sb.append(all.size()).append(" 条[");
        for (int i = 0; i < all.size(); i++) {
            if (i > 0) {
                sb.append("; ");
            }
            Violation v = all.get(i);
            sb.append(v.getRuleId()).append('|')
                    .append(v.getLevel()).append('|')
                    .append(v.getDbType()).append('|')
                    .append(v.getViolationDesc());
        }
        sb.append(']');
        return sb.toString();
    }

    private static List<SQLStatement> parseQuietly(String sql) {
        try {
            if (sql == null || sql.trim().isEmpty()) {
                return new ArrayList<SQLStatement>();
            }
            return SQLUtils.parseStatements(sql, DbType.mysql);
        } catch (RuntimeException e) {
            return new ArrayList<SQLStatement>();
        }
    }

    private static String escape(String s) {
        if (s == null) {
            return "<null>";
        }
        return s.replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t");
    }

    private static Path repoRoot() {
        Path p = Paths.get("").toAbsolutePath();
        while (p != null) {
            if (Files.exists(p.resolve(".git"))) {
                return p;
            }
            p = p.getParent();
        }
        throw new IllegalStateException("无法定位仓库根（未找到 .git）");
    }
}
