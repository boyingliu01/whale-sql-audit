package io.github.boyingliu01.whaleaudit.filter;

import com.alibaba.druid.DbType;
import io.github.boyingliu01.whaleaudit.cache.NegativeCache;
import io.github.boyingliu01.whaleaudit.config.AuditConfig;
import io.github.boyingliu01.whaleaudit.metrics.AuditMetrics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link SqlParseStage} 的单元测试：解析 → 负缓存 → 失败处置这条链路。
 *
 * <h3>为什么需要专门测这个类</h3>
 * <p>它是 0.4.1.0 从 {@code WhaleAuditFilter} 拆出来的新类，拆分后<b>一直只被
 * Filter 集成测试间接覆盖，没有自己的测试锚点</b>（拆分前分支覆盖率就偏低）。
 * 而它承载的恰恰是一条安全决策：</p>
 *
 * <ul>
 *   <li>{@code parseFailAction=BLOCK} + 阻断生效 → 解析失败必须<b>阻断</b>；</li>
 *   <li>{@code parseFailAction=BLOCK} + 阻断未生效（prod/shadow）→ 必须<b>降级放行</b>
 *       并计入 shadow，而不是照样阻断业务。</li>
 * </ul>
 *
 * <p>这两条走反的后果都不轻：前者让 prod 环境因一条无法解析的 SQL 阻断业务，
 * 后者让「配置了 BLOCK」在需要时形同虚设。都不容易在集成测试里被断言到。</p>
 */
class SqlParseStageTest {

    private NegativeCache negativeCache;
    private ViolationReporter reporter;
    private AtomicBoolean returningRecoveryLogged;
    private AuditMetrics metrics;

    @BeforeEach
    void setUp() {
        negativeCache = new NegativeCache(64, 60_000L);
        reporter = new ViolationReporter();
        returningRecoveryLogged = new AtomicBoolean(false);
        metrics = new AuditMetrics("parse-stage");
    }

    private SqlParseStage stage() {
        return new SqlParseStage(negativeCache, reporter, returningRecoveryLogged, metrics);
    }

    // ---------- 正常解析 ----------

    @Test
    @DisplayName("合法 SQL 解析成功，返回语句列表且无阻断")
    void parsesValidSql() {
        SqlParseStage.ParseOutcome outcome = stage().parse(
                "select id from t where id = 1", allowConfig());

        assertThat(outcome.isParsed()).as("合法 SQL 应解析成功").isTrue();
        assertThat(outcome.statements()).hasSize(1);
        assertThat((Object) outcome.block()).as("解析成功不应产生阻断").isNull();
    }

    @Test
    @DisplayName("多语句一次解析返回多条语句")
    void parsesMultipleStatements() {
        SqlParseStage.ParseOutcome outcome = stage().parse(
                "select id from t where id = 1; select name from t where id = 2", allowConfig());

        assertThat(outcome.isParsed()).isTrue();
        assertThat(outcome.statements()).as("分号分隔的两条语句都应被解析").hasSize(2);
    }

    // ---------- 解析失败：ALLOW 放行 ----------

    @Test
    @DisplayName("解析失败且 parseFailAction=ALLOW 时放行（fail-open），并写入负缓存")
    void parseFailureAllowedWritesNegativeCache() {
        String badSql = "select from where (";
        SqlParseStage.ParseOutcome outcome = stage().parse(badSql, allowConfig());

        assertThat(outcome.isParsed()).as("非法 SQL 不应报告解析成功").isFalse();
        assertThat((Object) outcome.block()).as("ALLOW 策略下不得阻断业务").isNull();
        // 负缓存：同一 SQL 下次直接命中，不再重复做昂贵解析
        assertThat(negativeCache.get(NegativeCache.keyOf(badSql)))
                .as("解析失败应写入负缓存，避免同一坏 SQL 反复解析").isTrue();
    }

    @Test
    @DisplayName("负缓存命中时直接放行，不重复解析")
    void negativeCacheHitShortCircuits() {
        String badSql = "select from where (";
        // 先打一次，写入负缓存
        stage().parse(badSql, allowConfig());
        // 换一个全新 stage，模拟下一次请求：必须走「命中负缓存」分支
        SqlParseStage fresh = stage();

        SqlParseStage.ParseOutcome outcome = fresh.parse(badSql, allowConfig());

        assertThat(outcome.isParsed()).isFalse();
        assertThat((Object) outcome.block()).isNull();
        assertThat(metrics.getNegativeCacheHits())
                .as("命中负缓存应计数").isEqualTo(1L);
    }

    // ---------- 解析失败：BLOCK 决策 ----------

    @Test
    @DisplayName("解析失败 + BLOCK + 阻断生效 → 抛出阻断异常（fail-closed）")
    void parseFailureBlocksWhenBlockingEffective() {
        SqlParseStage.ParseOutcome outcome = stage().parse(
                "select from where (", blockEffectiveConfig());

        assertThat(outcome.isParsed()).isFalse();
        SQLException block = outcome.block();
        assertThat((Object) block).as("阻断生效时解析失败必须阻断").isNotNull();
        // SQLSTATE 必须是 Filter 约定的阻断码，否则上层识别不出这是「审计阻断」
        assertThat(block.getSQLState()).isEqualTo(WhaleAuditFilter.BLOCK_SQLSTATE);
        assertThat(block.getErrorCode()).isEqualTo(WhaleAuditFilter.BLOCK_VENDOR_CODE);
        // 异常消息带样本，便于定位是哪条 SQL
        assertThat(block.getMessage()).contains("parseFailAction=BLOCK");
    }

    @Test
    @DisplayName("解析失败 + BLOCK 但阻断未生效（prod）→ 降级放行并计 shadow")
    void parseFailureDegradesToShadowWhenProd() {
        // prod 环境即使配了 BLOCK 也只观测不阻断（G1 防护）
        long shadowBefore = metrics.getShadowCount();

        SqlParseStage.ParseOutcome outcome = stage().parse(
                "select from where (", blockIneffectiveProdConfig());

        assertThat((Object) outcome.block())
                .as("prod 下 BLOCK 必须降级放行，不得阻断业务").isNull();
        assertThat(metrics.getShadowCount())
                .as("降级放行必须计入 shadow，否则运维不知道有多少 SQL 本该被拦")
                .isEqualTo(shadowBefore + 1L);
    }

    @Test
    @DisplayName("解析失败 + BLOCK 但 shadow=true（阻断未生效）→ 同样降级放行")
    void parseFailureDegradesToShadowWhenShadowMode() {
        long shadowBefore = metrics.getShadowCount();

        SqlParseStage.ParseOutcome outcome = stage().parse(
                "select from where (", blockIneffectiveShadowConfig());

        assertThat((Object) outcome.block()).isNull();
        assertThat(metrics.getShadowCount()).isEqualTo(shadowBefore + 1L);
    }

    // ---------- 日志样本截断 ----------

    @Test
    @DisplayName("truncate 截断超长 SQL，避免整条语句进日志")
    void truncateShortensLongSql() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 600; i++) {
            sb.append('x');
        }
        String truncated = SqlParseStage.truncate(sb.toString());

        // 敏感值可能出现在任意位置，日志样本必须截断
        assertThat(truncated.length()).as("超长 SQL 必须被截断").isLessThan(sb.length());
        assertThat(truncated).as("截断后应带省略标记，便于看出被截过").contains("...");
    }

    @Test
    @DisplayName("truncate 保留短 SQL 原样")
    void truncateKeepsShortSqlIntact() {
        String shortSql = "select 1";
        assertThat(SqlParseStage.truncate(shortSql)).isEqualTo(shortSql);
    }

    @Test
    @DisplayName("truncate 对 null 安全")
    void truncateHandlesNull() {
        // 日志路径不能因为一个 null 再抛一次异常
        assertThat(SqlParseStage.truncate(null)).isNotNull();
    }

    // ---------- rootMessage ----------

    @Test
    @DisplayName("rootMessage 取异常自身消息（不解包 cause），空消息回落到异常类名")
    void rootMessageUsesOwnMessageOrClassName() {
        // 取「最外层」而不是「最内层」是有意的：Druid 的解析异常把关键上下文
        // （出错位置、期望的 token）放在外层消息里，解包反而不利于定位。
        Exception outer = new RuntimeException("外层包装", new IllegalStateException("最内层原因"));
        assertThat(SqlParseStage.rootMessage(outer)).isEqualTo("外层包装");

        // 消息为空的异常：不能返回空串，否则日志里只看到一句「解析失败 | 」
        Exception noMessage = new RuntimeException();
        assertThat(SqlParseStage.rootMessage(noMessage))
                .as("异常无消息时应回落到类名").contains("RuntimeException");
    }

    // ---------- 夹具 ----------

    /** parseFailAction=ALLOW，阻断生效（dev + 非 shadow）。 */
    private static AuditConfig allowConfig() {
        return new AuditConfig(true, false, AuditConfig.Env.DEV, DbType.mysql,
                64, 8, 60, AuditConfig.ParseFailAction.ALLOW, 1L);
    }

    /** parseFailAction=BLOCK 且阻断生效（dev + 非 shadow）。 */
    private static AuditConfig blockEffectiveConfig() {
        return new AuditConfig(true, false, AuditConfig.Env.DEV, DbType.mysql,
                64, 8, 60, AuditConfig.ParseFailAction.BLOCK, 1L);
    }

    /** parseFailAction=BLOCK 但 env=prod → 阻断不生效。 */
    private static AuditConfig blockIneffectiveProdConfig() {
        return new AuditConfig(true, false, AuditConfig.Env.PROD, DbType.mysql,
                64, 8, 60, AuditConfig.ParseFailAction.BLOCK, 1L);
    }

    /** parseFailAction=BLOCK 但 shadow=true → 阻断不生效。 */
    private static AuditConfig blockIneffectiveShadowConfig() {
        return new AuditConfig(true, true, AuditConfig.Env.DEV, DbType.mysql,
                64, 8, 60, AuditConfig.ParseFailAction.BLOCK, 1L);
    }
}
