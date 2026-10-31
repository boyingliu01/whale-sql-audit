package io.github.boyingliu01.whaleaudit.explain;

import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;

/**
 * MySQL {@code EXPLAIN} 表格式解析器：把一行计划转成 {@link PlanResult}。
 *
 * <h3>一、为什么只按列名取值，绝不按列序号</h3>
 * <p>MySQL 表格式的列顺序是「<b>逻辑上</b>」固定的
 * （{@code id, select_type, table, partitions, type, possible_keys, key, key_len, ref, rows, filtered, Extra}），
 * 但跨版本与跨实现并不保证：{@code partitions} 列只在 5.1+ 出现、
 * MariaDB 与 MySQL 的列集合已经分化、部分中间件/代理会自行增删列。
 * 一旦按序号取值（{@code rs.getString(4)}），升一次库就可能把 {@code rows} 读成 {@code table}，
 * <b>而错误不会被任何断言发现</b>——它只是安静地得出错误结论。
 * 按列名取值（{@code getString("type")}）则对列顺序完全免疫，唯一前提是列名稳定，
 * 而列名是 MySQL 的对外契约（§8.1 NFR-6 明确要求）。</p>
 *
 * <p>配套措施：列名匹配<b>大小写不敏感</b>——MySQL 返回小写，但 JDBC 驱动的
 * {@code getColumnLabel} 在部分版本/配置（如 {@code lower_case_table_names} 相关路径）
 * 下可能返回大写，保险起见统一归一化后比对。</p>
 *
 * <h3>二、为什么字段缺失或未知取值一律容错，绝不抛异常</h3>
 * <ol>
 *   <li><b>语义匹配 fail-open</b>（HC-1）：解析不出计划 = 「没有计划证据」，
 *       正确后果是<b>保全</b> WH006 的原判定。抛异常会让「解析失败」被采集侧计成
 *       「采集失败」甚至触发熔断，把「少一条证据」升级成「整个特性不可用」。</li>
 *   <li><b>跨版本前向兼容</b>：MySQL 8.x 会持续新增 {@code type} 与 {@code Extra} 取值。
 *       白名单 + 抛异常的解析器会在升库当天把采集功能整体变成噪音；
 *       而「未知 → {@link PlanResult.AccessType#UNKNOWN}」只是少一个可降级的机会，
 *       不会产生错误结论（UNKNOWN 不可能是 EFFECTIVE）。</li>
 *   <li><b>驱动层异常同理</b>：{@link #parse(ResultSet)} 内部已把 {@code java.sql.SQLException}
 *       收敛为降级结果，调用方无需再包一层 try/catch 也不会让异常外溢到业务路径。</li>
 * </ol>
 * <p>注意「容错」不等于「静默」：降级结果中的 {@code UNKNOWN}/{@code NONE} 是显式可观测的值，
 * 采集侧据此计 {@code planParseDegraded}（REQ-E2 验收项），不会无声无息。</p>
 *
 * <h3>三、判定只用三列</h3>
 * <p>判据严格照设计 §4.2 的表格，只用 {@code type} / {@code key} / {@code possible_keys}；
 * {@code rows} / {@code Extra} / {@code key_len} 等仅作证据。
 * 这样跨版本兼容性由「判定面最小化」保证，而不是靠穷举版本差异（§8.1）。</p>
 *
 * <p>本类无状态、线程安全，可全进程共享一个实例。</p>
 */
public final class ExplainPlanParser implements PlanParser {

    static final String COL_TYPE = "type";
    static final String COL_KEY = "key";
    static final String COL_POSSIBLE_KEYS = "possible_keys";
    static final String COL_ROWS = "rows";
    static final String COL_EXTRA = "Extra";

    /**
     * MySQL {@code type} 列的已知取值 → 枚举。
     *
     * <p>键为大写（查表前统一 {@code toUpperCase}）。表外的取值一律 UNKNOWN，
     * 由 {@link #toAccessType} 兜底 —— 「已知」与「未知」在结构上分离，
     * 避免 if 链既长又难以证明是否覆盖完备。</p>
     */
    private static final Map<String, PlanResult.AccessType> KNOWN_ACCESS_TYPES;

    static {
        Map<String, PlanResult.AccessType> m = new LinkedHashMap<String, PlanResult.AccessType>();
        m.put("ALL", PlanResult.AccessType.ALL);
        m.put("INDEX", PlanResult.AccessType.INDEX);
        m.put("RANGE", PlanResult.AccessType.RANGE);
        m.put("REF", PlanResult.AccessType.REF);
        m.put("EQ_REF", PlanResult.AccessType.EQ_REF);
        m.put("CONST", PlanResult.AccessType.CONST);
        m.put("SYSTEM", PlanResult.AccessType.SYSTEM);
        KNOWN_ACCESS_TYPES = Collections.unmodifiableMap(m);
    }

    /**
     * 可用于「索引定位」的 access type —— EFFECTIVE 的必要条件之一。
     *
     * <p>刻意<b>不含</b> {@code INDEX}（全索引扫）与 {@code ALL}：两者都不定位索引，
     * 不构成「索引有效」的证据。</p>
     */
    private static final Set<PlanResult.AccessType> INDEXABLE_ACCESS_TYPES = Collections.unmodifiableSet(
            new LinkedHashSet<PlanResult.AccessType>(Arrays.asList(
                    PlanResult.AccessType.REF,
                    PlanResult.AccessType.RANGE,
                    PlanResult.AccessType.EQ_REF,
                    PlanResult.AccessType.CONST,
                    PlanResult.AccessType.SYSTEM)));

    /**
     * 解析 {@code ResultSet} 的<b>当前行</b>（调用方负责先 {@code next()}）。
     *
     * <p>方法签名不声明 {@code throws SQLException}：这是刻意的 fail-open 设计，
     * 内部把驱动层异常收敛为 {@link PlanResult#unknown()}，调用方（采集线程）
     * 不必为「解析」单独准备失败分支，也不存在把解析异常误判成采集异常的路径。</p>
     *
     * @param rs 指向当前计划行的结果集，可为 null（返回降级结果）
     * @return 永不为 null 的解析结果
     */
    @SuppressFBWarnings(value = "REC_CATCH_EXCEPTION",
            justification = "REC_CATCH_EXCEPTION 捕获宽异常正是本方法的契约：解析是旁路只读动作，"
                    + "驱动层可能抛 SQLException 也可能抛 IllegalStateException（已关闭的 ResultSet），"
                    + "两类都必须收敛为 unknown() 才满足 HC-1 fail-open；"
                    + "不收窄到具体类型是因为「哪些运行期异常会被驱动抛出」不属本项目的可控契约")
    @Override
    public PlanResult parse(ResultSet rs) {
        if (rs == null) {
            return PlanResult.unknown();
        }
        try {
            ResultSetMetaData md = rs.getMetaData();
            int columnCount = md.getColumnCount();
            // 读全部列到 Map 再统一按列名取值：既满足「只按列名」的原则，
            // 也让 Map 版本与 ResultSet 版本共用同一套判定逻辑（单一事实来源）。
            Map<String, String> cols = new LinkedHashMap<String, String>();
            for (int i = 1; i <= columnCount; i++) {
                String label = md.getColumnLabel(i);
                if (label == null) {
                    continue;
                }
                cols.put(label, rs.getString(i));
            }
            return parseRow(cols);
        } catch (Exception e) {
            // fail-open（HC-1）：解析是旁路能力的「读」动作，任何读取侧的意外都不得外溢给采集线程。
            // 这里刻意用 Exception 而非 SQLException，覆盖两类真实故障：
            //   ① 驱动层故障（连接被断、超时）→ SQLException；
            //   ② 部分驱动对已关闭的 ResultSet 抛 IllegalStateException/NullPointerException
            //      （非 SQLException），若只 catch SQLException 会漏掉这一类。
            // 不捕获 Throwable 是有意的边界：Error（OOM/StackOverflow）不应被静默吞掉。
            return PlanResult.unknown();
        }
    }

    /**
     * 解析一行 MySQL 表格式计划（Map 版本，便于单测与跨格式复用）。
     *
     * @param columns 列名 → 列值；列名大小写不敏感，可为 null
     * @return 永不为 null 的解析结果
     */
    public PlanResult parse(Map<String, String> columns) {
        if (columns == null) {
            return PlanResult.unknown();
        }
        return parseRow(columns);
    }

    private PlanResult parseRow(Map<String, String> columns) {
        Map<String, String> normalized = normalizeKeys(columns);
        PlanResult.AccessType accessType = toAccessType(value(normalized, COL_TYPE));
        String usedKey = value(normalized, COL_KEY);
        String possibleKeys = value(normalized, COL_POSSIBLE_KEYS);
        long rows = toRows(value(normalized, COL_ROWS));
        String extra = value(normalized, COL_EXTRA);
        return new PlanResult(accessType, toIndexUsage(accessType, usedKey, possibleKeys),
                usedKey, possibleKeys, rows, extra);
    }

    /**
     * 列名归一化：小写 + trim。
     *
     * <p>用 {@code LinkedHashMap} 保留原始顺序（便于诊断输出），
     * 同名键（仅大小写不同）以首次出现为准——不同版本不会真实出现这种冲突，
     * 这里只是给出确定行为而非随机覆盖。</p>
     */
    private static Map<String, String> normalizeKeys(Map<String, String> columns) {
        Map<String, String> normalized = new LinkedHashMap<String, String>();
        for (Map.Entry<String, String> e : columns.entrySet()) {
            String key = e.getKey();
            if (key == null) {
                continue;
            }
            String lower = key.trim().toLowerCase(Locale.ROOT);
            if (!normalized.containsKey(lower)) {
                normalized.put(lower, e.getValue());
            }
        }
        return normalized;
    }

    /**
     * 取列值：trim；null 与空白一律视为「缺失」（返回 null）。
     *
     * <p>为什么不把空串原样返回：{@code key=""} 不是有效索引名，
     * 若当「非空」处理会误判成 EFFECTIVE，直接导致 WH006 被错误降级（漏报方向）。</p>
     */
    private static String value(Map<String, String> normalized, String column) {
        String raw = normalized.get(column.toLowerCase(Locale.ROOT));
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /**
     * {@code type} → 枚举；未知/缺失一律 {@link PlanResult.AccessType#UNKNOWN}（大小写不敏感）。
     *
     * <p>用查表而非 if 链实现：一是把环复杂度压到阈值内（项目门禁 CCN &lt;= 5），
     * 二是「已知取值」与「未知兜底」在代码结构上一目了然 ——
     * 新增取值只需往表里加一行，不必改控制流。</p>
     *
     * <p>表里没有的取值（fulltext / ref_or_null / index_merge / range_checked / 未来新值）
     * 一律 UNKNOWN：宁可「没有可降级的证据」，也不能把它们当成 EFFECTIVE 去降级（漏报方向）。</p>
     */
    static PlanResult.AccessType toAccessType(String type) {
        if (type == null) {
            return PlanResult.AccessType.UNKNOWN;
        }
        PlanResult.AccessType known = KNOWN_ACCESS_TYPES.get(type.trim().toUpperCase(Locale.ROOT));
        return known == null ? PlanResult.AccessType.UNKNOWN : known;
    }

    /**
     * 索引有效性判定，<b>严格按设计 §4.2 判据表</b>，顺序即优先级：
     * <ol>
     *   <li>{@code type == index} → {@code FULL_INDEX_SCAN}（全索引扫）</li>
     *   <li>{@code key} 为空但 {@code possible_keys} 非空 → {@code FULL_INDEX_SCAN}
     *       （索引候选存在却未选用）</li>
     *   <li>{@code type} ∈ {ref, range, eq_ref, const, system} 且 {@code key} 非空 → {@code EFFECTIVE}</li>
     *   <li>{@code type == all} → {@code NONE}</li>
     *   <li>其他/缺失 → {@code NONE}</li>
     * </ol>
     * <p>第 1、2 条排在 {@code EFFECTIVE} 之前是必要的：MySQL 可能给出
     * {@code type=index, key=idx_x}（覆盖索引全扫，{@code key} 非空），
     * 若先判 {@code key} 非空就会把它错判成 EFFECTIVE。</p>
     *
     * <p><b>{@code type} 是 EFFECTIVE 的必要条件</b>：缺 {@code type} 时即便
     * {@code key} 非空也<b>不</b>返回 EFFECTIVE（而是落到 NONE）。
     * 这条刻意的「证据不全就不下有利结论」是本解析器最重要的安全性质 ——
     * EFFECTIVE 是唯一允许把 WH006 降级的形态，任何放宽都会直接转化为漏报面。</p>
     */
    static PlanResult.IndexUsage toIndexUsage(PlanResult.AccessType accessType,
                                             String usedKey,
                                             String possibleKeys) {
        // ① 全索引扫，或「索引候选存在却未选用」：都不是「索引有效」，必须先于 EFFECTIVE 判掉
        if (isFullIndexScan(accessType, usedKey, possibleKeys)) {
            return PlanResult.IndexUsage.FULL_INDEX_SCAN;
        }
        // ② 唯一允许 EFFECTIVE 的形态：可索引定位的 access type + 确实选中了索引
        if (usedKey != null && INDEXABLE_ACCESS_TYPES.contains(accessType)) {
            return PlanResult.IndexUsage.EFFECTIVE;
        }
        // ③ type=ALL 与「其他/缺失」在此合并为 NONE：两者对 WH006 的结论都是「不降级」
        return PlanResult.IndexUsage.NONE;
    }

    /**
     * 是否属于「全索引扫」类 —— 都不是「索引有效」的证据。
     *
     * <p>两种情况：{@code type=index}（扫整棵索引树）；
     * 或 {@code key} 为空但 {@code possible_keys} 非空（索引候选存在却未被选用，
     * 即 spike 中 {@code YEAR(col)} 的形态 —— 这比 {@code possible_keys} 也为空
     * 更强地说明「索引本该能用却没用」）。</p>
     */
    private static boolean isFullIndexScan(PlanResult.AccessType accessType,
                                           String usedKey,
                                           String possibleKeys) {
        if (accessType == PlanResult.AccessType.INDEX) {
            return true;
        }
        return usedKey == null && possibleKeys != null;
    }

    /**
     * {@code rows} → long；缺失/非整数/超范围一律 0。
     *
     * <p>{@code rows} 只是证据列（不进判定），所以「解析不出」用 0 表达足够，
     * 无需为此引入 Optional 或异常。MySQL 声明该列为 BIGINT，
     * 但中间件偶见返回 {@code "200.0"} 之类，故按严格整数解析并容错。</p>
     */
    static long toRows(String rows) {
        if (rows == null) {
            return 0L;
        }
        try {
            return Long.parseLong(rows.trim());
        } catch (NumberFormatException e) {
            return 0L;
        }
    }
}
