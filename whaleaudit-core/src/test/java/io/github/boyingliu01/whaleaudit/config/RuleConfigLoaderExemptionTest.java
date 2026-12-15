package io.github.boyingliu01.whaleaudit.config;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.boyingliu01.whaleaudit.api.ViolationLevel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * RuleConfigLoader 例外台账热加载透传 + 解析失败隔离 + 不可变发布单测/集成（REQ-002）。
 *
 * <p>覆盖 AC-002-01..07：坏台账保留上一份 + rules 不冻结、文件缺失/删除/目录 fail-closed、
 * 台账增删经 reload 生效且 configVersion 不因 YAML 内容递增、ExemptionSet 原子不可变快照、
 * ERROR 结构化字段（path/exceptionType/reusedLastGood/firstLoad）、reload 过期扫描 gauge/日志、
 * 解析规模基准。</p>
 *
 * <p>台账路径经 jdbcParams（内存 Properties）注入，避开 .properties 文件反斜杠转义；
 * 规则键亦置 jdbcParams，reload 间可变更以验证「rules 不冻结」。</p>
 */
class RuleConfigLoaderExemptionTest {

    private static final String NO_CLASSPATH = "no-such-whale-audit.properties";
    private static final String LOADER_LOGGER = "io.github.boyingliu01.whaleaudit.config.RuleConfigLoader";
    private static final String FP = "SELECT * FROM t WHERE id = ?";

    @TempDir
    Path tmpDir;

    private ListAppender<ILoggingEvent> appender;

    @AfterEach
    void detachAppender() {
        if (appender != null) {
            ((Logger) LoggerFactory.getLogger(LOADER_LOGGER)).detachAppender(appender);
            appender = null;
        }
    }

    // ---------- 默认：未配置台账路径 → 空集合，无 ERROR（特性 opt-in） ----------

    @Test
    void unconfiguredPathYieldsEmptySetWithoutError() {
        attachAppender();
        RuleConfigLoader loader = new RuleConfigLoader(NO_CLASSPATH, null);
        RuleConfigLoader.LoadedConfig loaded = loader.load();
        assertThat(loaded.getExemptionSet()).isNotNull();
        assertThat(loaded.getExemptionSet().size()).isZero();
        assertThat(errorCount()).isZero();
    }

    @Test
    void configuredGoodLedgerIsParsedAndExposed() throws IOException {
        File ledger = ledgerFile("good.yaml");
        write(ledger, entry("EX-1", FP, "2099-12-31"));
        RuleConfigLoader loader = loaderWithLedger(ledger);

        ExemptionSet set = loader.load().getExemptionSet();
        assertThat(set.size()).isEqualTo(1);
        assertThat(set.match("nightly-job", FP, "WH001", "mysql", LocalDate.of(2026, 11, 13))).isPresent();
    }

    // ---------- AC-002-01：坏台账保留上一份 + rules 仍更新不冻结 ----------

    @Test
    void badLedgerReusesLastGoodAndRulesStillUpdate() throws IOException {
        attachAppender();
        File ledger = ledgerFile("reuse.yaml");
        write(ledger, entry("EX-1", FP, "2099-12-31"));
        Properties jdbc = jdbcWithLedger(ledger);
        jdbc.setProperty(RuleConfigLoader.RULE_KEY_PREFIX + "WH001.level", "warn");
        RuleConfigLoader loader = new RuleConfigLoader(NO_CLASSPATH, jdbc);

        assertThat(loader.load().getExemptionSet().size()).isEqualTo(1);
        assertThat(loader.current().getRuleConfig("WH001").getLevel()).isEqualTo(ViolationLevel.WARN);

        // 台账损坏 + 规则级别变更：reload 必须成功（rules 不冻结），台账复用上一份
        write(ledger, "- id: \"BROKEN\"\n  appName: [this is not a quoted scalar\n");
        jdbc.setProperty(RuleConfigLoader.RULE_KEY_PREFIX + "WH001.level", "error");
        assertThat(loader.reload()).isTrue();

        assertThat(loader.current().getRuleConfig("WH001").getLevel())
                .as("坏台账不得冻结规则热加载").isEqualTo(ViolationLevel.ERROR);
        assertThat(loader.current().getExemptionSet().size())
                .as("坏台账保留上一份有效台账（fail-closed，绝不放行）").isEqualTo(1);
        assertThat(errorCount()).isGreaterThanOrEqualTo(1);
    }

    // ---------- AC-002-02：文件缺失 / 运行期删除 / 目录 → fail-closed ----------

    @Test
    void missingFileOnFirstLoadYieldsEmptyAndError() {
        attachAppender();
        File absent = tmpDir.resolve("does-not-exist.yaml").toFile();
        RuleConfigLoader loader = loaderWithLedger(absent);

        assertThat(loader.load().getExemptionSet().size()).isZero();
        assertThat(errorCount()).isEqualTo(1);
        assertThat(lastError().getFormattedMessage())
                .contains("firstLoad=true").contains("reusedLastGood=false");
    }

    @Test
    void runtimeDeletedFileReusesLastGoodAndError() throws IOException {
        attachAppender();
        File ledger = ledgerFile("deleted.yaml");
        write(ledger, entry("EX-1", FP, "2099-12-31"));
        RuleConfigLoader loader = loaderWithLedger(ledger);
        assertThat(loader.load().getExemptionSet().size()).isEqualTo(1);

        assertThat(ledger.delete()).isTrue();
        assertThat(loader.reload()).isTrue();
        assertThat(loader.current().getExemptionSet().size())
                .as("运行期删除保留上一份（可用性取舍，非撤销语义）").isEqualTo(1);
        assertThat(lastError().getFormattedMessage())
                .contains("firstLoad=false").contains("reusedLastGood=true");
    }

    @Test
    void directoryPathOnFirstLoadYieldsEmptyAndError() {
        attachAppender();
        File dir = tmpDir.toFile();
        RuleConfigLoader loader = loaderWithLedger(dir);

        assertThat(loader.load().getExemptionSet().size()).isZero();
        assertThat(errorCount()).isEqualTo(1);
        assertThat(lastError().getFormattedMessage()).contains("firstLoad=true");
    }

    // ---------- AC-002-03：台账增删经 reload 生效，configVersion 不因 YAML 内容递增 ----------

    @Test
    void ledgerContentChangeTakesEffectWithoutVersionBump() throws IOException {
        File ledger = ledgerFile("hot.yaml");
        write(ledger, entry("EX-1", FP, "2099-12-31"));
        RuleConfigLoader loader = loaderWithLedger(ledger);

        RuleConfigLoader.LoadedConfig first = loader.load();
        long v1 = first.getAuditConfig().getConfigVersion();
        assertThat(first.getExemptionSet().size()).isEqualTo(1);

        // 仅改 YAML 内容（新增一条），properties 不变 → configVersion 不递增，台账即时生效
        write(ledger, entry("EX-1", FP, "2099-12-31") + entry("EX-2", "SELECT * FROM t2 WHERE id = ?", "2099-12-31"));
        assertThat(loader.reload()).isTrue();

        RuleConfigLoader.LoadedConfig second = loader.current();
        assertThat(second.getExemptionSet().size()).as("台账新增经 reload 生效").isEqualTo(2);
        assertThat(second.getAuditConfig().getConfigVersion())
                .as("YAML 内容不进 mergedSignature，configVersion 不递增").isEqualTo(v1);

        // 删除一条 → reload 生效
        write(ledger, entry("EX-1", FP, "2099-12-31"));
        assertThat(loader.reload()).isTrue();
        assertThat(loader.current().getExemptionSet().size()).isEqualTo(1);
        assertThat(loader.current().getAuditConfig().getConfigVersion()).isEqualTo(v1);
    }

    // ---------- AC-002-04：ExemptionSet 原子不可变快照（结构性验证为主） ----------

    @Test
    void exemptionSetIsImmutableAtomicSnapshot() throws IOException {
        File ledger = ledgerFile("snapshot.yaml");
        write(ledger, entry("EX-1", FP, "2099-12-31"));
        RuleConfigLoader loader = loaderWithLedger(ledger);

        RuleConfigLoader.LoadedConfig first = loader.current();
        ExemptionSet firstSet = first.getExemptionSet();
        assertThat(firstSet.size()).isEqualTo(1);
        assertThatThrownBy(() -> firstSet.entries().clear())
                .isInstanceOf(UnsupportedOperationException.class);

        write(ledger, entry("EX-1", FP, "2099-12-31") + entry("EX-2", "SELECT * FROM t2 WHERE id = ?", "2099-12-31"));
        loader.reload();
        RuleConfigLoader.LoadedConfig second = loader.current();

        // 旧快照不受新加载影响（不可变 + 原子引用替换，旧读者视图一致，无 torn read）
        assertThat(first.getExemptionSet()).isSameAs(firstSet);
        assertThat(firstSet.size()).isEqualTo(1);
        assertThat(second.getExemptionSet()).isNotSameAs(firstSet);
        assertThat(second.getExemptionSet().size()).isEqualTo(2);
    }

    @Test
    void concurrentReadsDuringReloadNeverTear() throws Exception {
        File ledger = ledgerFile("concurrent.yaml");
        write(ledger, entry("EX-1", FP, "2099-12-31"));
        final RuleConfigLoader loader = loaderWithLedger(ledger);
        loader.current();

        final int readers = 4;
        final ExecutorService pool = Executors.newFixedThreadPool(readers + 1); // NOPMD CloseResource finally 无条件 shutdownNow
        final CountDownLatch start = new CountDownLatch(1);
        final AtomicInteger failures = new AtomicInteger();
        final AtomicInteger badSize = new AtomicInteger();
        try {
            for (int i = 0; i < readers; i++) {
                pool.submit(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            start.await();
                            for (int k = 0; k < 200; k++) {
                                ExemptionSet s = loader.current().getExemptionSet();
                                if (s == null || (s.size() != 1 && s.size() != 2)) {
                                    badSize.incrementAndGet();
                                }
                            }
                        } catch (Throwable t) { // NOPMD AvoidCatchingThrowable 测试需捕获任何异常并计数
                            failures.incrementAndGet();
                        }
                    }
                });
            }
            pool.submit(new Runnable() {
                @Override
                public void run() {
                    try {
                        start.await();
                        for (int k = 0; k < 50; k++) {
                            write(ledger, k % 2 == 0
                                    ? entry("EX-1", FP, "2099-12-31")
                                    : entry("EX-1", FP, "2099-12-31") + entry("EX-2", "SELECT * FROM t2 WHERE id = ?", "2099-12-31"));
                            loader.reload();
                        }
                    } catch (Throwable t) { // NOPMD AvoidCatchingThrowable 测试需捕获任何异常并计数
                        failures.incrementAndGet();
                    }
                }
            });
            start.countDown();
            pool.shutdown();
            assertThat(pool.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
        } finally {
            pool.shutdownNow();
        }
        assertThat(failures.get()).as("并发读 + reload 不得抛异常").isZero();
        assertThat(badSize.get()).as("任何时刻读到的 ExemptionSet 必须是完整快照（size 1 或 2，无 torn read）").isZero();
    }

    // ---------- AC-002-05：ERROR 结构化字段 + 区分 I/O 失败类型 ----------

    @Test
    void errorLogCarriesStructuredFieldsForMissingFile() {
        attachAppender();
        File absent = tmpDir.resolve("missing-io.yaml").toFile();
        loaderWithLedger(absent).load();

        String msg = lastError().getFormattedMessage();
        assertThat(msg).contains("path=" + absent.getAbsolutePath());
        assertThat(msg).contains("exceptionType=java.nio.file.NoSuchFileException");
        assertThat(msg).contains("reusedLastGood=false").contains("firstLoad=true");
    }

    @Test
    void errorLogDistinguishesParseFailureFromIoFailure() throws IOException {
        attachAppender();
        File ledger = ledgerFile("parsefail.yaml");
        write(ledger, entry("EX-1", FP, "2099-12-31"));
        RuleConfigLoader loader = loaderWithLedger(ledger);
        loader.load();

        write(ledger, "- id: \"EX-1\"\n  appName: \"app\"\n  dbType: \"mysql\"\n  rule: \"WH999\"\n"
                + "  fingerprint: \"x\"\n  reason: \"r\"\n  owner: \"o\"\n");
        loader.reload();

        String msg = lastError().getFormattedMessage();
        assertThat(msg).contains("exceptionType=java.lang.IllegalArgumentException")
                .contains("reusedLastGood=true").contains("firstLoad=false");
    }

    // ---------- AC-002-06：reload 过期扫描 gauge / 日志 ----------

    @Test
    void countExpiredBoundary() {
        LocalDate today = LocalDate.of(2026, 11, 13);
        ExemptionSet set = ExemptionSet.of(Arrays.asList(
                new ExemptionEntry("A", "app", "mysql", "WH001", "fpA", "r", "o", null),
                new ExemptionEntry("B", "app", "mysql", "WH002", "fpB", "r", "o", today),
                new ExemptionEntry("C", "app", "mysql", "WH003", "fpC", "r", "o", today.minusDays(1))));
        // null 长期有效、当日 inclusive 有效、次日失效 → 仅 C 过期
        assertThat(RuleConfigLoader.countExpired(set, today)).isEqualTo(1);
        assertThat(RuleConfigLoader.countExpired(set, today.plusDays(1))).isEqualTo(2);
        assertThat(RuleConfigLoader.countExpired(ExemptionSet.empty(), today)).isZero();
    }

    @Test
    void reloadScansExpiredEntriesIntoGaugeAndLog() throws IOException {
        attachAppender();
        File ledger = ledgerFile("expiry.yaml");
        // 一条已过期（2020-01-01）+ 一条长期有效 → 无流量也暴露台账腐化
        write(ledger, entry("EX-OLD", FP, "2020-01-01")
                + entry("EX-NEW", "SELECT * FROM t2 WHERE id = ?", "2099-12-31"));
        RuleConfigLoader loader = loaderWithLedger(ledger);
        loader.load();

        assertThat(loader.getLastExpiredExemptionCount()).isEqualTo(1);
        assertThat(appender.list).anyMatch(e -> e.getLevel() == Level.WARN
                && e.getFormattedMessage().contains("过期"));
    }

    // ---------- AC-002-07：台账解析规模基准 ----------

    @Test
    void parseScaleBenchmark() {
        int n = 2000;
        StringBuilder sb = new StringBuilder(n * 200);
        for (int i = 0; i < n; i++) {
            sb.append(entry("EX-" + i, "SELECT * FROM t" + i + " WHERE id = ?", "2099-12-31"));
        }
        String text = sb.toString();

        long startNanos = System.nanoTime();
        List<ExemptionEntry> parsed = ExemptionsParser.parseString(text);
        long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;

        assertThat(parsed).hasSize(n);
        // 宽松上界（数千条解析应在秒级内，不阻塞 30s reload 周期）；记录耗时供观测
        assertThat(elapsedMs).as("2000 条台账解析耗时 %d ms", elapsedMs).isLessThan(5000L);
        System.out.printf("[REQ-002 benchmark] parsed %d exemptions in %d ms%n", n, elapsedMs);
    }

    // ---------- MC-01（走查 R1 架构 major）：lastGood 按 path 绑定，切换/取消不复活旧台账 ----------

    @Test
    void pathSwitchToBrokenFileDoesNotResurrectOldLedger() throws IOException {
        attachAppender();
        File ledgerA = ledgerFile("switch-A.yaml");
        write(ledgerA, entry("EX-A", FP, "2099-12-31"));
        File ledgerB = ledgerFile("switch-B.yaml");
        write(ledgerB, brokenYaml());
        Properties jdbc = jdbcWithLedger(ledgerA);
        RuleConfigLoader loader = new RuleConfigLoader(NO_CLASSPATH, jdbc);
        assertThat(loader.load().getExemptionSet().size()).isEqualTo(1);

        // 切到 B（从未成功解析）：B 失败不得复用 A 的台账（当前配置意图已退役 A）
        jdbc.setProperty(RuleConfigLoader.KEY_EXEMPTIONS_PATH, ledgerB.getAbsolutePath());
        assertThat(loader.reload()).isTrue();
        assertThat(loader.current().getExemptionSet().size())
                .as("路径切换到坏文件不得复活旧路径台账（fail-closed 对当前配置）").isZero();
    }

    @Test
    void unsettingPathClearsLastGoodSoLaterBrokenReloadStaysEmpty() throws IOException {
        attachAppender();
        File ledger = ledgerFile("unset.yaml");
        write(ledger, entry("EX-1", FP, "2099-12-31"));
        Properties jdbc = jdbcWithLedger(ledger);
        RuleConfigLoader loader = new RuleConfigLoader(NO_CLASSPATH, jdbc);
        assertThat(loader.load().getExemptionSet().size()).isEqualTo(1);

        // 取消路径 → 空台账（应急旁路：全部例外失效）
        jdbc.remove(RuleConfigLoader.KEY_EXEMPTIONS_PATH);
        assertThat(loader.reload()).isTrue();
        assertThat(loader.current().getExemptionSet().size()).isZero();

        // 重新配置同路径但文件已损坏：lastGood 已在取消时清空，不得复活
        write(ledger, brokenYaml());
        jdbc.setProperty(RuleConfigLoader.KEY_EXEMPTIONS_PATH, ledger.getAbsolutePath());
        assertThat(loader.reload()).isTrue();
        assertThat(loader.current().getExemptionSet().size())
                .as("取消路径已清空 lastGood，重新配置坏文件不得复活旧台账").isZero();
    }

    @Test
    void samePathBrokenStillReusesLastGood() throws IOException {
        attachAppender();
        File ledger = ledgerFile("same-path.yaml");
        write(ledger, entry("EX-1", FP, "2099-12-31"));
        RuleConfigLoader loader = loaderWithLedger(ledger);
        assertThat(loader.load().getExemptionSet().size()).isEqualTo(1);

        // 同路径损坏：仍复用上一份（path 绑定不破坏同路径 fail-closed 可用性取舍）
        write(ledger, brokenYaml());
        assertThat(loader.reload()).isTrue();
        assertThat(loader.current().getExemptionSet().size()).isEqualTo(1);
    }

    // ---------- issue #72：last-good 快照成对发布（结构守卫） ----------

    @Test
    void lastGoodIsSingleImmutableSnapshot() throws IOException {
        // 这条守的是**结构**：台账 / 路径 / 成功时间必须"同生共死"。
        // 它们是同一次解析的同一份事实，若拆成多个字段，就只能靠「只在 synchronized
        // 块里成对写、且没有外部读者」这个约定维持——约定一旦被下一次重构破坏，
        // 症状是并发下"路径不匹配却复用了旧台账"，测试很难稳定复现。
        String source = readSource();

        // 用正则匹配"独立的字段声明"，与修饰符/换行/空白写法无关。
        // 第一版用 `doesNotContain("private volatile " + name)`——那种断言只要换个
        // 修饰符顺序（final / transient / 换行断行）或改下缩进就静默失效。
        List<String> forbidden = Arrays.asList(
                "lastGoodExemptionSet", "lastGoodExemptionPath", "lastExemptionSuccessEpochMillis");
        for (String name : forbidden) {
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("(?:^|[\\s;{])(?:private|protected|public|static|final|volatile|transient)"
                            + "[\\w\\s]*?\\b" + name + "\\s*[;=]", java.util.regex.Pattern.MULTILINE)
                    .matcher(source);
            assertThat(m.find())
                    .as("字段 %s 不应再作为独立字段存在——它必须与同源数据一起发布（issue #72）。"
                            + "若确需拆开，请先说明并发契约并更新本守卫", name)
                    .isFalse();
        }
        assertThat(source)
                .as("last-good 必须由一个不可变快照持有")
                .contains("LastGood lastGood")
                .contains("private static final class LastGood");
    }

    @Test
    void lastGoodSnapshotCoversAllThreeFacts() throws IOException {
        // 快照必须同时携带三者，否则"成对"只是换了个地方继续靠约定。
        String source = readSource();
        int start = source.indexOf("private static final class LastGood");
        assertThat(start).as("LastGood 快照类必须存在").isPositive();
        String body = source.substring(start, Math.min(source.length(), start + 900));

        assertThat(body).contains("ExemptionSet set").contains("String path")
                .contains("long successEpochMillis");
    }

    /**
     * 读取主源码文本（供结构守卫断言）。
     *
     * <p>用**绝对路径**而不是相对路径：surefire 的 working directory 是模块目录，
     * 而同一个测试也可能被别的构建方式从仓库根启动——相对路径会随启动方式指向不同文件，
     * 而「读到另一个文件」不会报错，只会让守卫**看错对象却显示通过**。</p>
     */
    private static String readSource() throws IOException {
        Path path = Paths.get("src/main/java/io/github/boyingliu01/whaleaudit/config/RuleConfigLoader.java")
                .toAbsolutePath();
        assertThat(Files.exists(path))
                .as("结构守卫的目标文件必须存在，否则断言会空跑：%s", path)
                .isTrue();
        return new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
    }

    // ---------- issue #70：同一文件的不同写法视为同路径 ----------

    @Test
    void sameFileWrittenDifferentlyStillReusesLastGood() throws IOException {
        // 关键点：路径字符串同时参与 samePath 判定，不只是拿来打开文件。
        // 若不做规范化，'./x.yaml' 与 'x.yaml' 会被当成两个路径 → 不复用 last-good。
        File ledger = ledgerFile("slash-dot.yaml");
        write(ledger, entry("EX-1", FP, "2099-12-31"));

        Properties jdbc = jdbcWithLedger(ledger);
        RuleConfigLoader loader = new RuleConfigLoader(NO_CLASSPATH, jdbc);
        assertThat(loader.load().getExemptionSet().size()).isEqualTo(1);

        // 换成带 ./ 与 .. 的等价写法：同一文件、不同文本
        File parent = ledger.getParentFile();
        String dotted = parent.getAbsolutePath() + "/./" + parent.getName() + "/../" + ledger.getName();
        jdbc.setProperty(RuleConfigLoader.KEY_EXEMPTIONS_PATH, dotted);
        write(ledger, brokenYaml());
        assertThat(loader.reload()).isTrue();

        assertThat(loader.current().getExemptionSet().size())
                .as("同一文件的不同写法必须判为同路径，坏台账时仍复用上一份")
                .isEqualTo(1);
        assertThat(loader.getExemptionLoadFailureCount()).isEqualTo(1L);
    }

    @Test
    void relativeAndAbsolutePathToSameFileCountAsSamePath() throws IOException {
        File ledger = ledgerFile("rel-abs.yaml");
        write(ledger, entry("EX-1", FP, "2099-12-31"));
        Properties jdbc = jdbcWithLedger(ledger);
        RuleConfigLoader loader = new RuleConfigLoader(NO_CLASSPATH, jdbc);
        assertThat(loader.load().getExemptionSet().size()).isEqualTo(1);

        // 用绝对路径的成功记录，再用「路径首段冗余化」的等价写法触发失败
        jdbc.setProperty(RuleConfigLoader.KEY_EXEMPTIONS_PATH,
                ledger.getAbsolutePath().replace("/", "//"));
        write(ledger, brokenYaml());
        assertThat(loader.reload()).isTrue();

        assertThat(loader.current().getExemptionSet().size())
                .as("重复分隔符属于同一路径的等价写法，必须复用 last-good")
                .isEqualTo(1);
    }

    // ---------- issue #69：最后成功时间与 lastGood 同生命周期 ----------

    @Test
    void lastSuccessResetsWhenLedgerPathCancelled() throws IOException {
        // 取消配置 = 应急旁路。若只清 lastGood 不清成功时间，gauge 会停在旧路径的时间上，
        // 与 entryCount=0 形成「当前没有台账、却显示很久以前成功过」的矛盾组合。
        File ledger = ledgerFile("cancel-gauge.yaml");
        write(ledger, entry("EX-1", FP, "2099-12-31"));
        Properties jdbc = jdbcWithLedger(ledger);
        RuleConfigLoader loader = new RuleConfigLoader(NO_CLASSPATH, jdbc);
        loader.load();
        assertThat(loader.getLastExemptionSuccessEpochMillis()).isGreaterThan(0L);

        jdbc.remove(RuleConfigLoader.KEY_EXEMPTIONS_PATH);
        assertThat(loader.reload()).isTrue();

        assertThat(loader.getExemptionEntryCount()).as("取消配置后无生效条目").isZero();
        assertThat(loader.getLastExemptionSuccessEpochMillis())
                .as("成功时间必须与 lastGood 一起清零，否则两个 gauge 语义不同源")
                .isZero();
    }

    @Test
    void lastSuccessResetsOnPathSwitchThenReflectsNewPath() throws IOException {
        File ledgerA = ledgerFile("switch-a.yaml");
        File ledgerB = ledgerFile("switch-b.yaml");
        write(ledgerA, entry("EX-A", FP, "2099-12-31"));

        Properties jdbc = jdbcWithLedger(ledgerA);
        RuleConfigLoader loader = new RuleConfigLoader(NO_CLASSPATH, jdbc);
        loader.load();
        long successA = loader.getLastExemptionSuccessEpochMillis();
        assertThat(successA).isGreaterThan(0L);

        // 切到 B，但 B 尚未成功解析 → 成功时间必须清零（不能沿用 A 的时间）
        jdbc.setProperty(RuleConfigLoader.KEY_EXEMPTIONS_PATH, ledgerB.getAbsolutePath());
        write(ledgerB, "- id: \"BROKEN\"\n");
        assertThat(loader.reload()).isTrue();
        assertThat(loader.getExemptionEntryCount()).as("B 首次加载失败 → 空台账").isZero();
        assertThat(loader.getLastExemptionSuccessEpochMillis())
                .as("B 从未成功过，成功时间必须是 0 而不是 A 的时间").isZero();

        // B 修好后成功 → 记录的是 B 的成功时间（> 0 且可继续推进）
        write(ledgerB, entry("EX-B", FP, "2099-12-31"));
        assertThat(loader.reload()).isTrue();
        assertThat(loader.getExemptionEntryCount()).isEqualTo(1);
        assertThat(loader.getLastExemptionSuccessEpochMillis()).isGreaterThan(0L);
    }

    // ---------- FC-M06（走查 R1 可行性 major）：台账健康度 gauge + 失败日志陈旧度 ----------

    @Test
    void loadFailureCountAndLastSuccessGauges() throws IOException {
        File ledger = ledgerFile("health.yaml");
        write(ledger, entry("EX-1", FP, "2099-12-31"));
        RuleConfigLoader loader = loaderWithLedger(ledger);
        loader.load();
        assertThat(loader.getExemptionLoadFailureCount()).isZero();
        assertThat(loader.getLastExemptionSuccessEpochMillis()).isGreaterThan(0L);
        long firstSuccess = loader.getLastExemptionSuccessEpochMillis();

        write(ledger, brokenYaml());
        assertThat(loader.reload()).isTrue();
        assertThat(loader.getExemptionLoadFailureCount()).isEqualTo(1L);
        assertThat(loader.getLastExemptionSuccessEpochMillis())
                .as("失败不更新最后成功时间").isEqualTo(firstSuccess);

        assertThat(loader.reload()).isTrue();
        assertThat(loader.getExemptionLoadFailureCount()).isEqualTo(2L);
    }

    @Test
    void entryCountGaugeReflectsEffectiveLedger() throws IOException {
        File ledger = ledgerFile("count.yaml");
        write(ledger, entry("EX-1", FP, "2099-12-31")
                + entry("EX-2", "SELECT * FROM t2 WHERE id = ?", "2099-12-31"));
        RuleConfigLoader loader = loaderWithLedger(ledger);
        loader.load();
        assertThat(loader.getExemptionEntryCount()).isEqualTo(2);

        write(ledger, entry("EX-1", FP, "2099-12-31"));
        loader.reload();
        assertThat(loader.getExemptionEntryCount()).isEqualTo(1);
    }

    @Test
    void failureLogCarriesCumulativeCountAndStaleness() throws IOException {
        attachAppender();
        File ledger = ledgerFile("staleness.yaml");
        write(ledger, entry("EX-1", FP, "2099-12-31"));
        RuleConfigLoader loader = loaderWithLedger(ledger);
        loader.load();

        write(ledger, brokenYaml());
        loader.reload();
        String msg = lastError().getFormattedMessage();
        assertThat(msg).contains("loadFailureCount=1")
                .contains("lastSuccessAgeMillis=")
                .contains("reusedEntryCount=1");
    }

    // ---------- helpers ----------

    private File ledgerFile(String name) {
        return tmpDir.resolve(name).toFile();
    }

    /** 语法损坏的台账 YAML（appName 非引号标量），触发解析失败。 */
    private static String brokenYaml() {
        return "- id: \"BROKEN\"\n  appName: [this is not a quoted scalar\n";
    }

    private Properties jdbcWithLedger(File ledger) {
        Properties jdbc = new Properties();
        jdbc.setProperty(RuleConfigLoader.KEY_EXEMPTIONS_PATH, ledger.getAbsolutePath());
        jdbc.setProperty(RuleConfigLoader.KEY_APP_NAME, "nightly-job");
        return jdbc;
    }

    private RuleConfigLoader loaderWithLedger(File ledger) {
        return new RuleConfigLoader(NO_CLASSPATH, jdbcWithLedger(ledger));
    }

    /** 单条台账 YAML 块（8 字段固定键序，reviewBy 可选；此处恒填）。 */
    private static String entry(String id, String fingerprint, String reviewBy) {
        return "- id: \"" + id + "\"\n"
                + "  appName: \"nightly-job\"\n"
                + "  dbType: \"mysql\"\n"
                + "  rule: \"WH001\"\n"
                + "  fingerprint: \"" + fingerprint + "\"\n"
                + "  reason: \"夜间 job 合法全表扫描\"\n"
                + "  owner: \"dba\"\n"
                + "  reviewBy: \"" + reviewBy + "\"\n";
    }

    private static void write(File file, String content) throws IOException {
        try (OutputStream out = new FileOutputStream(file)) {
            out.write(content.getBytes(StandardCharsets.UTF_8));
        }
    }

    private void attachAppender() {
        appender = new ListAppender<ILoggingEvent>();
        appender.start();
        ((Logger) LoggerFactory.getLogger(LOADER_LOGGER)).addAppender(appender);
    }

    private long errorCount() {
        return appender.list.stream().filter(e -> e.getLevel() == Level.ERROR).count();
    }

    private ILoggingEvent lastError() {
        List<ILoggingEvent> errors = new ArrayList<ILoggingEvent>();
        for (ILoggingEvent e : appender.list) {
            if (e.getLevel() == Level.ERROR) {
                errors.add(e);
            }
        }
        assertThat(errors).as("应至少有一条 ERROR 日志").isNotEmpty();
        return errors.get(errors.size() - 1);
    }
}
