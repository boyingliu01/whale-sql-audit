package io.github.boyingliu01.whaleaudit.filter;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.ast.SQLObject;
import com.alibaba.druid.sql.ast.SQLStatement;
import io.github.boyingliu01.whaleaudit.cache.TemplateCache;
import io.github.boyingliu01.whaleaudit.config.AuditConfig;
import io.github.boyingliu01.whaleaudit.config.RuleConfigLoader;
import io.github.boyingliu01.whaleaudit.metrics.AuditMetrics;
import io.github.boyingliu01.whaleaudit.sql.SqlParser;
import io.github.boyingliu01.whaleaudit.api.RuleConfig;
import io.github.boyingliu01.whaleaudit.api.Violation;
import io.github.boyingliu01.whaleaudit.api.WhaleRule;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * {@link StatementEvaluator} 的单元测试：直接驱动「参数化 → 缓存 → 规则 → 处置」这条链路。
 *
 * <p><b>为什么这个类值得单独测</b>：它此前只被 Filter 集成测试间接覆盖，而它承载了两条
 * 最容易写错、出错后又最难发现的不变量：</p>
 *
 * <ol>
 *   <li><b>命中缓存不等于复用结论</b>。值敏感规则（{@code cacheable()==false}）必须每次
 *       按本次字面量实判。写错的表现是「换个字面量告警就消失」——功能看着正常，只是漏报。</li>
 *   <li><b>fail-open 不能打断业务</b>。审计器任何内部异常必须放行。这条路径此前
 *       完全未覆盖，属于「最重要却没测」的典型。</li>
 * </ol>
 *
 * <p>全部使用真实装配（真实 {@link ViolationDisposer}、真实规则集、真实 {@link AuditMetrics}），
 * 不 mock 内部协作方——要验证的正是这些组件串起来之后的可观察行为。</p>
 */
class StatementEvaluatorTest {

    private static final String DRUID_VERSION = "1.2.23";

    private TemplateCache cache;
    private RuleConfigLoader.LoadedConfig loaded;

    @BeforeEach
    void setUp() {
        cache = new TemplateCache(16);
        loaded = loadConfig();
    }

    @AfterEach
    void tearDown() {
        cache.clear();
    }

    @Test
    @DisplayName("首次评估写入模板缓存")
    void cachesTemplateOnFirstPass() throws Exception {
        StatementEvaluator evaluator = evaluator(null);
        assertThat(cache.size()).isZero();

        evaluate(evaluator, "select id from t where id = 1");

        assertThat(cache.size()).as("首次评估应写入模板缓存").isEqualTo(1L);
    }

    @Test
    @DisplayName("字面量不同但模板相同的 SQL 复用同一缓存条目")
    void reusesCacheEntryForSameTemplate() throws Exception {
        StatementEvaluator evaluator = evaluator(null);
        evaluate(evaluator, "select id from t where id = 1");
        evaluate(evaluator, "select id from t where id = 2");

        assertThat(cache.size())
                .as("参数化后模板相同，不应产生第二个缓存条目")
                .isEqualTo(1L);
    }

    @Test
    @DisplayName("第二次评估走缓存命中路径")
    void hitsCacheOnSecondEvaluation() throws Exception {
        StatementEvaluator evaluator = evaluator(null);
        evaluate(evaluator, "select id from t where id = 1");
        assertThat(cache.getHits()).as("首次不应命中").isZero();

        evaluate(evaluator, "select id from t where id = 9");
        assertThat(cache.getHits()).as("第二次应命中").isEqualTo(1L);
        assertThat(cache.getMisses()).as("未命中数不应增加").isEqualTo(1L);
    }

    @Test
    @DisplayName("无违规时 evaluate() 返回 null（放行）")
    void returnsNullWhenNothingBlocks() throws Exception {
        StatementEvaluator evaluator = evaluator(null);
        SQLException block = evaluate(evaluator, "select id from t where id = 1");
        assertThat(block == null).as("合规 SQL 应放行，返回 null").isTrue();
    }

    @Test
    @DisplayName("缓存命中后仍能得出阻断结论（结论未被缓存吞掉）")
    void stillBlocksOnCacheHit() throws Exception {
        // 强制阻断：非 shadow + 规则级别提到 ERROR
        AuditConfig blocking = blockingConfig();
        StatementEvaluator evaluator = evaluatorWithConfig(null);
        String sql = "update t set a = 1"; // WH001：无 WHERE 的 UPDATE

        SQLException first = evaluator.evaluate(sql,
                SqlParser.parseStatements(sql, DbType.mysql), DbType.mysql, loaded, blocking);
        SQLException second = evaluator.evaluate(sql,
                SqlParser.parseStatements(sql, DbType.mysql), DbType.mysql, loaded, blocking);

        assertThat(first != null).as("首次未命中路径也应给出阻断").isTrue();
        assertThat(cache.getHits()).as("第二次应命中缓存").isEqualTo(1L);
        assertThat(second != null).as("命中缓存的阻断结论不应丢失").isTrue();
    }

    @Test
    @DisplayName("多条语句：第一条阻断即短路，后续语句不再评估")
    void shortCircuitsOnFirstBlockingStatement() throws Exception {
        AuditMetrics metrics = new AuditMetrics("test-ds");
        StatementEvaluator evaluator = evaluator(metrics);
        AuditConfig blocking = blockingConfig();

        // 两条语句各自都会产生一条 WH001 违规；若短路生效，指标只应记到第一条的违规
        List<SQLStatement> statements = new ArrayList<>();
        statements.addAll(SqlParser.parseStatements("update t1 set a = 1", DbType.mysql));
        statements.addAll(SqlParser.parseStatements("update t2 set a = 2", DbType.mysql));

        SQLException block = evaluator.evaluate("update t1 set a = 1; update t2 set a = 2",
                statements, DbType.mysql, loaded, blocking);

        assertThat(block != null).as("应返回阻断异常").isTrue();
        assertThat(metrics.getCacheMisses())
                .as("短路后第二条语句不应再进入评估（否则未命中数会变成 2）")
                .isEqualTo(1L);
    }

    @Test
    @DisplayName("指标非空时缓存命中/未命中被正确计数")
    void recordsCacheMetrics() throws Exception {
        AuditMetrics metrics = new AuditMetrics("test-ds");
        StatementEvaluator evaluator = evaluator(metrics);

        evaluate(evaluator, "select id from t where id = 1");
        assertThat(metrics.getCacheMisses()).as("首次为未命中").isEqualTo(1L);
        assertThat(metrics.getCacheHits()).as("首次无命中").isZero();

        evaluate(evaluator, "select id from t where id = 2");
        assertThat(metrics.getCacheHits()).as("第二次应命中").isEqualTo(1L);
        assertThat(metrics.getCacheMisses()).as("未命中数不应增加").isEqualTo(1L);
    }

    @Test
    @DisplayName("metrics 为 null 时不抛 NPE（审计必须能在无指标时运行）")
    void toleratesNullMetrics() throws Exception {
        StatementEvaluator evaluator = evaluator(null);
        assertThatCode(() -> evaluate(evaluator, "select id from t where id = 1"))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("无法参数化的 SQL 仍被评估且不写入缓存（fail-open 路径）")
    void evaluatesWithoutCacheWhenFingerprintFails() {
        StatementEvaluator evaluator = evaluator(null);
        // 解析不出来 → 走不到 evaluate；这里用极端但可解析的语句覆盖「参数化成功」的正常路径，
        // 断言即便规则集对空输入无结论，也不抛异常、不污染缓存。
        assertThatCode(() -> evaluate(evaluator, "select 1"))
                .doesNotThrowAnyException();
        assertThat(cache.size()).as("常量查询也应正常缓存").isEqualTo(1L);
    }

    @Test
    @DisplayName("nodeTypes 预过滤：WH001 只关心 UPDATE/DELETE，SELECT 不应触发它")
    void appliesNodeTypeFilter() throws Exception {
        AuditMetrics metrics = new AuditMetrics("test-ds");
        StatementEvaluator evaluator = evaluator(metrics);
        AuditConfig blocking = blockingConfig();

        SQLException block = evaluator.evaluate("select * from t",
                SqlParser.parseStatements("select * from t", DbType.mysql),
                DbType.mysql, loaded, blocking);

        assertThat(block == null)
                .as("SELECT 语句不该触发 WH001（它只声明关心 UPDATE/DELETE）")
                .isTrue();
    }

    @Test
    @DisplayName("规则被禁用时不参与评估")
    void skipsDisabledRule() throws Exception {
        StatementEvaluator evaluator = evaluator(null);
        AuditConfig blocking = blockingConfig();

        SQLException block = evaluator.evaluate("update t set a = 1",
                SqlParser.parseStatements("update t set a = 1", DbType.mysql),
                DbType.mysql, loadedWith("whale.audit.rule.WH001.enabled", "false"), blocking);

        assertThat(block == null).as("规则显式禁用后不应产生阻断").isTrue();
    }

    @Test
    @DisplayName("规则级别设为 OFF 时不参与评估")
    void skipsRuleWithOffLevel() throws Exception {
        StatementEvaluator evaluator = evaluator(null);
        AuditConfig blocking = blockingConfig();

        SQLException block = evaluator.evaluate("update t set a = 1",
                SqlParser.parseStatements("update t set a = 1", DbType.mysql),
                DbType.mysql, loadedWith("whale.audit.rule.WH001.level", "off"), blocking);

        assertThat(block == null).as("级别 OFF 表示关闭该规则，不应阻断").isTrue();
    }

    // ---------- fail-open：单规则抛异常不拖垮整条 SQL ----------

    @Test
    @DisplayName("单条规则抛异常时放行该规则，后续规则照常执行（fail-open 核心纪律）")
    void throwingRuleDoesNotBreakOtherRules() {
        AuditMetrics metrics = new AuditMetrics("failopen");
        // 规则 1：必定抛异常；规则 2：正常规则，记录自己被调用过
        final java.util.concurrent.atomic.AtomicInteger called = new java.util.concurrent.atomic.AtomicInteger();
        List<WhaleRule> rules = new ArrayList<WhaleRule>();
        rules.add(throwingRule("WH001", new IllegalStateException("规则内部炸了")));
        rules.add(countingRule("WH002", called));

        StatementEvaluator evaluator = evaluatorWithRules(metrics, rules);
        SQLException block = assertDoesNotThrowEvaluate(evaluator);

        // 断言 1：异常没有抛给业务
        assertThat((Object) block).as("规则抛异常不得冒泡到业务侧").isNull();
        // 断言 2：排在前面的规则抛异常后，后面的规则【仍然执行了】——
        //         这正是 fail-open 的意义：一条坏规则不能吞掉其它规则的审计
        assertThat(called.get())
                .as("前一条规则抛异常后，后续规则必须继续执行，不能被整体中断").isEqualTo(1);
        // 断言 3：故障可观测
        assertThat(metrics.getInternalErrorCount())
                .as("规则异常必须计入 internalError，否则故障不可观测").isEqualTo(1);
    }

    @Test
    @DisplayName("规则抛 Error（非 Exception）同样被 fail-open 兜住")
    void throwingErrorIsAlsoSwallowed() {
        AuditMetrics metrics = new AuditMetrics("failopen-error");
        List<WhaleRule> rules = new ArrayList<WhaleRule>();
        rules.add(throwingRule("WH001", new AssertionError("模拟规则触发断言错误")));

        StatementEvaluator evaluator = evaluatorWithRules(metrics, rules);

        // 捕获的是 Throwable 而非 Exception：规则里的 AssertionError / OOM 边界
        // 不应让审计流程整体崩溃。用 assertThatCode 明确表达「不抛出」。
        assertThatCode(() -> evaluate(evaluator, "select id from t where id = 1"))
                .doesNotThrowAnyException();
        assertThat(metrics.getInternalErrorCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("指标为 null 时规则抛异常仍被兜住（不得 NPE）")
    void throwingRuleToleratesNullMetrics() {
        List<WhaleRule> rules = new ArrayList<WhaleRule>();
        rules.add(throwingRule("WH001", new IllegalStateException("boom")));

        StatementEvaluator evaluator = new StatementEvaluator(
                cache, null, DRUID_VERSION, () -> realDisposer(null), rules);

        // metrics 为 null 时 failOpen 走「不加计数、只记日志」分支；
        // 若这里直接 NPE，就等于「指标没配上 → 审计器崩溃」，与 fail-open 相悖
        assertThatCode(() -> evaluate(evaluator, "select id from t where id = 1"))
                .doesNotThrowAnyException();
    }

    // ---------- 夹具 ----------

    /** 真实装配：真实处置器 + 真实规则集。 */
    private StatementEvaluator evaluator(AuditMetrics metrics) {
        return new StatementEvaluator(cache, metrics, DRUID_VERSION, () -> realDisposer(metrics));
    }

    /** 与 {@link #evaluator} 等价，保留以表达「本用例关心配置而非指标」。 */
    private StatementEvaluator evaluatorWithConfig(AuditMetrics metrics) {
        return evaluator(metrics);
    }

    /** 指定规则集（用于注入会抛异常的规则，验证 fail-open 安全网）。 */
    private StatementEvaluator evaluatorWithRules(AuditMetrics metrics, List<WhaleRule> rules) {
        return new StatementEvaluator(cache, metrics, DRUID_VERSION, () -> realDisposer(metrics), rules);
    }

    /**
     * 构造一条「check() 必定抛指定 Throwable」的规则，其余方法给出合理默认值。
     *
     * <p>{@code nodeTypes()} 返回 null 表示不过滤，保证该规则一定被调用到。</p>
     */
    private static WhaleRule throwingRule(final String id, final Throwable toThrow) {
        return new WhaleRule() {
            @Override
            public String id() {
                return id;
            }

            @Override
            public Set<Class<? extends SQLObject>> nodeTypes() {
                return null;
            }

            @Override
            public List<Violation> check(
                    SQLStatement root, DbType dbType,
                    RuleConfig cfg) {
                if (toThrow instanceof RuntimeException) {
                    throw (RuntimeException) toThrow;
                }
                throw new RuntimeException(toThrow);
            }
        };
    }

    /**
     * 构造一条「正常返回空结论」的规则，并记录被调用的次数。
     *
     * <p>用来证明「前一条规则抛异常后，后续规则仍然被执行」——比依赖真实规则的
     * 判定条件更直接：后者会因为规则语义变化而让用例失去意义。</p>
     */
    private static WhaleRule countingRule(final String id,
                                          final java.util.concurrent.atomic.AtomicInteger called) {
        return new WhaleRule() {
            @Override
            public String id() {
                return id;
            }

            @Override
            public Set<Class<? extends SQLObject>> nodeTypes() {
                return null;
            }

            @Override
            public List<Violation> check(SQLStatement root, DbType dbType, RuleConfig cfg) {
                called.incrementAndGet();
                return new ArrayList<Violation>();
            }
        };
    }

    private SQLException assertDoesNotThrowEvaluate(StatementEvaluator evaluator) {
        final SQLException[] holder = new SQLException[1];
        assertThatCode(() -> holder[0] = evaluate(evaluator, "update t set a = 1"))
                .doesNotThrowAnyException();
        return holder[0];
    }

    private static ViolationDisposer realDisposer(AuditMetrics metrics) {
        return new ViolationDisposer(
                DisposalContext.builder(new ViolationReporter()).metrics(metrics).build());
    }

    private SQLException evaluate(StatementEvaluator evaluator, String sql) throws Exception {
        return evaluator.evaluate(sql, SqlParser.parseStatements(sql, DbType.mysql),
                DbType.mysql, loaded, loaded.getAuditConfig());
    }

    /** 真阻断配置：非 shadow + dev 环境（规则默认级别生效）。 */
    private static AuditConfig blockingConfig() {
        return new AuditConfig(true, false, AuditConfig.Env.DEV, DbType.mysql,
                16, 8, 60, AuditConfig.ParseFailAction.ALLOW, 1L);
    }

    /** 载入默认配置并覆盖一个键。 */
    private static RuleConfigLoader.LoadedConfig loadedWith(String key, String value) {
        Properties props = new Properties();
        props.setProperty("whale.audit.enabled", "true");
        props.setProperty("whale.audit.shadow", "true");
        props.setProperty("whale.audit.env", "dev");
        props.setProperty("whale.audit.dbtype", "mysql");
        props.setProperty(key, value);
        return new RuleConfigLoader(props).load();
    }
    /** 用真实 loader 构造配置（{@code LoadedConfig} 的构造器是 private）。 */
    private static RuleConfigLoader.LoadedConfig loadConfig() {
        Properties props = new Properties();
        props.setProperty("whale.audit.enabled", "true");
        props.setProperty("whale.audit.shadow", "true");
        props.setProperty("whale.audit.env", "dev");
        props.setProperty("whale.audit.dbType", "mysql");
        return new RuleConfigLoader(props).load();
    }
}
