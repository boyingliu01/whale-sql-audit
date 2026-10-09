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
}
