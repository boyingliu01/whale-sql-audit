package com.hj.whaleaudit.rules;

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
}
