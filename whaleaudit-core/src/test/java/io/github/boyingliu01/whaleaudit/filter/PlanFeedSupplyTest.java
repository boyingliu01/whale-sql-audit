package io.github.boyingliu01.whaleaudit.filter;

import com.alibaba.druid.DbType;
import io.github.boyingliu01.whaleaudit.cache.TemplateCache;
import io.github.boyingliu01.whaleaudit.config.RuleConfigLoader;
import io.github.boyingliu01.whaleaudit.explain.PlanCache;
import io.github.boyingliu01.whaleaudit.metrics.AuditMetrics;
import io.github.boyingliu01.whaleaudit.sql.SqlParser;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
/**
 * 采集供给接线（REQ-001 / AC-001 / AC-002 / AC-003）。
 *
 * <h3>这个类守的是什么</h3>
 * <p>v0.4.0 的核心缺陷就是「生产从不调用 {@code sidecar.submit}」，导致计划采集恒空。
 * 本类钉死两件事：</p>
 * <ul>
 *   <li><b>关闭态零交付</b>：{@code PlanFeed.noop()} 时连内容摘要都不算、绝不调 submit
 *       （与 0.5.1.0 行为完全一致）；</li>
 *   <li><b>启用态真提交</b>：{@code isEnabled()==true} 时主路径对解析成功的 SELECT 调一次
 *       submit，且传入的 contentDigest 与 {@link PlanCache#sqlDigest} 同源
 *       （与 {@code PlanEvidence} 同一命名空间）。</li>
 * </ul>
 */
@DisplayName("采集供给接线（REQ-001：关闭态零交付 / 启用态真提交）")
class PlanFeedSupplyTest { // NOPMD UseUtilityClass JUnit 测试类须可实例化且非 final

    private static final String DRUID_VERSION = "1.2.23";

    @Test
    @DisplayName("关闭态：不提交任何东西（零状态变化）")
    void disabledFeedSubmitsNothing() throws Exception {
        RecordingFeed feed = new RecordingFeed(false);
        StatementEvaluator evaluator = evaluator(feed);

        evaluate(evaluator, "select id from t where id = 1");

        assertThat(feed.submitCount).as("关闭态绝不提交（连摘要都不算）").isZero();
    }

    @Test
    @DisplayName("启用态：对解析成功的 SELECT 提交一次，且 contentDigest 与 PlanCache.sqlDigest 同源")
    void enabledFeedSubmitsWithContentDigest() throws Exception {
        RecordingFeed feed = new RecordingFeed(true);
        StatementEvaluator evaluator = evaluator(feed);
        String sql = "select id from t where id = 1";

        evaluate(evaluator, sql);

        assertThat(feed.submitCount).as("启用态应提交一次").isEqualTo(1);
        assertThat(feed.lastDigest)
                .as("提交的摘要必须是内容摘要（sha256: 前缀），与计划证据同一命名空间")
                .isEqualTo(PlanCache.sqlDigest(sql));
        assertThat(feed.lastRawSql).isEqualTo(sql);
    }

    @Test
    @DisplayName("启用态：内容摘要非 null 且带 sha256: 前缀")
    void digestHasSha256Prefix() throws Exception {
        RecordingFeed feed = new RecordingFeed(true);

        evaluate(evaluator(feed), "select id from t where id = 2");

        assertThat(feed.lastDigest).startsWith("sha256:");
    }

    @Test
    @DisplayName("多语句 SQL：一次执行至多提交一次（不按语句数放大采样计数）")
    void multiStatementSqlSubmitsAtMostOnce() throws Exception {
        RecordingFeed feed = new RecordingFeed(true);
        StatementEvaluator evaluator = evaluator(feed);
        String sql = "select id from t where id = 1; select id from t where id = 2";

        evaluate(evaluator, sql);

        assertThat(feed.submitCount)
                .as("多语句共用同一份原文与摘要，逐语句提交会把同一 digest 的采样计数放大 N 倍")
                .isLessThanOrEqualTo(1);
    }

    // ---------- 夹具 ----------

    private static StatementEvaluator evaluator(PlanFeed feed) {
        return new StatementEvaluator(new TemplateCache(16), new AuditMetrics("pf"),
                DRUID_VERSION, () -> new ViolationDisposer(
                        DisposalContext.builder(new ViolationReporter()).build()), feed);
    }

    private java.sql.SQLException evaluate(StatementEvaluator evaluator, String sql) throws Exception {
        return evaluator.evaluate(sql, SqlParser.parseStatements(sql, DbType.mysql),
                DbType.mysql, loaded(), loaded().getAuditConfig());
    }

    private static RuleConfigLoader.LoadedConfig loaded() {
        Properties props = new Properties();
        props.setProperty("whale.audit.enabled", "true");
        props.setProperty("whale.audit.env", "dev");
        props.setProperty("whale.audit.dbtype", "mysql");
        return new RuleConfigLoader(props).load();
    }

    /** 记录提交次数的假供给。 */
    private static final class RecordingFeed implements PlanFeed {
        private final boolean enabled;
        private int submitCount;
        private String lastDigest;
        private String lastRawSql;

        private RecordingFeed(boolean enabled) {
            this.enabled = enabled;
        }

        @Override
        public boolean isEnabled() {
            return enabled;
        }

        @Override
        public void submit(String rawSql, String contentDigest, DbType dbType, String configVersion) {
            submitCount++;
            lastDigest = contentDigest;
            lastRawSql = rawSql;
        }
    }
}
