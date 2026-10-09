package io.github.boyingliu01.whaleaudit.rules;

/**
 * 规则层对外钩子：未知 AST 节点计数（G4 覆盖审计）。
 *
 * <p>rules 层零依赖约束：本类只依赖 JDK，listener 接口由外层（filter/metrics）
 * 注入；规则层只调用静态 {@link #notifyUnknownNode(Class)}，不感知 metrics。</p>
 *
 * <p>并发口径：listener 为 volatile 单引用，filter init 时注入、destroy 时清除；
 * 多数据源场景后者覆盖前者（计数器丢失可接受，观测口径）。notify 无锁，listener
 * 自身需线程安全（AuditMetrics 内部为 ConcurrentHashMap）。</p>
 */
public final class RuleAuditHook {

    private static volatile Listener listener;

    private RuleAuditHook() {
    }

    public static void setListener(Listener l) {
        listener = l;
    }

    public static void clearListener() {
        listener = null;
    }

    /** RuleSupport 兜底分支调用；listener 缺席时无操作、绝不抛异常 */
    static void notifyUnknownNode(Class<?> nodeType) {
        Listener l = listener;
        if (l != null) {
            try {
                l.onUnknownNode(nodeType == null ? "null" : nodeType.getSimpleName());
            } catch (Throwable ignored) { // NOPMD AvoidCatchingThrowable 有意的 fail-open 安全网：观测钩子绝不影响主流程
                // 观测钩子绝不影响主流程
            }
        }
    }

    /** 未知节点回调（由外层注入，如转接 AuditMetrics.onUnknownNode） */
    public interface Listener {
        void onUnknownNode(String nodeType);
    }
}
