package io.github.boyingliu01.whaleaudit.explain;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link ExplainPlanParser} / {@link PlanResult} / {@link ExplainConfig} 的单元测试。
 *
 * <p><b>为什么不用 H2</b>（设计 §8.0 明确）：H2 的 {@code EXPLAIN} 输出格式与 MySQL
 * 表格式完全不同，用它断言解析器会把「H2 语义」污染进「MySQL 语义」。因此本测试全部使用
 * <b>手工构造的 MySQL 表格式语料</b>（取自 {@code docs/EXPLAIN-spike-2026-10-22.md} §3.1
 * 与 {@code ExplainSpikeProbeTest} 的真实实测输出），离线可复跑、结论稳定。</p>
 *
 * <p><b>语料的组织方式</b>：每个用例只给出 {@code Map}，用 {@link #row} 按 MySQL 真实列名
 * 逐列构造（{@code id/select_type/table/type/possible_keys/key/key_len/ref/rows/Extra}）。
 * 键的顺序可以任意打乱 —— 这正是「按列名取值而非按列序号」要保证的性质，
 * 见 {@link ByColumnNameNotPosition} 用例。</p>
 *
 * <p><b>容错的语义（为什么「绝不抛异常」）</b>：设计 §8.1 要求「防御性解析」——
 * 判定只依赖 {@code type}/{@code key}/{@code possible_keys}，其余列只作证据；
 * 字段缺失或未知取值一律降级为 {@link PlanResult.AccessType#UNKNOWN} /
 * {@link PlanResult.IndexUsage#NONE}，<b>不得抛出异常</b>。原因有两个：
 * ① 计划采集是 fail-open 旁路（HC-1），解析器抛异常会污染采集侧的失败计数，
 * 把「解析不出」误报成「采集失败」；
 * ② 未来 MySQL 8.x 会新增 {@code type}/{@code Extra} 取值，抛异常的解析器会在
 * 升库当天把采集功能整体变成噪音。降级为 NONE 的语义是「没有计划证据」，
 * 恰好等于 fail-open 期望的结果（保全 WH006 原判定）。
 */
@DisplayName("EXPLAIN 计划解析（MySQL 方言）")
class ExplainPlanParserTest { // NOPMD UseUtilityClass JUnit 测试类须可实例化且非 final

    private static final String TYPE = "type";
    private static final String KEY = "key";
    private static final String POSSIBLE_KEYS = "possible_keys";
    private static final String ROWS = "rows";
    private static final String EXTRA = "Extra";

    /** 被测解析器（无状态，全类共享一个实例 = 顺带验证线程安全性无隐藏状态）。 */
    private final ExplainPlanParser parser = new ExplainPlanParser();

    // ------------------------------------------------------------------
    // 辅助（必须在所有内部类之前定义，满足 InnerTypeLastCheck）
    // ------------------------------------------------------------------

    /**
     * 构造一行 MySQL 表格式计划。
     *
     * <p>只填判定/证据列；{@code id/select_type/table/key_len/ref} 之类对判定无贡献的列
     * 故意不填 —— 这同时验证「解析器不会因为缺列而爆炸」。</p>
     */
    private static Map<String, String> row(String type, String possibleKeys, String key, String rows, String extra) {
        Map<String, String> cols = new LinkedHashMap<String, String>();
        cols.put("id", "1");
        cols.put("select_type", "SIMPLE");
        cols.put("table", "survey");
        cols.put(TYPE, type);
        cols.put(POSSIBLE_KEYS, possibleKeys);
        cols.put(KEY, key);
        cols.put("key_len", "258");
        cols.put("ref", "const");
        cols.put(ROWS, rows);
        cols.put(EXTRA, extra);
        return cols;
    }

    /** 六形态语料的公共构造：只给 type/possible_keys/key，rows/Extra 用默认值。 */
    private static Map<String, String> typedRow(String type, String possibleKeys, String key) {
        return row(type, possibleKeys, key, "1", "");
    }

    /**
     * 每次访问都抛 {@link SQLException} 的 {@link ResultSet} 桩（模拟驱动层/网络层故障）。
     *
     * <p>为什么不引入 Mockito：本用例只需「取任何东西都抛异常」，用动态代理一行即可，
     * 且不引入额外的 mock 框架语义（计划采集的关键行为是「异常不得外溢」，不是「调用了哪个方法」）。</p>
     */
    private static ResultSet throwingResultSet() {
        return (ResultSet) java.lang.reflect.Proxy.newProxyInstance(
                ExplainPlanParserTest.class.getClassLoader(),
                new Class<?>[] {ResultSet.class},
                (proxy, method, args) -> {
                    throw new SQLException("模拟驱动层故障：" + method.getName());
                });
    }

    // ==================================================================
    // 以下为 @Nested 内部类 —— 必须位于所有成员方法与字段之后（InnerTypeLastCheck）
    // ==================================================================

    @Nested
    @DisplayName("六种 accessType 与三值索引有效性判定（设计 §4.2 判据表）")
    class AccessTypeAndIndexUsage {

        @Test
        @DisplayName("type=ALL → AccessType.ALL 且 IndexUsage.NONE（全表扫，无索引可用）")
        void allMeansTableScan() {
            // spike 实测：LOWER(key_hash) = 'abc' → ALL，possible_keys 为 NULL
            PlanResult plan = parser.parse(row("ALL", null, null, "200", "Using where"));

            assertThat(plan.accessType()).isEqualTo(PlanResult.AccessType.ALL);
            assertThat(plan.indexUsage()).isEqualTo(PlanResult.IndexUsage.NONE);
            assertThat(plan.usedKey()).isNull();
            assertThat(plan.possibleKeys()).isNull();
            assertThat(plan.estimatedRows()).isEqualTo(200L);
            assertThat(plan.extra()).isEqualTo("Using where");
        }

        @Test
        @DisplayName("type=index → AccessType.INDEX 且 IndexUsage.FULL_INDEX_SCAN（全索引扫，不降级）")
        void indexMeansFullIndexScan() {
            // 覆盖索引全扫：type=index，key 非空但语义是「扫完整个索引」，不是定位
            PlanResult plan = parser.parse(row("index", null, "idx_status", "200", "Using index"));

            assertThat(plan.accessType()).isEqualTo(PlanResult.AccessType.INDEX);
            assertThat(plan.indexUsage()).isEqualTo(PlanResult.IndexUsage.FULL_INDEX_SCAN);
            assertThat(plan.usedKey()).isEqualTo("idx_status");
        }

        @Test
        @DisplayName("type=ref 且 key 非空 → EFFECTIVE（spike §3.1 的真实输出样式）")
        void refWithKeyIsEffective() {
            // 与 spike 报告 §3.1 的表格式样例逐列一致：| 1 | SIMPLE | survey | ref |
            // idx_key_hash | idx_key_hash | 258 | const | 1 | Using index condition |
            PlanResult plan = parser.parse(row("ref", "idx_key_hash", "idx_key_hash", "1",
                    "Using index condition"));

            assertThat(plan.accessType()).isEqualTo(PlanResult.AccessType.REF);
            assertThat(plan.indexUsage()).isEqualTo(PlanResult.IndexUsage.EFFECTIVE);
            assertThat(plan.usedKey()).isEqualTo("idx_key_hash");
            assertThat(plan.possibleKeys()).isEqualTo("idx_key_hash");
            assertThat(plan.estimatedRows()).isEqualTo(1L);
            assertThat(plan.extra()).isEqualTo("Using index condition");
        }

        @Test
        @DisplayName("type=range 且 key 非空 → EFFECTIVE（DATE(col)=常量 的真误报场景）")
        void rangeWithKeyIsEffective() {
            // spike §6.1 价值证明：DATE(created_at)='2026-05-01' 走 range + idx_created（key_len=5）
            Map<String, String> cols = row("range", "idx_created", "idx_created", "1", "Using where");
            cols.put("key_len", "5");

            PlanResult plan = parser.parse(cols);

            assertThat(plan.accessType()).isEqualTo(PlanResult.AccessType.RANGE);
            assertThat(plan.indexUsage()).isEqualTo(PlanResult.IndexUsage.EFFECTIVE);
            assertThat(plan.usedKey()).isEqualTo("idx_created");
        }

        @Test
        @DisplayName("type=eq_ref 且 key 非空 → EFFECTIVE（JOIN 主键等值）")
        void eqRefWithKeyIsEffective() {
            PlanResult plan = parser.parse(row("eq_ref", "PRIMARY", "PRIMARY", "1", ""));

            assertThat(plan.accessType()).isEqualTo(PlanResult.AccessType.EQ_REF);
            assertThat(plan.indexUsage()).isEqualTo(PlanResult.IndexUsage.EFFECTIVE);
            assertThat(plan.usedKey()).isEqualTo("PRIMARY");
        }

        @Test
        @DisplayName("type=const 且 key 非空 → EFFECTIVE（常量表，设计要求的形态之一）")
        void constWithKeyIsEffective() {
            PlanResult plan = parser.parse(row("const", "PRIMARY", "PRIMARY", "1", "Using index"));

            assertThat(plan.accessType()).isEqualTo(PlanResult.AccessType.CONST);
            assertThat(plan.indexUsage()).isEqualTo(PlanResult.IndexUsage.EFFECTIVE);
        }

        @Test
        @DisplayName("type=system 且 key 非空 → EFFECTIVE（单行系统表）")
        void systemWithKeyIsEffective() {
            PlanResult plan = parser.parse(typedRow("system", "PRIMARY", "PRIMARY"));

            assertThat(plan.accessType()).isEqualTo(PlanResult.AccessType.SYSTEM);
            assertThat(plan.indexUsage()).isEqualTo(PlanResult.IndexUsage.EFFECTIVE);
        }

        @Test
        @DisplayName("key=null 但 possible_keys 非空 → FULL_INDEX_SCAN（索引候选存在却未选用）")
        void keyNullButPossibleKeysPresentIsFullIndexScan() {
            // spike §6.1：YEAR(created_at)=2026 → ALL，possible_keys=idx_created 但 key=NULL。
            // 这是比 possible_keys=null 更强的「索引失效」证据（设计 §4.2 判据表第 3 行）。
            PlanResult plan = parser.parse(row("ALL", "idx_created", null, "200", "Using where"));

            assertThat(plan.accessType()).isEqualTo(PlanResult.AccessType.ALL);
            assertThat(plan.indexUsage()).isEqualTo(PlanResult.IndexUsage.FULL_INDEX_SCAN);
            assertThat(plan.usedKey()).isNull();
            assertThat(plan.possibleKeys()).isEqualTo("idx_created");
        }

        @Test
        @DisplayName("type=ref 但 key 为空串 → 按 key 为空处理，possible_keys 非空则 FULL_INDEX_SCAN")
        void emptyKeyStringTreatedAsNoKey() {
            // 防御性：空串不是有效索引名，不能因为「非 null」就判成 EFFECTIVE
            PlanResult plan = parser.parse(typedRow("ref", "idx_key_hash", ""));

            assertThat(plan.usedKey()).isNull();
            assertThat(plan.indexUsage()).isEqualTo(PlanResult.IndexUsage.FULL_INDEX_SCAN);
        }

        @Test
        @DisplayName("type=ref 但 key=null 且 possible_keys=null → NONE")
        void refWithoutAnyKeyIsNone() {
            PlanResult plan = parser.parse(typedRow("ref", null, null));

            assertThat(plan.accessType()).isEqualTo(PlanResult.AccessType.REF);
            assertThat(plan.indexUsage()).isEqualTo(PlanResult.IndexUsage.NONE);
        }

        @Test
        @DisplayName("type 大小写不敏感：REF / Range / ALL 与 MySQL 原生小写等价")
        void accessTypeIsCaseInsensitive() {
            assertThat(parser.parse(typedRow("REF", null, "idx_a")).indexUsage())
                    .isEqualTo(PlanResult.IndexUsage.EFFECTIVE);
            assertThat(parser.parse(typedRow("Range", null, "idx_a")).accessType())
                    .isEqualTo(PlanResult.AccessType.RANGE);
            assertThat(parser.parse(typedRow("ALL", null, null)).accessType())
                    .isEqualTo(PlanResult.AccessType.ALL);
        }

        @Test
        @DisplayName("AccessType.UNKNOWN 的 UNKNOWN 值不会被误判成 EFFECTIVE")
        void unknownAccessTypeIsNotEffective() {
            PlanResult plan = parser.parse(typedRow("fulltext", "ft_idx", null));

            assertThat(plan.accessType()).isEqualTo(PlanResult.AccessType.UNKNOWN);
            assertThat(plan.indexUsage()).isEqualTo(PlanResult.IndexUsage.FULL_INDEX_SCAN);
        }
    }

    @Nested
    @DisplayName("只按列名取值，绝不按列序号（跨 MySQL 5.7/8.0/MariaDB 版本兼容）")
    class ByColumnNameNotPosition {

        @Test
        @DisplayName("列顺序打乱后判定结果不变（版本列顺序差异不改变结论）")
        void columnOrderDoesNotMatter() {
            Map<String, String> shuffled = new LinkedHashMap<String, String>();
            // 故意把 Extra/rows 放最前、type 放最后：按序号取值的实现会把它读成 id/select_type 等
            shuffled.put(EXTRA, "Using where");
            shuffled.put(ROWS, "200");
            shuffled.put(KEY, null);
            shuffled.put(POSSIBLE_KEYS, "idx_created");
            shuffled.put(TYPE, "ALL");

            PlanResult plan = parser.parse(shuffled);

            assertThat(plan.accessType()).isEqualTo(PlanResult.AccessType.ALL);
            assertThat(plan.indexUsage()).isEqualTo(PlanResult.IndexUsage.FULL_INDEX_SCAN);
            assertThat(plan.estimatedRows()).isEqualTo(200L);
            assertThat(plan.extra()).isEqualTo("Using where");
        }

        @Test
        @DisplayName("列名大小写不敏感：Type / KEY / possible_keys / ROWS 均能命中")
        void columnNameIsCaseInsensitive() {
            Map<String, String> cols = new LinkedHashMap<String, String>();
            cols.put("Type", "RANGE");
            cols.put("Possible_Keys", "idx_created");
            cols.put("KEY", "idx_created");
            cols.put("Rows", "42");
            cols.put("EXTRA", "Using index condition");

            PlanResult plan = parser.parse(cols);

            assertThat(plan.accessType()).isEqualTo(PlanResult.AccessType.RANGE);
            assertThat(plan.indexUsage()).isEqualTo(PlanResult.IndexUsage.EFFECTIVE);
            assertThat(plan.usedKey()).isEqualTo("idx_created");
            assertThat(plan.possibleKeys()).isEqualTo("idx_created");
            assertThat(plan.estimatedRows()).isEqualTo(42L);
            assertThat(plan.extra()).isEqualTo("Using index condition");
        }

        @Test
        @DisplayName("多出的无关列（MariaDB 12.x 的 10 列之外）不影响判定")
        void extraColumnsAreIgnored() {
            Map<String, String> cols = typedRow("ALL", null, null);
            cols.put("filtered", "100.00");
            cols.put("rows_examined_per_scan", "200");
            cols.put("used_key_parts", "id");

            PlanResult plan = parser.parse(cols);

            assertThat(plan.accessType()).isEqualTo(PlanResult.AccessType.ALL);
            assertThat(plan.indexUsage()).isEqualTo(PlanResult.IndexUsage.NONE);
        }
    }

    @Nested
    @DisplayName("容错：字段缺失 / null / 未知取值一律降级，绝不抛异常")
    class LenientOnMissingAndUnknown {

        @Test
        @DisplayName("整行缺 type 列 → AccessType.UNKNOWN 且 IndexUsage.NONE，不抛异常")
        void missingTypeColumnDoesNotThrow() {
            // 关键安全性质：type 是判定 EFFECTIVE 的必要条件（设计 §4.2 判据表第一行要求
            // 「type ∈ {ref,range,eq_ref,const,system} 且 key 非空」）。
            // 缺了 type 绝不能仅凭 key 非空就判 EFFECTIVE —— 那会让 WH006 在证据不全时被降级（漏报方向）。
            Map<String, String> cols = new LinkedHashMap<String, String>();
            cols.put(KEY, "idx_a");
            cols.put(POSSIBLE_KEYS, "idx_a");

            PlanResult plan = parser.parse(cols);

            assertThat(plan.accessType()).isEqualTo(PlanResult.AccessType.UNKNOWN);
            assertThat(plan.indexUsage()).isEqualTo(PlanResult.IndexUsage.NONE);
        }

        @Test
        @DisplayName("type 列为 null 值 → UNKNOWN；key/possible_keys 均缺失 → NONE")
        void nullTypeValueDegradesToUnknown() {
            Map<String, String> cols = new LinkedHashMap<String, String>();
            cols.put(TYPE, null);

            PlanResult plan = parser.parse(cols);

            assertThat(plan.accessType()).isEqualTo(PlanResult.AccessType.UNKNOWN);
            assertThat(plan.indexUsage()).isEqualTo(PlanResult.IndexUsage.NONE);
            assertThat(plan.usedKey()).isNull();
            assertThat(plan.possibleKeys()).isNull();
            assertThat(plan.estimatedRows()).isZero();
            assertThat(plan.extra()).isNull();
        }

        @Test
        @DisplayName("完全空表（Map 为空）→ UNKNOWN + NONE，不抛异常")
        void emptyRowDoesNotThrow() {
            PlanResult plan = parser.parse(new LinkedHashMap<String, String>());

            assertThat(plan.accessType()).isEqualTo(PlanResult.AccessType.UNKNOWN);
            assertThat(plan.indexUsage()).isEqualTo(PlanResult.IndexUsage.NONE);
        }

        @Test
        @DisplayName("null 的 Map 入参 → UNKNOWN + NONE，不抛异常（fail-open）")
        void nullMapDoesNotThrow() {
            PlanResult plan = parser.parse((Map<String, String>) null);

            assertThat(plan.accessType()).isEqualTo(PlanResult.AccessType.UNKNOWN);
            assertThat(plan.indexUsage()).isEqualTo(PlanResult.IndexUsage.NONE);
            assertThat(plan.estimatedRows()).isZero();
        }

        @Test
        @DisplayName("未知 type 取值（MySQL 8.x 新形态）→ UNKNOWN，不抛异常")
        void unknownTypeValueDegradesToUnknown() {
            PlanResult plan = parser.parse(typedRow("skip_scan_something_new", null, null));

            assertThat(plan.accessType()).isEqualTo(PlanResult.AccessType.UNKNOWN);
            assertThat(plan.indexUsage()).isEqualTo(PlanResult.IndexUsage.NONE);
        }

        @Test
        @DisplayName("未知 Extra 取值（Using index for skip scan）原样保留，不参与判定、不抛异常")
        void unknownExtraValueIsPreservedVerbatim() {
            // 设计 §8.1：Extra 只作证据，未知值原样保留（不丢信息，供人工复核）
            PlanResult plan = parser.parse(row("REF", null, "idx_a", "1", "Using index for skip scan"));

            assertThat(plan.extra()).isEqualTo("Using index for skip scan");
            assertThat(plan.indexUsage()).isEqualTo(PlanResult.IndexUsage.EFFECTIVE);
        }

        @Test
        @DisplayName("rows 非法/缺失/为 null 字符串 → estimatedRows=0，不抛异常")
        void unparsableRowsDegradesToZero() {
            assertThat(parser.parse(row("ALL", null, null, "not-a-number", "")).estimatedRows()).isZero();
            assertThat(parser.parse(row("ALL", null, null, null, "")).estimatedRows()).isZero();
            assertThat(parser.parse(row("ALL", null, null, "", "")).estimatedRows()).isZero();
            // MySQL 的 rows 列声明为 BIGINT，但历史上某些代理/中间件会返回 "200.0"
            assertThat(parser.parse(row("ALL", null, null, "200.0", "")).estimatedRows()).isZero();
        }

        @Test
        @DisplayName("rows 为超大值时不溢出成负数（防御性解析）")
        void hugeRowsDoesNotOverflowToNegative() {
            assertThat(parser.parse(row("ALL", null, null, String.valueOf(Long.MAX_VALUE), ""))
                    .estimatedRows()).isEqualTo(Long.MAX_VALUE);
            assertThat(parser.parse(row("ALL", null, null, "999999999999999999999999", ""))
                    .estimatedRows()).isZero();
        }

        @Test
        @DisplayName("所有列都是空白字符串 → 等同缺失，UNKNOWN + NONE")
        void blankValuesAreTreatedAsMissing() {
            PlanResult plan = parser.parse(row("   ", "  ", "   ", "  ", "   "));

            assertThat(plan.accessType()).isEqualTo(PlanResult.AccessType.UNKNOWN);
            assertThat(plan.indexUsage()).isEqualTo(PlanResult.IndexUsage.NONE);
            assertThat(plan.usedKey()).isNull();
            assertThat(plan.possibleKeys()).isNull();
            assertThat(plan.estimatedRows()).isZero();
            assertThat(plan.extra()).isNull();
        }

        @Test
        @DisplayName("parse(ResultSet) 对 SQLException 同样 fail-open：返回降级结果而非抛出")
        void parseResultSetFailOpenOnSqlException() {
            // 采集侧用 try/finally 归还连接；若解析器把 SQLException 抛给调用方，
            // 会被计成「采集失败」并可能触发熔断，与「解析不出只是没有证据」的语义错配。
            // 用「每次访问元数据都抛 SQLException」的 ResultSet 桩模拟驱动层异常。
            PlanResult plan = parser.parse(throwingResultSet());

            assertThat(plan.accessType()).isEqualTo(PlanResult.AccessType.UNKNOWN);
            assertThat(plan.indexUsage()).isEqualTo(PlanResult.IndexUsage.NONE);
            assertThat(plan.estimatedRows()).isZero();
        }

        @Test
        @DisplayName("parse(null ResultSet) → 降级结果，不抛 NPE（fail-open）")
        void nullResultSetDoesNotThrow() {
            PlanResult plan = parser.parse((ResultSet) null);

            assertThat(plan.accessType()).isEqualTo(PlanResult.AccessType.UNKNOWN);
            assertThat(plan.indexUsage()).isEqualTo(PlanResult.IndexUsage.NONE);
        }
    }

    @Nested
    @DisplayName("PlanResult 不可变性与默认值")
    class PlanResultShape {

        @Test
        @DisplayName("parse 出的 usedKey/possibleKeys 为 trimmed 值，避免 'idx_a ' 这类空白污染缓存键比较")
        void keysAreTrimmed() {
            PlanResult plan = parser.parse(row("ref", " idx_a ", " idx_a ", "1", ""));

            assertThat(plan.usedKey()).isEqualTo("idx_a");
            assertThat(plan.possibleKeys()).isEqualTo("idx_a");
            assertThat(plan.indexUsage()).isEqualTo(PlanResult.IndexUsage.EFFECTIVE);
        }

        @Test
        @DisplayName("枚举取值集合与设计 §4.2 完全一致（防止后续被悄悄扩张）")
        void enumSurfaceMatchesDesign() {
            assertThat(PlanResult.AccessType.values()).containsExactly(
                    PlanResult.AccessType.ALL, PlanResult.AccessType.INDEX, PlanResult.AccessType.RANGE,
                    PlanResult.AccessType.REF, PlanResult.AccessType.EQ_REF, PlanResult.AccessType.CONST,
                    PlanResult.AccessType.SYSTEM, PlanResult.AccessType.UNKNOWN);
            assertThat(PlanResult.IndexUsage.values()).containsExactly(
                    PlanResult.IndexUsage.EFFECTIVE, PlanResult.IndexUsage.FULL_INDEX_SCAN,
                    PlanResult.IndexUsage.NONE);
        }
    }

    @Nested
    @DisplayName("ExplainConfig：默认值 + fromProperties fail-safe")
    class ConfigDefaultsAndFailSafe {

        @Test
        @DisplayName("builder 缺省构造的默认值与设计 §6 一致（全部关闭，参数取保守默认）")
        void defaultsMatchDesign() {
            ExplainConfig cfg = ExplainConfig.builder().build();

            assertThat(cfg.isEnabled()).isFalse();
            assertThat(cfg.isCorroborate()).isFalse();
            assertThat(cfg.getDialect()).isEqualTo("mysql");
            assertThat(cfg.getSampleThreshold()).isEqualTo(10);
            assertThat(cfg.getRateLimitPerSecond()).isEqualTo(10);
            assertThat(cfg.getQueueSize()).isEqualTo(1024);
            assertThat(cfg.getCacheTtlSeconds()).isEqualTo(300L);
            assertThat(cfg.getCacheMaxEntries()).isEqualTo(2000);
            assertThat(cfg.getNegativeMemoryTtlSeconds()).isEqualTo(1800L);
            assertThat(cfg.getMaxTrackedFingerprints()).isEqualTo(10000);
        }

        @Test
        @DisplayName("fromProperties(空的 Properties) → 采用默认值，不抛异常")
        void emptyPropertiesUsesDefaults() {
            ExplainConfig cfg = ExplainConfig.fromProperties(new Properties());

            assertThat(cfg.isEnabled()).isFalse();
            assertThat(cfg.getSampleThreshold()).isEqualTo(10);
            assertThat(cfg.getQueueSize()).isEqualTo(1024);
        }

        @Test
        @DisplayName("fromProperties(null) → 采用默认值，不抛异常（fail-safe）")
        void nullPropertiesUsesDefaults() {
            ExplainConfig cfg = ExplainConfig.fromProperties(null);

            assertThat(cfg.isEnabled()).isFalse();
            assertThat(cfg.getCacheTtlSeconds()).isEqualTo(300L);
        }

        @Test
        @DisplayName("fromProperties 正确读取全部 whale.audit.explain.* 键")
        void readsAllKeys() {
            Properties props = new Properties();
            props.setProperty("whale.audit.explain.enabled", "true");
            props.setProperty("whale.audit.explain.corroborate", "true");
            props.setProperty("whale.audit.explain.dialect", "mariadb");
            props.setProperty("whale.audit.explain.sample-threshold", "3");
            props.setProperty("whale.audit.explain.rate-limit", "5");
            props.setProperty("whale.audit.explain.queue-size", "64");
            props.setProperty("whale.audit.explain.cache-ttl-seconds", "60");
            props.setProperty("whale.audit.explain.cache-max-entries", "100");
            props.setProperty("whale.audit.explain.negative-memory-ttl-seconds", "900");
            props.setProperty("whale.audit.explain.max-tracked-fingerprints", "500");

            ExplainConfig cfg = ExplainConfig.fromProperties(props);

            assertThat(cfg.isEnabled()).isTrue();
            assertThat(cfg.isCorroborate()).isTrue();
            assertThat(cfg.getDialect()).isEqualTo("mariadb");
            assertThat(cfg.getSampleThreshold()).isEqualTo(3);
            assertThat(cfg.getRateLimitPerSecond()).isEqualTo(5);
            assertThat(cfg.getQueueSize()).isEqualTo(64);
            assertThat(cfg.getCacheTtlSeconds()).isEqualTo(60L);
            assertThat(cfg.getCacheMaxEntries()).isEqualTo(100);
            assertThat(cfg.getNegativeMemoryTtlSeconds()).isEqualTo(900L);
            assertThat(cfg.getMaxTrackedFingerprints()).isEqualTo(500);
        }

        @Test
        @DisplayName("非法布尔值 → 回落默认值 false，不抛异常（REQ-E6 fail-safe）")
        void illegalBooleanFallsBack() {
            Properties props = new Properties();
            props.setProperty("whale.audit.explain.enabled", "yes-please");
            props.setProperty("whale.audit.explain.corroborate", "1");

            ExplainConfig cfg = ExplainConfig.fromProperties(props);

            assertThat(cfg.isEnabled()).isFalse();
            assertThat(cfg.isCorroborate()).isFalse();
        }

        @Test
        @DisplayName("非法整数/非正数 → 回落默认值，不抛异常")
        void illegalIntsFallBack() {
            Properties props = new Properties();
            props.setProperty("whale.audit.explain.sample-threshold", "abc");
            props.setProperty("whale.audit.explain.rate-limit", "0");
            props.setProperty("whale.audit.explain.queue-size", "-1");
            props.setProperty("whale.audit.explain.cache-max-entries", "not-a-number");

            ExplainConfig cfg = ExplainConfig.fromProperties(props);

            assertThat(cfg.getSampleThreshold()).isEqualTo(10);
            assertThat(cfg.getRateLimitPerSecond()).isEqualTo(10);
            assertThat(cfg.getQueueSize()).isEqualTo(1024);
            assertThat(cfg.getCacheMaxEntries()).isEqualTo(2000);
        }

        @Test
        @DisplayName("非法 long → 回落默认值；空白值等同未配置")
        void illegalLongAndBlankFallBack() {
            Properties props = new Properties();
            props.setProperty("whale.audit.explain.cache-ttl-seconds", "60s");
            props.setProperty("whale.audit.explain.negative-memory-ttl-seconds", "   ");
            props.setProperty("whale.audit.explain.max-tracked-fingerprints", "");

            ExplainConfig cfg = ExplainConfig.fromProperties(props);

            assertThat(cfg.getCacheTtlSeconds()).isEqualTo(300L);
            assertThat(cfg.getNegativeMemoryTtlSeconds()).isEqualTo(1800L);
            assertThat(cfg.getMaxTrackedFingerprints()).isEqualTo(10000);
        }

        @Test
        @DisplayName("dialect 规范化：trim + 小写；空白方言回落 mysql")
        void dialectIsNormalized() {
            Properties props = new Properties();
            props.setProperty("whale.audit.explain.dialect", "  MySQL ");
            assertThat(ExplainConfig.fromProperties(props).getDialect()).isEqualTo("mysql");

            Properties blank = new Properties();
            blank.setProperty("whale.audit.explain.dialect", "   ");
            assertThat(ExplainConfig.fromProperties(blank).getDialect()).isEqualTo("mysql");
        }

        @Test
        @DisplayName("布尔值容错：常见变体（TRUE/True/0/false）能识别，其余回落默认")
        void booleanVariants() {
            assertThat(ExplainConfig.fromProperties(prop("whale.audit.explain.enabled", "TRUE")).isEnabled())
                    .isTrue();
            assertThat(ExplainConfig.fromProperties(prop("whale.audit.explain.enabled", "False")).isEnabled())
                    .isFalse();
        }

        @Test
        @DisplayName("不可变：builder 的后续修改不影响已构建实例")
        void builtConfigIsImmutable() {
            ExplainConfig.Builder b = ExplainConfig.builder().enabled(true);
            ExplainConfig cfg = b.build();
            b.enabled(false);

            assertThat(cfg.isEnabled()).isTrue();
        }

        private Properties prop(String key, String value) {
            Properties p = new Properties();
            p.setProperty(key, value);
            return p;
        }
    }

    @Nested
    @DisplayName("ExplainConnectionProvider 契约：只声明 borrow()，且不暴露任何 Druid 类型")
    class ProviderContract {

        @Test
        @DisplayName("接口只有一个抽象方法，返回类型是 java.sql.Connection（分层约束 AC-10/AC-12）")
        void borrowIsTheOnlyMethodAndUsesJdkType() {
            java.lang.reflect.Method[] methods = ExplainConnectionProvider.class.getDeclaredMethods();

            assertThat(methods).hasSize(1);
            assertThat(methods[0].getName()).isEqualTo("borrow");
            assertThat(methods[0].getReturnType()).isEqualTo(Connection.class);
            // 声明抛 SQLException（不是 RuntimeException）：调用方必须显式处理借连接失败
            assertThat(methods[0].getExceptionTypes()).containsExactly(SQLException.class);
        }

        @Test
        @DisplayName("接口签名中不出现任何 com.alibaba.druid 类型（explain 层不依赖 Druid）")
        void noDruidTypeInSignature() {
            assertThat(ExplainConnectionProvider.class.getDeclaredMethods()[0]
                    .getReturnType().getName()).startsWith("java.sql.");
        }
    }
}
