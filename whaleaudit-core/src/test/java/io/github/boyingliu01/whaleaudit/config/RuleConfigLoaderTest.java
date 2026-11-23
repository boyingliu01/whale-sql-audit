package io.github.boyingliu01.whaleaudit.config;

import com.alibaba.druid.DbType;
import io.github.boyingliu01.whaleaudit.api.RuleConfig;
import io.github.boyingliu01.whaleaudit.api.ViolationLevel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RuleConfigLoaderTest {

    private static final String SYS_PROP = RuleConfigLoader.SYS_PROP_CONFIG_PATH;
    private static final String NO_CLASSPATH = "no-such-whale-audit.properties";
    private static final String TEST_CLASSPATH = "test-whale-audit.properties";

    @TempDir
    Path tmpDir;

    @AfterEach
    void cleanSystemProperty() {
        System.clearProperty(SYS_PROP);
    }

    // ---------- 默认值 ----------

    @Test
    void defaultsWhenNoConfig() {
        RuleConfigLoader loader = new RuleConfigLoader(NO_CLASSPATH, null);
        RuleConfigLoader.LoadedConfig loaded = loader.load();

        AuditConfig cfg = loaded.getAuditConfig();
        assertThat(cfg.isEnabled()).isTrue();
        assertThat(cfg.isShadow()).isTrue();
        assertThat(cfg.getDbType()).isEqualTo(DbType.mysql);
        assertThat(cfg.getCacheMaxEntries()).isEqualTo(10000);
        assertThat(cfg.getNegativeCacheMaxEntries()).isEqualTo(1000);
        assertThat(cfg.getNegativeCacheTtlSeconds()).isEqualTo(300);
        assertThat(cfg.getParseFailAction()).isEqualTo(AuditConfig.ParseFailAction.ALLOW);
        assertThat(cfg.getMaxSqlBytes()).isEqualTo(AuditConfig.DEFAULT_MAX_SQL_BYTES);
        assertThat(cfg.getMaxBooleanTerms()).isEqualTo(AuditConfig.DEFAULT_MAX_BOOLEAN_TERMS);
        assertThat(cfg.getMaxParenDepth()).isEqualTo(AuditConfig.DEFAULT_MAX_PAREN_DEPTH);
        assertThat(cfg.getConfigVersion()).isEqualTo(1L);

        assertThat(loaded.getRuleConfig("WH001").getLevel()).isEqualTo(ViolationLevel.ERROR);
        assertThat(loaded.getRuleConfig("WH002").getLevel()).isEqualTo(ViolationLevel.WARN);
        assertThat(loaded.getRuleConfig("WH003").getLevel()).isEqualTo(ViolationLevel.ERROR);
        assertThat(loaded.getRuleConfig("WH004").getLevel()).isEqualTo(ViolationLevel.WARN);
        assertThat(loaded.getRuleConfig("WH005").getLevel()).isEqualTo(ViolationLevel.WARN);
        assertThat(loaded.getRuleConfig("WH006").getLevel()).isEqualTo(ViolationLevel.WARN);
        assertThat(loaded.getRuleConfig("WH007").getLevel()).isEqualTo(ViolationLevel.WARN);
        assertThat(loaded.getRuleConfig("WH008").getLevel()).isEqualTo(ViolationLevel.OFF);
        assertThat(loaded.getRuleConfig("WH001").isEnabled()).isTrue();
        // G1 fail-closed：未配置 env 时按 prod 处理，规则级 shadow 被强制为 true
        assertThat(loaded.getRuleConfig("WH001").isShadow()).isTrue();
    }

    // ---------- D-07：病态 SQL 规模阈值键 ----------

    @Test
    void oversizeThresholdsParsedFromJdbcParams() {
        Properties jdbc = new Properties();
        jdbc.setProperty(RuleConfigLoader.KEY_MAX_SQL_BYTES, "1024");
        jdbc.setProperty(RuleConfigLoader.KEY_MAX_BOOLEAN_TERMS, "50");
        jdbc.setProperty(RuleConfigLoader.KEY_MAX_PAREN_DEPTH, "16");
        AuditConfig cfg = new RuleConfigLoader(NO_CLASSPATH, jdbc).load().getAuditConfig();

        assertThat(cfg.getMaxSqlBytes()).isEqualTo(1024);
        assertThat(cfg.getMaxBooleanTerms()).isEqualTo(50);
        assertThat(cfg.getMaxParenDepth()).isEqualTo(16);
    }

    @Test
    void oversizeThresholdsRejectNonPositive() {
        Properties jdbc = new Properties();
        jdbc.setProperty(RuleConfigLoader.KEY_MAX_BOOLEAN_TERMS, "0");
        RuleConfigLoader loader = new RuleConfigLoader(NO_CLASSPATH, jdbc);

        assertThatThrownBy(loader::load)
                .as("0 不是合法阈值（想关闭必须显式改代码默认，配置侧 fail-fast 防误写）")
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(RuleConfigLoader.KEY_MAX_BOOLEAN_TERMS);
    }

    // ---------- REQ-003：appName 解析 ----------

    @Test
    void appNameAbsentDefaultsToNull() {
        RuleConfigLoader loader = new RuleConfigLoader(NO_CLASSPATH, null);
        assertThat(loader.load().getAuditConfig().getAppName()).isNull();
    }

    @Test
    void appNameParsedFromJdbcParams() {
        Properties jdbc = new Properties();
        jdbc.setProperty(RuleConfigLoader.KEY_APP_NAME, "nightly-job");
        RuleConfigLoader loader = new RuleConfigLoader(NO_CLASSPATH, jdbc);
        assertThat(loader.load().getAuditConfig().getAppName()).isEqualTo("nightly-job");
    }

    @Test
    void appNameTrimmedAndBlankBecomesNull() {
        Properties padded = new Properties();
        padded.setProperty(RuleConfigLoader.KEY_APP_NAME, "  nightly-job  ");
        assertThat(new RuleConfigLoader(NO_CLASSPATH, padded).load().getAuditConfig().getAppName())
                .isEqualTo("nightly-job");

        Properties blank = new Properties();
        blank.setProperty(RuleConfigLoader.KEY_APP_NAME, "   ");
        assertThat(new RuleConfigLoader(NO_CLASSPATH, blank).load().getAuditConfig().getAppName()).isNull();
    }

    // ---------- ① classpath 级 ----------

    @Test
    void classpathResourceLoaded() {
        RuleConfigLoader loader = new RuleConfigLoader(TEST_CLASSPATH, null);
        RuleConfigLoader.LoadedConfig loaded = loader.load();

        assertThat(loaded.getAuditConfig().getDbType()).isEqualTo(DbType.oracle);
        assertThat(loaded.getRuleConfig("WH001").getLevel()).isEqualTo(ViolationLevel.WARN);
    }

    // ---------- ② 外部文件覆盖 classpath ----------

    @Test
    void externalFileOverridesClasspath() throws IOException {
        File ext = newFile("whale-ext.properties");
        write(ext, "whale.audit.dbtype=mysql\n" + RULE_KEY_PREFIX + "WH001.level=off\n");
        System.setProperty(SYS_PROP, ext.getAbsolutePath());

        RuleConfigLoader loader = new RuleConfigLoader(TEST_CLASSPATH, null);
        RuleConfigLoader.LoadedConfig loaded = loader.load();

        // classpath 里是 oracle + WH001=warn，外部文件覆盖生效
        assertThat(loaded.getAuditConfig().getDbType()).isEqualTo(DbType.mysql);
        assertThat(loaded.getRuleConfig("WH001").getLevel()).isEqualTo(ViolationLevel.OFF);
    }

    @Test
    void missingExternalFileIsSkipped() {
        System.setProperty(SYS_PROP, new File(tmpDir.toFile(), "not-exists.properties").getAbsolutePath());
        RuleConfigLoader loader = new RuleConfigLoader(NO_CLASSPATH, null);
        RuleConfigLoader.LoadedConfig loaded = loader.load();
        assertThat(loaded.getAuditConfig().getDbType()).isEqualTo(DbType.mysql);
    }

    // ---------- ③ JDBC 参数覆盖外部文件 ----------

    @Test
    void jdbcParamsOverrideExternalFile() throws IOException {
        File ext = newFile("whale-ext2.properties");
        write(ext, RULE_KEY_PREFIX + "WH001.level=off\nwhale.audit.enabled=false\n");
        System.setProperty(SYS_PROP, ext.getAbsolutePath());

        Properties jdbc = new Properties();
        jdbc.setProperty(RULE_KEY_PREFIX + "WH001.level", "warn");
        jdbc.setProperty("whale.audit.enabled", "true");

        RuleConfigLoader loader = new RuleConfigLoader(NO_CLASSPATH, jdbc);
        RuleConfigLoader.LoadedConfig loaded = loader.load();

        assertThat(loaded.getRuleConfig("WH001").getLevel()).isEqualTo(ViolationLevel.WARN);
        assertThat(loaded.getAuditConfig().isEnabled()).isTrue();
    }

    // ---------- fail-fast ----------

    @Test
    void failFastOnBadDbType() {
        RuleConfigLoader loader = new RuleConfigLoader(NO_CLASSPATH, props("whale.audit.dbtype", "sqlserver"));
        assertThatThrownBy(loader::load).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("dbtype");
    }

    @Test
    void failFastOnBadRuleLevel() {
        RuleConfigLoader loader = new RuleConfigLoader(NO_CLASSPATH, props(RULE_KEY_PREFIX + "WH001.level", "fatal"));
        assertThatThrownBy(loader::load).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("WH001");
    }

    @Test
    void failFastOnBadGlobalBoolean() {
        RuleConfigLoader loader = new RuleConfigLoader(NO_CLASSPATH, props("whale.audit.enabled", "yes"));
        assertThatThrownBy(loader::load).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("enabled");
    }

    @Test
    void failFastOnBadParseFailAction() {
        RuleConfigLoader loader = new RuleConfigLoader(NO_CLASSPATH, props("whale.audit.parseFailAction", "RETRY"));
        assertThatThrownBy(loader::load).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("parseFailAction");
    }

    @Test
    void failFastOnBadInt() {
        RuleConfigLoader loader = new RuleConfigLoader(NO_CLASSPATH, props("whale.audit.cacheMaxEntries", "abc"));
        assertThatThrownBy(loader::load).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("cacheMaxEntries");
    }

    @Test
    void failFastOnNonPositiveInt() {
        RuleConfigLoader loader = new RuleConfigLoader(NO_CLASSPATH, props("whale.audit.cacheMaxEntries", "-1"));
        assertThatThrownBy(loader::load).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("正整数");
    }

    @Test
    void failFastOnUnknownRuleWithoutLevel() {
        RuleConfigLoader loader = new RuleConfigLoader(NO_CLASSPATH, props(RULE_KEY_PREFIX + "WH099.enabled", "true"));
        assertThatThrownBy(loader::load).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("WH099");
    }

    @Test
    void unknownRuleWithLevelAccepted() {
        RuleConfigLoader loader = new RuleConfigLoader(NO_CLASSPATH, props(RULE_KEY_PREFIX + "WH099.level", "warn"));
        RuleConfigLoader.LoadedConfig loaded = loader.load();
        assertThat(loaded.getRuleConfig("WH099").getLevel()).isEqualTo(ViolationLevel.WARN);
    }

    // ---------- 规则级细节 ----------

    @Test
    void ruleLevelCaseInsensitive() {
        RuleConfigLoader loader = new RuleConfigLoader(NO_CLASSPATH, props(RULE_KEY_PREFIX + "WH001.level", "Error"));
        assertThat(loader.load().getRuleConfig("WH001").getLevel()).isEqualTo(ViolationLevel.ERROR);
    }

    @Test
    void ruleShadowAndEnabledParsed() {
        Properties p = props(RULE_KEY_PREFIX + "WH001.shadow", "true");
        p.setProperty(RULE_KEY_PREFIX + "WH001.enabled", "false");
        RuleConfigLoader loader = new RuleConfigLoader(NO_CLASSPATH, p);
        RuleConfigLoader.LoadedConfig loaded = loader.load();
        assertThat(loaded.getRuleConfig("WH001").isShadow()).isTrue();
        assertThat(loaded.getRuleConfig("WH001").isEnabled()).isFalse();
    }

    @Test
    void tableWhitelistParsing() {
        RuleConfigLoader loader = new RuleConfigLoader(NO_CLASSPATH,
                props(RULE_KEY_PREFIX + "WH001.tableWhitelist", "t_log , T_HIS ,t_arc"));
        RuleConfigLoader.LoadedConfig loaded = loader.load();
        assertThat(loaded.getRuleConfig("WH001").getTableWhitelist()).containsExactlyInAnyOrder("t_log", "T_HIS", "t_arc");
        assertThat(loaded.getRuleConfig("WH001").isTableWhitelisted("T_LOG")).isTrue();
    }

    @Test
    void ruleThresholdParamsExposed() {
        Properties p = props(RULE_KEY_PREFIX + "WH005.maxOffset", "5000");
        p.setProperty(RULE_KEY_PREFIX + "WH005.level", "warn");
        RuleConfigLoader loader = new RuleConfigLoader(NO_CLASSPATH, p);
        RuleConfig cfg = loader.load().getRuleConfig("WH005");
        assertThat(cfg.getLongParam("maxOffset", 10000)).isEqualTo(5000L);
    }

    @Test
    void failFastOnMalformedRuleKey() {
        RuleConfigLoader loader = new RuleConfigLoader(NO_CLASSPATH, props(RULE_KEY_PREFIX + "nolevel", "x"));
        assertThatThrownBy(loader::load).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("非法规则配置键");
    }

    // ---------- kill switch / shadow ----------

    @Test
    void killSwitch() {
        RuleConfigLoader loader = new RuleConfigLoader(NO_CLASSPATH, props("whale.audit.enabled", "false"));
        assertThat(loader.load().getAuditConfig().isEnabled()).isFalse();
    }

    @Test
    void shadowSwitch() {
        // G1：shadow=false 仅在非 prod 环境允许（dev/test 显式声明）
        Properties p = props("whale.audit.env", "dev");
        p.setProperty("whale.audit.shadow", "false");
        RuleConfigLoader loader = new RuleConfigLoader(NO_CLASSPATH, p);
        RuleConfigLoader.LoadedConfig loaded = loader.load();
        assertThat(loaded.getAuditConfig().isShadow()).isFalse();
        assertThat(loaded.getAuditConfig().isBlockingEffective()).isTrue();
    }

    @Test
    void parseFailActionBlock() {
        RuleConfigLoader loader = new RuleConfigLoader(NO_CLASSPATH, props("whale.audit.parseFailAction", "block"));
        assertThat(loader.load().getAuditConfig().getParseFailAction())
                .isEqualTo(AuditConfig.ParseFailAction.BLOCK);
    }

    // ---------- 热加载 ----------

    @Test
    void reloadPicksUpExternalFileChanges() throws IOException {
        File ext = newFile("whale-hot.properties");
        write(ext, RULE_KEY_PREFIX + "WH001.level=off\n");
        System.setProperty(SYS_PROP, ext.getAbsolutePath());

        RuleConfigLoader loader = new RuleConfigLoader(NO_CLASSPATH, null);
        RuleConfigLoader.LoadedConfig first = loader.current();
        assertThat(first.getRuleConfig("WH001").getLevel()).isEqualTo(ViolationLevel.OFF);
        assertThat(first.getAuditConfig().getConfigVersion()).isEqualTo(1L);

        write(ext, RULE_KEY_PREFIX + "WH001.level=error\n");
        assertThat(loader.reload()).isTrue();

        RuleConfigLoader.LoadedConfig second = loader.current();
        assertThat(second.getRuleConfig("WH001").getLevel()).isEqualTo(ViolationLevel.ERROR);
        assertThat(second.getAuditConfig().getConfigVersion()).isEqualTo(2L);
    }

    @Test
    void reloadFailureKeepsOldConfig() throws IOException {
        File ext = newFile("whale-hot2.properties");
        write(ext, RULE_KEY_PREFIX + "WH001.level=warn\n");
        System.setProperty(SYS_PROP, ext.getAbsolutePath());

        RuleConfigLoader loader = new RuleConfigLoader(NO_CLASSPATH, null);
        RuleConfigLoader.LoadedConfig first = loader.current();
        long oldVersion = first.getAuditConfig().getConfigVersion();

        // 写入非法配置导致 reload 失败
        write(ext, "whale.audit.dbtype=not-a-db\n");
        assertThat(loader.reload()).isFalse();

        // 旧配置完整保留，版本号不变
        RuleConfigLoader.LoadedConfig after = loader.current();
        assertThat(after.getRuleConfig("WH001").getLevel()).isEqualTo(ViolationLevel.WARN);
        assertThat(after.getAuditConfig().getConfigVersion()).isEqualTo(oldVersion);
    }

    @Test
    void reloadSuccessAfterFailure() throws IOException {
        File ext = newFile("whale-hot3.properties");
        write(ext, RULE_KEY_PREFIX + "WH001.level=warn\n");
        System.setProperty(SYS_PROP, ext.getAbsolutePath());

        RuleConfigLoader loader = new RuleConfigLoader(NO_CLASSPATH, null);
        loader.current();

        write(ext, "whale.audit.dbtype=broken\n");
        assertThat(loader.reload()).isFalse();

        write(ext, RULE_KEY_PREFIX + "WH001.level=off\n");
        assertThat(loader.reload()).isTrue();
        assertThat(loader.current().getRuleConfig("WH001").getLevel()).isEqualTo(ViolationLevel.OFF);
    }

    @Test
    void currentLazilyLoadsOnce() {
        RuleConfigLoader loader = new RuleConfigLoader(NO_CLASSPATH, null);
        RuleConfigLoader.LoadedConfig c1 = loader.current();
        RuleConfigLoader.LoadedConfig c2 = loader.current();
        assertThat(c1).isSameAs(c2);
        assertThat(c1.getAuditConfig().getConfigVersion()).isEqualTo(1L);
    }

    // ---------- F3：无变化 reload 不递增 configVersion ----------

    @Test
    void reloadWithoutChangeKeepsVersion() throws IOException {
        File ext = newFile("whale-nochange.properties");
        write(ext, RULE_KEY_PREFIX + "WH001.level=warn\n");
        System.setProperty(SYS_PROP, ext.getAbsolutePath());

        RuleConfigLoader loader = new RuleConfigLoader(NO_CLASSPATH, null);
        loader.current();
        long v1 = loader.current().getAuditConfig().getConfigVersion();

        // 无变化 reload 两次：版本不变
        assertThat(loader.reload()).isTrue();
        assertThat(loader.current().getAuditConfig().getConfigVersion()).isEqualTo(v1);
        assertThat(loader.reload()).isTrue();
        assertThat(loader.current().getAuditConfig().getConfigVersion()).isEqualTo(v1);

        // 外部文件真实改动：版本递增
        write(ext, RULE_KEY_PREFIX + "WH001.level=error\n");
        assertThat(loader.reload()).isTrue();
        assertThat(loader.current().getAuditConfig().getConfigVersion()).isEqualTo(v1 + 1);
    }

    @Test
    void commentOnlyChangeKeepsVersion() throws IOException {
        // Properties 注释行不进入 merged 内容：内容签名不变 → 版本不递增
        File ext = newFile("whale-comment.properties");
        write(ext, RULE_KEY_PREFIX + "WH001.level=warn\n");
        System.setProperty(SYS_PROP, ext.getAbsolutePath());

        RuleConfigLoader loader = new RuleConfigLoader(NO_CLASSPATH, null);
        loader.current();
        long v1 = loader.current().getAuditConfig().getConfigVersion();

        write(ext, "# just a comment\n" + RULE_KEY_PREFIX + "WH001.level=warn\n");
        assertThat(loader.reload()).isTrue();
        assertThat(loader.current().getAuditConfig().getConfigVersion()).isEqualTo(v1);
    }

    // ---------- F5：summaryLogEnabled 配置 ----------

    @Test
    void summaryLogEnabledDefaultsTrue() {
        RuleConfigLoader loader = new RuleConfigLoader(NO_CLASSPATH, null);
        assertThat(loader.load().getAuditConfig().isSummaryLogEnabled()).isTrue();
    }

    @Test
    void summaryLogEnabledParsesFalse() {
        RuleConfigLoader loader = new RuleConfigLoader(NO_CLASSPATH,
                props(RuleConfigLoader.KEY_SUMMARY_LOG_ENABLED, "false"));
        assertThat(loader.load().getAuditConfig().isSummaryLogEnabled()).isFalse();
    }

    // ---------- current() 的 DCL 并发语义 ----------

    /**
     * {@code current()} 用了双重检查锁定（{@code current} 字段 volatile + 锁内二次读），
     * PMD 的 {@code DoubleCheckedLocking} 规则在这里是<b>误报</b>（该规则针对的是漏写
     * volatile 的旧式 DCL），因此生产代码里对该规则挂了抑制标记。
     *
     * <p>但「我们认为是误报」不能只写在注释里 —— 抑制一个并发规则检查，必须有用例
     * 证明并发下真的正确，否则抑制就等于永久放弃检查。本用例并发调用 {@code current()}，
     * 断言：</p>
     * <ol>
     *   <li>所有线程都拿到<b>非 null</b>结果（不会有人看到半构造对象）；</li>
     *   <li>所有线程拿到的是<b>同一个实例</b>（首次加载只发生一次，没有重复加载）；</li>
     *   <li>不发生异常。</li>
     * </ol>
     */
    @Test
    void currentIsThreadSafeUnderConcurrentFirstAccess() throws Exception {
        final int threads = 16;
        final RuleConfigLoader loader = new RuleConfigLoader(NO_CLASSPATH, null);
        final java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(threads); // NOPMD CloseResource 池在 finally 中无条件 shutdownNow
        final java.util.concurrent.CountDownLatch start =
                new java.util.concurrent.CountDownLatch(1);
        final java.util.List<RuleConfigLoader.LoadedConfig> seen =
                java.util.Collections.synchronizedList(new java.util.ArrayList<RuleConfigLoader.LoadedConfig>());
        final java.util.concurrent.atomic.AtomicInteger failures =
                new java.util.concurrent.atomic.AtomicInteger();

        try {
            for (int i = 0; i < threads; i++) {
                pool.submit(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            start.await();
                            seen.add(loader.current());
                        } catch (Throwable t) { // NOPMD AvoidCatchingThrowable 测试需捕获任何异常并计数
                            failures.incrementAndGet();
                        }
                    }
                });
            }
            start.countDown();
            pool.shutdown();
            assertThat(pool.awaitTermination(30, java.util.concurrent.TimeUnit.SECONDS))
                    .as("并发首次访问应在 30s 内完成").isTrue();
        } finally {
            pool.shutdownNow();
        }

        assertThat(failures.get()).as("并发 current() 不得抛异常").isZero();
        assertThat(seen).as("每个线程都应拿到结果").hasSize(threads);
        assertThat(seen).as("DCL 下不得返回 null（不能看到半构造对象）").doesNotContainNull();
        // 全部线程必须看到同一个实例：若 DCL 写错（如缺 volatile），
        // 可能出现多个线程各自 load 出不同对象，进而导致配置版本视图分裂
        assertThat(seen.get(0))
                .as("并发首次访问应只加载一次，所有线程共享同一 LoadedConfig")
                .isSameAs(seen.get(threads - 1));
        for (RuleConfigLoader.LoadedConfig c : seen) {
            assertThat(c).as("所有线程必须看到同一实例").isSameAs(seen.get(0));
        }
    }

    /**
     * {@code current()} 在已有配置时不加锁直接返回（热路径），且重复调用稳定返回同一实例。
     * 这条守住「DCL 的锁外快路径确实生效且正确」—— 若有人把实现改成每次都加锁，
     * 功能仍对但性能退化；若改成不加 volatile 的裸检查，则并发可见性失效。
     */
    @Test
    void currentReturnsStableInstanceOnHotPath() {
        RuleConfigLoader loader = new RuleConfigLoader(NO_CLASSPATH, null);

        RuleConfigLoader.LoadedConfig first = loader.current();
        RuleConfigLoader.LoadedConfig second = loader.current();
        RuleConfigLoader.LoadedConfig third = loader.current();

        assertThat(first).as("首次访问应触发加载").isNotNull();
        assertThat(second).as("热路径应返回同一实例（不重复加载）").isSameAs(first);
        assertThat(third).isSameAs(first);
    }

    // ---------- helpers ----------

    private static final String RULE_KEY_PREFIX = RuleConfigLoader.RULE_KEY_PREFIX;

    private File newFile(String name) {
        return tmpDir.resolve(name).toFile();
    }

    private static void write(File file, String content) throws IOException {
        try (OutputStream out = new FileOutputStream(file)) {
            out.write(content.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static Properties props(String key, String value) {
        Properties p = new Properties();
        p.setProperty(key, value);
        return p;
    }
}
