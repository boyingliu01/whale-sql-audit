package io.github.boyingliu01.whaleaudit.rules;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * whaleAudit 规则包专用的有序分发表（作用域限本包，非通用容器——硬依赖
 * {@link RuleSupport.Walker} / {@link RuleSupport.Walker.ExprContext}）。
 *
 * <p><b>first-match</b>：按注册序首个「锚定类型 isInstance（+可选附加谓词）」命中即分发，
 * 未命中返回 {@code false}，由调用方执行兜底（不下降、计 unknown——见
 * {@link RuleAuditHook}）。锚定类型匹配用 {@code isInstance} 而非 {@code getClass()}
 * 精确映射：方言子类（如 {@code OracleSelectQueryBlock extends SQLSelectQueryBlock}，
 * javap @ druid 1.2.25 实证）必须命中父类型处置。</p>
 *
 * <p><b>不变量（DispatchRegistryInvariantTest 锁定，需求 C4(b)）</b>：
 * (b-i) 每注册表条目锚定类型两两无祖先-后代关系；(b-ii) 条目锚点与已知叶子白名单
 * 交叉方向无 isAssignableFrom 关系。注册序须镜像原 instanceof 分支序（C4a，
 * 防御性保障——不变量成立时匹配本身唯一）。</p>
 *
 * <p><b>扩展路径（issue #8 单点注册）</b>：在对应 {@code *_DISPATCH} 声明块内
 * 加一行 {@code entry(...)}（复杂处置提具名 {@code handleXxx} 方法引用）；
 * 匹配为 isInstance 语义，无需触碰分发循环。</p>
 *
 * @param <N> 本表节点的公共父类型（SQLStatement / SQLSelectQuery / SQLTableSource / SQLExpr）
 */
final class DispatchRegistry<N> {



    private final List<Entry<N>> entries;

    private DispatchRegistry(List<Entry<N>> entries) {
        this.entries = entries;
    }

    /** 静态工厂：varargs 数组先克隆再包装（只读遍历，不写数组——SpotBugs/堆污染安全）。 */
    @SafeVarargs
    static <N> DispatchRegistry<N> of(Entry<N>... entries) {
        return new DispatchRegistry<N>(Collections.unmodifiableList(Arrays.asList(entries.clone())));
    }

    /** 首中即断；未命中返回 false（调用方兜底）。 */
    boolean dispatch(N node, RuleSupport.Walker w, RuleSupport.Walker.ExprContext ctx) {
        for (Entry<N> e : entries) {
            if (e.matches(node)) {
                e.handler.handle(node, w, ctx);
                return true;
            }
        }
        return false;
    }

    /** 锚定类型只读列表（包私有，供 DispatchRegistryInvariantTest 做不变量/反 catch-all 断言）。 */
    List<Class<? extends N>> anchors() {
        List<Class<? extends N>> out = new ArrayList<Class<? extends N>>(entries.size());
        for (Entry<N> e : entries) {
            out.add(e.anchor);
        }
        return Collections.unmodifiableList(out);
    }

    // ---------- 嵌套类型（置于类末尾以满足 InnerTypeLast；Java 前向引用无需前置声明） ----------

    /** 处置动作。契约：仅 expr 类条目消费 {@code ctx}；statement/query/tableSource 条目忽略 ctx。 */
    interface Handler<N> {
        void handle(N node, RuleSupport.Walker w, RuleSupport.Walker.ExprContext ctx);
    }

    /** 注册条目：锚定类型 + 可选附加谓词 + 处置动作（谓词型复合条目经 guard 表达，需求 C5）。 */
    static final class Entry<N> {
        final Class<? extends N> anchor;
        final java.util.function.Predicate<N> guard;
        final Handler<N> handler;

        Entry(Class<? extends N> anchor, java.util.function.Predicate<N> guard, Handler<N> handler) {
            this.anchor = anchor;
            this.guard = guard;
            this.handler = handler;
        }

        boolean matches(N node) {
            return anchor.isInstance(node) && (guard == null || guard.test(node));
        }
    }
}
