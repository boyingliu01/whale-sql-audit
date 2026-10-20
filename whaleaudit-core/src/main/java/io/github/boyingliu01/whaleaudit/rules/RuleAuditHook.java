package io.github.boyingliu01.whaleaudit.rules;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 规则层对外钩子：未知 AST 节点计数（G4 覆盖审计）。
 *
 * <p>rules 层零依赖约束：本类只依赖 JDK，listener 接口由外层（filter/metrics）
 * 注入；规则层只调用静态 {@link #notifyUnknownNode(Class)}，不感知 metrics。</p>
 *
 * <p><b>多数据源正确性（P-01）</b>：listener 以 {@code key} 分别登记。
 * 早期实现是单个 volatile 引用，多数据源时后注册的覆盖先注册的——第一个数据源的
 * {@code UnknownNodeCounts} 全部丢失；更严重的是任一 filter 销毁时会无条件清空
 * 全局 listener，导致**其他仍存活的数据源**也一起失去计数。这两个问题在"一个应用
 * 配多个连接池"的生产场景下会直接造成覆盖审计失真。</p>
 *
 * <p>现在：key 用数据源标识（同一个 key 重复注册视为替换，支持配置热重载），
 * {@link #unregister(Object)} 只摘除自己的那条，通知时遍历全部 listener。</p>
 *
 * <p>并发口径：注册表为 ConcurrentHashMap；notify 无锁遍历。listener 自身需线程安全
 * （AuditMetrics 内部为 ConcurrentHashMap）。单个 listener 抛异常只跳过它自己，
 * 不影响其他 listener，也绝不影响主流程。</p>
 */
public final class RuleAuditHook {

    /** 未指定 key 时的默认槽位（单数据源场景 / 测试） */
    private static final Object DEFAULT_KEY = RuleAuditHook.class.getName() + "#default";

    private static final Map<Object, Listener> LISTENERS = new ConcurrentHashMap<Object, Listener>();

    private RuleAuditHook() {
    }

    /**
     * 注册 listener（默认槽位）。
     *
     * @deprecated 多数据源场景请用 {@link #setListener(Object, Listener)} 按数据源分槽，
     *             否则与其他数据源互相覆盖。保留此重载仅为兼容单数据源调用方。
     */
    @Deprecated
    public static void setListener(Listener l) {
        setListener(DEFAULT_KEY, l);
    }

    /**
     * 按 key 注册 listener。
     *
     * @param key 数据源标识（非 null）；同一 key 重复注册为替换语义（配置热重载）
     * @param l   listener；传 null 等价于移除该 key
     */
    public static void setListener(Object key, Listener l) {
        Object k = key == null ? DEFAULT_KEY : key;
        if (l == null) {
            LISTENERS.remove(k);
        } else {
            LISTENERS.put(k, l);
        }
    }

    /**
     * 移除指定 key 的 listener。
     *
     * <p>只影响该 key，不影响其他数据源——这是修复"任一 filter 销毁导致全部数据源
     * 失去计数"的关键。</p>
     */
    public static void unregister(Object key) {
        LISTENERS.remove(key == null ? DEFAULT_KEY : key);
    }

    /**
     * 清空全部 listener（默认槽位 + 所有 key）。
     *
     * <p>仅供测试隔离与 JVM 级重置使用。生产路径请用 {@link #unregister(Object)}，
     * 否则会误伤其他仍存活的数据源。</p>
     */
    public static void clearListener() {
        LISTENERS.clear();
    }

    /** 当前已注册的 listener 数量（观测/测试用） */
    static int listenerCount() {
        return LISTENERS.size();
    }

    /** RuleSupport 兜底分支调用；listener 缺席时无操作、绝不抛异常 */
    static void notifyUnknownNode(Class<?> nodeType) {
        if (LISTENERS.isEmpty()) {
            return;
        }
        String name = nodeType == null ? "null" : nodeType.getSimpleName();
        // 快照遍历：notify 期间若有注册/注销，ConcurrentHashMap 的弱一致迭代器已足够，
        // 但这里显式拷贝，保证同一节点不会被"遍历途中新注册"的 listener 重复计数。
        List<Listener> snapshot = new ArrayList<Listener>(LISTENERS.values());
        for (Listener l : snapshot) {
            try {
                l.onUnknownNode(name);
            } catch (Throwable ignored) { // NOPMD AvoidCatchingThrowable 有意的 fail-open 安全网：观测钩子绝不影响主流程
                // 观测钩子绝不影响主流程；单个 listener 失败不波及其他 listener
            }
        }
    }

    /** 未知节点回调（由外层注入，如转接 AuditMetrics.onUnknownNode） */
    public interface Listener {
        void onUnknownNode(String nodeType);
    }
}
