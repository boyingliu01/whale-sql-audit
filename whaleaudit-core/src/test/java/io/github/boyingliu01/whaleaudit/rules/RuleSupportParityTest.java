package io.github.boyingliu01.whaleaudit.rules;

/*
 * ═══════════════════════════════════════════════════════════════════════════
 * 【规则判定 parity 快照门禁（sprint-20261010-19 / issue #4 的 DR-005（设计决策，见 .sprint-state/decisions.md））】
 *
 * 目的：SQLIntervalExpr 下钻（walkTailExpr 新分支）会向规则投递新的 onExpr 事件，
 * 理论上 WH004/006/008 可能新命中。本测试以 (sql, dbType) 为键的全量语料快照，
 * 保证任何判定变化都必须显式评审后才更新基线——不静默变更。
 *
 * 语料源（设计钉死）：regression/wh001-008-cases.properties 全量 + issue #4
 * 触发形态补充（分页 / INTERVAL 时间运算 / FROM t / FROM db.t）。
 *
 * digest 契约（设计钉死）：
 *   - 键 = dbType.name() + " :: " + sql，重复键 fail-fast；
 *   - violation 列表按 ruleId 排序，每条固定字段序
 *     ruleId|level|tables=..|desc=..，StringJoiner 拼接，不依赖集合遍历序；
 *   - timestamp/sqlFingerprint 不入 digest（前者非确定，后者冗余）。
 *
 * 基线再生成（仅本地，CI 禁用防误刷）：
 *   mvn test -Dtest=RuleSupportParityTest -Dparity.regenerate=true
 *   → 以当前代码行为重写基线文件。xp-gate 提交前必须先本地预验。
 *
 * INTERVAL 新命中处置：diff 中新增的违规逐条评审——合理新捕获则重生成基线
 * 并在本文件 HISTORY 注释记录理由；判定为误伤则修实现，不许改基线迁就。
 *
 * HISTORY（INTERVAL 新命中评审记录，0.3.1 首版）：
 *   - 本发布 INTERVAL 语料（ISSUE_CORPUS 7 条）零新增命中（值子表达式全为字面量，
 *     不触发 WH001~WH008 判定路径），基线即改动前行为，无需更新。—— 已评审
 *
 * HISTORY（0.3.4 阶段 B 遍历骨架修复，2026-10-20）：
 *   语料新增 16 条 CTE / RETURNING * / OFFSET-cast 用例（wh001-008-cases.properties
 *   的 *cte* / *ret* / *cast* 段），diff 全部为 MISSING baseline key，**零 STALE、零 DIFF**，
 *   即：既有语料的判定一律未变，只有新增语料带来新键。逐条评审结论：
 *   - WH002.cte1~cte6（6 条）：CTE 体内裸 SELECT *。修复前 walkQuery 只走
 *     select.getQuery()，WITH 挂在 getWithSubQuery() 上从未被访问——属 P0 静默漏判，
 *     此前"零告警"。修复后四方言一致地上报，属合理新捕获。
 *   - WH008.cte1（1 条）：CTE 体内 OR 条件，同理原为漏判。
 *   - WH002.cteok1 / WH008.cteok1 等 ok 用例：无命中，进键但 digest 为空，符合预期。
 *   - WH002.ret1/ret2（2 条）：UPDATE/INSERT 的 RETURNING *。投影在 DML 语句根上，
 *     不产生 SQLSelectQueryBlock，onQueryBlock 回调看不到；实测 Druid 可正常解析
 *     （recovered=false 且 getReturning() 返回 [*]），可检即应检。
 *   - WH005.cast1/cast2（2 条）：literalValue 原先只认裸 SQLIntegerExpr，
 *     PGTypeCastExpr / SQLCastExpr 包裹的 OFFSET 取不到值而静默放过，语义上完全等价。
 *   - "UPDATE u SET a = 1 WHERE id = 2" 等 4 条 ok 用例：实测零违规（已用探针逐个核对），
 *     进键仅因对新语料建图，不构成误报。
 *   结论：全部为合理新捕获，无一误伤，故重生成基线。—— 已评审
 *
 * HISTORY（0.3.4 E-05 WH003 方言 join 复核，2026-10-20）：
 *   语料新增 6 条（wh001-008-cases.properties 的 WH003.* 段），diff 全为
 *   MISSING baseline key，零 STALE、零 DIFF。逐条评审结论：
 *   - WH003.lateral / WH003.ontrue（2 条）：`JOIN LATERAL ... ON true` 与 `JOIN b ON true`。
 *     修复前 Druid 把 `ON true` 解析为非 null condition，被"有显式 ON"分支豁免 → 零命中。
 *     语义上 `ON true` 与无连接条件等价（优化器会退化成笛卡尔积），正是 WH003 要抓的
 *     形态。修复后正确上报 WH003，属合理新捕获。
 *   - WH003.lateral.ok1 / straight / crossapply / outerapply（4 条 ok 用例）：
 *     实测零 WH003 命中（仅 WH002 的裸 * 命中，与本规则无关）。
 *     **复核更正**：扫描报告 E-05 把 STRAIGHT_JOIN / CROSS APPLY / OUTER APPLY 的
 *     "零命中"判为漏判，这是误读——三者本就属设计 §4 的豁免口径
 *     （STRAIGHT_JOIN 是显式连接顺序提示，APPLY 无 ON 概念）。此处保留 ok 用例钉住
 *     正确行为，防止后续被误"修复"成误报。
 *   即：E-05 三项方言 join 中只有 `ON true` 是真缺陷，其余为报告误判。—— 已评审
 *
 * HISTORY（0.3.4 Walker 契约扩展 onDmlStatement，2026-10-20）：
 *   语料新增 2 条（WH001.dmcte1 / dmcteok1），diff 全为 MISSING baseline key，
 *   零 STALE、零 DIFF —— 既有语料判定一律未变。评审结论：
 *   - WH001.dmcte1：`WITH x AS (DELETE FROM t) SELECT id FROM u`。
 *     修复前 WH001 靠 root instanceof 自判，该语句根是 SELECT（DML 体在
 *     Entry.getReturningStatement() 上），WH001 完全看不到 → 零命中。
 *     这既是 CTE 下钻遗留的最后一环，也代表"任何 DML 嵌在其他语句里"的整类形态。
 *     改为 Walker.onDmlStatement 回调驱动后正确上报 WH001，属合理新捕获。
 *   - WH001.dmcteok1：`WITH x AS (DELETE FROM t WHERE id = 1)` —— 带 WHERE 不该报，
 *     实测零命中，符合预期。
 *   注：本改动是 Walker 契约的扩展（新增 no-op 默认回调），对所有规则的既有行为
 *   中性——parity 零 DIFF 即为佐证。—— 已评审
 *
 * HISTORY（PG 一等公民 M1-B LATERAL 遍历 + 恒真 ON 收口，2026-10-31）：
 *   diff 为 2 条 DIFF key，均为 LATERAL 语料，零 STALE、零 MISSING。逐条评审结论：
 *   - "SELECT * FROM a JOIN LATERAL (SELECT * FROM b WHERE b.x = a.x) s ON true"
 *     baseline=WH002+WH003 → current=WH002+WH002。两处变化都是本次改动的目的：
 *     ① 恒真 ON 收口（AC-003）：`ON true` 在与 LATERAL 同形时属占位写法（子查询自身
 *        在 WHERE 里引用外层列），不再是"缺连接条件"，故 WH003 命中消失；
 *     ② LATERAL 子查询下钻（AC-004）：LATERAL 表源的 expr 是 SQLMethodInvokeExpr，
 *        原先不下降，内层裸 `SELECT *` 对 WH002 不可见；现在多出一次 WH002，属合理新捕获。
 *   - "SELECT * FROM a JOIN LATERAL (SELECT * FROM b) s ON (b.x = a.x)"
 *     baseline=WH002 → current=WH002+WH002。原因同 ②，WH003 本就因有真实 ON 条件而豁免。
 *   注：非 LATERAL 的 `JOIN b ON true` 仍报 WH003（WH003.ontrue 用例钉住），
 *   豁免范围刻意收窄到 LATERAL 右表同形，不放松到一切恒真条件。—— 已评审
 *
 * HISTORY（PG 一等公民 M1-C RETURNING 投影文案分家，2026-10-31）：
 *   diff 为 2 条 DIFF key（`INSERT INTO t (a) VALUES (1) RETURNING *` 与
 *   `UPDATE u SET a = 1 WHERE id = 2 RETURNING *`），零 STALE、零 MISSING——
 *   规则判定本身（命中 WH002）未变，只是告警文案由「SELECT 列表存在裸 *」改为
 *   「RETURNING 列表存在裸 *」。逐条评审结论：
 *   - 命中与否未变：两条语料的 RETURNING 投影一直是裸 `*`，此前即报 WH002。
 *   - 文案必须分家：RETURNING 的投影不在 SELECT 列表里，沿用 SELECT 文案会让运维
 *     去找一条根本不存在的 SELECT 列表（这两条 SQL 里没有 SELECT）。
 *   - SELECT 列表侧文案一字未改（MySQL 金样 rule-behavior-golden.txt 仍逐字匹配），
 *     故既有语料的 digest 不受影响，仅这 2 条 RETURNING 语料的 desc 变化。
 *   结论：属合理的新捕获（文案归位），非误伤，故重生成基线。—— 已评审
 *
 * HISTORY（WH002 规范对齐 DR-009 / 4061 §4.19 正例纠正，2026-12-08）：
 *   diff 为 3 条 DIFF + 1 条 MISSING + 1 条 STALE，**全部来自两处有意的口径变更**，
 *   无一条是意外漂移。逐条评审结论：
 *   - mysql `SELECT t.* FROM t` / `SELECT a.*, b.* FROM a JOIN b ON a.id = b.id`
 *     （DIFF，新增 WH002×1 与 ×2）：DR-009——限定星号 owner 指向**真实表**时等价于
 *     SELECT *，规范 4061 §4.4 要求「即使需要查询表中的所有列时，也需列出所有的字段名」。
 *     旧口径一律豁免 t.*,属漏判。属合理新捕获。
 *   - oracle `SELECT * FROM (SELECT tmp.*, ROWNUM rn FROM (...) tmp WHERE ROWNUM <= 10020) WHERE rn > 10001`
 *     与占位符变体（DIFF，WH002 由有变无）：规范 4061 §4.4 Note「如果有子查询，而且子查询
 *     有列名的，可以使用 select *」，§4.19 分页正例即此形态。外层裸 * 的 FROM 是子查询且
 *     该子查询投影为 `tmp.*`（有列名）⇒ 应豁免。旧口径误报，**这是规范正例纠正，不是漏报**。
 *     WH005 的深分页命中未受任何影响（仍报 offset=10001）。
 *   - oracle `SELECT t.* FROM t WHERE ROWNUM <= 10`（MISSING→语料已改为 violation 形态）：
 *     同一 DR-009 口径在 Oracle 方言下的等价条目，随语料更新而换键。
 *   - **未受影响**：其余全部语料（含 CTE / RETURNING / INTERVAL / 各规则的触发面）
 *     digest 逐字节不变，说明本次改动只触达星号投影判定，没有波及其它规则的遍历。
 *   结论：两处变更均对齐规范原文、可逐条追溯，非误伤，故重生成基线。—— 已评审
 *
 * 语料不变式：同一 (sql, dbType) 键不得重复（为多条规则复用同一 SQL 属合法场景，
 * 但会触发本测试 fail-fast——此时请合并为一条语料或改用不同 dbType 变体）。
 * ═══════════════════════════════════════════════════════════════════════════
 */

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.SQLUtils;
import com.alibaba.druid.sql.ast.SQLStatement;
import io.github.boyingliu01.whaleaudit.api.RuleConfig;
import io.github.boyingliu01.whaleaudit.api.Violation;
import io.github.boyingliu01.whaleaudit.api.ViolationLevel;
import io.github.boyingliu01.whaleaudit.api.WhaleRule;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.StringJoiner;
import java.util.TreeMap;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

class RuleSupportParityTest {

    private static final String CASES_RESOURCE = "/regression/wh001-008-cases.properties";
    private static final String BASELINE_RESOURCE = "/regression/rule-parity-baseline.properties";
    private static final Path BASELINE_PATH =
            Paths.get("src/test/resources/regression/rule-parity-baseline.properties");
    private static final String REGENERATE_PROPERTY = "parity.regenerate";

    /** issue #4 触发形态补充语料（{sql, dbType} 对）。 */
    private static final Object[][] ISSUE_CORPUS = {
            {"SELECT * FROM user ORDER BY id LIMIT 20 OFFSET 10", DbType.mysql},
            {"SELECT * FROM t WHERE created_at > NOW() - INTERVAL 7 DAY", DbType.mysql},
            {"SELECT DATE_ADD(NOW(), INTERVAL 1 DAY) FROM t", DbType.mysql},
            {"SELECT * FROM t WHERE c BETWEEN DATE_SUB(NOW(), INTERVAL 30 DAY) AND NOW()", DbType.mysql},
            {"UPDATE t SET a = 1 WHERE created < NOW() - INTERVAL 1 HOUR", DbType.mysql},
            {"SELECT * FROM db.t WHERE x = 1", DbType.mysql},
            {"DELETE FROM t WHERE id IN (SELECT id FROM u) AND updated > NOW() - INTERVAL 2 DAY", DbType.mysql},
    };

    @Test
    void violationDigestMatchesBaseline() throws Exception {
        TreeMap<String, String> current = buildCurrentDigests(); // NOPMD LooseCoupling TreeMap 有意为之，保证摘要生成顺序确定

        if (Boolean.getBoolean(REGENERATE_PROPERTY)) {
            requireLocalEnvironment();
            writeBaseline(current);
            return;
        }

        Properties baseline = loadBaseline();
        List<String> diffs = new ArrayList<String>();
        collectKeyDiffs(current, baseline, diffs);
        collectStaleKeys(current, baseline, diffs);
        if (!diffs.isEmpty()) {
            fail("规则判定与 parity 基线不一致（" + diffs.size() + " 条）。\n"
                    + "含 INTERVAL 语料的新命中须逐条评审：合理新捕获 → 重生成基线"
                    + "（-Dparity.regenerate=true，仅本地）并在本类 HISTORY 注释记录理由；"
                    + "误伤 → 修实现。\n\n" + String.join("\n\n", diffs));
        }
    }

    /** MISSING / DIFF：当前语料相对基线的每个键比对（从 violationDigestMatchesBaseline 拆出）。 */
    private static void collectKeyDiffs(TreeMap<String, String> current, Properties baseline, List<String> diffs) {
        for (Map.Entry<String, String> e : current.entrySet()) {
            String expected = baseline.getProperty(e.getKey());
            if (expected == null) {
                diffs.add("MISSING baseline key: " + e.getKey());
            } else if (!expected.equals(e.getValue())) {
                diffs.add("DIFF key: " + e.getKey() + "\n  baseline=" + expected + "\n  current =" + e.getValue());
            }
        }
    }

    /** STALE：基线里有、当前语料已不存在的键（语料被删或改名）。 */
    private static void collectStaleKeys(TreeMap<String, String> current, Properties baseline, List<String> diffs) {
        for (Object staleKey : baseline.keySet()) {
            if (!current.containsKey(staleKey)) {
                diffs.add("STALE baseline key (语料已删除?): " + staleKey);
            }
        }
    }

    /** 全量语料 → (sql, dbType) → digest。重复键 fail-fast（设计钉死）。 */
    private static TreeMap<String, String> buildCurrentDigests() { // NOPMD LooseCoupling TreeMap 有意为之，保证摘要生成顺序确定
        TreeMap<String, String> digests = new TreeMap<String, String>(); // NOPMD LooseCoupling TreeMap 有意为之，保证摘要生成顺序确定
        for (Object[] issueCase : ISSUE_CORPUS) {
            putDigest(digests, (DbType) issueCase[1], ((String) issueCase[0]).trim());
        }
        for (Case c : loadRegressionCases()) {
            putDigest(digests, c.dbType, c.sql);
        }
        return digests;
    }

    private static void putDigest(TreeMap<String, String> digests, DbType dbType, String sql) { // NOPMD LooseCoupling TreeMap 有意为之，保证摘要生成顺序确定
        String key = dbType.name() + " :: " + sql;
        String prev = digests.put(key, digestFor(sql, dbType));
        if (prev != null) {
            throw new AssertionError("parity 语料键重复（fail-fast）: " + key);
        }
    }

    /** 单条 SQL 跑全部内置规则（每规则独立 parse，防 AST 复用串味），产出确定性 digest。 */
    private static String digestFor(String sql, DbType dbType) {
        StringJoiner joined = new StringJoiner(";");
        List<String> parts = new ArrayList<String>();
        for (WhaleRule rule : WhaleRules.defaults()) {
            SQLStatement stmt = SQLUtils.parseSingleStatement(sql, dbType);
            RuleConfig config = new RuleConfig(rule.id(), ViolationLevel.WARN, false, true,
                    new TreeSet<String>(String.CASE_INSENSITIVE_ORDER),
                    Collections.<String, String>emptyMap());
            for (Violation v : rule.check(stmt, dbType, config)) {
                // 固定字段序；timestamp/sqlFingerprint 不入 digest
                parts.add(v.getRuleId() + "|" + v.getLevel()
                        + "|tables=" + sortedTables(v)
                        + "|desc=" + v.getViolationDesc());
            }
        }
        // ruleId 排序（设计钉死：不依赖规则遍历序/集合遍历序）
        Collections.sort(parts);
        for (String p : parts) {
            joined.add(p);
        }
        return joined.toString();
    }

    private static String sortedTables(Violation v) {
        List<String> tables = v.getTables();
        if (tables == null || tables.isEmpty()) {
            return "";
        }
        List<String> copy = new ArrayList<String>(tables);
        Collections.sort(copy);
        return String.join(",", copy);
    }

    // ---------- 语料加载（与 RegressionCasesTest 同源的极简版） ----------


    private static List<Case> loadRegressionCases() {
        Properties props = new Properties();
        try (InputStream in = RuleSupportParityTest.class.getResourceAsStream(CASES_RESOURCE)) {
            if (in == null) {
                throw new IllegalStateException("回归数据文件缺失: " + CASES_RESOURCE);
            }
            props.load(in);
        } catch (IOException e) {
            throw new IllegalStateException("回归数据文件读取失败: " + CASES_RESOURCE, e);
        }
        List<Case> cases = new ArrayList<Case>();
        for (String key : props.stringPropertyNames()) {
            if (!key.endsWith(".sql")) {
                continue;
            }
            String prefix = key.substring(0, key.length() - ".sql".length());
            String db = props.getProperty(prefix + ".db", "mysql");
            cases.add(new Case(props.getProperty(key).trim(), DbType.valueOf(db)));
        }
        assertThat(cases).as("回归语料不得为空").isNotEmpty();
        return cases;
    }

    // ---------- 基线 IO ----------

    private static Properties loadBaseline() {
        Properties props = new Properties();
        try (InputStream in = RuleSupportParityTest.class.getResourceAsStream(BASELINE_RESOURCE)) {
            if (in == null) {
                throw new IllegalStateException("parity 基线缺失: " + BASELINE_RESOURCE
                        + "。请本地执行 mvn test -Dtest=RuleSupportParityTest -Dparity.regenerate=true 生成"
                        + "（仅限改动前行为的首跑或经评审的行为变更）。");
            }
            props.load(in);
        } catch (IOException e) {
            throw new IllegalStateException("parity 基线读取失败: " + BASELINE_RESOURCE, e);
        }
        return props;
    }

    /**
     * CI 环境硬拒（走查 A-M2/B-M1/C-M4 收口）：regenerate 是评审后的本地显式动作，
     * 在 CI 误触发会静默重写基线使门禁恒绿——这恰是本测试要防的"静默变更"。
     */
    private static void requireLocalEnvironment() {
        for (String envKey : new String[] {"CI", "GITHUB_ACTIONS", "TF_BUILD", "BUILD_NUMBER", "JENKINS_URL", "TEAMCITY_VERSION"}) {
            if (System.getenv(envKey) != null) {
                throw new AssertionError("parity 基线再生成仅允许本地执行（检测到 CI 环境变量 " + envKey
                        + "）。基线更新必须走人工评审：本地重生成 → diff 审查 → 提交。");
            }
        }
    }

    /** 仅本地再生成用：写出按 key 排序的基线（稳定 diff），并打印条数。 */
    private static void writeBaseline(TreeMap<String, String> digests) throws IOException { // NOPMD LooseCoupling TreeMap 有意为之，保证摘要生成顺序确定
        Properties out = new Properties() {
            @Override
            public synchronized java.util.Enumeration<Object> keys() {
                return Collections.enumeration(new TreeSet<Object>(keySet()));
            }
        };
        for (Map.Entry<String, String> e : digests.entrySet()) {
            out.setProperty(e.getKey(), e.getValue());
        }
        if (BASELINE_PATH.getParent() != null) {
            Files.createDirectories(BASELINE_PATH.getParent());
        }
        // store(OutputStream) 按 ISO-8859-1 写出并把非 Latin1 字符转义为反斜杠 u 形式，
        // 与 load(InputStream) 的解码对称——中文 desc 可无损 round-trip
        try (java.io.OutputStream os = Files.newOutputStream(BASELINE_PATH)) {
            out.store(os, "rule parity baseline; regenerate locally with -Dparity.regenerate=true only");
        }
        System.out.println("[RuleSupportParityTest] baseline regenerated: " + digests.size() + " entries -> " // -@cs[RegexpSinglelineJava] test diagnostic output, prints report for manual review
                + BASELINE_PATH);
    }

    // ---------- 嵌套类型（置于类末尾以满足 InnerTypeLast；Java 前向引用无需前置声明） ----------

    private static final class Case {
        final String sql;
        final DbType dbType;

        Case(String sql, DbType dbType) {
            this.sql = sql;
            this.dbType = dbType;
        }
    }
}
