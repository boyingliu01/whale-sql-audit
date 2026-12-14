package io.github.boyingliu01.whaleaudit.bench.nfr;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;

/**
 * 运行期抓取指定 logger 的实际输出，供安全预算逐行扫描。
 *
 * <p>抓的是 logback 格式化前的 {@code getFormattedMessage()}：消息里若带原始换行，
 * 它在 appender 看来就是一条「多行消息」，终端展示时才被拆成两行——扫描这一步
 * 必须能看到同样的字节，否则日志注入类问题会被编码层抹掉。</p>
 */
final class NfrLogs {

    private NfrLogs() {
    }

    static ListAppender<ILoggingEvent> attach(String... loggerNames) {
        ListAppender<ILoggingEvent> appender = new ListAppender<ILoggingEvent>();
        appender.start();
        for (String name : loggerNames) {
            logger(name).addAppender(appender);
        }
        return appender;
    }

    static void detach(ListAppender<ILoggingEvent> appender, String... loggerNames) {
        for (String name : loggerNames) {
            logger(name).detachAppender(appender);
        }
        appender.stop();
    }

    static List<String> messages(ListAppender<ILoggingEvent> appender) {
        List<String> out = new ArrayList<String>();
        for (ILoggingEvent event : appender.list) {
            out.add(event.getFormattedMessage());
        }
        return out;
    }

    /**
     * 只取指定 logger 子树的消息。
     *
     * <p>同一个 appender 上可能挂着别的 logger（驱动、连接池），把它们的输出
     * 一并算进安全用例会让「没命中」变成假通过、也会让别的模块的文本混进证据。</p>
     */
    static List<String> messages(ListAppender<ILoggingEvent> appender, String... loggerNames) {
        List<String> out = new ArrayList<String>();
        for (ILoggingEvent event : appender.list) {
            String name = event.getLoggerName();
            for (String prefix : loggerNames) {
                if (name != null && (name.equals(prefix) || name.startsWith(prefix + "."))) {
                    out.add(event.getFormattedMessage());
                    break;
                }
            }
        }
        return out;
    }

    static void clear(ListAppender<ILoggingEvent> appender) {
        appender.list.clear();
    }

    private static Logger logger(String name) {
        return (Logger) LoggerFactory.getLogger(name);
    }

    /**
     * 安全扫描需要 WARN 级审计日志真的被输出；测试进程里把它显式打开。
     *
     * @return 各 logger 原来的级别（可能为 null，表示继承父级），交给 {@link #restore} 还原
     */
    static Level[] enableWarn(String... loggerNames) {
        Level[] previous = new Level[loggerNames.length];
        for (int i = 0; i < loggerNames.length; i++) {
            Logger logger = logger(loggerNames[i]);
            previous[i] = logger.getLevel();
            logger.setLevel(Level.WARN);
        }
        return previous;
    }

    /** 还原 {@link #enableWarn} 改过的级别：探针是进程内的一个阶段，不能改变后续行为的日志口径。 */
    static void restore(String[] loggerNames, Level[] previous) {
        for (int i = 0; i < loggerNames.length && i < previous.length; i++) {
            logger(loggerNames[i]).setLevel(previous[i]);
        }
    }
}
