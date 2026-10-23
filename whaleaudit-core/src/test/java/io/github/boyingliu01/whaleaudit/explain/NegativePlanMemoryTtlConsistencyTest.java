package io.github.boyingliu01.whaleaudit.explain;

import io.github.boyingliu01.whaleaudit.explain.PlanTestFixtures.FakeNanoClock;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * S8 必验项：悲观记忆 TTL 与计划缓存 TTL 的一致性（设计 §5.1.1）。
 *
 * <h3>要关闭的那个「翻转窗口」</h3>
 * <p>设计承诺：「记忆 TTL(30min) &gt; 缓存 TTL(5min) ⇒ 同一份缓存计划不可能
 * 既抑制降级又允许降级」。但这条承诺<b>只在记忆 TTL 从「写入缓存时刻」起算时</b>成立。
 * 反例（本类第一个测试就是它）：</p>
 * <pre>
 *   t=0s      观测到无索引      → 记忆写入，到期 t=1800s
 *   t=1700s   再采样、写入缓存   → 缓存到期 t=2000s
 *   t=1800s   记忆到期          → 开始允许降级
 *   t=1800~2000s  同一份缓存计划：先抑制、后允许  ← 200s 翻转
 * </pre>
 * <p>{@link NegativePlanMemory#touch} 在缓存写入时把记忆时间戳对齐到该时刻，
 * 于是记忆到期 t=4700s &gt; 缓存到期 t=2000s，翻转窗口消失。</p>
 *
 * <h3>同时必须守住的另一条不变量</h3>
 * <p>{@link NegativePlanMemory#recordIndexed} <b>不得</b>刷新时间戳 ——
 * 否则「不断采样成功」就能无限延长抑制窗口。两个方法语义不同，本类分别验证。</p>
 */
@DisplayName("S8 记忆 TTL 与缓存 TTL 一致性（§5.1.1 翻转窗口）")
class NegativePlanMemoryTtlConsistencyTest { // NOPMD UseUtilityClass JUnit 测试类须可实例化且非 final

    private static final String DIGEST = "sha256:ttl-consistency";

    /** 缓存 TTL = 5 分钟，记忆 TTL = 30 分钟（设计默认关系） */
    private static ExplainConfig config() {
        return ExplainConfig.builder()
                .enabled(true)
                .cacheTtlSeconds(300)              // 5min
                .negativeMemoryTtlSeconds(1800)    // 30min
                .build();
    }

    private static void advanceSeconds(FakeNanoClock clock, long seconds) {
        clock.advanceMillis(TimeUnit.SECONDS.toMillis(seconds));
    }

    // ==================================================================
    // 核心：关闭翻转窗口
    // ==================================================================

    @Test
    @DisplayName("t=0 记无索引 → t=1700s 写缓存（touch）→ t=1800s 仍抑制降级")
    void touchClosesFlipWindow() {
        FakeNanoClock clock = new FakeNanoClock();
        NegativePlanMemory memory = new NegativePlanMemory(config(), clock);

        // t=0s：观测到坏计划
        memory.recordNoIndex(DIGEST);
        assertThat(memory.isSuppressed(DIGEST)).isTrue();

        // t=1700s：再次采样成功并写入缓存 → 触发 touch
        advanceSeconds(clock, 1700);
        assertThat(memory.isSuppressed(DIGEST)).as("1700s 时记忆尚未到期").isTrue();
        memory.touch(DIGEST);

        // t=1800s：按「旧口径」记忆此时到期；按「新口径」（从 1700s 起算）应仍存活
        advanceSeconds(clock, 100);
        assertThat(memory.isSuppressed(DIGEST))
                .as("关键断言：记忆 TTL 从写入缓存时刻起算，t=1800s 时仍必须抑制降级。"
                        + "若这里返回 false，说明存在 200s 的『时而降级时而不降级』窗口")
                .isTrue();

        // t=1999s：缓存仍活（2000s 到期），记忆也必须仍活 —— 整个缓存生命周期内一致
        advanceSeconds(clock, 199);
        assertThat(memory.isSuppressed(DIGEST))
                .as("缓存存活期内（< 2000s）记忆必须一直存活，保证判断一致")
                .isTrue();

        // 反证：没有 touch 的话，1800s 就已经到期了
    }

    @Test
    @DisplayName("对照实验：不做 touch 时 t>1800s 记忆确实已到期（证明 touch 是必要的那一步）")
    void withoutTouchMemoryExpiresAt1800() {
        FakeNanoClock clock = new FakeNanoClock();
        NegativePlanMemory memory = new NegativePlanMemory(config(), clock);

        memory.recordNoIndex(DIGEST);

        // 注意边界：过期判据是「超过 TTL」而非「达到 TTL」，
        // 所以正好 1800s 时仍存活，1801s 才过期。这里用 1801s 表达"已过期"。
        advanceSeconds(clock, 1801);
        assertThat(memory.isSuppressed(DIGEST))
                .as("这是 touch 要修复的反例：不 touch 则刚过 1800s 就放开降级了，"
                        + "而此时缓存（2000s 到期）还活着 —— 那 200s 正是翻转窗口")
                .isFalse();
    }

    @Test
    @DisplayName("touch 把记忆 TTL 对齐到写入缓存的时刻（30min 从 touch 起算）")
    void touchResetsTtlFromTouchMoment() {
        FakeNanoClock clock = new FakeNanoClock();
        NegativePlanMemory memory = new NegativePlanMemory(config(), clock);

        memory.recordNoIndex(DIGEST);
        advanceSeconds(clock, 1700);
        memory.touch(DIGEST);

        // touch 后 1799s：仍在 30min 内
        advanceSeconds(clock, 1799);
        assertThat(memory.isSuppressed(DIGEST)).isTrue();

        // touch 后 1801s：超过 30min，允许恢复降级
        advanceSeconds(clock, 2);
        assertThat(memory.isSuppressed(DIGEST))
                .as("记忆依然会过期 —— touch 只是对齐起算点，不是永久延长")
                .isFalse();
    }

    // ==================================================================
    // touch 不得滥用：不创建条目
    // ==================================================================

    @Test
    @DisplayName("touch 对从未坏过的指纹不创建条目（正常 SQL 不得占用记忆容量）")
    void touchDoesNotCreateEntries() {
        FakeNanoClock clock = new FakeNanoClock();
        NegativePlanMemory memory = new NegativePlanMemory(config(), clock);

        memory.touch("sha256:never-bad");

        assertThat(memory.size())
                .as("touch 绝不能凭空造出记忆条目，否则正常 SQL 会挤爆容量")
                .isZero();
        assertThat(memory.isSuppressed("sha256:never-bad")).isFalse();
        assertThat(memory.getTouches()).as("没有条目可延长，不应计一次 touch").isZero();
    }

    @Test
    @DisplayName("touch 对「只成功过、从未坏过」的指纹也不延长（不创建抑制）")
    void touchIgnoresPositiveOnlyEntries() {
        FakeNanoClock clock = new FakeNanoClock();
        NegativePlanMemory memory = new NegativePlanMemory(config(), clock);

        memory.recordIndexed(DIGEST);
        memory.touch(DIGEST);

        assertThat(memory.isSuppressed(DIGEST))
                .as("采样成功不构成抑制理由，touch 不得把它变成抑制")
                .isFalse();
        assertThat(memory.getTouches()).as("没有坏记忆可延长").isZero();
    }

    @Test
    @DisplayName("touch(null) 安全且不改计数")
    void touchNullIsSafe() {
        FakeNanoClock clock = new FakeNanoClock();
        NegativePlanMemory memory = new NegativePlanMemory(config(), clock);

        memory.touch(null);

        assertThat(memory.size()).isZero();
        assertThat(memory.getTouches()).isZero();
    }

    @Test
    @DisplayName("touch 累加 getTouches（观测用）")
    void touchCountsHits() {
        FakeNanoClock clock = new FakeNanoClock();
        NegativePlanMemory memory = new NegativePlanMemory(config(), clock);

        memory.recordNoIndex(DIGEST);
        memory.touch(DIGEST);
        memory.touch(DIGEST);

        assertThat(memory.getTouches()).isEqualTo(2L);
    }

    // ==================================================================
    // 反向不变量：recordIndexed 不得刷新时间戳
    // ==================================================================

    @Test
    @DisplayName("recordIndexed 不刷新时间戳：反复采样成功不得延长抑制窗口")
    void recordIndexedDoesNotRefreshTimestamp() {
        FakeNanoClock clock = new FakeNanoClock();
        NegativePlanMemory memory = new NegativePlanMemory(config(), clock);

        memory.recordNoIndex(DIGEST);

        // 每隔 10 分钟采样成功一次，持续到 1790s
        for (int i = 0; i < 179; i++) {
            advanceSeconds(clock, 10);
            memory.recordIndexed(DIGEST);
        }
        // 此时距首次坏观测 1790s

        assertThat(memory.isSuppressed(DIGEST))
                .as("1790s 仍在 30min 内，应继续抑制")
                .isTrue();

        // 再过 20s 就满 1800s：若 recordIndexed 刷新过时间戳，这里仍会 true（就是 bug）
        advanceSeconds(clock, 20);
        assertThat(memory.isSuppressed(DIGEST))
                .as("recordIndexed 绝不刷新时间戳 —— 否则持续成功采样会把记忆永久续命，"
                        + "抑制窗口长度就由采样频率而非 TTL 决定了")
                .isFalse();
    }

    @Test
    @DisplayName("一次成功采样不清除悲观记忆（SF-3：最乐观不得推翻最悲观）")
    void oneSuccessDoesNotClearMemory() {
        FakeNanoClock clock = new FakeNanoClock();
        NegativePlanMemory memory = new NegativePlanMemory(config(), clock);

        memory.recordNoIndex(DIGEST);
        memory.recordIndexed(DIGEST);

        assertThat(memory.isSuppressed(DIGEST))
                .as("SF-3 核心：这次好了不代表曾经坏过的事实消失")
                .isTrue();
    }

    // ==================================================================
    // 悲观记忆优先于降级（佐证侧的一致性）
    // ==================================================================

    @Test
    @DisplayName("记忆命中时佐证不得降级（即使计划是 EFFECTIVE）")
    void memorySuppressesDowngradeEvenWithEffectivePlan() {
        FakeNanoClock clock = new FakeNanoClock();
        NegativePlanMemory memory = new NegativePlanMemory(config(), clock);
        memory.recordNoIndex(DIGEST);

        PlanResult plan = new PlanResult(PlanResult.AccessType.RANGE,
                PlanResult.IndexUsage.EFFECTIVE, "idx_created", "idx_created", 42L, "");
        PlanEvidence evidence = new PlanEvidence(plan, clock.nanoTime(), DIGEST, 1);

        // 佐证本身只看计划，记忆的否决由调用方（Filter）在 evaluate 之前处理。
        // 这里验证「佐证会给出可降级」，从而说明『记忆必须先被检查』是调用方的硬约束
        PlanCorroborator corroborator = new PlanCorroborator(true, new PlanCorroborator.PlanLookup() {
            @Override
            public PlanEvidence find(String sqlDigest) {
                return evidence;
            }
        });
        assertThat(corroborator.evaluate(DIGEST).downgradable()).isTrue();

        // 而记忆明确说「不行」
        assertThat(memory.isSuppressed(DIGEST))
                .as("记忆命中时最终必须保持 WARN —— 调用方需以 isSuppressed 否决佐证结果")
                .isTrue();
    }
}
