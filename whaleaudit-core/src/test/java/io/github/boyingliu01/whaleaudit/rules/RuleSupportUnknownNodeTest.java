package io.github.boyingliu01.whaleaudit.rules;

import com.alibaba.druid.sql.ast.SQLObject;
import com.alibaba.druid.sql.ast.expr.SQLIdentifierExpr;
import com.alibaba.druid.sql.ast.expr.SQLIntegerExpr;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * G4 未知 AST 节点计数：RuleSupport 遍历兜底分支经 RuleAuditHook 上报，
 * 已知叶子（字面量/列引用等）不计。listener 由外层（filter）注入。
 */
class RuleSupportUnknownNodeTest {

    @AfterEach
    void tearDown() {
        RuleAuditHook.clearListener();
    }

    @Test
    void unknownContainerExprIsReported() {
        List<String> reported = new ArrayList<String>();
        RuleAuditHook.setListener(new RuleAuditHook.Listener() {
            @Override
            public void onUnknownNode(String nodeType) {
                reported.add(nodeType);
            }
        });

        // mock 一个 walkExpr 白名单分支与已知叶子白名单均不匹配的未知表达式 → 计数。
        // 注：druid 1.2.25 的 SQLAggregateExpr 继承 SQLMethodInvokeExpr（属已遍历分支），不能当未知样例。
        com.alibaba.druid.sql.ast.SQLExpr unknown = mock(com.alibaba.druid.sql.ast.SQLExpr.class);
        RuleSupport.walkExpr(unknown, new RuleSupport.Walker());

        assertThat(reported).hasSize(1);
        assertThat(reported.get(0)).contains("SQLExpr");
    }

    @Test
    void knownLeafExprIsNotReported() {
        final AtomicInteger count = new AtomicInteger();
        RuleAuditHook.setListener(new RuleAuditHook.Listener() {
            @Override
            public void onUnknownNode(String nodeType) {
                count.incrementAndGet();
            }
        });

        RuleSupport.walkExpr(new SQLIntegerExpr(1), new RuleSupport.Walker());
        RuleSupport.walkExpr(new SQLIdentifierExpr("col"), new RuleSupport.Walker());

        assertThat(count.get()).isZero();
    }

    @Test
    void unknownSelectQueryNodeIsReported() {
        List<String> reported = new ArrayList<String>();
        RuleAuditHook.setListener(new RuleAuditHook.Listener() {
            @Override
            public void onUnknownNode(String nodeType) {
                reported.add(nodeType);
            }
        });

        // mock 一个未识别的 SQLSelectQuery 实现（walkQueryNode 只识别 QueryBlock/UnionQuery）
        SQLObject unknownQuery = mock(SQLObject.class);
        RuleSupport.walkObject(unknownQuery, new RuleSupport.Walker());

        assertThat(reported).hasSize(1);
    }

    @Test
    void noListenerIsSafe() {
        // 未注册 listener 时兜底分支不抛异常
        com.alibaba.druid.sql.ast.SQLExpr unknown = mock(com.alibaba.druid.sql.ast.SQLExpr.class);
        RuleSupport.walkExpr(unknown, new RuleSupport.Walker());
    }

    @Test
    void pgBooleanExprIsKnownLeaf() {
        // M3：PG WHERE a = TRUE 的 SQLBooleanExpr 不再计 unknown（G4 信号污染）。
        // 定点遍历 WHERE 表达式子树（整句 walk 会触达表源等非表达式节点，超出本测试口径）。
        final AtomicInteger count = new AtomicInteger();
        RuleAuditHook.setListener(new RuleAuditHook.Listener() {
            @Override
            public void onUnknownNode(String nodeType) {
                count.incrementAndGet();
            }
        });

        com.alibaba.druid.sql.ast.SQLStatement st = com.alibaba.druid.sql.SQLUtils
                .parseSingleStatement("SELECT * FROM t WHERE a = TRUE", com.alibaba.druid.DbType.postgresql);
        com.alibaba.druid.sql.ast.statement.SQLSelectQueryBlock block =
                (com.alibaba.druid.sql.ast.statement.SQLSelectQueryBlock)
                        ((com.alibaba.druid.sql.ast.statement.SQLSelectStatement) st).getSelect().getQuery();
        RuleSupport.walkExpr(block.getWhere(), new RuleSupport.Walker());

        assertThat(count.get()).isZero();
    }

    @Test
    void oracleOuterExprIsKnownLeaf() {
        // M3：Oracle (+) 的 OracleOuterExpr 不再计 unknown（定点遍历 WHERE 表达式子树）
        final AtomicInteger count = new AtomicInteger();
        RuleAuditHook.setListener(new RuleAuditHook.Listener() {
            @Override
            public void onUnknownNode(String nodeType) {
                count.incrementAndGet();
            }
        });

        com.alibaba.druid.sql.ast.SQLStatement st = com.alibaba.druid.sql.SQLUtils
                .parseSingleStatement("SELECT * FROM t WHERE e.col(+) IS NOT NULL", com.alibaba.druid.DbType.oracle);
        com.alibaba.druid.sql.ast.statement.SQLSelectQueryBlock block =
                (com.alibaba.druid.sql.ast.statement.SQLSelectQueryBlock)
                        ((com.alibaba.druid.sql.ast.statement.SQLSelectStatement) st).getSelect().getQuery();
        RuleSupport.walkExpr(block.getWhere(), new RuleSupport.Walker());

        assertThat(count.get()).isZero();
    }

    // ---------- sprint-20261010-19 / issue #4：表源叶子降噪 + INTERVAL 下钻 ----------

    @Test
    void simpleExprTableSourceIsNotReported() {
        // issue #4 R1.1：FROM t / FROM db.t（SQLIdentifierExpr/SQLPropertyExpr）
        // 是已知叶表源，不再计 unknown（纯指标降噪，onTableSource 行为不变）
        final AtomicInteger count = new AtomicInteger();
        RuleAuditHook.setListener(new RuleAuditHook.Listener() {
            @Override
            public void onUnknownNode(String nodeType) {
                count.incrementAndGet();
            }
        });

        com.alibaba.druid.sql.ast.SQLStatement st = com.alibaba.druid.sql.SQLUtils
                .parseSingleStatement("SELECT * FROM t", com.alibaba.druid.DbType.mysql);
        com.alibaba.druid.sql.ast.statement.SQLSelectQueryBlock block =
                (com.alibaba.druid.sql.ast.statement.SQLSelectQueryBlock)
                        ((com.alibaba.druid.sql.ast.statement.SQLSelectStatement) st).getSelect().getQuery();

        final List<com.alibaba.druid.sql.ast.statement.SQLTableSource> seen =
                new ArrayList<com.alibaba.druid.sql.ast.statement.SQLTableSource>();
        RuleSupport.Walker walker = new RuleSupport.Walker() {
            @Override
            public void onTableSource(com.alibaba.druid.sql.ast.statement.SQLTableSource ts) {
                seen.add(ts);
            }
        };
        RuleSupport.walkTableSource(block.getFrom(), walker);

        assertThat(count.get()).as("FROM t 不应计 unknown").isZero();
        assertThat(seen).as("onTableSource 仍须把表源交给规则（行为不变）").hasSize(1);
    }

    @Test
    void qualifiedExprTableSourceIsNotReported() {
        // FROM db.t：SQLPropertyExpr 形态同样不计 unknown
        final AtomicInteger count = new AtomicInteger();
        RuleAuditHook.setListener(new RuleAuditHook.Listener() {
            @Override
            public void onUnknownNode(String nodeType) {
                count.incrementAndGet();
            }
        });

        com.alibaba.druid.sql.ast.SQLStatement st = com.alibaba.druid.sql.SQLUtils
                .parseSingleStatement("SELECT * FROM db.t WHERE x = 1", com.alibaba.druid.DbType.mysql);
        com.alibaba.druid.sql.ast.statement.SQLSelectQueryBlock block =
                (com.alibaba.druid.sql.ast.statement.SQLSelectQueryBlock)
                        ((com.alibaba.druid.sql.ast.statement.SQLSelectStatement) st).getSelect().getQuery();
        RuleSupport.walkTableSource(block.getFrom(), new RuleSupport.Walker());

        assertThat(count.get()).as("FROM db.t 不应计 unknown").isZero();
    }

    @Test
    void complexExprTableSourceStillReported() {
        // 复杂 expr 形态（非标识符/属主引用）维持 unknown 上报（覆盖观测语义）
        final List<String> reported = new ArrayList<String>();
        RuleAuditHook.setListener(new RuleAuditHook.Listener() {
            @Override
            public void onUnknownNode(String nodeType) {
                reported.add(nodeType);
            }
        });

        com.alibaba.druid.sql.ast.SQLExpr complexExpr = mock(com.alibaba.druid.sql.ast.SQLExpr.class);
        com.alibaba.druid.sql.ast.statement.SQLExprTableSource ts =
                new com.alibaba.druid.sql.ast.statement.SQLExprTableSource(complexExpr);
        RuleSupport.walkTableSource(ts, new RuleSupport.Walker());

        assertThat(reported).hasSize(1);
    }

    @Test
    void intervalExprDescendsAndIsNotReported() {
        // issue #4 R1.2：SQLIntervalExpr 合法容器——不计 unknown，
        // 值子表达式经 walkExpr 下钻，且 ExprContext 原样透传。
        // 经真实语句驱动：walkQueryNode 对 WHERE 子树以 WHERE 上下文进入，
        // INTERVAL 内部的值子表达式应继承 WHERE（而非 OTHER）
        final AtomicInteger unknownCount = new AtomicInteger();
        RuleAuditHook.setListener(new RuleAuditHook.Listener() {
            @Override
            public void onUnknownNode(String nodeType) {
                unknownCount.incrementAndGet();
            }
        });

        com.alibaba.druid.sql.ast.SQLStatement st = com.alibaba.druid.sql.SQLUtils
                .parseSingleStatement("SELECT * FROM t WHERE created_at > NOW() - INTERVAL 7 DAY",
                        com.alibaba.druid.DbType.mysql);
        com.alibaba.druid.sql.ast.statement.SQLSelectQueryBlock block =
                (com.alibaba.druid.sql.ast.statement.SQLSelectQueryBlock)
                        ((com.alibaba.druid.sql.ast.statement.SQLSelectStatement) st).getSelect().getQuery();

        final List<com.alibaba.druid.sql.ast.SQLExpr> visited =
                new ArrayList<com.alibaba.druid.sql.ast.SQLExpr>();
        final List<RuleSupport.Walker.ExprContext> contexts =
                new ArrayList<RuleSupport.Walker.ExprContext>();
        RuleSupport.walkQueryNode(block, new RuleSupport.Walker() {
            @Override
            public void onExpr(com.alibaba.druid.sql.ast.SQLExpr e) {
                visited.add(e);
                contexts.add(currentExprContext());
            }
        });

        assertThat(unknownCount.get()).as("INTERVAL 不应计 unknown").isZero();

        // 定位 INTERVAL 的值子表达式（字面量 7）：应在 WHERE 上下文中被访问
        int childIdx = -1;
        for (int i = 0; i < visited.size(); i++) {
            if (visited.get(i) instanceof SQLIntegerExpr
                    && Integer.valueOf(7).equals(((SQLIntegerExpr) visited.get(i)).getNumber())) {
                childIdx = i;
            }
        }
        assertThat(childIdx).as("INTERVAL 值子表达式应被下钻触达").isGreaterThanOrEqualTo(0);
        assertThat(contexts.get(childIdx)).as("INTERVAL 子表达式应继承 WHERE 上下文")
                .isEqualTo(RuleSupport.Walker.ExprContext.WHERE);
    }
}
