package io.github.boyingliu01.whaleaudit.sql;

import com.alibaba.druid.DbType;
import io.github.boyingliu01.whaleaudit.api.RuleConfig;
import io.github.boyingliu01.whaleaudit.api.Violation;
import io.github.boyingliu01.whaleaudit.api.ViolationLevel;
import io.github.boyingliu01.whaleaudit.api.WhaleRule;
import io.github.boyingliu01.whaleaudit.rules.WhaleRules;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * SqlParser 两段式恢复测试（issue #12 闭环验证）：
 * 直接解析失败 → 剥顶层 RETURNING → 重试成功 → WH001 正常评估。
 */
class SqlParserRecoveryTest {

    private static final DbType PG = DbType.postgresql;

    /** Prisma delete 真实形态（dialog-survey 收割语料 r026 原型）：WHERE 存在，恢复后 WH001 不判 */
    @Test
    void deleteReturningWithWhereRecoversAndWh001Passes() throws Exception {
        String sql = "DELETE FROM \"public\".\"Interview\" WHERE (\"public\".\"Interview\".\"id\" = ? AND 1=1) "
                + "RETURNING \"public\".\"Interview\".\"id\", \"public\".\"Interview\".\"userId\"";

        SqlParser.ParseResult pr = SqlParser.parse(sql, PG);
        assertThat(pr.isRecovered()).as("PG DELETE...RETURNING 必须走恢复路径").isTrue();

        WhaleRule wh001 = WhaleRules.byId("WH001");
        List<Violation> vs = wh001.check(pr.getStatements().get(0), PG, warnConfig("WH001"));
        assertThat(vs).as("WHERE 存在 → 恢复后 WH001 不判").isEmpty();
    }

    /** 无 WHERE 的 DELETE...RETURNING：修复前 fail-open 漏报，修复后恢复解析并命中 WH001（盲区闭环） */
    @Test
    void deleteReturningWithoutWhereFiresWh001AfterRecovery() throws Exception {
        String sql = "DELETE FROM \"public\".\"Interview\" RETURNING \"public\".\"Interview\".\"id\"";

        SqlParser.ParseResult pr = SqlParser.parse(sql, PG);
        assertThat(pr.isRecovered()).isTrue();

        WhaleRule wh001 = WhaleRules.byId("WH001");
        List<Violation> vs = wh001.check(pr.getStatements().get(0), PG, warnConfig("WH001"));
        assertThat(vs).as("无 WHERE → 恢复后 WH001 必须命中（#12 修复前此路径 fail-open 漏报）").isNotEmpty();
    }

    /** INSERT/UPDATE 的 RETURNING Druid 原生支持：直接解析成功，不走恢复 */
    @Test
    void insertReturningParsesDirectlyWithoutRecovery() throws Exception {
        SqlParser.ParseResult pr = SqlParser.parse(
                "INSERT INTO t (a) VALUES (1) RETURNING id", PG);
        assertThat(pr.isRecovered()).isFalse();

        pr = SqlParser.parse("UPDATE t SET a = 1 WHERE id = 2 RETURNING id", PG);
        assertThat(pr.isRecovered()).isFalse();
    }

    /** 普通 SQL 不受影响：直接解析成功 */
    @Test
    void ordinarySqlUnaffected() throws Exception {
        SqlParser.ParseResult pr = SqlParser.parse("SELECT * FROM t WHERE id = ?", PG);
        assertThat(pr.isRecovered()).isFalse();
        assertThat(pr.getStatements()).hasSize(1);
    }

    /** 不可恢复的解析失败：原样外抛异常（fail-open 链路口径不变） */
    @Test
    void unrecoverableParseFailureRethrows() {
        assertThatThrownBy(() -> SqlParser.parse("BEGIN plsql_proc(1); END;", PG))
                .isInstanceOf(Exception.class);
    }

    /** 恢复路径仅 PG 启用：非 PG 方言的解析失败不进入 RETURNING 剥离，避免 MySQL 反斜杠串误剥假阳性 */
    @Test
    void recoveryOnlyForPostgresql() {
        // MySQL 不支持 RETURNING：直接解析失败；非 PG 不进入恢复路径 → 原样外抛（不恢复）
        assertThatThrownBy(() -> SqlParser.parse(
                "DELETE FROM t WHERE id = 1 RETURNING id", DbType.mysql))
                .isInstanceOf(Exception.class);
    }

    /** parseSingleStatement：多语句仍抛 IllegalArgumentException */
    @Test
    void parseSingleStatementRejectsMulti() {
        assertThatThrownBy(() -> SqlParser.parseSingleStatement("SELECT 1; SELECT 2", PG))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static RuleConfig warnConfig(String ruleId) {
        return new RuleConfig(ruleId, ViolationLevel.WARN, false, true,
                Collections.<String>emptySet(), Collections.<String, String>emptyMap());
    }
}
