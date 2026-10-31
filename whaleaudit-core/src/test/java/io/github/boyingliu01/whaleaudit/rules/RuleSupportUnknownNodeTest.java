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
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;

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
    @SuppressFBWarnings(value = "SIC_INNER_SHOULD_BE_STATIC_ANON", justification = "匿名类捕获外部实例状态，改静态会破坏封装")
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
    @SuppressFBWarnings(value = "SIC_INNER_SHOULD_BE_STATIC_ANON", justification = "匿名类捕获外部实例状态，改静态会破坏封装")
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
    @SuppressFBWarnings(value = "SIC_INNER_SHOULD_BE_STATIC_ANON", justification = "匿名类捕获外部实例状态，改静态会破坏封装")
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
    @SuppressFBWarnings(value = "SIC_INNER_SHOULD_BE_STATIC_ANON", justification = "匿名类捕获外部实例状态，改静态会破坏封装")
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
    @SuppressFBWarnings(value = "SIC_INNER_SHOULD_BE_STATIC_ANON", justification = "匿名类捕获外部实例状态，改静态会破坏封装")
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
    @SuppressFBWarnings(value = "SIC_INNER_SHOULD_BE_STATIC_ANON", justification = "匿名类捕获外部实例状态，改静态会破坏封装")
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
    @SuppressFBWarnings(value = "SIC_INNER_SHOULD_BE_STATIC_ANON", justification = "匿名类捕获外部实例状态，改静态会破坏封装")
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
    @SuppressFBWarnings(value = "SIC_INNER_SHOULD_BE_STATIC_ANON", justification = "匿名类捕获外部实例状态，改静态会破坏封装")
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
    @SuppressFBWarnings(value = "SIC_INNER_SHOULD_BE_STATIC_ANON", justification = "匿名类捕获外部实例状态，改静态会破坏封装")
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

    // ---------- sprint-20261010-08 / issue #8：注册表扩展演示（AC-2b）+ 方言子类命中（AC-6） ----------

    @Test
    @SuppressFBWarnings(value = "SIC_INNER_SHOULD_BE_STATIC_ANON", justification = "匿名类捕获外部实例状态，改静态会破坏封装")
    void registrySinglePointRegistrationDemo() {
        // AC-2b 扩展性演示（issue #8「单点注册一行」）：
        //   ① 未注册 → 兜底计 unknown（不下降、只计数）；
        //   ② 以 DispatchRegistry.of(entry(...)) 单行注册 → 同一节点被正确分类/处置。
        // 演示节点用 SQLListExpr（javap @ 1.2.25：SQLExprImpl 具体子类，不在 expr
        // 条目锚点内、不在 KNOWN_LEAF_TYPES 白名单内，且与两者无祖先-后代关系）。
        // 2026-10-31 PG 支持（M1-B）起 SQLArrayExpr 已成为注册容器，故不再可用作"未注册"样例。
        // 等效性论证（设计 D3.3）：真实 EXPR_DISPATCH 声明块加行的路径由
        // RuleSupportDispatchStructureTest 的单行对齐断言 + DispatchRegistryInvariantTest
        // 的反 catch-all/不变量断言机械锁定（扩展 = 声明块加一行 + 如需复杂语义加一个
        // handleXxx 方法，均在 RuleSupport 单文件内）；本用例实证注册机制运行时正确性，
        // 二者合成 AC-2(b) 完整闭环。
        final List<String> reported = new ArrayList<String>();
        RuleAuditHook.setListener(new RuleAuditHook.Listener() {
            @Override
            public void onUnknownNode(String nodeType) {
                reported.add(nodeType);
            }
        });

        com.alibaba.druid.sql.ast.expr.SQLListExpr dummy = new com.alibaba.druid.sql.ast.expr.SQLListExpr();
        // 前提自检（走查 R1-A Major 修复）：演示节点「不在任何注册表锚点/已知叶子白名单内」
        // 是本用例的前提，绑定 Druid 1.2.25 类层级；显式断言使 Druid 升级改变层级时 fail-loud
        // 在前提处而非行为断言处暴露（契约演进时按需求 AC-7 注记处理，不得静默换样例）。
        for (Class<? extends com.alibaba.druid.sql.ast.SQLExpr> anchor : AstWalker.EXPR_DISPATCH.anchors()) {
            assertThat(anchor.isInstance(dummy))
                    .as("演示节点前提：SQLListExpr 不得命中任何 expr 注册条目锚点").isFalse();
        }
        for (Class<? extends SQLObject> leaf : RuleSupport.KNOWN_LEAF_TYPES) {
            assertThat(leaf.isInstance(dummy))
                    .as("演示节点前提：SQLListExpr 不得命中已知叶子白名单").isFalse();
        }
        RuleSupport.walkExpr(dummy, new RuleSupport.Walker());
        assertThat(reported).as("未注册节点应走兜底计 unknown").hasSize(1);

        // 单行注册（AC-2b 的「一行」）：锚定类型 + 处置动作
        final AtomicInteger handled = new AtomicInteger();
        DispatchRegistry<com.alibaba.druid.sql.ast.SQLExpr> extended = DispatchRegistry.of(
                new DispatchRegistry.Entry<com.alibaba.druid.sql.ast.SQLExpr>(
                        com.alibaba.druid.sql.ast.expr.SQLListExpr.class, null,
                        new DispatchRegistry.Handler<com.alibaba.druid.sql.ast.SQLExpr>() {
                            @Override
                            public void handle(com.alibaba.druid.sql.ast.SQLExpr node,
                                               RuleSupport.Walker w, RuleSupport.Walker.ExprContext ctx) {
                                handled.incrementAndGet();
                            }
                        }));

        boolean dispatched = extended.dispatch(dummy, new RuleSupport.Walker(),
                RuleSupport.Walker.ExprContext.OTHER);

        assertThat(dispatched).as("单行注册后新节点类型应被注册表命中（单点注册实证）").isTrue();
        assertThat(handled.get()).as("处置动作应被执行（handler 直调）").isEqualTo(1);
        assertThat(reported).as("直接 dispatch 不走兜底计数（对照①的兜底路径）").hasSize(1);
    }

    @Test
    @SuppressFBWarnings(value = "SIC_INNER_SHOULD_BE_STATIC_ANON", justification = "匿名类捕获外部实例状态，改静态会破坏封装")
    void oracleSelectQueryBlockHitsParentHandlerViaIsInstance() {
        // AC-6：OracleSelectQueryBlock extends SQLSelectQueryBlock（javap @ 1.2.25 实证）。
        // oracle 方言解析产出方言查询块，注册表 isInstance 语义必须命中 SQLSelectQueryBlock
        // 处置（onQueryBlock 触达 + unknown=0），不得因 getClass() 精确匹配掉出分发。
        final AtomicInteger unknownCount = new AtomicInteger();
        RuleAuditHook.setListener(new RuleAuditHook.Listener() {
            @Override
            public void onUnknownNode(String nodeType) {
                unknownCount.incrementAndGet();
            }
        });

        com.alibaba.druid.sql.ast.SQLStatement st = com.alibaba.druid.sql.SQLUtils
                .parseSingleStatement("SELECT * FROM t WHERE x = 1", com.alibaba.druid.DbType.oracle);
        com.alibaba.druid.sql.ast.statement.SQLSelectQuery query =
                ((com.alibaba.druid.sql.ast.statement.SQLSelectStatement) st).getSelect().getQuery();
        // 确认解析产出确为方言子类（前提自检，防 Druid 升级静默改变解析路径）
        assertThat(query).isInstanceOf(com.alibaba.druid.sql.dialect.oracle.ast.stmt.OracleSelectQueryBlock.class);

        final AtomicInteger queryBlocks = new AtomicInteger();
        RuleSupport.walkQueryNode(query, new RuleSupport.Walker() {
            @Override
            public void onQueryBlock(com.alibaba.druid.sql.ast.statement.SQLSelectQueryBlock block) {
                queryBlocks.incrementAndGet();
            }
        });

        assertThat(queryBlocks.get()).as("方言查询块应命中 SQLSelectQueryBlock 处置").isEqualTo(1);
        assertThat(unknownCount.get()).as("方言子类不得计 unknown").isZero();
    }

    @Test
    @SuppressFBWarnings(value = "SIC_INNER_SHOULD_BE_STATIC_ANON", justification = "匿名类捕获外部实例状态，改静态会破坏封装")
    void oracleSelectTableReferenceHitsLeafTableSourcePredicate() {
        // AC-6：OracleSelectTableReference extends SQLExprTableSource（javap @ 1.2.25 实证）。
        // FROM t（oracle 解析）产出方言表源，谓词条目（SQLExprTableSource + 标识符谓词）
        // 必须经 isInstance 命中叶表源处置：onTableSource 触达 + unknown=0。
        final AtomicInteger unknownCount = new AtomicInteger();
        RuleAuditHook.setListener(new RuleAuditHook.Listener() {
            @Override
            public void onUnknownNode(String nodeType) {
                unknownCount.incrementAndGet();
            }
        });

        com.alibaba.druid.sql.ast.SQLStatement st = com.alibaba.druid.sql.SQLUtils
                .parseSingleStatement("SELECT * FROM t WHERE x = 1", com.alibaba.druid.DbType.oracle);
        com.alibaba.druid.sql.ast.statement.SQLSelectQueryBlock block =
                (com.alibaba.druid.sql.ast.statement.SQLSelectQueryBlock)
                        ((com.alibaba.druid.sql.ast.statement.SQLSelectStatement) st).getSelect().getQuery();
        assertThat(block.getFrom())
                .isInstanceOf(com.alibaba.druid.sql.dialect.oracle.ast.stmt.OracleSelectTableReference.class);

        final AtomicInteger tableSources = new AtomicInteger();
        RuleSupport.walkTableSource(block.getFrom(), new RuleSupport.Walker() {
            @Override
            public void onTableSource(com.alibaba.druid.sql.ast.statement.SQLTableSource ts) {
                tableSources.incrementAndGet();
            }
        });

        assertThat(tableSources.get()).as("方言表源应命中叶表源谓词条目处置").isEqualTo(1);
        assertThat(unknownCount.get()).as("方言叶表源不得计 unknown").isZero();
    }
}
