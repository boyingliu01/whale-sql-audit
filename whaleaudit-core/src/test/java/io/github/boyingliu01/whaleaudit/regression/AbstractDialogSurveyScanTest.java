package io.github.boyingliu01.whaleaudit.regression;

/*
 * ═══════════════════════════════════════════════════════════════════════════
 * 【dialog-survey 实测语料 · 公共扫描基类】
 *
 * 三个 dialog-survey 语料套件（推导构造 / 运行时收割 / 后续扩充）共用同一
 * 扫描机制：全规则 WARN 口径跑语料，断言「实际命中 == 预期命中」：
 *   多判 = 潜在误报（false positive）；
 *   少判 = 预期偏差（规则未按设想命中）；
 *   解析失败 = 引擎方言盲区，必须显式声明 parseFailExpected 才允许通过，
 *   未声明的解析失败一律判失败（fail-open 放行路径的真盲区清单）。
 *
 * 子类只需提供：语料 classpath 路径、报告落盘路径、报告标题。
 * 扫描报告逐条命中矩阵 + 汇总，作为各套件的验证报告交付。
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
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;

abstract class AbstractDialogSurveyScanTest {

    private static final DbType DB_TYPE = DbType.postgresql;

    /** 语料 classpath 路径（子类提供）。 */
    protected abstract String casesResource();

    /** 扫描报告落盘路径（子类提供）。 */
    protected abstract String reportPath();

    /** 报告标题（子类提供）。 */
    protected abstract String reportTitle();

    @Test
    void scanSqlAgainstAllRules() throws IOException {
        List<ScanCase> cases = loadCases();
        assertThat(cases).as("扫描语料不得为空").isNotEmpty();

        StringBuilder report = new StringBuilder();
        report.append(reportTitle()).append('\n');
        report.append("================================================================\n\n");

        List<String> mismatches = new ArrayList<String>();
        int matched = 0;
        int blindspots = 0;

        for (ScanCase c : cases) {
            String line;
            SQLStatement stmt = parseQuietly(c.sql);
            if (stmt == null) {
                if (c.parseFailExpected) {
                    blindspots++;
                    line = verdict("BLINDSPOT(已声明)", c, "PARSE_FAIL", "-");
                } else {
                    mismatches.add(c.caseId + ": 解析失败（未声明 parseFailExpected，引擎方言盲区）: " + c.sql);
                    line = verdict("PARSE_FAIL", c, "PARSE_FAIL", "-");
                }
            } else {
                Set<String> fired = fireAllRules(stmt);
                String firedStr = fired.isEmpty() ? "(无)" : String.join(", ", fired);
                if (fired.equals(c.expectedRules)) {
                    matched++;
                    line = verdict("MATCH", c, "OK", firedStr);
                } else {
                    Set<String> extras = new LinkedHashSet<String>(fired);
                    extras.removeAll(c.expectedRules);
                    Set<String> missed = new LinkedHashSet<String>(c.expectedRules);
                    missed.removeAll(fired);
                    List<String> reasons = new ArrayList<String>();
                    if (!extras.isEmpty()) {
                        reasons.add("多判（潜在误报）: " + extras);
                    }
                    if (!missed.isEmpty()) {
                        reasons.add("少判（预期偏差）: " + missed);
                    }
                    mismatches.add(c.caseId + ": " + String.join("; ", reasons) + " | fired=" + fired
                            + " expected=" + c.expectedRules + " | " + c.sql);
                    line = verdict("MISMATCH", c, "OK", firedStr);
                }
            }
            report.append(line).append('\n');
        }

        report.append('\n')
                .append("================================================================\n")
                .append(String.format("汇总: 总计 %d | 命中一致 %d | 误报/偏差 %d | 解析盲区 %d%n",
                        cases.size(), matched, mismatches.size(), blindspots));

        String reportText = report.toString();
        System.out.println(reportText); // -@cs[RegexpSinglelineJava] test diagnostic output, prints report for manual review
        Path out = Paths.get(reportPath());
        Files.createDirectories(out.getParent());
        Files.write(out, reportText.getBytes(StandardCharsets.UTF_8));

        assertThat(mismatches)
                .as("误报/预期偏差/未声明解析盲区必须清零后才算验证通过（详见 %s）", reportPath())
                .isEmpty();
    }

    // ------------------------------------------------------------------
    // 内部实现（三个套件共用）
    // ------------------------------------------------------------------

    private static SQLStatement parseQuietly(String sql) {
        try {
            // 走 SqlParser 两段式恢复（issue #12）：DELETE...RETURNING 剥离后评估，
            // 与生产 filter 链路同一条解析入口，保证扫描口径 = 运行时口径
            return SqlParser.parseSingleStatement(sql, DB_TYPE);
        } catch (Exception e) {
            return null;
        }
    }

    /** 全规则 WARN 口径跑一遍（WH008 生产默认 off，此处同样以 WARN 显式开启验证形态识别）。 */
    private static Set<String> fireAllRules(SQLStatement stmt) {
        Set<String> fired = new TreeSet<String>();
        for (WhaleRule rule : WhaleRules.defaults()) {
            RuleConfig rc = new RuleConfig(rule.id(), ViolationLevel.WARN, false, true,
                    Collections.<String>emptySet(), Collections.<String, String>emptyMap());
            try {
                List<Violation> vs = rule.check(stmt, DB_TYPE, rc);
                if (vs != null && !vs.isEmpty()) {
                    fired.add(rule.id());
                }
            } catch (Throwable t) { // NOPMD AvoidCatchingThrowable 扫描 harness 沿用引擎 fail-open 语义，异常规则显式标注
                fired.add(rule.id() + "(EXCEPTION)");
            }
        }
        return fired;
    }

    private static String verdict(String verdict, ScanCase c, String parseStatus, String fired) {
        return String.format("[%s] %-28s | parse=%-10s | fired=%-24s | %s",
                verdict, c.caseId, parseStatus, fired, c.desc);
    }

    /** 读取语料（UTF-8，desc 含中文），按 caseId 排序保证报告稳定。 */
    private static List<ScanCase> loadCases(String resource) throws IOException {
        Properties props = new Properties();
        try (InputStream in = AbstractDialogSurveyScanTest.class.getResourceAsStream(resource)) {
            if (in == null) {
                throw new IllegalStateException("扫描语料缺失: " + resource);
            }
            // Reader 与 in 同域管理：关闭 reader 即关闭底层流，避免"包装器持有未关闭流"的形态
            try (Reader reader = new InputStreamReader(in, StandardCharsets.UTF_8)) {
                props.load(reader);
            }
        }
        Map<String, String[]> raw = new TreeMap<String, String[]>();
        for (String key : props.stringPropertyNames()) {
            if (!key.endsWith(".sql")) {
                continue;
            }
            String caseId = key.substring(0, key.length() - 4);
            String sql = props.getProperty(caseId + ".sql");
            assertThat(sql).as("%s 缺少 sql", caseId).isNotBlank();
            String expect = props.getProperty(caseId + ".expectRules", "");
            Set<String> expected = new LinkedHashSet<String>();
            for (String r : expect.split(",")) {
                String id = r.trim();
                if (!id.isEmpty()) {
                    expected.add(id);
                }
            }
            String desc = props.getProperty(caseId + ".desc", "");
            boolean parseFailExpected = Boolean.parseBoolean(props.getProperty(caseId + ".parseFailExpected", "false"));
            raw.put(caseId, new String[] {sql, String.join(",", expected), desc,
                    Boolean.toString(parseFailExpected)});
        }
        List<ScanCase> cases = new ArrayList<ScanCase>();
        for (Map.Entry<String, String[]> e : raw.entrySet()) {
            String[] v = e.getValue();
            Set<String> expected = new LinkedHashSet<String>();
            if (!v[1].isEmpty()) {
                expected.addAll(Arrays.asList(v[1].split(",")));
            }
            cases.add(new ScanCase(e.getKey(), v[0], expected, v[2], Boolean.parseBoolean(v[3])));
        }
        return cases;
    }

    private List<ScanCase> loadCases() throws IOException {
        return loadCases(casesResource());
    }

    /** 不可变扫描用例（字段顺序：sql / expectedRules / desc / parseFailExpected）。 */
    private static final class ScanCase {
        final String caseId;
        final String sql;
        final Set<String> expectedRules;
        final String desc;
        final boolean parseFailExpected;

        ScanCase(String caseId, String sql, Set<String> expectedRules, String desc, boolean parseFailExpected) {
            this.caseId = caseId;
            this.sql = sql;
            this.expectedRules = Collections.unmodifiableSet(expectedRules);
            this.desc = desc;
            this.parseFailExpected = parseFailExpected;
        }
    }
}
