package io.github.boyingliu01.whaleaudit.explain;

import com.alibaba.druid.DbType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link EffectiveDialect} 的方言推导契约（ADR-004 / AC-001b）。
 *
 * <h3>一、这个类守的是「方言决定采什么、怎么采、失败怎么分类」</h3>
 * <p>有效方言由两个来源决定：显式 {@code whale.audit.explain.dialect} 与
 * {@code AuditConfig.dbType}。三处下游行为全部由它决定 ——
 * EXPLAIN 前缀（{@code EXPLAIN } vs {@code EXPLAIN (FORMAT JSON) }）、
 * 语句解析方言、以及权限拒绝的识别口径（MySQL vendor code vs PG SQLState）。
 * 推导错任何一处，PG 部署就会用 MySQL 的方式去读 PG 的计划，
 * 结果是「静默地读不出计划」，比报错更危险。</p>
 *
 * <h3>二、为什么必须逐组合断言，而不是只测 happy path</h3>
 * <p>推导规则有 7 种组合，其中三组是<b>反直觉</b>的：</p>
 * <ul>
 *   <li>显式方言<b>优先于</b> dbType（哪怕两者冲突）；</li>
 *   <li>{@code dbtype=other}（Oracle 等）<b>不</b>触发 mismatch ——
 *       「本项目不认识这个库」与「运维写错了方言」是两回事；</li>
 *   <li>mismatch 与 unsupported <b>正交</b>：同一请求可以既冲突又不可采集。</li>
 * </ul>
 * <p>只测「dbtype=postgresql → postgresql」的话，上面三条一条都测不到。</p>
 *
 * <h3>三、一次性 WARN 的口径</h3>
 * <p>mismatch 的 WARN 与计数发生在<b>装配期</b>（{@link PlanCollectorFactory}），
 * 因此天然「每 Filter 实例 × 每数据源一次」——
 * Druid 对每个 Filter 实例的每个数据源只调用一次 {@code init}。
 * 本类用两个独立实例断言各计 1 次，正是为了钉住这个「各算各的」语义。</p>
 */
@DisplayName("有效方言推导（ADR-004 / AC-001b）")
class EffectiveDialectTest { // NOPMD UseUtilityClass JUnit 测试类须可实例化且非 final

    // ==================================================================
    // 一、7 组合矩阵
    // ==================================================================

    @Test
    @DisplayName("★ 7 组合矩阵：未显式配置跟随 dbType，显式配置时显式优先且冲突被标记")
    void sevenCombinationMatrix() {
        // 1：未配置 + mysql
        assertCombination("未配置 + mysql", null, false, DbType.mysql,
                "mysql", false, true);
        // 2：未配置 + postgresql（PG 部署的默认路径）
        assertCombination("未配置 + postgresql", null, false, DbType.postgresql,
                "postgresql", false, true);
        // 3：未配置 + mariadb（归一为 mysql）
        assertCombination("未配置 + mariadb", null, false, DbType.mariadb,
                "mysql", false, true);
        // 4：未配置 + null（缺省 mysql）
        assertCombination("未配置 + null", null, false, null,
                "mysql", false, true);
        // 5：未配置 + 其他方言（Oracle 等：不可采集，但不算运维写错）
        assertCombination("未配置 + oracle", null, false, DbType.oracle,
                "other", false, false);
        // 6：显式 mysql + dbtype postgresql（冲突：显式优先）
        assertCombination("显式 mysql + dbtype postgresql", "mysql", true, DbType.postgresql,
                "mysql", true, true);
        // 7：显式 postgresql + dbtype mysql（冲突：显式优先）
        assertCombination("显式 postgresql + dbtype mysql", "postgresql", true, DbType.mysql,
                "postgresql", true, true);
    }

    // ==================================================================
    // 二、mismatch 与 unsupported 正交
    // ==================================================================

    @Test
    @DisplayName("★ mismatch 与 unsupported 正交：显式 oracle + dbtype postgresql 同时命中两者")
    void mismatchAndUnsupportedAreOrthogonal() {
        EffectiveDialect dialect = EffectiveDialect.resolve(
                config("oracle", true), DbType.postgresql);

        assertThat(dialect.effective())
                .as("显式优先：有效的方言是 oracle，不是 dbtype 的 postgresql")
                .isEqualTo("oracle");
        assertThat(dialect.isMismatch())
                .as("dbtype 是已知方言（postgresql）且与显式值不同 → mismatch")
                .isTrue();
        assertThat(dialect.isSupported())
                .as("effective=oracle 不在采集能力范围内 → unsupported")
                .isFalse();
    }

    @Test
    @DisplayName("dbtype=other 不触发 mismatch（不认识这个库 ≠ 运维写错了方言）")
    void otherDbTypeNeverMismatches() {
        EffectiveDialect dialect = EffectiveDialect.resolve(
                config("postgresql", true), DbType.oracle);

        assertThat(dialect.effective()).isEqualTo("postgresql");
        assertThat(dialect.dbTypeKind()).isEqualTo(EffectiveDialect.OTHER);
        assertThat(dialect.isMismatch())
                .as("dbtype 属「其他」时不判定冲突，否则运维会查错方向")
                .isFalse();
        assertThat(dialect.isSupported()).isTrue();
    }

    // ==================================================================
    // 三、大小写与空白归一
    // ==================================================================

    @Test
    @DisplayName("方言名大小写与空白归一：\" PostgreSQL \" == postgresql，且与 dbtype 不算冲突")
    void dialectNameIsTrimmedAndLowerCased() {
        EffectiveDialect dialect = EffectiveDialect.resolve(
                config("  PostgreSQL  ", true), DbType.postgresql);

        assertThat(dialect.effective()).isEqualTo("postgresql");
        assertThat(dialect.isMismatch()).as("归一后与 dbtype 相同，不算冲突").isFalse();
    }

    @Test
    @DisplayName("空白方言不算显式配置（写了但没写对 ≈ 没写），跟随 dbType")
    void blankDialectIsNotExplicit() {
        ExplainConfig config = config("   ", true);

        assertThat(config.isDialectExplicit())
                .as("空白值不是「运维的明确意图」")
                .isFalse();
        assertThat(EffectiveDialect.resolve(config, DbType.postgresql).effective())
                .isEqualTo("postgresql");
    }

    @Test
    @DisplayName("mariadb 在显式侧也归一为 mysql（EXPLAIN 表格式同源）")
    void mariadbIsNormalizedOnBothSides() {
        assertThat(EffectiveDialect.resolve(config("MariaDB", true), DbType.mariadb).effective())
                .isEqualTo("mysql");
        assertThat(EffectiveDialect.resolve(config("MariaDB", true), DbType.mariadb).isMismatch())
                .as("两侧归一后相同，不算冲突")
                .isFalse();
    }

    // ==================================================================
    // 四、方言决定下游行为
    // ==================================================================

    @Test
    @DisplayName("★ EXPLAIN 前缀与解析方言随有效方言切换")
    void dialectDrivesExplainPrefixAndParserType() {
        EffectiveDialect mysql = EffectiveDialect.resolve(config(null, false), DbType.mysql);
        EffectiveDialect postgres = EffectiveDialect.resolve(config(null, false), DbType.postgresql);

        assertThat(mysql.explainPrefix()).isEqualTo("EXPLAIN ");
        assertThat(mysql.druidDbType()).isEqualTo(DbType.mysql);
        assertThat(mysql.isMysql()).isTrue();
        assertThat(mysql.isPostgresql()).isFalse();

        assertThat(postgres.explainPrefix()).isEqualTo("EXPLAIN (FORMAT JSON) ");
        assertThat(postgres.druidDbType()).isEqualTo(DbType.postgresql);
        assertThat(postgres.isPostgresql()).isTrue();
        assertThat(postgres.isMysql()).isFalse();
    }

    @Test
    @DisplayName("fromProperties：键不存在=未显式配置，键存在=显式配置（ADR-004 的标志位）")
    void fromPropertiesTracksExplicitIntent() {
        Properties absent = new Properties();
        assertThat(ExplainConfig.fromProperties(absent).isDialectExplicit())
                .as("未配置 → 跟随 dbType")
                .isFalse();

        Properties explicit = new Properties();
        explicit.setProperty(ExplainConfig.KEY_DIALECT, "postgresql");
        ExplainConfig config = ExplainConfig.fromProperties(explicit);
        assertThat(config.isDialectExplicit()).isTrue();
        assertThat(config.getDialect()).isEqualTo("postgresql");

        Properties blank = new Properties();
        blank.setProperty(ExplainConfig.KEY_DIALECT, "  ");
        assertThat(ExplainConfig.fromProperties(blank).isDialectExplicit())
                .as("空白值与「没写」同义")
                .isFalse();
    }

    // ==================================================================
    // 五、一次性 WARN 与计数（每 Filter 实例 × 每数据源）
    // ==================================================================

    @Test
    @DisplayName("★ 方言冲突的计数按实例各算各的：两个独立装配实例各计 1 次")
    void mismatchIsCountedPerAssembly() {
        Properties props = new Properties();
        props.setProperty(ExplainConfig.KEY_ENABLED, "true");
        props.setProperty(ExplainConfig.KEY_DIALECT, "postgresql");

        PlanCollectorFactory.Assembly first =
                PlanCollectorFactory.assemble(new FakeDataSource(), props, "ds-mismatch-1", DbType.mysql);
        PlanCollectorFactory.Assembly second =
                PlanCollectorFactory.assemble(new FakeDataSource(), props, "ds-mismatch-2", DbType.mysql);

        try {
            assertThat(first.getMetrics().getDialectMismatch())
                    .as("第一个实例计 1 次（显式 postgresql 与 dbtype mysql 冲突）")
                    .isEqualTo(1L);
            assertThat(second.getMetrics().getDialectMismatch())
                    .as("第二个实例独立计 1 次 —— 不是全局去重")
                    .isEqualTo(1L);
            assertThat(first.getMetrics().getUnsupportedDialect())
                    .as("冲突不等于不可采集：postgresql 是支持方言")
                    .isZero();
        } finally {
            release(first);
            release(second);
        }
    }

    // ==================================================================
    // 辅助
    // ==================================================================

    private static void assertCombination(String label, String explicitDialect, boolean dialectCalled,
                                          DbType dbType, String expectedEffective,
                                          boolean expectedMismatch, boolean expectedSupported) {
        EffectiveDialect dialect = EffectiveDialect.resolve(config(explicitDialect, dialectCalled), dbType);

        assertThat(dialect.effective()).as("%s → effective", label).isEqualTo(expectedEffective);
        assertThat(dialect.isMismatch()).as("%s → mismatch", label).isEqualTo(expectedMismatch);
        assertThat(dialect.isSupported()).as("%s → supported", label).isEqualTo(expectedSupported);
    }

    private static ExplainConfig config(String explicitDialect, boolean dialectCalled) {
        ExplainConfig.Builder builder = ExplainConfig.builder();
        if (dialectCalled) {
            builder.dialect(explicitDialect);
        }
        return builder.build();
    }

    private static void release(PlanCollectorFactory.Assembly assembly) {
        if (assembly != null && assembly.isAvailable()) {
            assembly.getSidecar().close();
            assembly.getMetrics().stopSummaryLog();
            assembly.getMetrics().unregister();
        }
    }
}
