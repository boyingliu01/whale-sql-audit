package io.github.boyingliu01.whaleaudit.governance;

import io.github.boyingliu01.whaleaudit.api.GovernanceMode;
import io.github.boyingliu01.whaleaudit.api.RuleConfig;
import io.github.boyingliu01.whaleaudit.api.RuleGovernance;
import io.github.boyingliu01.whaleaudit.api.ViolationLevel;
import io.github.boyingliu01.whaleaudit.config.AuditConfig;
import io.github.boyingliu01.whaleaudit.config.RuleConfigLoader;
import io.github.boyingliu01.whaleaudit.metrics.AuditMetrics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.management.MBeanServer;
import javax.management.ObjectName;
import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;

/**
 * 分阶段治理控制器（设计 §5/§6，REQ-G3~G7）。
 *
 * <p>核心职责：</p>
 * <ol>
 *   <li>有效级别解析（dispose 单点消费）：运行期 override &gt; 文件 governance &gt;
 *       mode 默认推导；mode=off 屏蔽一切治理行为（含 override）；封顶只做 ERROR→WARN；</li>
 *   <li>按类型归并告警总数（rollup）+ 基线快照增量（统一公式 max(0, current−baseline)）；
 *       enforced 规则 cleared=N/A 不计入 clearedCount；</li>
 *   <li>重启恢复：加载状态文件（override + 旧基线仅审计留痕）后，自动以当前计数重拍基线
 *       ——杜绝「旧基线 × 零计数」造成的假 cleared 安全失真（A-Critical②/B-M2 修复）；</li>
 *   <li>可选状态文件持久化：路径模板 {@code {ds}} 按数据源展开（多数据源互不串味）；
 *       临时文件 + 原子 move；损坏/写失败降级为仅内存 + WARN，不阻断（S11）。</li>
 * </ol>
 *
 * <p>JMX：{@code whale.audit:type=Governance,ds=<dsId>}，注册失败降级仅内存。</p>
 */
public class GovernanceController implements GovernanceControllerMXBean {
    /** 治理 rollup 报告的 StringBuilder 初始容量：实测规则数上百时报告约 4–8KB。 */
    private static final int ROLLUP_REPORT_CAPACITY = 512;

    private static final Logger LOG = LoggerFactory.getLogger(GovernanceController.class);

    /** 状态文件路径系统属性；支持 {ds} 占位符（按 dataSourceId 展开）；未设置则纯内存。 */
    public static final String SYS_PROP_STATE_PATH = GovernanceStateStore.SYS_PROP_STATE_PATH;

    private final String dataSourceId;
    private final AuditMetrics metrics;
    private final RuleConfigLoader loader;
    private final ObjectName objectName;

    /** 状态文件读写（REQ-G6 / S11；未配置路径时为纯内存空操作）。 */
    private final GovernanceStateStore stateStore;

    /** 运行期 override（热操作写入，可 auto 清除），优先级最高 */
    private final ConcurrentMap<String, RuleGovernance> overrides =
            new ConcurrentHashMap<String, RuleGovernance>();
    /** 基线快照：ruleId → 拍基线时的 WARN 计数 */
    private final ConcurrentMap<String, Long> baselines =
            new ConcurrentHashMap<String, Long>();
    private volatile boolean baselineCaptured;

    @SuppressFBWarnings(value = {"CRLF_INJECTION_LOGS", "REC_CATCH_EXCEPTION"}, justification = "日志实参为内部状态/配置值/异常消息，非外部不可信输入，无日志注入面")
    public GovernanceController(String dataSourceId, AuditMetrics metrics, RuleConfigLoader loader) {
        this.dataSourceId = dataSourceId == null || dataSourceId.isEmpty() ? "default" : dataSourceId;
        this.metrics = metrics;
        this.loader = loader;
        ObjectName name = null;
        try {
            name = new ObjectName("whale.audit:type=Governance,ds=" + ObjectName.quote(this.dataSourceId));
        } catch (Exception e) {
            // 理论不可达（quote 后必合法）；保底走 null，register 时降级
            name = null;
        }
        this.objectName = name;
        this.stateStore = new GovernanceStateStore(this.dataSourceId);
        loadPersistedState();
        if (baselineCaptured) {
            // REQ-G5：重启恢复 captured=true 后自动以当前计数重拍基线（刚启动=0）——仅内存生效，
            // 不回写状态文件，旧持久化基线值保留为审计留痕（盲评 M1 修复）。
            // 门控用 captured 而非 anyValid：仅含 override 的状态文件不触发重拍（走查 A minor）
            recaptureBaselineInMemory();
            LOG.info("whaleAudit 治理状态已从文件恢复，基线已自动重拍（仅内存，旧基线留痕）: ds={}", this.dataSourceId);
        }
    }

    /**
     * 从状态文件恢复 override / 基线 / captured 标志。
     *
     * <p>{@link GovernanceStateStore#load} 需要把 captured 写回本类的 volatile 字段，
     * 因此这里用一个单元素 boolean 容器做转接：store 逐行解析时把 captured 写进容器，
     * 解析结束后本方法再赋回字段。</p>
     *
     * <p>为什么用容器而不是「让 store 返回 captured」：{@code load} 是逐行应用的，
     * captured 与 override/基线三者在<b>同一趟解析</b>里写入。若改成返回值，就要么
     * 让 store 返回一个复合对象（把「怎么存」泄露给调用方），要么让 load 接受三份
     * 输出参数（签名比容器更糟）。容器的生命周期不超过构造期，不存在共享风险。</p>
     */
    private void loadPersistedState() {
        boolean[] capturedHolder = new boolean[] {baselineCaptured};
        stateStore.load(overrides, baselines, capturedHolder);
        if (capturedHolder[0] != baselineCaptured) {
            baselineCaptured = capturedHolder[0];
        }
    }

    // ------------------------------------------------------------------
    // 有效级别解析（REQ-G3，dispose 单点消费）
    // ------------------------------------------------------------------

    /**
     * 解析有效级别：mode=off/null 直通配置级别（override 挂起不生效）；
     * baseline 模式下非 enforced 规则封顶 ERROR→WARN；OFF/WARN 不变。
     * 判空 fail-open：rc=null 返回 null、ac=null 返回配置级别，绝不抛异常。
     */
    public ViolationLevel resolveEffectiveLevel(RuleConfig rc, AuditConfig ac) {
        if (rc == null) {
            return null;
        }
        if (ac == null) {
            return rc.getLevel();
        }
        GovernanceMode mode = ac.getGovernanceMode();
        if (mode == null || mode == GovernanceMode.OFF) {
            return rc.getLevel();
        }
        if (effectiveGovernance(rc) == RuleGovernance.ENFORCED) {
            return rc.getLevel();
        }
        return rc.getLevel() == ViolationLevel.ERROR ? ViolationLevel.WARN : rc.getLevel();
    }

    /** 生效治理阶段：运行期 override > 文件 governance > 默认 ENFORCED */
    public RuleGovernance effectiveGovernance(RuleConfig rc) {
        if (rc == null) {
            return RuleGovernance.ENFORCED;
        }
        RuleGovernance o = overrides.get(rc.getRuleId());
        if (o != null) {
            return o;
        }
        return rc.getGovernance() == null ? RuleGovernance.ENFORCED : rc.getGovernance();
    }

    // ------------------------------------------------------------------
    // 归并与基线（REQ-G4 / REQ-G5）
    // ------------------------------------------------------------------

    /** 当前 WARN 计数快照（键 = ruleId|level，观测口径最终一致） */
    private Map<String, Long> violationSnapshot() {
        // null=指标未装配（关闭态）；空 Map=装配了但无计数。两者在 currentWarn 里分支处理。
        return metrics == null ? null : metrics.getViolationCounts(); // NOPMD ReturnEmptyCollectionRatherThanNull
    }

    private long currentWarn(String ruleId, Map<String, Long> snapshot) {
        if (snapshot == null) {
            return 0L;
        }
        Long v = snapshot.get(ruleId + "|WARN");
        return v == null ? 0L : v;
    }

    /** 归并快照：按规则聚合当前告警、基线增量、治理阶段与清除判定 */
    public GovernanceRollup getRollup() {
        Map<String, Long> snapshot = violationSnapshot();
        List<RuleGovernanceStatus> statuses = new ArrayList<RuleGovernanceStatus>();
        long totalWarn = 0L;
        int clearedCount = 0;
        int enforcedCount = 0;

        // 取一次 LoadedConfig，避免热加载整体替换瞬间 rules/ac 口径不一致（盲评 m3）
        RuleConfigLoader.LoadedConfig lc = loader == null ? null : loader.current();
        Map<String, RuleConfig> rules = lc == null ? null : lc.getRules();
        AuditConfig ac = lc == null ? null : lc.getAuditConfig();
        // captured 循环外快照：并发 capture/reset 时保证单份 rollup 口径一致（走查 A/B minor）
        boolean capturedSnapshot = this.baselineCaptured;

        if (rules != null) {
            for (RuleConfig rc : rules.values()) {
                long current = currentWarn(rc.getRuleId(), snapshot);
                totalWarn += current;
                RuleGovernance phase = effectiveGovernance(rc);
                ViolationLevel effective = resolveEffectiveLevel(rc, ac);
                long baseline = resolveBaseline(rc.getRuleId(), capturedSnapshot);
                long increment = capturedSnapshot ? Math.max(0L, current - baseline) : current;
                Boolean cleared = resolveCleared(phase, capturedSnapshot, increment);
                if (phase == RuleGovernance.ENFORCED) {
                    enforcedCount++;
                }
                if (Boolean.TRUE.equals(cleared)) {
                    clearedCount++;
                }
                statuses.add(new RuleGovernanceStatus(rc.getRuleId(), rc.getLevel(), effective,
                        phase.name(), current, baseline, capturedSnapshot, increment, cleared));
            }
        }
        return new GovernanceRollup(statuses, totalWarn, clearedCount, enforcedCount, capturedSnapshot);
    }

    /** 基线取值（拆分自 getRollup）：基线已拍且含该规则时取快照值，否则 0 */
    private long resolveBaseline(String ruleId, boolean capturedSnapshot) {
        return capturedSnapshot && baselines.containsKey(ruleId) ? baselines.get(ruleId) : 0L;
    }

    /**
     * cleared 三态判定（拆分自 getRollup）：enforced 规则 N/A（真实阻断已开，清除判定不再适用）；
     * 其余仅在基线已拍时按「增量为 0 即已清零」判定，未拍基线返回 null。
     */
    @edu.umd.cs.findbugs.annotations.SuppressFBWarnings(value = "NP_BOOLEAN_RETURN_NULL", justification = "null 表达 N/A（enforced 或基线未捕获），REQ-G4 设计语义")
    private static Boolean resolveCleared(RuleGovernance phase, boolean capturedSnapshot, long increment) {
        if (phase == RuleGovernance.ENFORCED) {
            return null;
        }
        return capturedSnapshot ? increment == 0L : null;
    }

    @Override
    public boolean isBaselineCaptured() {
        return baselineCaptured;
    }

    @Override
    public void captureBaseline() {
        Map<String, Long> snapshot = violationSnapshot();
        Map<String, RuleConfig> rules = loader == null ? null : loader.current().getRules();
        if (rules != null) {
            for (String ruleId : rules.keySet()) {
                baselines.put(ruleId, currentWarn(ruleId, snapshot));
            }
        }
        baselineCaptured = true;
        stateStore.persist(overrides, baselines, baselineCaptured);
    }

    /** 重启恢复后的内存重拍：语义同 captureBaseline 但不落盘，保留旧基线值审计留痕 */
    private void recaptureBaselineInMemory() {
        Map<String, Long> snapshot = violationSnapshot();
        Map<String, RuleConfig> rules = loader == null ? null : loader.current().getRules();
        if (rules != null) {
            for (String ruleId : rules.keySet()) {
                baselines.put(ruleId, currentWarn(ruleId, snapshot));
            }
        }
        baselineCaptured = true;
    }

    @Override
    public void resetBaseline() {
        baselines.clear();
        baselineCaptured = false;
        stateStore.persist(overrides, baselines, baselineCaptured);
    }

    // ------------------------------------------------------------------
    // 运行期热操作（REQ-G6）
    // ------------------------------------------------------------------

    @Override
    public void setRuleGovernance(String ruleId, String phase) {
        if (ruleId == null || ruleId.trim().isEmpty()) {
            throw new IllegalArgumentException("ruleId 不能为空");
        }
        String p = parsePhase(phase);
        rejectIfGovernanceOff(p, ruleId);
        applyOverride(ruleId, p);
        // S10：未知 ruleId 容忍（孤儿无害），但提示可能的拼写错误（走查 C m3）
        warnIfUnknownRule(ruleId, p);
        stateStore.persist(overrides, baselines, baselineCaptured);
    }

    /** 解析并校验治理阶段入参，返回小写规范值 */
    private static String parsePhase(String phase) {
        String p = phase == null ? "" : phase.trim().toLowerCase(Locale.ROOT);
        if (!"enforced".equals(p) && !"baseline".equals(p) && !"auto".equals(p)) {
            throw new IllegalArgumentException("治理阶段非法值: " + phase + "（支持 baseline/enforced/auto）");
        }
        return p;
    }

    /**
     * G-01：governance.mode=off 时拒绝写入 override。
     *
     * <p>off 模式下 {@link #resolveEffectiveLevel} 直接返回 {@code rc.getLevel()}，完全不看
     * overrides——写进去的值永远不生效。但原实现仍照写不误，于是运维通过 JMX 一次次调
     * {@code setRuleGovernance} 都"成功"了却没有任何效果，overrides 无限累积
     * （只有显式传 auto 才能清掉，而运维通常不知道要这么做）。</p>
     *
     * <p>这里显式拒绝（而非静默丢弃）：让调用方立刻知道"当前治理被 off 屏蔽"，
     * 而不是误以为设置生效。{@code auto} 例外放行——它是清除动作，必须始终可用，
     * 否则 off 期间遗留的 override 在切回 baseline/enforced 后会立刻复活。</p>
     */
    private void rejectIfGovernanceOff(String phase, String ruleId) {
        if ("auto".equals(phase) || !isGovernanceOff()) {
            return;
        }
        throw new IllegalStateException(
                "当前 governance.mode=off，治理阶段被整体屏蔽，override 不会生效，已拒绝写入规则 "
                        + ruleId + " 的 override。如确需设置，请先把 governance.mode 切到 baseline 或 enforced"
                        + "（可用 \"auto\" 清除历史 override）。");
    }

    /** 写入 / 清除单规则的运行期 override */
    private void applyOverride(String ruleId, String phase) {
        if ("enforced".equals(phase)) {
            overrides.put(ruleId, RuleGovernance.ENFORCED);
        } else if ("baseline".equals(phase)) {
            overrides.put(ruleId, RuleGovernance.BASELINE);
        } else {
            overrides.remove(ruleId); // 清除 override，恢复跟随文件配置
        }
    }

    /** 未知 ruleId 只提示、不阻断（孤儿无害） */
    @SuppressFBWarnings(value = "CRLF_INJECTION_LOGS", justification = "日志实参为内部状态/配置值/异常消息，非外部不可信输入，无日志注入面")
    private void warnIfUnknownRule(String ruleId, String phase) {
        RuleConfig rc = loader == null ? null : loader.current().getRuleConfig(ruleId);
        if (rc == null && !"auto".equals(phase)) {
            LOG.warn("whaleAudit setRuleGovernance 规则 {} 不在当前规则集中（override 已记录，孤儿无害）", ruleId);
        }
    }

    /** 当前 governance.mode 是否为 off（无配置时 AuditConfig 默认即 off） */
    private boolean isGovernanceOff() {
        if (loader == null) {
            return false;
        }
        RuleConfigLoader.LoadedConfig lc = loader.current();
        AuditConfig ac = lc == null ? null : lc.getAuditConfig();
        if (ac == null) {
            return false;
        }
        GovernanceMode mode = ac.getGovernanceMode();
        return mode == null || mode == GovernanceMode.OFF;
    }

    @Override
    public String getRuleGovernance(String ruleId) {
        if (ruleId == null) {
            return null;
        }
        RuleConfig rc = loader == null ? null : loader.current().getRuleConfig(ruleId);
        // 小写返回，与 setRuleGovernance 接受的小写值对称（JMX 运营口径一致）
        return effectiveGovernance(rc).name().toLowerCase(Locale.ROOT);
    }

    // ------------------------------------------------------------------
    // JMX（REQ-G7）
    // ------------------------------------------------------------------

    /**
     * 注册 JMX；失败（含 ObjectName 冲突）降级返回 false，不抛异常不阻断。
     *
     * <p><b>冲突后果必须显式告知（G-02）</b>：MBean 名称内嵌 {@code dataSourceId}，
     * 因此只有两个数据源配置了<b>相同的 dataSourceId</b> 时才冲突。此时后注册者失败，
     * 该数据源将<b>永久无法通过 JMX 做治理操作</b>（切 phase / 调基线等都走 MBean），
     * 而错误只有一行 WARN —— 运维看不到日志就会以为"JMX 操作没反应"是别的原因。
     * 故此处把后果直接写进日志，并在数据源清单里点出该怎么改。</p>
     */
    @SuppressFBWarnings(value = "CRLF_INJECTION_LOGS", justification = "日志实参为内部状态/配置值/异常消息，非外部不可信输入，无日志注入面")
    public synchronized boolean register() {
        if (objectName == null) {
            return false;
        }
        try {
            MBeanServer server = ManagementFactory.getPlatformMBeanServer();
            server.registerMBean(this, objectName);
            return true;
        } catch (javax.management.InstanceAlreadyExistsException e) {
            LOG.warn("whaleAudit 治理 JMX 注册冲突，本数据源将无法通过 JMX 做治理操作"
                    + "（切治理阶段/清基线等会失效），治理仍按内存态运行。"
                    + "原因：另一个数据源使用了相同的 dataSourceId。"
                    + "修复：为每个连接池配置不同的 whale.audit.dataSourceId。ObjectName={}",
                    objectName);
            return false;
        } catch (Exception e) {
            if (LOG.isWarnEnabled()) {
                LOG.warn("whaleAudit 治理 JMX 注册失败，降级为仅内存: {}", e.toString());
            }
            return false;
        }
    }

    @SuppressFBWarnings(value = "CRLF_INJECTION_LOGS", justification = "日志实参为内部状态/配置值/异常消息，非外部不可信输入，无日志注入面")
    public synchronized void unregister() {
        if (objectName == null) {
            return;
        }
        try {
            MBeanServer server = ManagementFactory.getPlatformMBeanServer();
            if (server.isRegistered(objectName)) {
                server.unregisterMBean(objectName);
            }
        } catch (Exception e) {
            if (LOG.isDebugEnabled()) {
                LOG.debug("whaleAudit 治理 JMX 注销异常（忽略）: {}", e.toString());
            }
        }
    }

    public ObjectName getObjectName() {
        return objectName;
    }

    @Override
    public String getGovernanceStatus() {
        StringBuilder sb = new StringBuilder(256);
        for (RuleGovernanceStatus s : getRollup().getStatuses()) {
            sb.append(s.toString()).append('\n');
        }
        return sb.toString();
    }

    @Override
    public String getGovernanceRollupReport() {
        GovernanceRollup r = getRollup();
        StringBuilder sb = new StringBuilder(ROLLUP_REPORT_CAPACITY);
        sb.append("=== whaleAudit 治理 rollup | ds=").append(dataSourceId)
                .append(" | baselineCaptured=").append(r.isBaselineCaptured())
                .append(" | totalWarn=").append(r.getTotalWarn())
                .append(" | cleared=").append(r.getClearedCount())
                .append(" | enforced=").append(r.getEnforcedCount())
                .append(" ===\n");
        for (RuleGovernanceStatus s : r.getStatuses()) {
            sb.append(s.toString()).append('\n');
        }
        return sb.toString();
    }

}
