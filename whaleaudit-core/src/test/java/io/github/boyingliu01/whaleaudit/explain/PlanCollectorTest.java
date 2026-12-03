package io.github.boyingliu01.whaleaudit.explain;

import io.github.boyingliu01.whaleaudit.probe.InternalSqlMarker;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.sql.SQLException;
import java.util.Collections;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * {@link PlanCollector} 的单元测试（REQ-E4 / 设计 §3.3 / HC-1 / HC-7 / HC-4）。
 *
 * <h3>一、本文件的第一优先级：防递归采集</h3>
 * <p>{@link InternalSqlMarker} 是整条审计链路唯一的「自我豁免」机制。采集线程执行
 * {@code EXPLAIN} 时若没打标记，这条 EXPLAIN 会再次穿过 {@code WhaleAuditFilter}
 * 被审计 → 再次触发采集 → <b>无限递归</b>，最终以连接池被自己占满的形式暴露。</p>
 * <p>因此 {@code explainRunsUnderInternalMarkerAndClearsIt} 用假 Statement 在
 * {@code executeQuery} 的<b>同一时刻</b>读取 {@code isInternalSql()} 快照：
 * 必须在执行中为 true、在执行后为 false。两条断言合起来才能证明
 * 「mark 生效」且「finally clear 生效」—— 少了任一条，标记泄漏到长期存活的
 * 采样线程上会让之后所有内部 SQL 永久免检。</p>
 *
 * <h3>二、fail-open 铁律的验证方式</h3>
 * <p>验证「不抛异常」必须针对<b>真实的失败来源</b>，而不是只写 {@code assertThatCode(...)}：
 * 本文件逐个注入 Provider 抛 SQLException / RuntimeException / Error、EXPLAIN 抛
 * 1044/1142/9999、连接 close 抛异常，确保每一种都不外溢，且各自的计数与日志口径正确。</p>
 *
 * <h3>三、连接不泄漏的验证方式</h3>
 * <p>假 Connection 自己数 {@code close()} 次数。成功路径、SQLException 路径、
 * close 自身失败路径都要断言「close 被调用过」——
 * 「异常路径忘了 finally」是资源泄漏最常见的形态，而它在功能测试里完全不可见。</p>
 */
@DisplayName("计划采集器（REQ-E4：EXPLAIN + 解析 + 写缓存 + fail-open）")
class PlanCollectorTest { // NOPMD UseUtilityClass JUnit 测试类须可实例化且非 final

    private static final String SELECT_SQL = "SELECT * FROM t_order WHERE created_at > '2026-01-01'";

    private PlanTestFixtures.FakeNanoClock clock;
    private PlanTestFixtures.RecordingMetricsSink metrics;
    private PlanCache cache;
    private NegativePlanMemory memory;
    private PlanCollectionCircuitBreaker breaker;
    private ListAppender<ILoggingEvent> logAppender;

    @BeforeEach
    void setUp() {
        clock = new PlanTestFixtures.FakeNanoClock();
        metrics = new PlanTestFixtures.RecordingMetricsSink();
        cache = new PlanCache(ExplainConfig.builder().build(), clock);
        memory = new NegativePlanMemory(ExplainConfig.builder().build(), clock);
        breaker = new PlanCollectionCircuitBreaker(clock, 1_000L, 4_000L);
        logAppender = attach();
    }

    @AfterEach
    void tearDown() {
        ((Logger) LoggerFactory.getLogger(PlanFailureDiagnostics.class)).detachAppender(logAppender);
        // 标记是 ThreadLocal：任何一条用例把它弄脏都会污染后续用例，
        // 这里兜底清一次让失败原因更聚焦（若采集器忘了 clear，专用用例仍会准确报红）
        InternalSqlMarker.clear();
    }

    private static ListAppender<ILoggingEvent> attach() {
        // 采集侧的日志口径已收敛到 PlanFailureDiagnostics（分类与日志同处一处，
        // 见该类类注释）——挂在这里而不是 PlanCollector 上，否则捕获到的是空列表，
        // 断言会以「expected 1 but was 0」的形式失败而不是报出真正的缺陷。
        Logger logger = (Logger) LoggerFactory.getLogger(PlanFailureDiagnostics.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        return appender;
    }

    /** 造采集器（默认 mysql 方言）。 */
    private PlanCollector collector(PlanTestFixtures.FakeProvider provider) {
        return buildCollector(provider, ExplainConfig.builder().build());
    }

    /**
     * 造采集器：有效方言由「配置 + dbType」<b>走真实解析路径</b>得出（ADR-004）。
     *
     * <p>为什么不直接 {@code EffectiveDialect.of(...)}：方言冲突的判定规则
     * （显式优先、mariadb 归一、dbtype=other 不判冲突）都住在
     * {@code EffectiveDialect.resolve} 里。测试若绕过它，就等于把这些规则
     * 从验证范围里摘掉了 —— 用例通过而线上行为未必如此。</p>
     */
    private PlanCollector buildCollector(PlanTestFixtures.FakeProvider provider, ExplainConfig config) {
        return buildCollector(provider, config, com.alibaba.druid.DbType.mysql);
    }

    private PlanCollector buildCollector(PlanTestFixtures.FakeProvider provider, ExplainConfig config,
                                         com.alibaba.druid.DbType dbType) {
        EffectiveDialect dialect = EffectiveDialect.resolve(config, dbType);
        return new PlanCollector(config, provider, dialect.isPostgresql()
                ? new PostgresExplainPlanParser() : new ExplainPlanParser(),
                cache, memory, breaker, clock, metrics, dialect);
    }

    private static long warnCount(ListAppender<ILoggingEvent> appender) {
        return appender.list.stream().filter(e -> e.getLevel() == Level.WARN).count();
    }

    // ==================================================================
    // 一、防递归采集（本切片最高的安全优先项）
    // ==================================================================

    @Test
    @DisplayName("issue #64：参数化 SQL 的 EXPLAIN 失败归为「本形态不可测」，不计入熔断")
    void parameterizedSqlFailureDoesNotTripBreaker() {
        // 让 EXPLAIN 抛 SQLException 1064（真实 MySQL 对含 ? 的语句正是这个错误）
        PlanTestFixtures.FakeProvider provider = PlanTestFixtures.provider().explainFails(1064);
        PlanCollector collector = collector(provider);

        collector.collect(PlanTestFixtures.selectRequest("SELECT * FROM t_order WHERE user_id = ?"));

        // 单独计一类：不与 COLLECT_ERROR 混在一起
        assertThat(metrics.countOf(PlanCollector.FailureKind.PARAMETERIZED_UNSUPPORTED)).isEqualTo(1);
        assertThat(metrics.countOf(PlanCollector.FailureKind.COLLECT_ERROR)).isZero();
        // 不计入熔断连续失败：否则参数化 SELECT 会把熔断器推 open，连带压制字面量 SQL
        assertThat(breaker.allowRequest()).as("熔断器必须仍为关闭态").isTrue();
    }

    @Test
    @DisplayName("issue #64 方向2：参数化 SQL 通过 PreparedStatement 绑定占位值后成功采集")
    void parameterizedSqlIsCollectedByBindingPlaceholders() {
        PlanTestFixtures.FakeProvider provider = PlanTestFixtures.provider();
        PlanCollector collector = collector(provider);

        collector.collect(PlanTestFixtures.selectRequest("SELECT * FROM t_order WHERE user_id = ?"));

        assertThat(metrics.countOf(PlanCollector.FailureKind.PARAMETERIZED_UNSUPPORTED)).isZero();
        assertThat(provider.borrowCount()).isEqualTo(1);
        // 走的是 PreparedStatement：执行的 SQL 仍然是 EXPLAIN 前缀 + 原 SQL（占位符原样保留，
        // 绑定发生在参数层，不进入 SQL 文本 —— 这是脱敏契约的前提）。
        assertThat(provider.executedSql()).anyMatch(sql -> sql.contains("user_id = ?"));
    }

    @Test
    @DisplayName("issue #64：占位符个数按代码区统计（字符串/注释里的 ? 不计数）")
    void placeholderCountIgnoresLiteralsAndComments() {
        assertThat(PlanCollector.countPlaceholders("SELECT * FROM t WHERE a = ? AND b = ?")).isEqualTo(2);
        assertThat(PlanCollector.countPlaceholders("SELECT * FROM t WHERE s = 'why?'")).isZero();
        assertThat(PlanCollector.countPlaceholders("SELECT 1 -- a?b")).isZero();
        assertThat(PlanCollector.countPlaceholders("SELECT 1 /* a?b */ WHERE x = ?")).isEqualTo(1);
    }

    @Test
    @DisplayName("issue #64：字面量 SQL 仍走原采集路径（参数化判定不误伤）")
    void literalSqlStillCollected() {
        PlanTestFixtures.FakeProvider provider = PlanTestFixtures.provider();
        PlanCollector collector = collector(provider);

        collector.collect(PlanTestFixtures.selectRequest(SELECT_SQL));

        assertThat(provider.borrowCount()).isEqualTo(1);
        assertThat(metrics.countOf(PlanCollector.FailureKind.PARAMETERIZED_UNSUPPORTED)).isZero();
    }

    @Test
    @DisplayName("issue #64：问号只认代码区——字符串/注释里的 ? 不算占位符")
    void placeholderDetectionIgnoresLiteralsAndComments() {
        assertThat(PlanCollector.isParameterized("SELECT * FROM t WHERE user_id = ?")).isTrue();
        assertThat(PlanCollector.isParameterized("SELECT * FROM t WHERE a = ? AND b = ?")).isTrue();
        assertThat(PlanCollector.isParameterized("SELECT * FROM t WHERE note = 'why?'")).isFalse();
        assertThat(PlanCollector.isParameterized("SELECT * FROM t -- is it ok?")).isFalse();
        assertThat(PlanCollector.isParameterized("SELECT * FROM t /* why? */ WHERE a = 1")).isFalse();
        assertThat(PlanCollector.isParameterized("SELECT `a?b` FROM t")).isFalse();
        assertThat(PlanCollector.isParameterized(null)).isFalse();
    }

    @Test
    @DisplayName("★ EXPLAIN 执行期间 InternalSqlMarker 为 true，结束后为 false（防递归 + finally 清理）")
    void explainRunsUnderInternalMarkerAndClearsIt() {
        PlanTestFixtures.FakeProvider provider = PlanTestFixtures.provider();
        PlanCollector collector = collector(provider);

        collector.collect(PlanTestFixtures.selectRequest(SELECT_SQL));

        // 执行时刻的快照：必须在标记内（否则 Filter 会再审计这条 EXPLAIN → 递归采集）
        assertThat(provider.markedAtExec()).containsExactly(Boolean.TRUE);
        // 执行结束后必须清除（LongThreadLocal 泄漏到长期存活的采样线程 = 永久免检）
        assertThat(InternalSqlMarker.isInternalSql()).isFalse();
    }

    @Test
    @DisplayName("★ 执行 EXPLAIN 抛异常时标记同样被清除（finally 路径）")
    void markerClearedOnSqlExceptionPath() {
        PlanTestFixtures.FakeProvider provider = PlanTestFixtures.provider();
        PlanCollector collector = collector(provider);

        // 先让 EXPLAIN 成功一次、再让 provider 抛 RuntimeException：
        // 两条路径都要留下「标记已清」的不变量
        collector.collect(PlanTestFixtures.selectRequest(SELECT_SQL));
        assertThat(InternalSqlMarker.isInternalSql()).isFalse();

        PlanTestFixtures.FakeProvider failing = PlanTestFixtures.provider().borrowThrowsRuntime();
        buildCollector(failing, ExplainConfig.builder().build()).collect(PlanTestFixtures.selectRequest(SELECT_SQL));
        assertThat(InternalSqlMarker.isInternalSql()).isFalse();
    }

    @Test
    @DisplayName("EXPLAIN 语句文本 = 原 SQL 前缀 \"EXPLAIN \"（不改写、不做字面量掩码）")
    void explainSqlIsPrefixPlusOriginal() {
        PlanTestFixtures.FakeProvider provider = PlanTestFixtures.provider();

        collector(provider).collect(PlanTestFixtures.selectRequest(SELECT_SQL));

        assertThat(provider.executedSql()).containsExactly(PlanCollector.EXPLAIN_PREFIX + SELECT_SQL);
    }

    // ==================================================================
    // 二、成功路径：解析 + 写缓存 + 写记忆
    // ==================================================================

    @Test
    @DisplayName("成功路径：解析出 EFFECTIVE 计划、写入缓存、记入负向记忆、回报熔断成功")
    void successWritesCacheAndMemory() {
        PlanTestFixtures.FakeProvider provider = PlanTestFixtures.provider();
        PlanRequest request = PlanTestFixtures.selectRequest(SELECT_SQL);

        collector(provider).collect(request);

        PlanEvidence evidence = cache.get(request.planKey());
        assertThat(evidence).isNotNull();
        assertThat(evidence.plan().indexUsage()).isEqualTo(PlanResult.IndexUsage.EFFECTIVE);
        assertThat(evidence.plan().usedKey()).isEqualTo("idx_created");
        assertThat(evidence.sqlDigest()).isEqualTo(request.sqlDigest());
        assertThat(evidence.observedAtNanos()).isEqualTo(request.observedAtNanos());
        assertThat(memory.isSuppressed(request.sqlDigest())).isFalse();
        assertThat(metrics.deltaOf("planSucceeded")).isEqualTo(1L);
    }

    @Test
    @DisplayName("全表扫计划记入负向记忆（SF-3：曾未走索引则不得降级）")
    void fullScanPlanRecordsNegativeMemory() {
        // 用 key 与 possible_keys 都为 null 的 ALL 行：这才是干净的 NONE。
        // 若 possible_keys 非空而 key 为空，解析器会判 FULL_INDEX_SCAN（「候选存在却未选用」），
        // 那是另一种形态（SF-6），不是本用例要断言的语义
        PlanTestFixtures.FakeProvider provider = PlanTestFixtures.provider()
                .rows(Collections.singletonList(
                        PlanTestFixtures.row("1", "SIMPLE", "t_order", "ALL", null, null)));
        PlanRequest request = PlanTestFixtures.selectRequest(SELECT_SQL);

        collector(provider).collect(request);

        assertThat(cache.get(request.planKey()).plan().indexUsage()).isEqualTo(PlanResult.IndexUsage.NONE);
        assertThat(memory.isSuppressed(request.sqlDigest())).isTrue();
    }

    @Test
    @DisplayName("FULL_INDEX_SCAN（key 空但 possible_keys 非空）同样记入负向记忆（SF-6：不降级）")
    void fullIndexScanAlsoRecordsNegativeMemory() {
        PlanTestFixtures.FakeProvider provider = PlanTestFixtures.provider()
                .rows(Collections.singletonList(PlanTestFixtures.ROW_ALL));
        PlanRequest request = PlanTestFixtures.selectRequest(SELECT_SQL);

        collector(provider).collect(request);

        assertThat(cache.get(request.planKey()).plan().indexUsage())
                .isEqualTo(PlanResult.IndexUsage.FULL_INDEX_SCAN);
        assertThat(memory.isSuppressed(request.sqlDigest())).isTrue();
    }

    @Test
    @DisplayName("EXPLAIN 返回 0 行不算失败：写入 unknown 计划、不触发熔断失败")
    void emptyResultIsNotFailure() {
        PlanTestFixtures.FakeProvider provider = PlanTestFixtures.provider()
                .rows(Collections.<java.util.Map<String, String>>emptyList());
        PlanRequest request = PlanTestFixtures.selectRequest(SELECT_SQL);

        collector(provider).collect(request);

        assertThat(cache.get(request.planKey()).plan().accessType())
                .isEqualTo(PlanResult.AccessType.UNKNOWN);
        assertThat(breaker.getConsecutiveFailures()).isZero();
        assertThat(metrics.deltaOf("planSucceeded")).isEqualTo(1L);
    }

    // ==================================================================
    // 三、只采 SELECT（HC-7）
    // ==================================================================

    @Test
    @DisplayName("★ INSERT / UPDATE / DELETE / DDL 一律不采集，且不借连接（只读账号必然 1142）")
    void nonSelectStatementsAreNeverCollected() {
        String[] statements = {
            "INSERT INTO t_order (id) VALUES (1)",
            "UPDATE t_order SET status = 1 WHERE id = 2",
            "DELETE FROM t_order WHERE id = 3",
            "CREATE TABLE t_x (id INT)",
            "DROP TABLE t_x",
            "SELECT 1; DROP TABLE t_order"
        };

        for (String sql : statements) {
            PlanTestFixtures.FakeProvider provider = PlanTestFixtures.provider();
            collector(provider).collect(PlanTestFixtures.requestFor(sql));

            assertThat(provider.borrowCount()).as("不应为非 SELECT 借连接: %s", sql).isZero();
            assertThat(cache.size()).as("不应缓存非 SELECT 的计划: %s", sql).isZero();
        }
        assertThat(metrics.deltaOf("planNonSelectSkipped")).isEqualTo((long) statements.length);
    }

    @Test
    @DisplayName("SELECT 的合法变体都能被识别为 SELECT（注释 / CTE / UNION / 子查询）")
    void selectVariantsAreCollected() {
        String[] statements = {
            "SELECT id FROM t_order",
            "/* hint */ SELECT id FROM t_order",
            "WITH c AS (SELECT id FROM t_order) SELECT id FROM c",
            "SELECT id FROM t_order UNION SELECT id FROM t_order",
            "SELECT id FROM (SELECT id FROM t_order) x"
        };

        for (String sql : statements) {
            PlanTestFixtures.FakeProvider provider = PlanTestFixtures.provider();
            collector(provider).collect(PlanTestFixtures.requestFor(sql));
            assertThat(provider.borrowCount()).as("应识别为 SELECT: %s", sql).isEqualTo(1);
        }
    }

    // ==================================================================
    // 四、方言（HC-4：不静默降级）
    // ==================================================================

    @Test
    @DisplayName("★ dialect=oracle：不采集、不借连接、计 planUnsupportedDialect、仅一次 WARN")
    void unsupportedDialectIsNotCollected() {
        PlanTestFixtures.FakeProvider provider = PlanTestFixtures.provider();
        // issue #31：方言唯一来源是 dbtype；oracle 由 DbType 表达。
        PlanCollector collector = buildCollector(provider, ExplainConfig.builder().build(),
                com.alibaba.druid.DbType.oracle);

        // 三条不同 SQL：方言判定发生在缓存查询<b>之前</b>，三条都该被计为「方言不支持」。
        // 若方言判定被挪到缓存之后，只数一次会掩盖问题；用不同 SQL 保证各自都走到判定点。
        collector.collect(PlanTestFixtures.selectRequest(SELECT_SQL));
        collector.collect(PlanTestFixtures.selectRequest("SELECT id FROM t_order"));
        collector.collect(PlanTestFixtures.selectRequest("SELECT status FROM t_order"));

        assertThat(provider.borrowCount()).isZero();
        assertThat(metrics.deltaOf("planUnsupportedDialect")).isEqualTo(3L);
        assertThat(warnCount(logAppender)).isEqualTo(1L);
        assertThat(collector.isUnsupportedDialectWarned()).isTrue();
        // issue #31：方言只来自 dbtype，oracle 被归为 other（本项目不认识的库）
        assertThat(logAppender.list.get(0).getFormattedMessage()).contains("other");
    }

    @Test
    @DisplayName("★ dialect=postgresql：一等公民，正常采集（不再判为不支持）")
    void postgresqlDialectIsCollected() {
        PlanTestFixtures.FakeProvider provider = PlanTestFixtures.provider();
        buildCollector(provider, ExplainConfig.builder().build(),
                com.alibaba.druid.DbType.postgresql).collect(PlanTestFixtures.selectRequest(SELECT_SQL));

        assertThat(provider.borrowCount()).as("PG 是支持方言，应真的去采集").isEqualTo(1);
        assertThat(metrics.deltaOf("planUnsupportedDialect")).isZero();
        assertThat(warnCount(logAppender)).as("支持的方言不应告警").isZero();
    }

    @Test
    @DisplayName("mariadb 是 mysql 的同义方言（EXPLAIN 表格式同源），正常采集")
    void mariadbIsTreatedAsMysql() {
        PlanTestFixtures.FakeProvider provider = PlanTestFixtures.provider();
        buildCollector(provider, ExplainConfig.builder().build(),
                com.alibaba.druid.DbType.mariadb).collect(PlanTestFixtures.selectRequest(SELECT_SQL));

        assertThat(provider.borrowCount()).isEqualTo(1);
        assertThat(metrics.deltaOf("planUnsupportedDialect")).isZero();
    }

    // ==================================================================
    // 五、错误码分类（设计 §3.3）
    // ==================================================================

    @Test
    @DisplayName("★ SQLException(1044) → PERMISSION_DENIED，fail-open 不外抛，且只 WARN 一次")
    void permissionDeniedIsClassifiedAndWarnedOnce() {
        PlanTestFixtures.FakeProvider provider = PlanTestFixtures.provider().explainFails(1044);
        PlanCollector collector = collector(provider);

        assertThatCode(() -> {
            // 三条不同 SQL：失败不写缓存，用不同 SQL 是为了排除「缓存命中提前返回」的干扰
            collector.collect(PlanTestFixtures.selectRequest(SELECT_SQL));
            collector.collect(PlanTestFixtures.selectRequest("SELECT id FROM t_order"));
            collector.collect(PlanTestFixtures.selectRequest("SELECT status FROM t_order"));
        }).doesNotThrowAnyException();

        assertThat(metrics.deltaOf("planFailed[PERMISSION_DENIED]")).isEqualTo(3L);
        assertThat(metrics.deltaOf("planFailed[COLLECT_ERROR]")).isZero();
        assertThat(warnCount(logAppender)).as("权限拒绝只提示首次，避免刷屏").isEqualTo(1L);
        assertThat(collector.isPermissionWarned()).isTrue();
    }

    @Test
    @DisplayName("★ SQLException(1142) 同样归 PERMISSION_DENIED（表级权限）")
    void tableAccessDeniedIsPermissionDenied() {
        PlanTestFixtures.FakeProvider provider = PlanTestFixtures.provider().explainFails(1142);

        collector(provider).collect(PlanTestFixtures.selectRequest(SELECT_SQL));

        assertThat(metrics.deltaOf("planFailed[PERMISSION_DENIED]")).isEqualTo(1L);
    }

    @Test
    @DisplayName("★ SQLException(9999) → COLLECT_ERROR，WARN 带错误码")
    void otherSqlExceptionIsCollectError() {
        PlanTestFixtures.FakeProvider provider = PlanTestFixtures.provider().explainFails(9999);

        collector(provider).collect(PlanTestFixtures.selectRequest(SELECT_SQL));

        assertThat(metrics.deltaOf("planFailed[COLLECT_ERROR]")).isEqualTo(1L);
        assertThat(metrics.deltaOf("planFailed[PERMISSION_DENIED]")).isZero();
        assertThat(warnCount(logAppender)).isEqualTo(1L);
        assertThat(logAppender.list.get(0).getFormattedMessage()).contains("9999");
    }

    @Test
    @DisplayName("borrow() 抛 SQLException → CONNECT_ERROR（不是 COLLECT_ERROR）")
    void borrowFailureIsConnectError() {
        PlanTestFixtures.FakeProvider provider = PlanTestFixtures.provider().borrowFails(0);

        collector(provider).collect(PlanTestFixtures.selectRequest(SELECT_SQL));

        assertThat(metrics.deltaOf("planFailed[CONNECT_ERROR]")).isEqualTo(1L);
        assertThat(provider.closeCount()).isZero();
    }

    @Test
    @DisplayName("失败不写缓存、不写记忆（没有证据就是没有证据）")
    void failureWritesNothing() {
        PlanTestFixtures.FakeProvider provider = PlanTestFixtures.provider().explainFails(9999);
        PlanRequest request = PlanTestFixtures.selectRequest(SELECT_SQL);

        collector(provider).collect(request);

        assertThat(cache.get(request.planKey())).isNull();
        assertThat(memory.isSuppressed(request.sqlDigest())).isFalse();
    }

    // ==================================================================
    // 六、fail-open（HC-1）
    // ==================================================================

    @Test
    @DisplayName("★ Provider 抛 RuntimeException：collect() 不外抛，计 UNEXPECTED")
    void providerRuntimeExceptionIsSwallowed() {
        PlanTestFixtures.FakeProvider provider = PlanTestFixtures.provider().borrowThrowsRuntime();

        assertThatCode(() -> collector(provider).collect(PlanTestFixtures.selectRequest(SELECT_SQL)))
                .doesNotThrowAnyException();
        assertThat(metrics.deltaOf("planFailed[UNEXPECTED]")).isEqualTo(1L);
    }

    @Test
    @DisplayName("★ Provider 抛 Error：collect() 同样不外抛（否则会静默杀死采样线程）")
    void providerErrorIsSwallowed() {
        PlanTestFixtures.FakeProvider provider = PlanTestFixtures.provider().borrowThrowsError();

        assertThatCode(() -> collector(provider).collect(PlanTestFixtures.selectRequest(SELECT_SQL)))
                .doesNotThrowAnyException();
        assertThat(metrics.deltaOf("planFailed[UNEXPECTED]")).isEqualTo(1L);
    }

    @Test
    @DisplayName("collect(null) 不抛异常，计 planSqlUnavailable")
    void nullRequestIsIgnored() {
        PlanTestFixtures.FakeProvider provider = PlanTestFixtures.provider();

        assertThatCode(() -> collector(provider).collect(null)).doesNotThrowAnyException();
        assertThat(metrics.deltaOf("planSqlUnavailable")).isEqualTo(1L);
        assertThat(provider.borrowCount()).isZero();
    }

    @Test
    @DisplayName("缺 sqlDigest 或缺 SQL 原文的请求不采集（无法定位键 / 无法拼 EXPLAIN）")
    void incompleteRequestIsSkipped() {
        PlanTestFixtures.FakeProvider provider = PlanTestFixtures.provider();
        PlanCollector collector = collector(provider);

        collector.collect(new PlanRequest(null, "mysql", "s", "c", SELECT_SQL, 1L));
        collector.collect(new PlanRequest(PlanCache.sqlDigest(SELECT_SQL), "mysql", "s", "c", null, 1L));
        collector.collect(new PlanRequest(PlanCache.sqlDigest(SELECT_SQL), "mysql", "s", "c", "   ", 1L));

        assertThat(provider.borrowCount()).isZero();
        assertThat(metrics.deltaOf("planSqlUnavailable")).isEqualTo(3L);
    }

    // ==================================================================
    // 七、连接不泄漏
    // ==================================================================

    @Test
    @DisplayName("★ 成功路径与异常路径都关闭连接（不泄漏）")
    void connectionClosedOnAllPaths() {
        PlanTestFixtures.FakeProvider ok = PlanTestFixtures.provider();
        collector(ok).collect(PlanTestFixtures.selectRequest(SELECT_SQL));
        assertThat(ok.closeCount()).isEqualTo(1);

        // 换成另一条 SQL：否则第一条已写入缓存，第二次会在缓存命中处提前返回、根本不借连接，
        // 「异常路径也 close」这条断言就变成了空断言（本切片最容易被写出的假绿）
        PlanTestFixtures.FakeProvider failing = PlanTestFixtures.provider().explainFails(9999);
        collector(failing).collect(PlanTestFixtures.selectRequest("SELECT id FROM t_order WHERE id = 7"));
        assertThat(failing.closeCount()).as("异常路径也必须 finally 归还连接").isEqualTo(1);
    }

    @Test
    @DisplayName("★ 连接 close() 自身失败：不掩盖原异常、不外抛")
    void closeFailureDoesNotMaskOriginalFailure() {
        PlanTestFixtures.FakeProvider provider = PlanTestFixtures.provider()
                .explainFails(9999)
                .closeFails(true);

        assertThatCode(() -> collector(provider).collect(PlanTestFixtures.selectRequest(SELECT_SQL)))
                .doesNotThrowAnyException();

        // 原异常仍按 COLLECT_ERROR 记账（若 close 的异常覆盖了它，这里会变成别的分类或直接炸）
        assertThat(metrics.deltaOf("planFailed[COLLECT_ERROR]")).isEqualTo(1L);
        assertThat(provider.closeCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("连接 close() 失败但采集成功：仍按成功记账（close 失败不影响结论）")
    void closeFailureOnSuccessPathStillSucceeds() {
        PlanTestFixtures.FakeProvider provider = PlanTestFixtures.provider().closeFails(true);
        PlanRequest request = PlanTestFixtures.selectRequest(SELECT_SQL);

        collector(provider).collect(request);

        assertThat(metrics.deltaOf("planSucceeded")).isEqualTo(1L);
        assertThat(cache.get(request.planKey())).isNotNull();
    }

    // ==================================================================
    // 八、缓存命中 / 熔断联动
    // ==================================================================

    @Test
    @DisplayName("缓存已命中时不重采（省下的 EXPLAIN 成本），计 planCacheHit")
    void cacheHitSkipsCollection() {
        PlanTestFixtures.FakeProvider provider = PlanTestFixtures.provider();
        PlanCollector collector = collector(provider);
        PlanRequest request = PlanTestFixtures.selectRequest(SELECT_SQL);

        collector.collect(request);
        collector.collect(request);
        collector.collect(request);

        assertThat(provider.borrowCount()).isEqualTo(1);
        assertThat(metrics.deltaOf("planCacheHit")).isEqualTo(2L);
    }

    @Test
    @DisplayName("★ 熔断期间：Provider 不再被调用，只累加 planCircuitOpen")
    void circuitOpenStopsBorrowing() {
        PlanTestFixtures.FakeProvider provider = PlanTestFixtures.provider().explainFails(9999);
        PlanCollector collector = collector(provider);

        // 连续 5 次不同 SQL 全部失败 → 熔断
        for (int i = 0; i < PlanCollectionCircuitBreaker.FAILURE_THRESHOLD; i++) {
            collector.collect(PlanTestFixtures.selectRequest("SELECT * FROM t_order WHERE id = " + i));
        }
        int borrowedAtOpen = provider.borrowCount();
        assertThat(breaker.state()).isEqualTo(PlanCollectionCircuitBreaker.State.OPEN);

        // 熔断期内再来 10 条：一条连接都不许借
        for (int i = 0; i < 10; i++) {
            collector.collect(PlanTestFixtures.selectRequest("SELECT * FROM t2 WHERE id = " + i));
        }

        assertThat(provider.borrowCount()).as("熔断期间不得再尝试连接").isEqualTo(borrowedAtOpen);
        assertThat(metrics.deltaOf("planCircuitOpen")).isEqualTo(10L);
    }

    @Test
    @DisplayName("退避到期后放行一次探测；探测成功则恢复 CLOSED 并真正采集")
    void halfOpenProbeCanRecover() {
        PlanTestFixtures.FakeProvider provider = PlanTestFixtures.provider().explainFails(9999);
        PlanCollector collector = collector(provider);
        for (int i = 0; i < PlanCollectionCircuitBreaker.FAILURE_THRESHOLD; i++) {
            collector.collect(PlanTestFixtures.selectRequest("SELECT * FROM t_order WHERE id = " + i));
        }
        assertThat(breaker.state()).isEqualTo(PlanCollectionCircuitBreaker.State.OPEN);

        // 假时钟推进到退避到期（1s），并让 provider 恢复正常
        clock.advanceMillis(1_000L);
        PlanTestFixtures.FakeProvider healthy = PlanTestFixtures.provider();
        PlanCollector healthyCollector = buildCollector(healthy, ExplainConfig.builder().build());

        healthyCollector.collect(PlanTestFixtures.selectRequest("SELECT * FROM t9 WHERE id = 1"));

        assertThat(breaker.state()).isEqualTo(PlanCollectionCircuitBreaker.State.CLOSED);
        assertThat(healthy.borrowCount()).isEqualTo(1);
    }

    // ==================================================================
    // 九、装配与观测
    // ==================================================================

    @Test
    @DisplayName("关键协作对象为 null 时构造失败（装配错误在启动时暴露）")
    void nullCollaboratorsAreRejected() {
        PlanTestFixtures.FakeProvider provider = PlanTestFixtures.provider();
        ExplainConfig config = ExplainConfig.builder().build();
        ExplainPlanParser parser = new ExplainPlanParser();
        EffectiveDialect dialect = EffectiveDialect.of(EffectiveDialect.MYSQL);

        assertThatCode(() -> new PlanCollector(config, provider, parser, cache, memory, breaker, clock, null, dialect))
                .as("metrics 为 null 时回落 noop（不是必需项）")
                .doesNotThrowAnyException();

        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> new PlanCollector(null, provider, parser, cache, memory, breaker, clock, metrics, dialect));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> new PlanCollector(config, null, parser, cache, memory, breaker, clock, metrics, dialect));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> new PlanCollector(config, provider, null, cache, memory, breaker, clock, metrics, dialect));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> new PlanCollector(config, provider, parser, null, memory, breaker, clock, metrics, dialect));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> new PlanCollector(config, provider, parser, cache, null, breaker, clock, metrics, dialect));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> new PlanCollector(config, provider, parser, cache, memory, null, clock, metrics, dialect));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> new PlanCollector(config, provider, parser, cache, memory, breaker, null, metrics, dialect));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> new PlanCollector(config, provider, parser, cache, memory, breaker, clock, metrics, null));
    }

    @Test
    @DisplayName("采集耗时通过 planCollectLatency 上报（S5 用它算 P50/P95/P99）")
    void latencyIsReported() {
        PlanTestFixtures.FakeProvider provider = PlanTestFixtures.provider();

        collector(provider).collect(PlanTestFixtures.selectRequest(SELECT_SQL));

        assertThat(metrics.events()).contains("planCollectLatency:0");
    }

    @Test
    @DisplayName("失败分类是 SQLException 的确定性函数（MySQL：1044/1142 vs 其他）")
    void classifyIsDeterministic() {
        EffectiveDialect mysql = EffectiveDialect.of(EffectiveDialect.MYSQL);
        assertThat(PlanCollector.classify(new SQLException("x", "42000", 1044), mysql))
                .isEqualTo(PlanCollector.FailureKind.PERMISSION_DENIED);
        assertThat(PlanCollector.classify(new SQLException("x", "42000", 1142), mysql))
                .isEqualTo(PlanCollector.FailureKind.PERMISSION_DENIED);
        assertThat(PlanCollector.classify(new SQLException("x", "42000", 1143), mysql))
                .isEqualTo(PlanCollector.FailureKind.COLLECT_ERROR);
        assertThat(PlanCollector.classify(new SQLException("x"), mysql))
                .isEqualTo(PlanCollector.FailureKind.COLLECT_ERROR);
    }
}
