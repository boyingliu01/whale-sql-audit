package io.github.boyingliu01.whaleaudit.governance;

import io.github.boyingliu01.whaleaudit.api.RuleGovernance;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentMap;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;

/**
 * 治理状态的<b>文件持久化</b>（REQ-G6 / S11 降级）：读回 override 与基线，写回状态文件。
 *
 * <h3>为什么从 {@link GovernanceController} 拆出来</h3>
 * <p>这个类的每个方法都只做一件事：<b>把内存里的三个值（override 表、基线表、
 * 「是否已拍基线」标志）与磁盘上的文本形式互转</b>。它与治理决策（什么档位生效、
 * 何时清除 override）完全无关 —— 后者才是 {@code GovernanceController} 的职责。
 * 混在一起时，控制器读起来像「一个文件 IO 类附带了一些治理逻辑」，
 * 而真正的风险点（原子写、损坏行容错、多数据源路径展开）反而被埋在中间。</p>
 *
 * <h3>S11 降级的核心纪律：文件故障绝不影响治理</h3>
 * <p>状态文件是<b>便利性</b>设施（让 JMX 操作跨重启保留），不是正确性前提。
 * 因此：</p>
 * <ul>
 *   <li>读取失败 → WARN + 当作「没有状态文件」，继续用内存状态；</li>
 *   <li>写入失败 → WARN + 仅内存生效（运维下次从 JMX 重新设置即可）；</li>
 *   <li>单行损坏 → 忽略该行，其余行照常应用（不因一行乱码丢掉整份状态）。</li>
 * </ul>
 * <p>任何一个失败都<b>不抛异常</b>：这条路径由构造期与 JMX 调用触发，
 * 抛异常会让「运维读了个仪表盘」变成「业务初始化失败」。</p>
 *
 * <h3>为什么写文件要「临时文件 + 原子 move」</h3>
 * <p>状态文件会被多个 JMX 线程与生命周期事件触发重写。直接覆盖写时，进程在写入中途
 * 被杀会留下半截文件，下次启动读回的就是残缺状态（可能丢掉全部 override）。
 * 原子 move 保证「读者看到的要么是旧完整文件，要么是新完整文件」。
 * 不支持原子 move 的文件系统（部分网络盘）降级为普通 move —— 此时仍有
 * 「临时文件已写完整」这一层保护，只是不再原子。</p>
 */
final class GovernanceStateStore {
    /** 单行状态序列化时的 StringBuilder 初始容量（一条 override 行约 40–80 字符）。 */
    private static final int OVERRIDE_LINE_CAPACITY = 128;

    private static final Logger LOG = LoggerFactory.getLogger(GovernanceStateStore.class);

    /** 状态文件路径系统属性；支持 {ds} 占位符（按 dataSourceId 展开）；未设置则纯内存 */
    static final String SYS_PROP_STATE_PATH = "whale.audit.governance.state.path";

    private static final String LINE_OVERRIDE = "override.";
    private static final String LINE_BASELINE = "baseline.";
    private static final String LINE_CAPTURED = "baseline.captured";

    private final String dataSourceId;

    /**
     * @param dataSourceId 数据源标识（用于 {@code {ds}} 占位符展开与文件头注释）
     */
    GovernanceStateStore(String dataSourceId) {
        this.dataSourceId = dataSourceId;
    }

    /**
     * 展开状态文件路径。
     *
     * @return 路径；未配置 {@link #SYS_PROP_STATE_PATH} 时 null（纯内存模式）
     */
    Path statePath() {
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
        return Paths.get(trimmed.replace("{ds}", dataSourceId));
    }

    /**
     * 从状态文件恢复进给定的内存状态。
     *
     * <p>「恢复过状态」以<b>解析出至少一条有效记录</b>为判定，而不是「文件存在」：
     * 一个只剩注释与损坏行的文件不该让调用方以为状态已恢复。</p>
     *
     * @param overrides        运行期 override 表（就地写入）
     * @param baselines        基线表（就地写入）
     * @param capturedHolder   「是否已拍基线」的单元素容器（就地写入 {@code [0]}）
     * @return true=至少恢复了一条有效记录
     */
    boolean load(ConcurrentMap<String, RuleGovernance> overrides,
                 ConcurrentMap<String, Long> baselines, boolean[] capturedHolder) {
        Path path = statePath();
        if (path == null || !Files.isRegularFile(path)) {
            return false;
        }
        boolean anyValid = false;
        try {
            for (String line : Files.readAllLines(path, StandardCharsets.UTF_8)) {
                if (applyLine(line, overrides, baselines, capturedHolder)) {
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

    /**
     * 单行应用：返回该行是否构成有效恢复记录。
     *
     * <p>分发顺序 captured → override → baseline 不变：{@code baseline.*} 前缀也匹配
     * {@code baseline.captured} 的前半段，但 captured 先判，因此不会被误当成
     * ruleId 为 {@code captured} 的基线行。</p>
     */
    private static boolean applyLine(String line, ConcurrentMap<String, RuleGovernance> overrides,
                                     ConcurrentMap<String, Long> baselines, boolean[] capturedHolder) {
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
            return applyCapturedLine(value, capturedHolder);
        }
        if (key.startsWith(LINE_OVERRIDE)) {
            return applyOverrideLine(key.substring(LINE_OVERRIDE.length()), value, overrides);
        }
        if (key.startsWith(LINE_BASELINE)) {
            return applyBaselineLine(key.substring(LINE_BASELINE.length()), value, baselines);
        }
        return false;
    }

    /** captured 行：仅 true 视为有效记录；false 行不触发重启自动重拍「复活」基线（盲评 m1 修复） */
    private static boolean applyCapturedLine(String value, boolean[] capturedHolder) {
        if ("true".equalsIgnoreCase(value)) {
            capturedHolder[0] = true;
            return true;
        }
        return false;
    }

    private static boolean applyOverrideLine(String ruleId, String value,
                                             ConcurrentMap<String, RuleGovernance> overrides) {
        RuleGovernance g = parsePhaseOrNull(value);
        if (!ruleId.isEmpty() && g != null) {
            overrides.put(ruleId, g);
            return true;
        }
        return false;
    }

    /** 旧基线仅审计留痕：先恢复，构造器随后自动重拍覆盖 */
    private static boolean applyBaselineLine(String ruleId, String value,
                                             ConcurrentMap<String, Long> baselines) {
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
     * 把内存状态写成状态文件（临时文件 + 原子 move）；失败降级为仅内存 + WARN，不抛异常。
     *
     * <p>{@code synchronized}：防多 JMX 线程并发写同一 tmp 文件交错（盲评 m2）。
     * 锁在 store 实例上而不是控制器上 —— 写文件本来就是 store 的独占资源，
     * 让控制器的方法为此加锁会把 IO 的竞争面扩散到治理决策路径。</p>
     *
     * @param overrides  override 表
     * @param baselines  基线表
     * @param captured   是否已拍基线（false 时不写基线明细：未拍基线时基线表无意义）
     */
    @SuppressFBWarnings(value = {"CRLF_INJECTION_LOGS", "REC_CATCH_EXCEPTION"},
            justification = "日志实参为内部状态/配置值/异常消息，非外部不可信输入，无日志注入面")
    synchronized void persist(Map<String, RuleGovernance> overrides,
                              Map<String, Long> baselines, boolean captured) {
        Path path = statePath();
        if (path == null) {
            return;
        }
        try {
            StringBuilder sb = new StringBuilder(OVERRIDE_LINE_CAPACITY);
            sb.append("# whaleAudit governance state | ds=").append(dataSourceId).append('\n');
            for (Map.Entry<String, RuleGovernance> e : overrides.entrySet()) {
                sb.append(LINE_OVERRIDE).append(e.getKey()).append('=').append(e.getValue().name()).append('\n');
            }
            sb.append(LINE_CAPTURED).append('=').append(captured).append('\n');
            if (captured) {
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
            } catch (IOException atomicUnsupported) {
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
