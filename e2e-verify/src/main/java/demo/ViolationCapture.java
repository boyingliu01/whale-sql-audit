package demo;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import org.slf4j.LoggerFactory;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 捕获 {@code whale.audit.violation} 日志，从中提取实际触发的规则 ID。
 *
 * <p><b>为什么需要它</b>：验证程序原先只断言「SQL 放行 / 被阻断」，
 * 这不足以证明规则真的看见了 SQL。开发时踩过一次——把 WH004 的样本从字面量 LIKE
 * 改成参数化 {@code ?} 后，规则按设计不判占位符，「放行」照旧、用例仍显示通过，
 * 但那一条规则其实一次都没命中。断言的空隙就在这里：<b>放行只说明 SQL 跑通，
 * 不说明规则看过它</b>。</p>
 *
 * <p>依据取违规日志而不是 JMX：{@code whale.audit.violation} 的每条 WARN 都带
 * {@code ruleId=WHxxx}，能精确到「哪条规则」，而 MBean 只给总评估数。</p>
 */
final class ViolationCapture extends AppenderBase<ILoggingEvent> {

    /** 违规日志里提取规则 ID 的正则（日志格式见 ViolationReporter）。 */
    private static final Pattern RULE_ID = Pattern.compile("ruleId=(WH\\d{3})");

    /** 本进程观测到的全部规则 ID（每个模式的验证开始前复位）。 */
    private static final Set<String> FIRED =
            Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());

    private ViolationCapture() {
    }

    /**
     * 把捕获器挂到 {@code whale.audit.violation} logger 上。
     *
     * <p>必须在建数据源之前调用——违规是在 SQL 执行时产生的，
     * 挂晚了会漏掉最初几条。</p>
     */
    static void install() {
        LoggerContext ctx = (LoggerContext) LoggerFactory.getILoggerFactory();
        Logger violationLogger = ctx.getLogger("whale.audit.violation");
        ViolationCapture appender = new ViolationCapture();
        appender.setContext(ctx);
        appender.start();
        violationLogger.addAppender(appender);
        // 保证 WARN 不会被级别过滤掉（出厂默认已足够，显式设置避免宿主环境改过）
        if (!violationLogger.isEnabledFor(Level.WARN)) {
            violationLogger.setLevel(Level.WARN);
        }
    }

    @Override
    protected void append(ILoggingEvent event) {
        String msg = event.getFormattedMessage();
        if (msg == null) {
            return;
        }
        Matcher m = RULE_ID.matcher(msg);
        if (m.find()) {
            FIRED.add(m.group(1));
        }
    }

    /** 已观测到的规则 ID 快照。 */
    static Set<String> firedRuleIds() {
        return new LinkedHashSet<String>(FIRED);
    }

    /**
     * 清空已观测到的规则 ID。
     *
     * <p>为什么需要：命中集合是进程级静态状态。若同一 JVM 内先跑 MySQL 模式、
     * 再跑 PG 模式，PG 的「规则是否真的命中」断言会看到 MySQL 留下的痕迹，
     * 于是「PG 规则命中」这条断言会假绿。每个模式的验证开始前复位，
     * 各模式的观测集合互不污染。</p>
     */
    static void reset() {
        FIRED.clear();
    }
}
