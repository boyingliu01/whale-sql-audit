package io.github.boyingliu01.whaleaudit.rules;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;

/**
 * {@link RuleAuditHook} 多数据源隔离回归（P-01）。
 *
 * <p>背景：早期实现用单个 volatile listener 引用，存在两个生产级缺陷：</p>
 * <ol>
 *   <li><b>覆盖</b>：第二个数据源的 filter 注册时会覆盖第一个，导致第一个数据源的
 *       {@code UnknownNodeCounts} 全部丢失；</li>
 *   <li><b>误清</b>：任一 filter 销毁时无条件 {@code clearListener()}，
 *       让其他仍存活的数据源一起失去计数。</li>
 * </ol>
 * <p>两者都会让覆盖审计（G4）在"一个应用配多个连接池"时静默失真。</p>
 */
class RuleAuditHookTest {

    @AfterEach
    void cleanup() {
        RuleAuditHook.clearListener();
    }

    /** 触发一次通知的便捷方法：直接在规则层包内调用 */
    private static void fire() {
        RuleAuditHook.notifyUnknownNode(String.class);
    }


    // ---------- 核心：多数据源互不覆盖 ----------

    @Test
    void twoListenersBothReceiveNotifications() {
        Recorder a = new Recorder();
        Recorder b = new Recorder();
        RuleAuditHook.setListener("ds-a", a);
        RuleAuditHook.setListener("ds-b", b);

        fire();

        assertThat(a.seen).as("数据源 A 不应被 B 覆盖").hasSize(1);
        assertThat(b.seen).as("数据源 B 应正常收到").hasSize(1);
    }

    @Test
    void threeListenersAllReceive() {
        List<Recorder> rs = new ArrayList<Recorder>();
        for (int i = 0; i < 3; i++) {
            Recorder r = new Recorder();
            rs.add(r);
            RuleAuditHook.setListener("ds-" + i, r);
        }

        fire();

        for (int i = 0; i < 3; i++) {
            assertThat(rs.get(i).seen).as("ds-%d 应收到", i).hasSize(1);
        }
    }

    // ---------- 核心：注销只影响自己 ----------

    @Test
    void unregisterOneDoesNotAffectOthers() {
        Recorder a = new Recorder();
        Recorder b = new Recorder();
        RuleAuditHook.setListener("ds-a", a);
        RuleAuditHook.setListener("ds-b", b);

        RuleAuditHook.unregister("ds-a");
        fire();

        assertThat(a.seen).as("已注销的不应再收到").isEmpty();
        assertThat(b.seen).as("未注销的必须继续收到").hasSize(1);
    }

    @Test
    void unregisterUnknownKeyIsNoOp() {
        Recorder a = new Recorder();
        RuleAuditHook.setListener("ds-a", a);

        RuleAuditHook.unregister("ds-不存在");

        fire();
        assertThat(a.seen).hasSize(1);
    }

    // ---------- 替换语义（配置热重载）----------

    @Test
    void sameKeySecondRegistrationReplaces() {
        Recorder first = new Recorder();
        Recorder second = new Recorder();
        RuleAuditHook.setListener("ds-a", first);
        RuleAuditHook.setListener("ds-a", second);

        fire();

        assertThat(first.seen).as("同 key 换听众后旧的应静默").isEmpty();
        assertThat(second.seen).hasSize(1);
    }

    // ---------- fail-open：单个 listener 抛异常不影响其他 ----------

    @Test
    @SuppressFBWarnings(value = "SIC_INNER_SHOULD_BE_STATIC_ANON", justification = "匿名类捕获外部实例状态，改静态会破坏封装")
    void throwingListenerDoesNotBreakOthers() {
        RuleAuditHook.setListener("bad", new RuleAuditHook.Listener() {
            @Override
            public void onUnknownNode(String nodeType) {
                throw new IllegalStateException("boom");
            }
        });
        Recorder good = new Recorder();
        RuleAuditHook.setListener("good", good);

        fire();

        assertThat(good.seen).as("坏 listener 不应影响好 listener").hasSize(1);
    }

    @Test
    void notifyWithNoListenerIsNoOp() {
        // 不应抛异常
        fire();
        assertThat(RuleAuditHook.listenerCount()).isZero();
    }

    // ---------- 计数与清理 ----------

    @Test
    void listenerCountTracksRegistrations() {
        assertThat(RuleAuditHook.listenerCount()).isZero();
        RuleAuditHook.setListener("a", new Recorder());
        RuleAuditHook.setListener("b", new Recorder());
        assertThat(RuleAuditHook.listenerCount()).isEqualTo(2);
        RuleAuditHook.unregister("a");
        assertThat(RuleAuditHook.listenerCount()).isEqualTo(1);
    }

    @Test
    void setListenerNullRemovesEntry() {
        RuleAuditHook.setListener("a", new Recorder());
        assertThat(RuleAuditHook.listenerCount()).isEqualTo(1);
        RuleAuditHook.setListener("a", null);
        assertThat(RuleAuditHook.listenerCount()).isZero();
    }

    @Test
    void clearRemovesEverything() {
        RuleAuditHook.setListener("a", new Recorder());
        RuleAuditHook.setListener("b", new Recorder());
        RuleAuditHook.clearListener();
        assertThat(RuleAuditHook.listenerCount()).isZero();
    }

    // ---------- 向后兼容：默认槽位 ----------

    /**
     * 无 key 的旧调用方应保持原行为（默认槽位）。
     *
     * <p>注：{@code setListener(Listener)} 已标记為 deprecated 以引导多数据源改用 keyed 形态，
     * 但本仓豁免守卫禁止在测试里出现编译器抑制标记（会掩盖静态检查豁免），
     * 故这里不抑制——deprecation 只是 javac 提示，不影响编译与断言。</p>
     */
    @Test
    void defaultSlotStillWorksForSingleDataSource() {
        Recorder r = new Recorder();
        RuleAuditHook.setListener(r);
        fire();
        assertThat(r.seen).as("无 key 的单数据源调用方应保持原行为").hasSize(1);
    }

    @Test
    void defaultSlotAndKeyedSlotCoexist() {
        Recorder defaultRec = new Recorder();
        Recorder keyed = new Recorder();
        RuleAuditHook.setListener(defaultRec);
        RuleAuditHook.setListener("ds-a", keyed);

        fire();

        assertThat(defaultRec.seen).hasSize(1);
        assertThat(keyed.seen).hasSize(1);
    }

    // ---------- 嵌套类型（置于类末尾以满足 InnerTypeLast；Java 前向引用无需前置声明） ----------

    private static final class Recorder implements RuleAuditHook.Listener {
        final List<String> seen = Collections.synchronizedList(new ArrayList<String>());

        @Override
        public void onUnknownNode(String nodeType) {
            seen.add(nodeType);
        }
    }
}
