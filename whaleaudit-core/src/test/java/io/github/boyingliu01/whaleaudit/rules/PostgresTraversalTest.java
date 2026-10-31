package io.github.boyingliu01.whaleaudit.rules;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.ast.SQLExpr;
import com.alibaba.druid.sql.ast.expr.SQLCharExpr;
import com.alibaba.druid.sql.ast.expr.SQLIdentifierExpr;
import com.alibaba.druid.sql.ast.expr.SQLMethodInvokeExpr;
import com.alibaba.druid.sql.ast.expr.SQLQueryExpr;
import com.alibaba.druid.sql.ast.statement.SQLExprTableSource;
import com.alibaba.druid.sql.ast.statement.SQLSelectQueryBlock;
import com.alibaba.druid.sql.ast.statement.SQLSelectStatement;
import com.alibaba.druid.sql.ast.statement.SQLTableSource;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * PG 遍历清单（M1-B / AC-004）：设计 §4.1 的每一类下钻点至少一个用例。
 *
 * <p>断言方式：用 {@link RuleSupport.Walker} 直接捕获遍历骨架实际访问到的节点
 * （表达式 + 上下文 / 表源名 / 查询块），而不是只看最终违规——违规结论可能被规则
 * 自身的口径挡住，无法证明"骨架到底走没走到"。</p>
 */
class PostgresTraversalTest extends RuleTestSupport {

    private static final DbType PG = DbType.postgresql;

    @Test
    void updateSetItemValueIsWalked() {
        Capture c = walk("UPDATE t SET a = lower(b) WHERE id = 1");
        // SET 值按 OTHER 上下文下钻（函数包裹列在此不判 WH006，但骨架必须看到它）
        assertThat(contextOfInvoke(c, "lower")).isEqualTo(RuleSupport.Walker.ExprContext.OTHER);
    }

    @Test
    void updateFromTableSourceIsWalked() {
        Capture c = walk("UPDATE t SET a = 1 FROM s WHERE s.id = t.id");
        assertThat(c.tableNames).contains("s");
    }

    @Test
    void updateFromSubQueryIsWalked() {
        Capture c = walk("UPDATE t SET a = 1 FROM (SELECT * FROM s) q WHERE q.id = t.id");
        assertThat(blockFromNames(c)).contains("s");
    }

    @Test
    void deleteUsingTableSourceIsWalked() {
        Capture c = walk("DELETE FROM t USING s WHERE s.id = t.id");
        assertThat(c.tableNames).contains("s");
    }

    @Test
    void deleteUsingSubQueryIsWalked() {
        Capture c = walk("DELETE FROM t USING (SELECT * FROM s) q WHERE q.id = t.id");
        assertThat(blockFromNames(c)).contains("s");
    }

    @Test
    void withClauseAttachedToDmlIsWalked() {
        Capture c = walk("WITH x AS (SELECT * FROM s) UPDATE t SET a = 1 FROM x WHERE x.id = t.id");
        assertThat(blockFromNames(c)).contains("s");
    }

    @Test
    void insertOnConflictSetValueIsWalkedAsOther() {
        Capture c = walk("INSERT INTO t(id) VALUES (1)"
                + " ON CONFLICT (id) DO UPDATE SET v = upper(EXCLUDED.v)");
        assertThat(contextOfInvoke(c, "upper")).isEqualTo(RuleSupport.Walker.ExprContext.OTHER);
    }

    @Test
    void insertOnConflictUpdateWhereIsWalkedAsWhere() {
        Capture c = walk("INSERT INTO t(id) VALUES (1)"
                + " ON CONFLICT (id) DO UPDATE SET v = EXCLUDED.v WHERE lower(t.v) = 'a'");
        assertThat(contextOfInvoke(c, "lower")).isEqualTo(RuleSupport.Walker.ExprContext.WHERE);
    }

    @Test
    void insertReturningExpressionIsWalked() {
        Capture c = walk("INSERT INTO t(id) VALUES (1) RETURNING id + 1");
        assertThat(c.exprs).anyMatch(e -> e instanceof SQLIdentifierExpr
                && "id".equals(((SQLIdentifierExpr) e).getName()));
    }

    @Test
    void lateralFunctionArgumentsAreWalked() {
        Capture c = walk("SELECT a.id FROM a JOIN LATERAL"
                + " (SELECT * FROM b WHERE lower(b.name) = 'x') x ON true");
        assertThat(contextOfInvoke(c, "lower")).isEqualTo(RuleSupport.Walker.ExprContext.WHERE);
        assertThat(blockFromNames(c)).contains("b");
        assertThat(c.tableNames).contains("a", "b");
    }

    @Test
    void lateralArgumentIsQueryExprShape() {
        // 形状前提：LATERAL 的参数是 SQLQueryExpr（子查询由此进入规则）
        Capture c = walk("SELECT a.id FROM a JOIN LATERAL (SELECT id FROM b) x ON true");
        assertThat(c.exprs).anyMatch(e -> e instanceof SQLQueryExpr);
    }

    @Test
    void pgTypeCastDescendsToInnerExpression() {
        Capture c = walk("SELECT id FROM t WHERE a = 'x'::text");
        assertThat(c.textLiterals()).contains("x");
    }

    @Test
    void jsonOperatorDescendsBothSides() {
        Capture c = walk("SELECT id FROM t WHERE data->>'k' = 'v'");
        assertThat(c.textLiterals()).contains("k", "v");
    }

    @Test
    void arrayLiteralElementsAreWalked() {
        Capture c = walk("SELECT id FROM t WHERE data->>'k' = ANY(ARRAY['a','b'])");
        assertThat(c.textLiterals()).contains("a", "b");
    }

    @Test
    void offsetFetchNextIsVisibleOnQueryBlock() {
        SQLSelectQueryBlock block = firstBlock("SELECT id FROM t ORDER BY id"
                + " OFFSET 20000 ROWS FETCH NEXT 10 ROWS ONLY");
        assertThat(RuleSupport.literalValue(block.getLimit().getOffset())).isEqualTo(20000L);
    }

    @Test
    void fetchFirstOnlyLeavesOffsetUnset() {
        // 实测 1.2.25：FETCH FIRST n ROWS ONLY（无 OFFSET）不产生 SQLLimit，WH005 天然不适用
        SQLSelectQueryBlock block = firstBlock("SELECT id FROM t ORDER BY id FETCH FIRST 5 ROWS ONLY");
        assertThat(block.getLimit()).isNull();
    }

    // ---------- 工具 ----------

    private static Capture walk(String sql) {
        Capture c = new Capture();
        RuleSupport.walkStatement(parse(sql, PG), c);
        return c;
    }

    private static SQLSelectQueryBlock firstBlock(String sql) {
        return (SQLSelectQueryBlock) ((SQLSelectStatement) parse(sql, PG)).getSelect().getQuery();
    }

    private static RuleSupport.Walker.ExprContext contextOfInvoke(Capture c, String methodName) {
        for (int i = 0; i < c.exprs.size(); i++) {
            SQLExpr e = c.exprs.get(i);
            if (e instanceof SQLMethodInvokeExpr
                    && methodName.equalsIgnoreCase(((SQLMethodInvokeExpr) e).getMethodName())) {
                return c.contexts.get(i);
            }
        }
        return null;
    }

    private static List<String> blockFromNames(Capture c) {
        List<String> names = new ArrayList<String>();
        for (SQLSelectQueryBlock block : c.blocks) {
            SQLTableSource from = block.getFrom();
            if (from instanceof SQLExprTableSource) {
                String name = ((SQLExprTableSource) from).getTableName();
                if (name != null) {
                    names.add(name);
                }
            }
        }
        return names;
    }

    /** 捕获遍历骨架实际访问的节点与上下文 */
    private static final class Capture extends RuleSupport.Walker {
        private final List<SQLExpr> exprs = new ArrayList<SQLExpr>();
        private final List<ExprContext> contexts = new ArrayList<ExprContext>();
        private final List<String> tableNames = new ArrayList<String>();
        private final List<SQLSelectQueryBlock> blocks = new ArrayList<SQLSelectQueryBlock>();

        /** 带 PG 方言：PG 专属下钻点（DML 上的 WITH、UPDATE 的 SET 值）按方言为门，只对 PG 开放。 */
        Capture() {
            super(PG);
        }

        @Override
        void onExpr(SQLExpr e) {
            exprs.add(e);
            contexts.add(currentExprContext());
        }

        @Override
        void onQueryBlock(SQLSelectQueryBlock block) {
            blocks.add(block);
        }

        @Override
        void onTableSource(SQLTableSource ts) {
            if (ts instanceof SQLExprTableSource) {
                String name = ((SQLExprTableSource) ts).getTableName();
                if (name != null && !name.isEmpty()) {
                    tableNames.add(name);
                }
            }
        }

        private List<String> textLiterals() {
            List<String> texts = new ArrayList<String>();
            for (SQLExpr e : exprs) {
                if (e instanceof SQLCharExpr) {
                    texts.add(((SQLCharExpr) e).getText());
                }
            }
            return texts;
        }
    }
}
