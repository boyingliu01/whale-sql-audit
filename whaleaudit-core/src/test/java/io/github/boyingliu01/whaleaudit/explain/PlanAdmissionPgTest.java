package io.github.boyingliu01.whaleaudit.explain;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link PlanAdmission} 的 PostgreSQL 准入判定（设计 §5.1 / AC-011）。
 *
 * <h3>一、这个类守的是「不该发的 EXPLAIN 一定不发」</h3>
 * <p>准入判定是采集链路的<b>第一个</b>决策点，且顺序固定：
 * 方言 → SQL 可用性 → 全 SELECT → PG 单语句。它决定两件事：
 * <b>放不放行</b>，以及<b>被拒时记哪个指标</b>。
 * 指标记错比拒绝本身更危险 ——
 * 运维看到 {@code planNonSelectSkipped} 暴涨会去查语句类型，
 * 而真相可能是「PG 上是多语句」，方向完全错了。</p>
 *
 * <h3>二、为什么 PG 要单独拒绝多语句</h3>
 * <p>{@code EXPLAIN (FORMAT JSON)} 在数据库侧<b>只接受单条语句</b>：
 * 多语句会直接报语法错。MySQL 的 {@code EXPLAIN} 可以一次解释多条 SELECT，
 * 因此 MySQL 侧保持「全部是 SELECT 即放行」（零回归，INV-1）。
 * PG 侧提前拒绝，是为了不把一次<b>注定失败</b>的采集送到数据库 ——
 * 那会白白占用一次连接借用与一次往返。</p>
 *
 * <h3>三、为什么判定顺序不能调换</h3>
 * <p>方言判定必须在最前：对方言不支持的库做任何 SQL 内容判断都没有意义，
 * 而把它放在最后会让「PG 库里的 SELECT」被计入采样候选，
 * 指标上表现为「支持了不该支持的方言」。同理，「全 SELECT」在「PG 单语句」之前：
 * {@code SELECT 1; DROP TABLE t} 两条都不是 SELECT，
 * 归口必须是 {@code planNonSelectSkipped} 而不是「多语句」——
 * 后者会让人以为业务 SQL 只是在拼接查询。</p>
 */
@DisplayName("采集准入的 PG 判定（设计 §5.1 / AC-011）")
class PlanAdmissionPgTest { // NOPMD UseUtilityClass JUnit 测试类须可实例化且非 final

    private static final String SELECT_SQL = "SELECT id FROM t_order WHERE created_at > '2026-01-01'";

    private PlanTestFixtures.RecordingMetricsSink metrics;
    private PlanAdmission admission;

    @BeforeEach
    void setUp() {
        metrics = new PlanTestFixtures.RecordingMetricsSink();
        admission = new PlanAdmission(metrics, new PlanFailureDiagnostics());
    }

    // ==================================================================
    // 一、PG 单语句放行
    // ==================================================================

    @Test
    @DisplayName("★ PG 单条 SELECT 放行，且不产生任何跳过计数")
    void pgSingleSelectIsAdmitted() {
        boolean admitted = admission.admit(pgRequest(SELECT_SQL), postgresql());

        assertThat(admitted).isTrue();
        assertThat(metrics.events())
                .as("放行路径不应有任何跳过计数")
                .isEmpty();
    }

    @Test
    @DisplayName("PG 的 SELECT 变体（CTE / UNION / 子查询）同样放行")
    void pgSelectVariantsAreAdmitted() {
        String[] variants = {
            "SELECT id FROM t_order",
            "WITH c AS (SELECT id FROM t_order) SELECT id FROM c",
            "SELECT id FROM t_order UNION SELECT id FROM t_order",
            "SELECT id FROM (SELECT id FROM t_order) x"
        };

        for (String sql : variants) {
            assertThat(admission.admit(pgRequest(sql), postgresql()))
                    .as("应放行: %s", sql)
                    .isTrue();
        }
    }

    // ==================================================================
    // 二、PG 多语句被拒
    // ==================================================================

    @Test
    @DisplayName("★ PG 多条 SELECT 被拒：计 planMultiStatementSkipped，不计非 SELECT")
    void pgMultipleSelectsAreSkipped() {
        boolean admitted = admission.admit(pgRequest("SELECT 1; SELECT 2"), postgresql());

        assertThat(admitted).isFalse();
        assertThat(metrics.deltaOf("planMultiStatementSkipped")).isEqualTo(1L);
        assertThat(metrics.deltaOf("planNonSelectSkipped"))
                .as("全是 SELECT，归口必须是「多语句」")
                .isZero();
    }

    @Test
    @DisplayName("★ MySQL 多条 SELECT 保持放行（零回归，INV-1）")
    void mysqlMultipleSelectsRemainAdmitted() {
        boolean admitted = admission.admit(mysqlRequest("SELECT 1; SELECT 2"), mysql());

        assertThat(admitted)
                .as("MySQL 的 EXPLAIN 能解释多条 SELECT，既有行为不得改变")
                .isTrue();
        assertThat(metrics.deltaOf("planMultiStatementSkipped")).isZero();
    }

    @Test
    @DisplayName("混合语句（SELECT + DDL）在 PG 上归口为「非 SELECT」而非「多语句」")
    void mixedStatementsCountAsNonSelect() {
        boolean admitted = admission.admit(pgRequest("SELECT 1; DROP TABLE t_order"), postgresql());

        assertThat(admitted).isFalse();
        assertThat(metrics.deltaOf("planNonSelectSkipped")).isEqualTo(1L);
        assertThat(metrics.deltaOf("planMultiStatementSkipped"))
                .as("不是「全是 SELECT 但有多条」，不该记多语句")
                .isZero();
    }

    /**
     * MySQL 侧：纯注释 SQL（解析出 0 条语句）仍按 0.6.x 放行。
     *
     * <p>INV-1：既有方言的准入判定不得漂移。0.6.x 的判定是「语句列表里没有非 SELECT」，
     * 零条语句天然满足，因此继续放行；把它改成拒绝会改变 MySQL 侧的
     * {@code planNonSelectSkipped} 计数与采样行为。</p>
     */
    @Test
    @DisplayName("MySQL 纯注释 SQL 仍放行（0.6.x 判定不变）")
    void mysqlCommentOnlySqlIsStillAdmitted() {
        boolean admitted = admission.admit(mysqlRequest("-- 只有注释"), mysql());

        assertThat(admitted)
                .as("MySQL 侧准入判定与 0.6.x 一致：零条语句即「全是 SELECT」")
                .isTrue();
        assertThat(metrics.deltaOf("planNonSelectSkipped")).isZero();
    }

    /** PG 侧：要求恰好一条语句，零条（纯注释 SQL）同样不放行。 */
    @Test
    @DisplayName("PG 纯注释 SQL 被拒：不是「恰好一条」")
    void pgCommentOnlySqlIsRejected() {
        boolean admitted = admission.admit(pgRequest("-- 只有注释"), postgresql());

        assertThat(admitted).isFalse();
        assertThat(metrics.deltaOf("planMultiStatementSkipped")).isEqualTo(1L);
    }

    /**
     * 解析失败必须归口为「非 SELECT」，不得折叠成「零语句」。
     *
     * <p>解析失败时 {@code parseStatements} 返回 {@code null}。若把它折叠成空列表，
     * MySQL 侧的判定会变成「零条语句即全是 SELECT」从而<b>放行</b>一条连语句类型都
     * 判定不了的 SQL——方向与「解析失败保守不采集」相反；PG 侧则会把解析失败误记成
     * {@code planMultiStatementSkipped}，让运维以为业务 SQL 在拼接多语句。</p>
     *
     * <p>本用例同时钉住 MySQL 侧与 0.6.x 的行为一致：0.6.x 的
     * {@code allStatementsAreSelect} 在解析失败时返回 false，
     * 即「解析失败 → 记 {@code planNonSelectSkipped} → 不采集」。</p>
     */
    @Test
    @DisplayName("解析失败的 SQL 被拒：归口 planNonSelectSkipped，不折叠成零语句")
    void unparsableSqlIsRejectedAsNonSelect() {
        boolean pgAdmitted = admission.admit(pgRequest("SELEC id FROM t_order"), postgresql());

        assertThat(pgAdmitted).isFalse();
        assertThat(metrics.deltaOf("planNonSelectSkipped")).isEqualTo(1L);
        assertThat(metrics.deltaOf("planMultiStatementSkipped"))
                .as("解析失败不是「解析出零条」，不该记多语句")
                .isZero();

        PlanTestFixtures.RecordingMetricsSink mysqlMetrics = new PlanTestFixtures.RecordingMetricsSink();
        PlanAdmission mysqlAdmission = new PlanAdmission(mysqlMetrics, new PlanFailureDiagnostics());

        boolean mysqlAdmitted = mysqlAdmission.admit(mysqlRequest("SELEC id FROM t_order"), mysql());

        assertThat(mysqlAdmitted)
                .as("MySQL 侧与 0.6.x 一致：解析失败即不采集")
                .isFalse();
        assertThat(mysqlMetrics.deltaOf("planNonSelectSkipped")).isEqualTo(1L);
    }
    /**
     * PG：dollar-quote 体内的分号不是语句分隔符。
     *
     * <p>归一化把 {@code $$a;b$$} 改写成单引号字面量 {@code 'a;b'}，解析器因此看到一条语句。
     * 不做归一化时 Druid 解析该形态直接失败（实测 {@code ParserException: not supported.pos}），
     * 而若分号被误当语句分隔符，这条 SQL 会被记成「多语句」而跳过——采样白跑一次，
     * 指标上还多出一条 {@code planMultiStatementSkipped} 噪声。</p>
     */
    @Test
    @DisplayName("PG：dollar-quote 体内的分号不构成多语句，仍放行")
    void pgDollarQuoteWithSemicolonIsAdmitted() {
        boolean admitted = admission.admit(pgRequest("SELECT id FROM t WHERE name = $$a;b$$"), postgresql());

        assertThat(admitted).as("体内分号属于字面量内容，不是语句分隔符").isTrue();
        assertThat(metrics.events()).as("放行路径不应有任何跳过计数").isEmpty();
    }

    // ==================================================================
    // 三、非 SELECT / 无 SQL / 未知方言，各自计数
    // ==================================================================

    @Test
    @DisplayName("PG 非 SELECT（DML / DDL）被拒：计 planNonSelectSkipped")
    void pgNonSelectStatementsAreSkipped() {
        String[] statements = {
            "INSERT INTO t_order (id) VALUES (1)",
            "UPDATE t_order SET status = 1 WHERE id = 2",
            "DELETE FROM t_order WHERE id = 3",
            "CREATE TABLE t_x (id INT)"
        };

        for (String sql : statements) {
            assertThat(admission.admit(pgRequest(sql), postgresql()))
                    .as("不应放行: %s", sql)
                    .isFalse();
        }
        assertThat(metrics.deltaOf("planNonSelectSkipped")).isEqualTo((long) statements.length);
    }

    @Test
    @DisplayName("SQL 原文缺失被拒：计 planSqlUnavailable")
    void missingSqlIsSkipped() {
        PlanRequest noText = new PlanRequest(
                PlanCache.sqlDigest(SELECT_SQL), "postgresql", "schema-1", "config-1", null, 1_000L);
        PlanRequest blankText = new PlanRequest(
                PlanCache.sqlDigest(SELECT_SQL), "postgresql", "schema-1", "config-1", "   ", 1_000L);
        PlanRequest noDigest = new PlanRequest(
                null, "postgresql", "schema-1", "config-1", SELECT_SQL, 1_000L);

        assertThat(admission.admit(noText, postgresql())).isFalse();
        assertThat(admission.admit(blankText, postgresql())).isFalse();
        assertThat(admission.admit(noDigest, postgresql())).isFalse();

        assertThat(metrics.deltaOf("planSqlUnavailable")).isEqualTo(3L);
    }

    @Test
    @DisplayName("★ 未知方言被拒：计 planUnsupportedDialect（且不占其他计数）")
    void unsupportedDialectIsSkipped() {
        boolean admitted = admission.admit(pgRequest(SELECT_SQL), oracle());

        assertThat(admitted).isFalse();
        assertThat(metrics.deltaOf("planUnsupportedDialect")).isEqualTo(1L);
        assertThat(metrics.deltaOf("planSqlUnavailable")).isZero();
        assertThat(metrics.deltaOf("planNonSelectSkipped")).isZero();
        assertThat(metrics.deltaOf("planMultiStatementSkipped")).isZero();
    }

    @Test
    @DisplayName("★ 方言判定在最前：不支持的方言下，SQL 内容再离谱也不会被记成别的跳过原因")
    void dialectIsCheckedBeforeSqlContent() {
        admission.admit(pgRequest("DELETE FROM t_order"), oracle());

        assertThat(metrics.deltaOf("planUnsupportedDialect")).isEqualTo(1L);
        assertThat(metrics.deltaOf("planNonSelectSkipped"))
                .as("方言不支持时不该继续判定语句类型")
                .isZero();
    }

    // ==================================================================
    // 辅助
    // ==================================================================

    private static EffectiveDialect postgresql() {
        return EffectiveDialect.of(EffectiveDialect.POSTGRESQL);
    }

    private static EffectiveDialect mysql() {
        return EffectiveDialect.of(EffectiveDialect.MYSQL);
    }

    private static EffectiveDialect oracle() {
        return EffectiveDialect.of("oracle");
    }

    private static PlanRequest pgRequest(String sql) {
        return new PlanRequest(PlanCache.sqlDigest(sql), "postgresql", "schema-1", "config-1", sql, 1_000L);
    }

    private static PlanRequest mysqlRequest(String sql) {
        return new PlanRequest(PlanCache.sqlDigest(sql), "mysql", "schema-1", "config-1", sql, 1_000L);
    }
}
