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
 * 捕获 {@code whale.audit.waived} 日志，从中提取被豁免放行的规则 ID（REQ-004 / AC-004-06）。
 *
 * <p><b>为什么独立于 {@link ViolationCapture}</b>：豁免是经审批的预期正常路径，不是违规。
 * 留痕走独立 {@code whale.audit.waived}（INFO）流，违规取证只挂 {@code whale.audit.violation}，
 * 两者物理隔离——豁免绝不污染「规则命中且阻断」类断言，违规取证不回归。本捕获器复用与
 * ViolationCapture 完全相同的 {@code ruleId=(WH\d{3})} 正则，证明 WAIVED 留痕的规则号可被
 * 既有取证链路原样提取。</p>
 */
final class WaivedCapture extends AppenderBase<ILoggingEvent> {

    /** 与 ViolationCapture 同源的规则 ID 提取正则（WAIVED 留痕的 ruleId={} 形态一致）。 */
    private static final Pattern RULE_ID = Pattern.compile("ruleId=(WH\\d{3})");

    /** 本进程观测到的全部被豁免规则 ID。验证程序单进程单次运行，无需清理。 */
    private static final Set<String> WAIVED =
            Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());

    private WaivedCapture() {
    }

    /**
     * 把捕获器挂到 {@code whale.audit.waived} logger 上。
     *
     * <p>必须在建数据源之前调用——豁免留痕产生于 SQL 执行时，挂晚了会漏掉最初几条。</p>
     */
    static void install() {
        LoggerContext ctx = (LoggerContext) LoggerFactory.getILoggerFactory();
        Logger waivedLogger = ctx.getLogger("whale.audit.waived");
        WaivedCapture appender = new WaivedCapture();
        appender.setContext(ctx);
        appender.start();
        waivedLogger.addAppender(appender);
        // 豁免留痕是 INFO 级：保证不被级别过滤掉（显式设置避免宿主环境改过）
        if (!waivedLogger.isEnabledFor(Level.INFO)) {
            waivedLogger.setLevel(Level.INFO);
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
            WAIVED.add(m.group(1));
        }
    }

    /** 已观测到的被豁免规则 ID 快照。 */
    static Set<String> waivedRuleIds() {
        return new LinkedHashSet<String>(WAIVED);
    }
}
