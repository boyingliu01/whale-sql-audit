package io.github.boyingliu01.whaleaudit.rules;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.ast.SQLStatement;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * PG 常见容器的 unknownNodes 计数（M1-B / AC-004）。
 *
 * <p>口径：known 分类 =「已登记容器」与「已知叶子」。前者下钻且不计 unknown
 * （PGTypeCastExpr / JSON 运算符 / 数组字面量 / LATERAL 表源 / RETURNING 表达式）；
 * 后者本就不需要下钻。仍未识别的容器（例如非 LATERAL 的表值函数
 * {@code FROM generate_series(...)}，Druid 解析为 {@code SQLGeneratedTableSource}）
 * 继续计 unknown——覆盖观测信号不能因为 PG 适配而失声。</p>
 */
class PostgresUnknownNodesTest extends RuleTestSupport {

    private static final DbType PG = DbType.postgresql;

    @AfterEach
    void tearDown() {
        RuleAuditHook.clearListener();
    }

    @Test
    void lateralJoinHasNoUnknownNodes() {
        // AC-003 第 9 行的 unknown 口径：LATERAL 参数正常下钻，不得计 unknown
        assertThat(unknownCount("SELECT * FROM a JOIN LATERAL"
                + " (SELECT * FROM b WHERE lower(b.name)='x') x ON true")).isZero();
    }

    @Test
    void arrayLiteralAndAnyAreKnownContainers() {
        assertThat(unknownCount("SELECT id FROM t WHERE data->>'k' = ANY(ARRAY['a','b'])")).isZero();
    }

    @Test
    void pgTypeCastIsKnownContainer() {
        assertThat(unknownCount("SELECT id FROM t WHERE a = 'x'::text AND b = 'y'::json")).isZero();
    }

    @Test
    void jsonOperatorIsKnownContainer() {
        assertThat(unknownCount("SELECT id FROM t WHERE data->>'k' = 'v' AND doc#>>'{a,b}' = 'w'")).isZero();
    }

    @Test
    void quotedIdentifiersAreKnownLeaves() {
        assertThat(unknownCount("SELECT \"name\" FROM \"t\" WHERE \"name\" = 'x'")).isZero();
    }

    @Test
    void returningExpressionsAreWalkedWithoutUnknown() {
        assertThat(unknownCount("UPDATE t SET a = 1 WHERE id = 1 RETURNING id")).isZero();
        assertThat(unknownCount("INSERT INTO t(id) VALUES (1) RETURNING id")).isZero();
    }

    @Test
    void updateFromAndDeleteUsingHaveNoUnknownNodes() {
        assertThat(unknownCount("UPDATE t SET a = 1 FROM s WHERE s.id = t.id")).isZero();
        assertThat(unknownCount("DELETE FROM t USING s WHERE s.id = t.id")).isZero();
    }

    /**
     * 精确计数（不是"大于 0"）：非 LATERAL 的表值函数解析为 {@code SQLGeneratedTableSource}，
     * 是语句里唯一的未识别容器。若未来把它纳入已知容器，本断言会显式失败并要求同步
     * 分类表与使用手册——不允许静默改变 unknown 口径。
     */
    @Test
    void nonLateralTableValuedFunctionCountIsExactlyOne() {
        assertThat(unknownCount("SELECT id FROM generate_series(1, 3) AS g WHERE id > 0")).isEqualTo(1);
    }

    // ---------- 工具 ----------

    private static long unknownCount(String sql) {
        CountingListener listener = new CountingListener();
        RuleAuditHook.setListener(listener);
        SQLStatement stmt = parse(sql, PG);
        RuleSupport.walkStatement(stmt, new RuleSupport.Walker());
        return listener.count.get();
    }

    /**
     * 计数监听器用具名静态内部类而非匿名类：匿名类捕获局部变量会被 SpotBugs 的
     * SIC_INNER_SHOULD_BE_STATIC_ANON 命中，每处都要登记豁免；用具名类消除豁免面。
     */
    private static final class CountingListener implements RuleAuditHook.Listener {

        private final AtomicInteger count = new AtomicInteger();

        @Override
        public void onUnknownNode(String nodeType) {
            count.incrementAndGet();
        }
    }
}
