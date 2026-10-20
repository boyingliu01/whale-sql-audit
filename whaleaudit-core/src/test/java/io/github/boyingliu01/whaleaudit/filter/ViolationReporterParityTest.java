package io.github.boyingliu01.whaleaudit.filter;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.boyingliu01.whaleaudit.api.Violation;
import io.github.boyingliu01.whaleaudit.api.ViolationLevel;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * report 与 reportParseFailure 的 suppressedBefore 结转 parity 测试（sprint-20261009-15 / AC-1.1-1.3）。
 *
 * <p>结构上杜绝"复制粘贴两份测试互证"：两条上报路径各实现一个 {@link Trigger}，
 * 断言套件只写一份，参数化地在两条路径上重放同一时钟脚本，要求
 * 「命中序列 + suppressedBefore 序列」完全一致。</p>
 *
 * <p>复用 {@link ViolationReporter} 既有 public {@code LongSupplier} 时钟注入点，不新增构造器。</p>
 */
class ViolationReporterParityTest {

    /** 上报路径抽象：在给定时刻驱动一次上报，返回是否实际输出日志。 */

    /** 三场景共享的时钟脚本执行结果（Java 8 兼容，不用 record）。 */


    private static final String SUPPRESSED_BEFORE_MARKER = "suppressedBefore=";

    /** 场景 (a) 窗口内连续命中：t=0 首见输出，t=+1m、+2m 均被抑制（计数递增）。 */
    @ParameterizedTest
    @EnumSource(PathKind.class)
    void consecutiveHitsInsideWindowSuppressWithGrowingCounter(PathKind kind) {
        Outcome outcome = runScript(kind, Arrays.asList(0L, 60_000L, 120_000L));
        assertThat(outcome.hits()).containsExactly(true, false, false);
        assertThat(outcome.suppressedBefore()).containsExactly(0L);
    }

    /**
     * 场景 (b) 恰好等于 WINDOW_MILLIS 的边界时刻：当前实现语义为"等于即过期"，
     * 新窗口首条输出并结转上一窗口抑制数（此处上一窗口抑制 2 条）。
     */
    @ParameterizedTest
    @EnumSource(PathKind.class)
    void exactlyWindowMillisIsExpiredAndCarriesSuppressedBefore(PathKind kind) {
        Outcome outcome = runScript(kind, Arrays.asList(0L, 60_000L, 120_000L, 300_000L));
        assertThat(outcome.hits()).containsExactly(true, false, false, true);
        assertThat(outcome.suppressedBefore()).containsExactly(0L, 2L);
    }

    /**
     * 场景 (c) 超过 WINDOW_MILLIS 后首命中：结转上一窗口抑制数（此处 4 条）。
     */
    @ParameterizedTest
    @EnumSource(PathKind.class)
    void beyondWindowCarriesPreviousWindowSuppressionCount(PathKind kind) {
        Outcome outcome = runScript(kind,
                Arrays.asList(0L, 60_000L, 120_000L, 180_000L, 240_000L, 300_001L));
        assertThat(outcome.hits()).containsExactly(true, false, false, false, false, true);
        assertThat(outcome.suppressedBefore()).containsExactly(0L, 4L);
    }

    /** 单份断言口径：同一脚本在两条路径上必须产生相同的命中序列与 suppressedBefore 序列。 */
    private Outcome runScript(PathKind kind, List<Long> timesMillis) {
        AtomicLong clock = new AtomicLong(0L);
        ViolationReporter reporter = new ViolationReporter(clock::get);
        Trigger trigger = kind.triggerFor(reporter);
        try {
            List<Boolean> hits = new ArrayList<>(timesMillis.size());
            for (long t : timesMillis) {
                clock.set(t);
                hits.add(trigger.hit());
            }
            List<Long> suppressed = trigger.appender().list.stream()
                    .map(ILoggingEvent::getFormattedMessage)
                    .map(msg -> msg.substring(msg.indexOf(SUPPRESSED_BEFORE_MARKER)
                            + SUPPRESSED_BEFORE_MARKER.length()))
                    .map(Long::parseLong)
                    .collect(Collectors.toList());
            return new Outcome(hits, suppressed);
        } finally {
            trigger.detachSelf();
        }
    }

    private static Violation violation() {
        return Violation.builder()
                .ruleId("WH002")
                .level(ViolationLevel.WARN)
                .sqlFingerprint("SELECT * FROM t WHERE id = ?")
                .dbType("mysql")
                .tables(Collections.singletonList("t"))
                .violationDesc("parity")
                .build();
    }

    private static ListAppender<ILoggingEvent> attach(String loggerName) {
        Logger logger = (Logger) LoggerFactory.getLogger(loggerName);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        return appender;
    }

    // ---------- 嵌套类型（置于类末尾以满足 InnerTypeLast；Java 前向引用无需前置声明） ----------

    private enum PathKind {
        /** report(Violation) 路径：限流键 ruleId|dbType|fingerprint */
        REPORT {
            @Override
            Trigger triggerFor(ViolationReporter reporter) {
                final ListAppender<ILoggingEvent> appender = attach("whale.audit.violation");
                final Logger logger = (Logger) LoggerFactory.getLogger("whale.audit.violation");
                return new Trigger() {
                    @Override
                    public boolean hit() {
                        return reporter.report(violation());
                    }

                    @Override
                    public ListAppender<ILoggingEvent> appender() {
                        return appender;
                    }

                    @Override
                    public void detachSelf() {
                        logger.detachAppender(appender);
                    }
                };
            }
        },
        /** reportParseFailure(sql, reason) 路径：限流键 NegativeCache.keyOf(sql) */
        PARSE_FAILURE {
            @Override
            Trigger triggerFor(ViolationReporter reporter) {
                final ListAppender<ILoggingEvent> appender = attach("whale.audit.parse");
                final Logger logger = (Logger) LoggerFactory.getLogger("whale.audit.parse");
                return new Trigger() {
                    @Override
                    public boolean hit() {
                        return reporter.reportParseFailure("SELECRT * FORM t", "parse error");
                    }

                    @Override
                    public ListAppender<ILoggingEvent> appender() {
                        return appender;
                    }

                    @Override
                    public void detachSelf() {
                        logger.detachAppender(appender);
                    }
                };
            }
        };

        abstract Trigger triggerFor(ViolationReporter reporter);
    }

    // ---------- 嵌套类型（置于类末尾以满足 InnerTypeLast；Java 前向引用无需前置声明） ----------

    private static final class Outcome {
        private final List<Boolean> hits;
        private final List<Long> suppressedBefore;

        private Outcome(List<Boolean> hits, List<Long> suppressedBefore) {
            this.hits = hits;
            this.suppressedBefore = suppressedBefore;
        }

        private List<Boolean> hits() {
            return hits;
        }

        private List<Long> suppressedBefore() {
            return suppressedBefore;
        }
    }

    // ---------- 嵌套类型（置于类末尾以满足 InnerTypeLast；Java 前向引用无需前置声明） ----------

    private interface Trigger {
        boolean hit();

        /** 该路径的 suppressedBefore 日志事件来源（whale.audit.violation / whale.audit.parse）。 */
        ListAppender<ILoggingEvent> appender();

        /** 仅摘除本 Trigger 挂载的 appender 实例（按引用，不污染其他测试）。 */
        void detachSelf();
    }
}
