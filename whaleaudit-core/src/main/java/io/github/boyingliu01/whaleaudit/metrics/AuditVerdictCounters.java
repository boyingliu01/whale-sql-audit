package io.github.boyingliu01.whaleaudit.metrics;

import java.util.concurrent.atomic.AtomicLong;

/**
 * 审计结论计数器：评了多少条 SQL、命中什么、拦了什么。
 *
 * <h3>为什么把一组 {@code AtomicLong} 收成一个类</h3>
 * <p>在 {@code AuditMetrics} 里，13 个 {@code AtomicLong} 直接铺在字段区，于是「哪个
 * 计数器属于哪一组语义」只能靠命名猜。更实际的问题是<b>读快照</b>：每个
 * {@code getXxx()} 各读一次原子变量，两次读之间计数仍在变，因此
 * 「shadow + blocked」这类需要放在一起看的数字永远不是同一瞬间的值。</p>
 *
 * <p>本类把同一组计数收拢，并提供 {@link #snapshot()} 一次性取整组值 —— 后续
 * 汇总日志与 JMX 都从同一个快照对象读，自然保持内部一致。对单个计数，
 * 各 getter 仍是独立的原子读（这本来就是"当前值"的语义，不需要强一致）。</p>
 *
 * <h3>为什么是「可变的计数器」而不是不可变值对象</h3>
 * <p>{@link AtomicLong} 的 {@code incrementAndGet} 是无锁 CAS，是本包热路径
 * （每条 SQL 一次）唯一可接受的开销。不可变写法会让每次计数都产生一次分配，
 * 在 audit 主路径上不可取。可变的只有内部原子量，<b>对外暴露的快照是不可变的</b>。</p>
 */
final class AuditVerdictCounters {

    /** 评估总量（kill switch / 内部标记跳过的不计）。 */
    private final AtomicLong totalEvaluations = new AtomicLong();

    /** shadow 计数（ERROR 级未真实阻断的观测计数）。 */
    private final AtomicLong shadowCount = new AtomicLong();

    /** 阻断量（真实抛 SQLException 的次数）。 */
    private final AtomicLong blockedCount = new AtomicLong();

    void incTotalEvaluations() {
        totalEvaluations.incrementAndGet();
    }

    void incShadow() {
        shadowCount.incrementAndGet();
    }

    void incBlocked() {
        blockedCount.incrementAndGet();
    }

    long totalEvaluations() {
        return totalEvaluations.get();
    }

    long shadowCount() {
        return shadowCount.get();
    }

    long blockedCount() {
        return blockedCount.get();
    }

    /**
     * 一次性取整组计数的快照。
     *
     * @return 本组计数的不可变快照
     */
    Snapshot snapshot() {
        return new Snapshot(totalEvaluations.get(), shadowCount.get(), blockedCount.get());
    }

    /** 一组结论计数的不可变快照。 */
    static final class Snapshot {
        private final long totalEvaluations;
        private final long shadowCount;
        private final long blockedCount;

        private Snapshot(long totalEvaluations, long shadowCount, long blockedCount) {
            this.totalEvaluations = totalEvaluations;
            this.shadowCount = shadowCount;
            this.blockedCount = blockedCount;
        }

        long totalEvaluations() {
            return totalEvaluations;
        }

        long shadowCount() {
            return shadowCount;
        }

        long blockedCount() {
            return blockedCount;
        }
    }
}
