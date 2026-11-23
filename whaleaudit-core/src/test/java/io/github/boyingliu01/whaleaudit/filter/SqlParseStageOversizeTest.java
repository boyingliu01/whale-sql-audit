package io.github.boyingliu01.whaleaudit.filter;

import com.alibaba.druid.DbType;
import io.github.boyingliu01.whaleaudit.cache.NegativeCache;
import io.github.boyingliu01.whaleaudit.config.AuditConfig;
import io.github.boyingliu01.whaleaudit.metrics.AuditMetrics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 病态 SQL 规模阈值的接入测试（D-07 / issue #50）。
 *
 * <p>断言的是<b>链路行为</b>而不是扫描器本身（后者见 {@code SqlComplexityScannerTest}）：
 * 超限语句必须做到 ① 不送进解析器（否则 StackOverflowError 仍会打到业务线程）、
 * ② 计 {@code oversizeSkip} 而<b>不</b>计 {@code parseFail}、③ 写负缓存使重复执行短路、
 * ④ 默认 fail-open 放行，只有显式 BLOCK 且阻断生效才阻断。</p>
 */
class SqlParseStageOversizeTest {

    private NegativeCache negativeCache;
    private ViolationReporter reporter;
    private AuditMetrics metrics;

    @BeforeEach
    void setUp() {
        negativeCache = new NegativeCache(64, 60_000L);
        reporter = new ViolationReporter();
        metrics = new AuditMetrics("oversize-stage");
    }

    private SqlParseStage stage() {
        return new SqlParseStage(negativeCache, reporter, new AtomicBoolean(false), metrics);
    }

    /** 三个 OR 连接词（4 个项）、阈值 2 —— 必然超限，且自身语法合法（证明拦截来自阈值而非解析失败）。 */
    private static String oversizeSql() {
        return "select id from t where id = 0 or id = 1 or id = 2 or id = 3";
    }

    private static AuditConfig tightConfig(AuditConfig.ParseFailAction action) {
        return AuditConfig.builder()
                .enabled(true).shadow(false).env(AuditConfig.Env.DEV).dbType(DbType.mysql)
                .cacheMaxEntries(64).negativeCacheMaxEntries(8).negativeCacheTtlSeconds(60)
                .parseFailAction(action).configVersion(1L)
                .maxSqlBytes(0).maxBooleanTerms(2).maxParenDepth(0)
                .build();
    }

    @Test
    @DisplayName("超限语句：不解析、放行、计 oversizeSkip 且不计 parseFail")
    void oversizeSkipsWithoutParseFail() {
        SqlParseStage.ParseOutcome outcome = stage().parse(oversizeSql(), tightConfig(AuditConfig.ParseFailAction.ALLOW));

        assertThat(outcome.isParsed()).as("超限语句不应进入评估").isFalse();
        assertThat((Object) outcome.block()).as("默认 fail-open，不阻断业务").isNull();
        assertThat(metrics.getOversizeSkipCount()).as("独立计数").isEqualTo(1L);
        assertThat(metrics.getParseFailCount()).as("超限不是解析失败，不计 parseFail").isZero();
    }

    @Test
    @DisplayName("超限语句写入负缓存：键与解析失败同一口径，可被后续执行识别")
    void oversizeIsNegativelyCached() {
        String sql = oversizeSql();
        stage().parse(sql, tightConfig(AuditConfig.ParseFailAction.ALLOW));

        assertThat(negativeCache.get(NegativeCache.keyOf(sql)))
                .as("超限结论必须进负缓存，避免每次执行都重扫超长文本").isTrue();
        // 已知限制：② 负缓存排在①规模预检之后，因此超限语句的后续执行仍会先经过预检
        // （一次线性扫描，无分配），再命中负缓存；oversizeSkip 只统计「判定超限」的次数
        assertThat(metrics.getNegativeCacheHits()).as("判定超限不走负缓存命中路径").isZero();
    }

    @Test
    @DisplayName("超限 + BLOCK + 阻断生效 → 阻断（与解析失败同口径）")
    void oversizeBlocksWhenExplicitlyConfigured() {
        SqlParseStage.ParseOutcome outcome = stage().parse(oversizeSql(), tightConfig(AuditConfig.ParseFailAction.BLOCK));

        assertThat(outcome.isParsed()).isFalse();
        assertThat((Object) outcome.block()).as("显式 BLOCK 且生效时应阻断").isNotNull();
    }

    @Test
    @DisplayName("未超限语句照常解析，oversizeSkip 不增长")
    void normalSqlIsUnaffected() {
        SqlParseStage.ParseOutcome outcome = stage().parse(
                "select id from t where id = 1 or id = 2", tightConfig(AuditConfig.ParseFailAction.ALLOW));

        assertThat(outcome.isParsed()).isTrue();
        assertThat(metrics.getOversizeSkipCount()).isZero();
    }

    @Test
    @DisplayName("默认配置（默认阈值）下 D-07 样本被拦截")
    void defaultThresholdCatchesD07Sample() {
        StringBuilder sb = new StringBuilder("select id from t where id = 0");
        for (int i = 1; i <= 20000; i++) {
            sb.append(" or id = ").append(i);
        }
        AuditConfig defaults = AuditConfig.builder().enabled(true).shadow(false)
                .env(AuditConfig.Env.DEV).dbType(DbType.mysql).configVersion(1L).build();

        SqlParseStage.ParseOutcome outcome = stage().parse(sb.toString(), defaults);

        assertThat(outcome.isParsed()).as("D-07 样本不应再进入解析器").isFalse();
        assertThat(metrics.getOversizeSkipCount()).isEqualTo(1L);
        assertThat(metrics.getParseFailCount()).as("修复后不再以 StackOverflow→parseFail 的形式出现").isZero();
    }
}
