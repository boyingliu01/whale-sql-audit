package io.github.boyingliu01.whaleaudit.regression;

/*
 * ═══════════════════════════════════════════════════════════════════════════
 * 【Druid 升级回归门禁（REQ-12 / G4：AST 节点演进防护）】
 *
 * 本测试从独立数据文件 regression/wh001-008-cases.properties 驱动全部规则
 * （WH001-WH008）跑全量正/反例断言。
 *
 * ▶ Druid 版本升级时必跑本类，任何一个用例失败即说明 AST 节点演进
 *   改变了规则判定口径（漏判/误判），必须人工复核规则实现后才能放行升级。
 *
 * 数据文件键规则化：
 *   ruleId.caseId.expect=violation|ok   （断言极性）
 *   ruleId.caseId.sql=<SQL>             （用例 SQL）
 *   ruleId.caseId.db=oracle|mysql|postgresql（可选，缺省 mysql）
 *   ruleId.caseId.whitelist=t1,t2       （可选，WH001 白名单逃生门注入）
 * ═══════════════════════════════════════════════════════════════════════════
 */

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.ast.SQLStatement;
import io.github.boyingliu01.whaleaudit.api.RuleConfig;
import io.github.boyingliu01.whaleaudit.api.Violation;
import io.github.boyingliu01.whaleaudit.api.ViolationLevel;
import io.github.boyingliu01.whaleaudit.api.WhaleRule;
import io.github.boyingliu01.whaleaudit.rules.WhaleRules;
import io.github.boyingliu01.whaleaudit.sql.SqlParser;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;

class RegressionCasesTest {

    private static final String CASES_RESOURCE = "/regression/wh001-008-cases.properties";

    private static List<Case> loadCases() {
        Properties props = loadCaseProperties();
        Map<String, List<String>> caseIdsByRule = collectCaseIds(props);
        List<Case> cases = buildCases(props, caseIdsByRule);
        assertThat(cases).as("回归用例不得为空").isNotEmpty();
        return cases;
    }

    /** 读取回归数据文件，try-with-resources 保证流关闭。 */
    private static Properties loadCaseProperties() {
        Properties props = new Properties();
        try (InputStream in = RegressionCasesTest.class.getResourceAsStream(CASES_RESOURCE)) {
            if (in == null) {
                throw new IllegalStateException("回归数据文件缺失: " + CASES_RESOURCE);
            }
            props.load(in);
        } catch (IOException e) {
            throw new IllegalStateException("回归数据文件读取失败: " + CASES_RESOURCE, e);
        }
        return props;
    }

    /** 收集 caseId（按 ruleId → caseId 分组，保持文件顺序）。 */
    private static Map<String, List<String>> collectCaseIds(Properties props) {
        Map<String, List<String>> caseIdsByRule = new LinkedHashMap<String, List<String>>();
        for (String key : props.stringPropertyNames()) {
            // 形如 WH001.v1.expect
            String[] parts = key.split("\\.");
            if (parts.length != 3 || !"expect".equals(parts[2])) {
                continue;
            }
            List<String> ids = caseIdsByRule.get(parts[0]);
            if (ids == null) {
                ids = new ArrayList<String>();
                caseIdsByRule.put(parts[0], ids);
            }
            if (!ids.contains(parts[1])) {
                ids.add(parts[1]);
            }
        }
        return caseIdsByRule;
    }

    /** 按极性/sql/db/whitelist 键构造用例对象。 */
    private static List<Case> buildCases(Properties props, Map<String, List<String>> caseIdsByRule) {
        List<Case> cases = new ArrayList<Case>();
        for (Map.Entry<String, List<String>> e : caseIdsByRule.entrySet()) {
            String ruleId = e.getKey();
            for (String caseId : e.getValue()) {
                String prefix = ruleId + "." + caseId + ".";
                String polarity = props.getProperty(prefix + "expect");
                String sql = props.getProperty(prefix + "sql");
                assertThat(polarity).as("%s%s 缺少 expect 极性", ruleId, caseId).isIn("violation", "ok");
                assertThat(sql).as("%s%s 缺少 sql", ruleId, caseId).isNotBlank();
                String db = props.getProperty(prefix + "db", "mysql");
                String wl = props.getProperty(prefix + "whitelist");
                String[] whitelist = wl == null || wl.trim().isEmpty()
                        ? new String[0] : wl.trim().split(",");
                cases.add(new Case(ruleId, caseId, sql.trim(),
                        "violation".equals(polarity), DbType.valueOf(db), whitelist));
            }
        }
        return cases;
    }

    private static RuleConfig buildRuleConfig(Case c) {
        Set<String> whitelist = new TreeSet<String>(String.CASE_INSENSITIVE_ORDER);
        whitelist.addAll(Arrays.asList(c.whitelist));
        return new RuleConfig(c.ruleId, ViolationLevel.WARN, false, true, whitelist,
                Collections.<String, String>emptyMap());
    }

    @TestFactory
    List<DynamicTest> regressionCases() {
        List<Case> cases = loadCases();
        List<DynamicTest> tests = new ArrayList<DynamicTest>();
        for (Case c : cases) {
            tests.add(DynamicTest.dynamicTest(c.ruleId + "." + c.caseId
                            + " [" + c.dbType + "] expect=" + (c.expectViolation ? "violation" : "ok"),
                    () -> {
                        WhaleRule rule = WhaleRules.byId(c.ruleId);
                        assertThat(rule).as("规则未注册: " + c.ruleId).isNotNull();
                        SQLStatement stmt = SqlParser.parseSingleStatement(c.sql, c.dbType);
                        List<Violation> violations = rule.check(stmt, c.dbType, buildRuleConfig(c));
                        if (c.expectViolation) {
                            assertThat(violations)
                                    .as("%s.%s 应判违规: %s", c.ruleId, c.caseId, c.sql)
                                    .isNotEmpty();
                        } else {
                            assertThat(violations)
                                    .as("%s.%s 应合规（不判）: %s", c.ruleId, c.caseId, c.sql)
                                    .isEmpty();
                        }
                    }));
        }
        return tests;
    }

    /** 命名内部类按规范置于类末尾。 */
    private static final class Case {
        final String ruleId;
        final String caseId;
        final String sql;
        final boolean expectViolation;
        final DbType dbType;
        final String[] whitelist;

        Case(String ruleId, String caseId, String sql, boolean expectViolation, DbType dbType, String[] whitelist) {
            this.ruleId = ruleId;
            this.caseId = caseId;
            this.sql = sql;
            this.expectViolation = expectViolation;
            this.dbType = dbType;
            this.whitelist = whitelist;
        }
    }
}
