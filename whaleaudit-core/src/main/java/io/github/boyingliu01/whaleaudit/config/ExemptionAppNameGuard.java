package io.github.boyingliu01.whaleaudit.config;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * appName 缺失的 fail-closed 守卫 + 一次性 WARN（REQ-003 / 设计 §3.8）。
 *
 * <p>例外（豁免）按四元组匹配，appName 是其中一维。未配置 {@code whale.audit.appName}
 * 时所有例外一律不生效（fail-closed，绝不因应用身份缺失而放行）。本守卫回答「给定 appName
 * 例外能否生效」，并在首次判定为缺失时打一条 WARN 提示运维注册应用名。</p>
 *
 * <p><b>一次性闩锁</b>：WARN 去重键为 {@link AtomicBoolean}，置位后永久静默——
 * appName 配置后再移除也不会重新告警（设计 §3.8 / AC-003-03）。生产用 {@link #shared()}
 * 的 per-JVM 单例保证进程内至多一次；测试可 new 独立实例确定性验证去重（静默的是日志，
 * 不是判定：每次缺失都返回 false）。</p>
 *
 * <p><b>线程安全</b>：{@code compareAndSet} 保证并发下只有一条线程打印。</p>
 */
@SuppressFBWarnings(value = "SING_SINGLETON_HAS_NONPRIVATE_CONSTRUCTOR",
        justification = "构造器有意非私有：一次性闩锁置位后永久静默（AC-003-03），共享单例无法跨用例复位，"
                + "单测须 new 独立实例确定性验证去重；生产恒用 shared() 的 static final 急切初始化单例，"
                + "无懒加载竞态或外部误实例化导致的重复告警面（文档化测试取舍，见类 javadoc）")
public final class ExemptionAppNameGuard {

    private static final Logger LOG = LoggerFactory.getLogger(ExemptionAppNameGuard.class);

    /** per-JVM 共享单例：处置热路径用此实例，保证进程内至多一次 WARN。 */
    private static final ExemptionAppNameGuard SHARED = new ExemptionAppNameGuard();

    private final AtomicBoolean missingAppNameWarned = new AtomicBoolean(false);

    /** per-JVM 共享守卫（生产处置点使用，进程内至多一次 WARN）。 */
    @SuppressFBWarnings(value = "SING_SINGLETON_GETTER_NOT_SYNCHRONIZED",
            justification = "SHARED 为 static final 急切初始化（类加载期完成），无懒加载竞态；"
                    + "shared() 仅返回共享引用，闩锁并发由 AtomicBoolean.compareAndSet 保证，getter 无需同步"
                    + "（SpotBugs 误报，与 ExemptionSet 同口径）")
    public static ExemptionAppNameGuard shared() {
        return SHARED;
    }

    /**
     * 给定 appName，例外能否生效（纯判定 + 缺失时一次性 WARN）。
     *
     * @param appName 应用名（{@code whale.audit.appName}）；null / 空白视为未配置
     * @return true=已配置（例外可参与匹配）；false=未配置（所有例外不生效，首次触发一次性 WARN）
     */
    public boolean exemptionsEnabled(String appName) {
        if (appName != null && !appName.trim().isEmpty()) {
            return true;
        }
        warnMissingAppNameOnce();
        return false;
    }

    /**
     * appName 缺失的一次性 WARN（置位后永久静默，appName 配置后再移除不重新告警）。
     *
     * @return true=本次调用打印了 WARN（供测试断言「只打一次」）
     */
    @SuppressFBWarnings(value = "CRLF_INJECTION_LOGS",
            justification = "CRLF_INJECTION_LOGS 日志实参为固定提示文案与配置键名，均由本类生成，非外部不可信输入，无日志注入面")
    public boolean warnMissingAppNameOnce() {
        if (!missingAppNameWarned.compareAndSet(false, true)) {
            return false;
        }
        if (LOG.isWarnEnabled()) {
            LOG.warn("whaleAudit 未配置 whale.audit.appName，所有违规例外（豁免）不生效（fail-closed）；"
                    + "请为每个程序注册有含义的应用名，例外方可按四元组匹配（仅首次提示）");
            return true;
        }
        return false;
    }

    /** 是否已因 appName 缺失告警过（测试与观测口）。 */
    public boolean isMissingAppNameWarned() {
        return missingAppNameWarned.get();
    }
}