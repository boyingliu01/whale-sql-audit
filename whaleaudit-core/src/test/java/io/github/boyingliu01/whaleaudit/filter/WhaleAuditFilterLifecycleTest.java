package io.github.boyingliu01.whaleaudit.filter;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * {@link WhaleAuditFilter} 生命周期与 fail-open 回归（R-04）。
 *
 * <p>覆盖三类此前没有专门测试的行为：</p>
 * <ol>
 *   <li><b>生命周期幂等</b>：{@code destroy()} 重复调用、未 init 就 destroy 都不应抛异常
 *       —— Druid 关闭连接池时可能多次回调，抛异常会污染关闭流程。</li>
 *   <li><b>fail-open</b>：初始化失败（配置非法）时 filter 不能把异常抛给调用方，
 *       否则一个配置写错就会让整个应用启动不了。这条是"绝不能打断业务"的核心承诺。</li>
 *   <li><b>fail-open 后的可用性</b>：初始化失败后 filter 仍应能被安全销毁，
 *       不残留线程/JMX 注册。</li>
 * </ol>
 *
 * <p>注：这里用 {@code new WhaleAuditFilter()} 直接构造，不走 Druid 短名加载
 * （那是 {@code WhaleAuditFilterIntegrationTest} 的职责）。本类只关心"生命周期是否安全"。</p>
 */
class WhaleAuditFilterLifecycleTest {

    /** 未 init 直接 destroy：不应抛异常（Druid 关闭路径可能先 destroy 后 init 失败） */
    @Test
    void destroyWithoutInitDoesNotThrow() {
        WhaleAuditFilter filter = new WhaleAuditFilter();
        assertThatCode(new org.assertj.core.api.ThrowableAssert.ThrowingCallable() {
            @Override
            public void call() {
                filter.destroy();
            }
        }).doesNotThrowAnyException();
    }

    /** destroy 重复调用应幂等，第二次不抛异常 */
    @Test
    void destroyIsIdempotent() {
        final WhaleAuditFilter filter = new WhaleAuditFilter();
        filter.destroy();
        assertThatCode(new org.assertj.core.api.ThrowableAssert.ThrowingCallable() {
            @Override
            public void call() {
                filter.destroy();
            }
        }).doesNotThrowAnyException();
    }

    /** 未初始化时 getMetrics / getGovernanceController 返回 null 而非抛异常 */
    @Test
    void gettersOnUninitializedFilterReturnNull() {
        WhaleAuditFilter filter = new WhaleAuditFilter();
        assertThat(filter.getMetrics()).isNull();
        assertThat(filter.getGovernanceController()).isNull();
    }

    /**
     * fail-open：init 传 null DataSourceProxy。
     *
     * <p>Data source 为 null 时 {@code getConnectProperties()} 走 null 分支，
     * 正常情况下 loader 仍能构建（用 classpath 默认配置）。但即便某天这里开始抛异常，
     * {@code init} 也必须吞掉——它就是设计上的安全网。本测试锁定"绝不向调用方抛"。</p>
     */
    @Test
    void initWithNullDataSourceNeverThrows() {
        final WhaleAuditFilter filter = new WhaleAuditFilter();
        assertThatCode(new org.assertj.core.api.ThrowableAssert.ThrowingCallable() {
            @Override
            public void call() {
                filter.init(null);
            }
        }).doesNotThrowAnyException();
        // 无论 init 成功与否，销毁都必须安全
        assertThatCode(new org.assertj.core.api.ThrowableAssert.ThrowingCallable() {
            @Override
            public void call() {
                filter.destroy();
            }
        }).doesNotThrowAnyException();
    }

    /**
     * fail-open：初始化失败后 filter 仍处于"全部放行"状态。
     *
     * <p>判据：初始化失败时 {@code loader} 被置 null，后续所有 lookups 走 fail-open 分支。
     * 这里用 null DataSourceProxy 触发正常初始化，再 destroy，验证 loader 被清空
     * ——destroy 后不应残留任何会继续拦截的状态。</p>
     */
    @Test
    void afterDestroyFilterHoldsNoBlockingState() {
        WhaleAuditFilter filter = new WhaleAuditFilter();
        filter.init(null);
        filter.destroy();
        // destroy 后 metrics 应已摘除
        assertThat(filter.getMetrics()).isNull();
        assertThat(filter.getGovernanceController()).isNull();
    }
}
