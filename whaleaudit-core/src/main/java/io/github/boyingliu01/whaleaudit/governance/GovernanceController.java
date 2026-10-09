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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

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

    private static final Logger LOG = LoggerFactory.getLogger(GovernanceController.class);

    /** 状态文件路径系统属性；支持 {ds} 占位符（按 dataSourceId 展开）；未设置则纯内存 */
    public static final String SYS_PROP_STATE_PATH = "whale.audit.governance.state.path";

    private static final String LINE_OVERRIDE = "override.";
    private static final String LINE_BASELINE = "baseline.";
    private static final String LINE_CAPTURED = "baseline.captured";

    private final String dataSourceId;
    private final AuditMetrics metrics;
    private final RuleConfigLoader loader;
    private final ObjectName objectName;

    /** 运行期 override（热操作写入，可 auto 清除），优先级最高 */
    private final ConcurrentMap<String, RuleGovernance> overrides =
            new ConcurrentHashMap<String, RuleGovernance>();
    /** 基线快照：ruleId → 拍基线时的 WARN 计数 */
    private final ConcurrentMap<String, Long> baselines =
            new ConcurrentHashMap<String, Long>();
    private volatile boolean baselineCaptured;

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
        loadState();
        if (baselineCaptured) {
            // REQ-G5：重启恢复 captured=true 后自动以当前计数重拍基线（刚启动=0）——仅内存生效，
            // 不回写状态文件，旧持久化基线值保留为审计留痕（盲评 M1 修复）。
            // 门控用 captured 而非 anyValid：仅含 override 的状态文件不触发重拍（走查 A minor）
            recaptureBaselineInMemory();
            LOG.info("whaleAudit 治理状态已从文件恢复，基线已自动重拍（仅内存，旧基线留痕）: ds={}", this.dataSourceId);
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
        return metrics == null ? null : metrics.getViolationCounts();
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
        persistState();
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
        persistState();
    }

    // ------------------------------------------------------------------
    // 运行期热操作（REQ-G6）
    // ------------------------------------------------------------------

    @Override
    public void setRuleGovernance(String ruleId, String phase) {
        if (ruleId == null || ruleId.trim().isEmpty()) {
            throw new IllegalArgumentException("ruleId 不能为空");
        }
        String p = phase == null ? "" : phase.trim().toLowerCase(Locale.ROOT);
        if ("enforced".equals(p)) {
            overrides.put(ruleId, RuleGovernance.ENFORCED);
        } else if ("baseline".equals(p)) {
            overrides.put(ruleId, RuleGovernance.BASELINE);
        } else if ("auto".equals(p)) {
            overrides.remove(ruleId); // 清除 override，恢复跟随文件配置
        } else {
            throw new IllegalArgumentException("治理阶段非法值: " + phase + "（支持 baseline/enforced/auto）");
        }
        // S10：未知 ruleId 容忍（孤儿无害），但提示可能的拼写错误（走查 C m3）
        RuleConfig rc = loader == null ? null : loader.current().getRuleConfig(ruleId);
        if (rc == null && !"auto".equals(p)) {
            LOG.warn("whaleAudit setRuleGovernance 规则 {} 不在当前规则集中（override 已记录，孤儿无害）", ruleId);
        }
        persistState();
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

    /** 注册 JMX；失败（含 ObjectName 冲突）降级返回 false，不抛异常不阻断 */
    public synchronized boolean register() {
        if (objectName == null) {
            return false;
        }
        try {
            MBeanServer server = ManagementFactory.getPlatformMBeanServer();
            server.registerMBean(this, objectName);
            return true;
        } catch (javax.management.InstanceAlreadyExistsException e) {
            if (LOG.isWarnEnabled()) {
                LOG.warn("whaleAudit 治理 JMX 注册冲突（可能同 ds 重复注册）: {}", objectName);
            }
            return false;
        } catch (Exception e) {
            if (LOG.isWarnEnabled()) {
                LOG.warn("whaleAudit 治理 JMX 注册失败，降级为仅内存: {}", e.toString());
            }
            return false;
        }
    }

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
        StringBuilder sb = new StringBuilder(512);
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

    // ------------------------------------------------------------------
    // 状态文件持久化（REQ-G6 / S11 降级）
    // ------------------------------------------------------------------

    private Path statePath() {
        String tpl = System.getProperty(SYS_PROP_STATE_PATH);
        if (tpl == null || tpl.trim().isEmpty()) {
            return null;
        }
        String trimmed = tpl.trim();
        if (!trimmed.contains("{ds}")) {
            // 多数据源共用固定路径会互相覆盖治理状态（走查 A minor：运行期提示）
            LOG.warn("whaleAudit {} 路径未含 {{ds}} 占位符，同 JVM 多数据源将共用同一状态文件: {}",
                    SYS_PROP_STATE_PATH, trimmed);
        }
        String expanded = trimmed.replace("{ds}", dataSourceId);
        return Paths.get(expanded);
    }

    /** 加载状态文件；解析出至少一条有效记录才视为「恢复过状态」（返回 true） */
    private boolean loadState() {
        Path path = statePath();
        if (path == null || !Files.isRegularFile(path)) {
            return false;
        }
        boolean anyValid = false;
        try {
            for (String line : Files.readAllLines(path, StandardCharsets.UTF_8)) {
                if (applyStateLine(line)) {
                    anyValid = true;
                }
            }
        } catch (Exception e) {
            if (LOG.isWarnEnabled()) {
                LOG.warn("whaleAudit 治理状态文件读取失败，降级为仅内存: {}（{}）", path, e.toString());
            }
            return false;
        }
        return anyValid;
    }

    /** 单行状态应用（拆分自 loadState）：返回该行是否构成有效恢复记录；分发顺序 captured → override → baseline 不变 */
    private boolean applyStateLine(String line) {
        String t = line.trim();
        if (t.isEmpty() || t.startsWith("#")) {
            return false;
        }
        int eq = t.indexOf('=');
        if (eq <= 0) {
            return false;
        }
        String key = t.substring(0, eq);
        String value = t.substring(eq + 1);
        if (LINE_CAPTURED.equals(key)) {
            return applyCapturedLine(value);
        }
        if (key.startsWith(LINE_OVERRIDE)) {
            return applyOverrideLine(key.substring(LINE_OVERRIDE.length()), value);
        }
        if (key.startsWith(LINE_BASELINE)) {
            return applyBaselineLine(key.substring(LINE_BASELINE.length()), value);
        }
        return false;
    }

    /** captured 行：仅 true 视为有效记录；false 行不触发重启自动重拍「复活」基线（盲评 m1 修复） */
    private boolean applyCapturedLine(String value) {
        if ("true".equalsIgnoreCase(value)) {
            baselineCaptured = true;
            return true;
        }
        return false;
    }

    private boolean applyOverrideLine(String ruleId, String value) {
        RuleGovernance g = parsePhaseOrNull(value);
        if (!ruleId.isEmpty() && g != null) {
            overrides.put(ruleId, g);
            return true;
        }
        return false;
    }

    /** 旧基线仅审计留痕：先恢复，构造器随后自动重拍覆盖 */
    private boolean applyBaselineLine(String ruleId, String value) {
        try {
            long v = Long.parseLong(value.trim());
            if (!ruleId.isEmpty() && v >= 0) {
                baselines.put(ruleId, v);
                return true;
            }
        } catch (NumberFormatException ignored) {
            // 损坏行：忽略（S11 降级）
        }
        return false;
    }

    /**
     * 持久化 override + 基线（临时文件 + 原子 move）；失败降级为仅内存 + WARN，不抛异常。
     * synchronized：防多 JMX 线程并发写同一 tmp 文件交错（盲评 m2）。
     */
    private synchronized void persistState() {
        Path path = statePath();
        if (path == null) {
            return;
        }
        try {
            StringBuilder sb = new StringBuilder(128);
            sb.append("# whaleAudit governance state | ds=").append(dataSourceId).append('\n');
            for (Map.Entry<String, RuleGovernance> e : overrides.entrySet()) {
                sb.append(LINE_OVERRIDE).append(e.getKey()).append('=').append(e.getValue().name()).append('\n');
            }
            sb.append(LINE_CAPTURED).append('=').append(baselineCaptured).append('\n');
            if (baselineCaptured) {
                for (Map.Entry<String, Long> e : baselines.entrySet()) {
                    sb.append(LINE_BASELINE).append(e.getKey()).append('=').append(e.getValue()).append('\n');
                }
            }
            Path tmp = path.resolveSibling(path.getFileName() + ".tmp");
            Files.write(tmp, sb.toString().getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
                    StandardOpenOption.WRITE);
            try {
                Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (java.io.IOException atomicUnsupported) {
                Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Exception e) {
            if (LOG.isWarnEnabled()) {
                LOG.warn("whaleAudit 治理状态文件写入失败，仅内存生效: {}（{}）", path, e.toString());
            }
        }
    }

    private static RuleGovernance parsePhaseOrNull(String value) {
        String v = value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
        if ("enforced".equals(v)) {
            return RuleGovernance.ENFORCED;
        }
        if ("baseline".equals(v)) {
            return RuleGovernance.BASELINE;
        }
        return null;
    }
}
