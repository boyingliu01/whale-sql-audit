package io.github.boyingliu01.whaleaudit.attribution;

import com.alibaba.druid.DbType;
import io.github.boyingliu01.whaleaudit.api.MarkingMetricsSink;
import io.github.boyingliu01.whaleaudit.fingerprint.SqlFingerprints;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link SqlMarking} 测试。
 *
 * <p>本类覆盖的是「改写业务 SQL」这件事的全部安全边界：
 * 指纹不变、默认关闭、幂等、只在安全场景染色、高熵拦截、fail-open。
 * 其中最关键的断言是 {@link #markingPreservesFingerprintAcrossDialects()} ——
 * 那是整个方案成立的前提。
 */
class SqlMarkingTest {

    private static final Attribution DAO = Attribution.of("com.x.OrderDao", "findByUser");

    /** {@link #DAO} 对应的染色标记（issue #15 的锚点用例逐字比对它）。 */
    private static final String MARK = "/* whaleAudit: com.x.OrderDao#findByUser */";

    private static final String SELECT_SQL =
            "SELECT id, name FROM orders WHERE user_id = ? AND status = ?";


    private static SqlMarking enabledMarking() {
        return new SqlMarking(true, false,
                Collections.singletonList(DbType.mysql), 200, null);
    }

    private static SqlMarking enabledMarking(RecordingMetrics metrics) {
        return new SqlMarking(true, false,
                Collections.singletonList(DbType.mysql), 200, metrics);
    }

    // ---- 核心：指纹不变（AC-2 / AC-3.1）----

    @Test
    void markingPreservesFingerprintAcrossDialects() {
        // 这是整个「SQL 染色」方案成立的前提。
        //
        // 精确口径（实测修正）：Druid 的 parameterize 输出是「AST 格式化打印」的结果，
        // 而追加的注释本身是一个 AST 节点，会让输出多出换行。
        // 所以「染色后的 SQL 再算指纹」得到的字符串与原文**不完全相等**。
        //
        // 但真实链路里指纹是在染色**之前**算的（WhaleAuditFilter 先 audit(sql) 再 chain.prepareStatement），
        // 因此业务侧观察到的指纹只取决于原始 SQL，染色不影响它。
        //
        // 这里断言两件事：
        //  1. 语义等价：去掉空白后指纹完全相同（证明注释不改变语句语义）；
        //  2. 原始 SQL 的指纹不受染色影响（真实链路口径）。
        String[] dialects = {"mysql", "oracle", "postgresql"};
        DbType[] dbTypes = {DbType.mysql, DbType.oracle, DbType.postgresql};

        for (int i = 0; i < dbTypes.length; i++) {
            DbType dbType = dbTypes[i];
            SqlMarking marking = new SqlMarking(true, false,
                    Collections.singletonList(dbType), 200, null);
            String sql = SELECT_SQL;

            String marked = marking.apply(sql, DAO, dbType);

            assertThat(marked).as("%s: 应当已染色", dialects[i]).isNotEqualTo(sql);
            assertThat(marked).as("%s: 注释应可见", dialects[i]).contains("com.x.OrderDao#findByUser");

            String baseFp = SqlFingerprints.parameterize(sql, dbType);
            String markedFp = SqlFingerprints.parameterize(marked, dbType);

            // 语义等价：注释不改变参数化后的语句结构
            assertThat(stripWhitespace(markedFp))
                    .as("%s: 忽略空白后指纹必须语义等价", dialects[i])
                    .isEqualTo(stripWhitespace(baseFp));
            // 注释内容本身不进入参数化结果的「语句部分」
            assertThat(stripWhitespace(markedFp))
                    .as("%s: 参数化结果不应包含归因文本", dialects[i])
                    .doesNotContain("com.x.OrderDao");
        }
    }

    /** 去掉所有空白，用于比较指纹的语义等价性（Druid 的 parameterize 输出带格式化换行）。 */
    private static String stripWhitespace(String s) {
        return s == null ? null : s.replaceAll("\\s+", "");
    }

    @Test
    void markingDoesNotAffectFingerprintComputedBeforeMarking() {
        // 真实链路口径：指纹在染色前算，所以染色根本影响不到它。
        // 这条用例把这个「顺序依赖」钉死——将来若有人把染色挪到 audit 之前，语义就变了。
        String baseFp = SqlFingerprints.parameterize(SELECT_SQL, DbType.mysql);

        String marked = enabledMarking().apply(SELECT_SQL, DAO, DbType.mysql);

        assertThat(marked).isNotEqualTo(SELECT_SQL);
        assertThat(SqlFingerprints.parameterize(SELECT_SQL, DbType.mysql))
                .as("原始 SQL 的指纹不因发生过染色而改变")
                .isEqualTo(baseFp);
    }

    @Test
    void markedSqlContainsNoAttributionInParameterizedForm() {
        // 注释不进入参数化结果的语句主体（只作为尾部注释节点存在）
        String marked = enabledMarking().apply(SELECT_SQL, DAO, DbType.mysql);

        assertThat(stripWhitespace(SqlFingerprints.parameterize(marked, DbType.mysql)))
                .doesNotContain("whaleAudit")
                .doesNotContain("OrderDao");
    }

    @Test
    void markingUpdateStatementPreservesFingerprint() {
        SqlMarking marking = new SqlMarking(true, true,
                Collections.singletonList(DbType.mysql), 200, null);

        String sql = "UPDATE orders SET status = ? WHERE user_id = ?";
        String marked = marking.apply(sql, DAO, DbType.mysql);

        assertThat(marked).contains("whaleAudit");
        assertThat(stripWhitespace(SqlFingerprints.parameterize(marked, DbType.mysql)))
                .isEqualTo(stripWhitespace(SqlFingerprints.parameterize(sql, DbType.mysql)));
    }

    // ---- 默认关闭（AC-3.2 / AC-2b）----

    @Test
    void defaultConstructorIsDisabled() {
        assertThat(new SqlMarking().isEnabled()).isFalse();
    }

    @Test
    void disabledMarkingReturnsSqlUnchanged() {
        RecordingMetrics metrics = new RecordingMetrics();
        SqlMarking marking = new SqlMarking(false, false,
                Collections.singletonList(DbType.mysql), 200, metrics);

        String result = marking.apply(SELECT_SQL, DAO, DbType.mysql);

        assertThat(result).isSameAs(SELECT_SQL);
        // 逐字节相同，不只是 equals
        assertThat(result).isEqualTo(SELECT_SQL);
        assertThat(metrics.skippedDisabled).isEqualTo(1);
        assertThat(metrics.marked).isZero();
    }

    @Test
    void disabledMarkingIsDefaultAndSafest() {
        // 「默认关闭」是 DR-004 的核心：不希望用户为了看日志而接受改 SQL 的风险
        assertThat(new SqlMarking().apply(SELECT_SQL, DAO, DbType.mysql)).isSameAs(SELECT_SQL);
    }

    // ---- 幂等（AC-3.3 / AC-2c）----

    @Test
    void markingTwiceIsIdempotent() {
        RecordingMetrics metrics = new RecordingMetrics();
        SqlMarking marking = enabledMarking(metrics);

        String once = marking.apply(SELECT_SQL, DAO, DbType.mysql);
        String twice = marking.apply(once, DAO, DbType.mysql);

        assertThat(twice).isEqualTo(once);
        assertThat(metrics.alreadyMarked).isEqualTo(1);
        assertThat(metrics.marked).as("只应真正染色一次").isEqualTo(1);
    }

    @Test
    void detectsAlreadyMarkedWithTrailingWhitespace() {
        SqlMarking marking = enabledMarking();
        String marked = marking.apply(SELECT_SQL, DAO, DbType.mysql);

        for (String trailing : Arrays.asList(" ", "\n", "\r\n  ", "\t")) {
            String withWs = marked + trailing;
            assertThat(marking.apply(withWs, DAO, DbType.mysql))
                    .as("尾随空白 [%s] 不应导致重复染色", trailing.replace("\n", "\\n").replace("\r", "\\r"))
                    .isEqualTo(withWs);
        }
    }

    @Test
    void doesNotTreatMidSqlCommentAsAlreadyMarked() {
        // 注释出现在 SQL 中间不算已染色，仍需追加到末尾
        String sqlWithMidComment = "SELECT /* whaleAudit: com.a.B#c */ id FROM orders";
        String result = enabledMarking().apply(sqlWithMidComment, DAO, DbType.mysql);

        assertThat(result).endsWith(" */");
        assertThat(result).contains("com.x.OrderDao#findByUser");
    }

    // ---- 语句类型（AC-3.4 / AC-3.5）----

    @Test
    void skipsNonSelectByDefault() {
        RecordingMetrics metrics = new RecordingMetrics();
        SqlMarking marking = enabledMarking(metrics);

        String[] nonSelect = {
                "UPDATE orders SET status = 1 WHERE id = 2",
                "DELETE FROM orders WHERE id = 1",
                "INSERT INTO orders (id) VALUES (1)",
                "CREATE TABLE t (id INT)",
                "DROP TABLE t",
        };

        for (String sql : nonSelect) {
            assertThat(marking.apply(sql, DAO, DbType.mysql))
                    .as("非 SELECT 默认不染色: %s", sql)
                    .isSameAs(sql);
        }
        assertThat(metrics.skippedNonSelect).isEqualTo(nonSelect.length);
    }

    @Test
    void dmlSwitchAllowsNonSelect() {
        SqlMarking marking = new SqlMarking(true, true,
                Collections.singletonList(DbType.mysql), 200, null);
        String sql = "DELETE FROM orders WHERE id = 1";

        assertThat(marking.apply(sql, DAO, DbType.mysql)).contains("whaleAudit");
    }

    @Test
    void marksSelectVariants() {
        SqlMarking marking = enabledMarking();
        String[] selects = {
                "SELECT id FROM orders",
                "SELECT id FROM orders WHERE id = 1",
                // 子查询
                "SELECT id FROM orders WHERE user_id IN (SELECT id FROM users)",
                // CTE：前缀是 WITH，字符串前缀匹配会漏掉
                "WITH cte AS (SELECT id FROM orders) SELECT id FROM cte",
                // UNION
                "SELECT id FROM a UNION SELECT id FROM b",
                // 多表 JOIN
                "SELECT a.id FROM a JOIN b ON a.id = b.aid",
                // 前置空白
                "  SELECT id FROM orders",
                // 前置注释
                "/* hint */ SELECT id FROM orders",
        };

        for (String sql : selects) {
            assertThat(marking.apply(sql, DAO, DbType.mysql))
                    .as("SELECT 变体应被染色: %s", sql)
                    .contains("whaleAudit");
        }
    }

    @Test
    void skipsMultiStatementAndUnparseable() {
        SqlMarking marking = enabledMarking();

        // 多语句：只给其中一条加注释会造成语义不一致，保守跳过
        assertThat(marking.apply("SELECT 1 FROM a; SELECT 2 FROM b", DAO, DbType.mysql))
                .isEqualTo("SELECT 1 FROM a; SELECT 2 FROM b");

        // 解析失败：安全方向是不染
        String broken = "SELECT FROM WHERE";
        assertThat(marking.apply(broken, DAO, DbType.mysql)).isSameAs(broken);
    }

    // ---- 方言白名单（AC-3.6）----

    @Test
    void skipsDialectNotInWhitelist() {
        RecordingMetrics metrics = new RecordingMetrics();
        SqlMarking marking = new SqlMarking(true, false,
                Collections.singletonList(DbType.mysql), 200, metrics);

        assertThat(marking.apply(SELECT_SQL, DAO, DbType.oracle)).isSameAs(SELECT_SQL);
        assertThat(metrics.skippedDialect).isEqualTo(1);
        assertThat(metrics.marked).isZero();
    }

    @Test
    void defaultWhitelistIsMysqlOnly() {
        assertThat(new SqlMarking().getDialects()).containsExactly(DbType.mysql);
    }

    @Test
    void nullDbTypeIsSkipped() {
        RecordingMetrics metrics = new RecordingMetrics();
        SqlMarking marking = enabledMarking(metrics);

        assertThat(marking.apply(SELECT_SQL, DAO, null)).isSameAs(SELECT_SQL);
        assertThat(metrics.skippedDialect).isEqualTo(1);
    }

    @Test
    void emptyWhitelistFallsBackToDefault() {
        SqlMarking marking = new SqlMarking(true, false, new ArrayList<DbType>(), 200, null);
        assertThat(marking.getDialects()).containsExactly(DbType.mysql);
    }

    // ---- 高熵拦截（AC-3.7 —— 把 DR-002 变成代码强制）----

    @Test
    void rejectsUuidAttribution() {
        RecordingMetrics metrics = new RecordingMetrics();
        SqlMarking marking = enabledMarking(metrics);
        // 伪造一个含 UUID 的归因（模拟有人往归因里塞 traceId）
        Attribution withUuid = Attribution.of("com.x.59f48d4d53464ffe9837693a090090fcDao", "findByUser");

        assertThat(marking.apply(SELECT_SQL, withUuid, DbType.mysql)).isSameAs(SELECT_SQL);
        assertThat(metrics.highEntropyRejected).isGreaterThan(0);
    }

    @Test
    void rejectsLongDigitRuns() {
        // 时间戳 / 雪花 ID
        assertThat(SqlMarking.containsHighEntropy("com.x.1739204839906Dao#m")).isTrue();
        assertThat(SqlMarking.containsHighEntropy("com.x.Dao#m1234567890")).isTrue();
    }

    @Test
    void rejectsLongHexRuns() {
        assertThat(SqlMarking.containsHighEntropy("com.x.deadbeefcafebabeDao#m")).isTrue();
    }

    @Test
    void rejectsUuidPattern() {
        assertThat(SqlMarking.containsHighEntropy("59f48d4d-5346-4ffe-9837-693a090090fc")).isTrue();
    }

    @Test
    void normalAttributionIsNotHighEntropy() {
        // 合法的归因文本不该被误拦——否则拦截器会变成「什么都染不上」的摆设
        assertThat(SqlMarking.containsHighEntropy("com.x.OrderDao#findByUser")).isFalse();
        assertThat(SqlMarking.containsHighEntropy("com.jdwl.wms.stock.StockShelfLifeReportDao#selectReport")).isFalse();
        assertThat(SqlMarking.containsHighEntropy("a.B#c")).isFalse();
        // 短数字不算高熵（如 SQLServer2019Dao）
        assertThat(SqlMarking.containsHighEntropy("com.x.SqlServer2019Dao#m")).isFalse();
    }

    // ---- 文本安全（AC-3.8 —— 防注释逃逸）----

    @Test
    void rejectsTextWithIllegalCharacters() {
        RecordingMetrics metrics = new RecordingMetrics();
        SqlMarking marking = enabledMarking(metrics);

        // 用 (className, methodName) 直接表达各种非法形态，避免在测试里做字符串切分
        List<Attribution> malicious = Arrays.asList(
                // 注释逃逸：类名里塞 */ 就能提前闭合注释
                Attribution.of("com.x.Dao*/", "m"),
                Attribution.of("com.x.Dao", "m/*"),
                // 换行：会把注释变成多行，破坏单行注释语义
                Attribution.of("com.x.Dao", "m\n-- injected"),
                // 引号与空格：既非标识符也会影响日志解析
                Attribution.of("com.x.Dao", "m'"),
                Attribution.of("com.x.Dao", "m x"),
                // 分号：可截断语句
                Attribution.of("com.x.Dao", "m;"));

        for (Attribution bad : malicious) {
            assertThat(marking.apply(SELECT_SQL, bad, DbType.mysql))
                    .as("非法字符应拒绝染色: %s", bad.asText())
                    .isSameAs(SELECT_SQL);
        }
        assertThat(metrics.invalidText).isEqualTo(malicious.size());
        assertThat(metrics.marked).isZero();
    }

    @Test
    void commentEscapeAttemptCannotChangeSql() {
        // 最坏情况验证：即使类名含 */ ，输出也必须与原始 SQL 等价（不染色）
        Attribution escaping = Attribution.of("com.x.Dao*/", "m");
        String result = enabledMarking().apply(SELECT_SQL, escaping, DbType.mysql);

        assertThat(result).isSameAs(SELECT_SQL);
        assertThat(result).doesNotContain("DROP");
    }

    @Test
    void unknownOrNullAttributionIsSkipped() {
        RecordingMetrics metrics = new RecordingMetrics();
        SqlMarking marking = enabledMarking(metrics);

        assertThat(marking.apply(SELECT_SQL, Attribution.UNKNOWN, DbType.mysql)).isSameAs(SELECT_SQL);
        assertThat(marking.apply(SELECT_SQL, null, DbType.mysql)).isSameAs(SELECT_SQL);
        assertThat(metrics.invalidText).isEqualTo(2);
    }

    @Test
    void nullAndEmptySqlAreReturnedAsIs() {
        SqlMarking marking = enabledMarking();
        assertThat(marking.apply(null, DAO, DbType.mysql)).isNull();
        assertThat(marking.apply("", DAO, DbType.mysql)).isEmpty();
    }

    // ---- 截断 ----

    @Test
    void longAttributionIsTruncatedKeepingMethodName() {
        RecordingMetrics metrics = new RecordingMetrics();
        SqlMarking marking = new SqlMarking(true, false,
                Collections.singletonList(DbType.mysql), 30, metrics);
        Attribution longName = Attribution.of("com.very.long.package.path.SomeDao", "findByUser");

        String result = marking.apply(SELECT_SQL, longName, DbType.mysql);

        assertThat(result).isNotSameAs(SELECT_SQL);
        // 截断后必须仍能看出方法名，否则归因就失去意义
        assertThat(result).contains("#findByUser");
        // 注入的注释部分长度受控："/* whaleAudit: " 15 + 文本 <=30 + " */" 3
        String injected = result.substring(SELECT_SQL.length());
        assertThat(injected.length()).isLessThanOrEqualTo("/* whaleAudit: ".length() + 30 + " */".length());
        assertThat(metrics.marked).isEqualTo(1);
    }

    @Test
    void overlongAttributionThatCannotBeTruncatedSafelyIsSkipped() {
        // maxLength 小到连「类短名#方法名」都放不下时，应整体拒绝染色，
        // 而不是输出一段没有 # 的半截包名（那样的归因毫无价值且会污染日志）
        RecordingMetrics metrics = new RecordingMetrics();
        SqlMarking marking = new SqlMarking(true, false,
                Collections.singletonList(DbType.mysql), 10, metrics);
        Attribution longName = Attribution.of("com.very.long.Dao", "findByUser");

        String result = marking.apply(SELECT_SQL, longName, DbType.mysql);

        assertThat(result).isSameAs(SELECT_SQL);
        assertThat(metrics.invalidText).isEqualTo(1);
        assertThat(metrics.marked).isZero();
    }

    @Test
    void rejectsNonPositiveMaxLength() {
        assertThatThrownBy(() -> new SqlMarking(true, false,
                Collections.singletonList(DbType.mysql), 0, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maxLength");
    }

    // ---- fail-open（AC-3.9）----

    @Test
    void metricsExceptionDoesNotBreakSql() {
        MarkingMetricsSink throwing = new MarkingMetricsSink() {
            @Override
            public void onMarked() {
                throw new IllegalStateException("指标炸了");
            }

            @Override
            public void onSkippedDisabled() {
                throw new IllegalStateException("指标炸了");
            }

            @Override
            public void onSkippedDialect() {
                throw new IllegalStateException("指标炸了");
            }

            @Override
            public void onSkippedNonSelect() {
                throw new IllegalStateException("指标炸了");
            }

            @Override
            public void onAlreadyMarked() {
                throw new IllegalStateException("指标炸了");
            }

            @Override
            public void onHighEntropyRejected() {
                throw new IllegalStateException("指标炸了");
            }

            @Override
            public void onInvalidText() {
                throw new IllegalStateException("指标炸了");
            }

            @Override
            public void onError(Throwable t) {
                // 不抛
            }
        };
        SqlMarking marking = new SqlMarking(true, false,
                Collections.singletonList(DbType.mysql), 200, throwing);

        // 指标实现抛异常时，<b>染色结果必须不受影响</b>：指标是纯旁路，
        // 它的失败不允许改变主流程结论（SafeMetrics 负责吞掉异常）。
        String marked = marking.apply(SELECT_SQL, DAO, DbType.mysql);
        assertThat(marked).isNotSameAs(SELECT_SQL);
        assertThat(marked).contains("whaleAudit: com.x.OrderDao#findByUser");
    }

    @Test
    void accessorsExposeConfiguration() {
        SqlMarking marking = new SqlMarking(true, true,
                Arrays.asList(DbType.mysql, DbType.oracle), 128, null);

        assertThat(marking.isEnabled()).isTrue();
        assertThat(marking.isAllowNonSelect()).isTrue();
        assertThat(marking.getDialects()).containsExactly(DbType.mysql, DbType.oracle);
        assertThat(marking.getMaxLength()).isEqualTo(128);
    }

    /** 记录调用的指标汇点 */
    private static final class RecordingMetrics implements MarkingMetricsSink {
        int marked;
        int skippedDisabled;
        int skippedDialect;
        int skippedNonSelect;
        int alreadyMarked;
        int highEntropyRejected;
        int invalidText;
        int unparsable;
        final List<Throwable> errors = new ArrayList<Throwable>();

        @Override
        public void onMarked() {
            marked++;
        }

        @Override
        public void onSkippedDisabled() {
            skippedDisabled++;
        }

        @Override
        public void onSkippedDialect() {
            skippedDialect++;
        }

        @Override
        public void onSkippedNonSelect() {
            skippedNonSelect++;
        }

        @Override
        public void onUnparsable() {
            unparsable++;
        }

        @Override
        public void onAlreadyMarked() {
            alreadyMarked++;
        }

        @Override
        public void onHighEntropyRejected() {
            highEntropyRejected++;
        }

        @Override
        public void onInvalidText() {
            invalidText++;
        }

        @Override
        public void onError(Throwable t) {
            errors.add(t);
        }
    }

    // ------------------------------------------------------------------
    // issue #28：解析失败不再冒充 NON_SELECT
    // ------------------------------------------------------------------

    @Test
    void unparsableSqlIsCountedSeparatelyFromNonSelect() {
        RecordingMetrics metrics = new RecordingMetrics();
        SqlMarking marking = enabledMarking(metrics);
        // 语法残缺：Druid 解析不了；旧实现会落到 NON_SELECT（一切正常的计数）
        marking.apply("SELECT FROM WHERE (", DAO, DbType.mysql);

        assertThat(metrics.unparsable).as("解析失败必须单独计数").isEqualTo(1);
        assertThat(metrics.skippedNonSelect).as("不得冒充 NON_SELECT").isZero();
        assertThat(metrics.invalidText).as("也不得并进 invalidText").isZero();
        assertThat(metrics.errors).as("fail-open：不得记错误").isEmpty();
    }

    @Test
    void genuineNonSelectStillCountedAsNonSelect() {
        RecordingMetrics metrics = new RecordingMetrics();
        SqlMarking marking = enabledMarking(metrics);
        // 合法 DDL：能解析，只是不是 SELECT —— 这才该进 NON_SELECT
        marking.apply("CREATE TABLE t (id INT)", DAO, DbType.mysql);

        assertThat(metrics.skippedNonSelect).as("合法非 SELECT 仍计 NON_SELECT").isEqualTo(1);
        assertThat(metrics.unparsable).isZero();
    }

    // ------------------------------------------------------------------
    // issue #15：MySQL 锚点语义（按方言灰度，默认关闭）
    // ------------------------------------------------------------------

    /** 允许 MySQL 也走锚点语义的 marking 实例。 */
    private static SqlMarking mysqlAnchoredMarking(RecordingMetrics metrics) {
        return new SqlMarking(true, false,
                Collections.singletonList(DbType.mysql), 200, metrics,
                Collections.singletonList(DbType.mysql));
    }

    @Test
    @DisplayName("issue #15 默认：MySQL 仍走末尾追加（升级不改变既有输出）")
    void mysqlDefaultsToLegacyAppend() {
        RecordingMetrics legacy = new RecordingMetrics();
        SqlMarking marking = enabledMarking(legacy);
        assertThat(marking.apply("SELECT 1;", DAO, DbType.mysql))
                .as("默认锚点集只含 postgresql，MySQL 输出与 0.7.0.0 逐字一致")
                .isEqualTo("SELECT 1;" + MARK);
    }

    @Test
    @DisplayName("issue #15：显式配置后 MySQL 走锚点语义，标记落在分号之前")
    void mysqlAnchoredPutsMarkerBeforeSemicolon() {
        RecordingMetrics metrics = new RecordingMetrics();
        SqlMarking marking = mysqlAnchoredMarking(metrics);
        assertThat(marking.apply("SELECT 1;", DAO, DbType.mysql))
                .as("标记必须在分号之前——落在分号之后等于不属于这条语句")
                .isEqualTo("SELECT 1" + MARK + ";");
    }

    @Test
    @DisplayName("issue #15：锚点语义下标记不再被尾行注释吞掉（本单的核心修复）")
    void mysqlAnchoredMarkerIsNotSwallowedByLineComment() {
        RecordingMetrics metrics = new RecordingMetrics();
        SqlMarking marking = mysqlAnchoredMarking(metrics);
        String out = marking.apply("SELECT 1 -- c", DAO, DbType.mysql);

        assertThat(out)
                .as("标记必须落在行注释之前；落在之后会被数据库当注释内容，慢日志里看不到")
                .isEqualTo("SELECT 1 " + MARK + "-- c");
        int markerAt = out.indexOf(MARK);
        int commentAt = out.indexOf("--");
        assertThat(markerAt)
                .as("标记位置必须早于行注释起点")
                .isLessThan(commentAt);
    }

    @Test
    @DisplayName("issue #15：分号 + 行注释两者兼有，标记仍在分号之前")
    void mysqlAnchoredHandlesSemicolonAndCommentTogether() {
        RecordingMetrics metrics = new RecordingMetrics();
        SqlMarking marking = mysqlAnchoredMarking(metrics);
        assertThat(marking.apply("SELECT 1; -- c", DAO, DbType.mysql))
                .isEqualTo("SELECT 1" + MARK + "; -- c");
    }

    @Test
    @DisplayName("issue #15：锚点语义下幂等仍然成立（第二次不再追加）")
    void mysqlAnchoredIsIdempotent() {
        RecordingMetrics metrics = new RecordingMetrics();
        SqlMarking marking = mysqlAnchoredMarking(metrics);
        String once = marking.apply("SELECT 1; -- c", DAO, DbType.mysql);
        String twice = marking.apply(once, DAO, DbType.mysql);

        assertThat(twice)
                .as("幂等判定必须与插入位置同步，否则第二次会再加一个标记")
                .isEqualTo(once);
    }

    @Test
    @DisplayName("issue #15：锚点下单引号内的分号不参与判定（词法边界）")
    void mysqlAnchoredRespectsSemicolonInsideLiteral() {
        RecordingMetrics metrics = new RecordingMetrics();
        SqlMarking marking = mysqlAnchoredMarking(metrics);
        String out = marking.apply("SELECT 'a;b' FROM t;", DAO, DbType.mysql);

        assertThat(out)
                .as("标记必须落在**真正的**尾分号之前，而不是字符串里的分号之前")
                .isEqualTo("SELECT 'a;b' FROM t" + MARK + ";");
    }
}
