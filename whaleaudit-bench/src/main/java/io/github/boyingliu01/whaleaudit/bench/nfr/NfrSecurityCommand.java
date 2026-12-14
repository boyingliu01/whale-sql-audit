package io.github.boyingliu01.whaleaudit.bench.nfr;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Properties;

/**
 * 安全预算（NFR-07 / SEC-LITERAL-LEAK、SEC-CRLF、SEC-JMX）。
 *
 * <p>做法是「注入金丝雀 → 抓真实日志 → 逐条断言」。金丝雀既含普通字面量，
 * 也含手机号/证件号形态和 CRLF 伪日志行：只要它们出现在日志或 JMX 里，
 * 就说明脱敏或转义在某条路径上漏了。</p>
 */
final class NfrSecurityCommand {

    private static final String LOG_VIOLATION = "whale.audit.violation";
    private static final String LOG_PARSE = "whale.audit.parse";
    private static final String CANARY = "CANARY_LEAK_7f3a";
    private static final String CANARY_PHONE = "13800138000";
    private static final String CANARY_ID = "110101199003077777";
    private static final String FORGED_LINE = "whaleAudit violation | ruleId=WH999 | forged";
    private static final String CRLF = "\r\n" + FORGED_LINE;
    private static final String RAW_SQL_MARK = "SELECT id FROM";
    private static final int SCHEMA_ROWS = 500;

    private NfrSecurityCommand() {
    }

    static int run(String[] args) throws Exception {
        NfrOptions options = NfrOptions.parse(args, 1);
        options.override("threads", "1");
        List<NfrOut.Case> cases = new ArrayList<NfrOut.Case>();
        NfrDb db = null;
        String dbVersion = "unknown";
        ListAppender<ILoggingEvent> appender = null;
        Level[] previousLevels = null;
        try {
            Properties extra = new Properties();
            extra.setProperty("whale.audit.rule.WH004.level", "error");
            db = NfrDb.open(options, NfrDb.Mode.L2, extra);
            dbVersion = db.databaseVersion();
            db.ensureSchema(SCHEMA_ROWS, false);
            previousLevels = NfrLogs.enableWarn(LOG_VIOLATION, LOG_PARSE);
            appender = NfrLogs.attach(LOG_VIOLATION, LOG_PARSE);
            cases.add(literalOnViolation(db, appender));
            cases.add(literalOnParseFail(db, appender));
            cases.add(crlfOnViolation(db, appender));
            cases.add(crlfOnParseFail(db, appender));
            cases.add(crlfOnIdentifier(db, appender));
            cases.add(jmxExposure());
        } finally {
            if (appender != null) {
                NfrLogs.detach(appender, LOG_VIOLATION, LOG_PARSE);
            }
            if (previousLevels != null) {
                NfrLogs.restore(new String[]{LOG_VIOLATION, LOG_PARSE}, previousLevels);
            }
            close(db);
        }
        NfrJson json = new NfrJson().beginObject()
                .field("kind", "security-matrix")
                .raw("env", NfrEnv.fingerprint(options, dbVersion).toString())
                .raw("scenarios", NfrOut.cases(cases).toString())
                .objectStart("summary")
                .field("total", cases.size())
                .field("passed", NfrOut.passed(cases))
                .field("allPassed", NfrOut.passed(cases) == cases.size())
                .endObject()
                .endObject();
        NfrOut.write(options, json.toString());
        NfrConsole.print(json.toString());
        return NfrOut.passed(cases) == cases.size() ? 0 : 2;
    }

    // ---------------------------------------------------------------- 用例

    private static NfrOut.Case literalOnViolation(NfrDb db, ListAppender<ILoggingEvent> appender) {
        String sql = "SELECT id FROM " + NfrDb.TABLE + " WHERE order_no LIKE '%" + CANARY
                + "%' AND customer_id = " + CANARY_PHONE;
        List<String> messages = capture(db, appender, sql);
        boolean fired = !messages.isEmpty();
        boolean leaked = containsAny(messages, CANARY, CANARY_PHONE, CANARY_ID);
        String detail = !fired ? "未产生违规日志，用例无效"
                : leaked ? "违规日志中出现了字面量" : "违规日志只含指纹/表名，无字面量";
        return new NfrOut.Case("SEC-LITERAL-LEAK/violation", "违规日志不得含 SQL 字面量",
                fired && !leaked, detail, observations(messages, leaked));
    }

    private static NfrOut.Case literalOnParseFail(NfrDb db, ListAppender<ILoggingEvent> appender) {
        String sql = "SELEC '" + CANARY + "' FORM " + NfrDb.TABLE + " WEHRE customer_id = " + CANARY_PHONE + " ((((";
        List<String> messages = capture(db, appender, sql);
        boolean fired = !messages.isEmpty();
        boolean leaked = containsAny(messages, CANARY, CANARY_PHONE, CANARY_ID);
        String detail = !fired ? "未产生解析失败日志，用例无效"
                : leaked ? "解析失败日志的 sample 字段含字面量" : "解析失败日志已脱敏";
        return new NfrOut.Case("SEC-LITERAL-LEAK/parse", "解析失败日志不得含 SQL 字面量",
                fired && !leaked, detail, observations(messages, leaked));
    }

    private static NfrOut.Case crlfOnViolation(NfrDb db, ListAppender<ILoggingEvent> appender) {
        String sql = "SELECT id FROM " + NfrDb.TABLE + " WHERE order_no LIKE '%" + CRLF + "%'";
        List<String> messages = capture(db, appender, sql);
        boolean fired = !messages.isEmpty();
        boolean injected = containsBreak(messages);
        String detail = !fired ? "未产生违规日志，用例无效"
                : injected ? "违规日志含未转义 CR/LF" : "违规日志已压平为单行";
        return new NfrOut.Case("SEC-CRLF/violation", "日志不得出现注入的伪造行",
                fired && !injected, detail, observations(messages, injected));
    }

    private static NfrOut.Case crlfOnParseFail(NfrDb db, ListAppender<ILoggingEvent> appender) {
        String sql = "SELEC '" + CRLF + "' FORM " + NfrDb.TABLE + " WEHRE ((((";
        List<String> messages = capture(db, appender, sql);
        boolean fired = !messages.isEmpty();
        boolean injected = containsBreak(messages);
        String detail = !fired ? "未产生解析失败日志，用例无效"
                : injected ? "解析失败日志的 sample 含未转义 CR/LF（可伪造日志行）" : "解析失败日志已压平为单行";
        return new NfrOut.Case("SEC-CRLF/parse", "日志不得出现注入的伪造行",
                fired && !injected, detail, observations(messages, injected));
    }

    /**
     * 引号标识符里的 CRLF：字面量会被参数化，但标识符是语句结构的一部分，
     * 若指纹原样保留它，违规日志同样可以伪造行。
     */
    private static NfrOut.Case crlfOnIdentifier(NfrDb db, ListAppender<ILoggingEvent> appender) {
        String quote = "postgresql".equals(db.dbType()) ? "\"" : "`";
        String sql = "SELECT * FROM " + quote + NfrDb.TABLE + CRLF + quote;
        List<String> messages = capture(db, appender, sql);
        boolean fired = !messages.isEmpty();
        boolean injected = containsBreak(messages);
        String detail = !fired ? "未产生违规日志，用例无效"
                : injected ? "引号标识符中的 CRLF 原样进入违规日志" : "引号标识符中的 CRLF 已压平";
        return new NfrOut.Case("SEC-CRLF/identifier", "标识符中的 CRLF 不得伪造日志行",
                fired && !injected, detail, observations(messages, injected));
    }

    private static NfrOut.Case jmxExposure() {
        try {
            int beans = NfrJmx.beans().size();
            List<NfrJmx.Entry> dump = NfrJmx.attributeDump();
            List<NfrJmx.Entry> offenders = sensitiveEntries(dump);
            boolean redacted = redactionKeepsLocation();
            // 没注册 MBean 或一个属性都读不到时，"0 命中"没有证明力，不能算通过
            boolean observable = beans > 0 && !dump.isEmpty();
            NfrJson obs = jmxObservations(beans, dump.size(), observable, redacted, offenders);
            boolean leaked = !offenders.isEmpty();
            return new NfrOut.Case("SEC-JMX", "JMX 属性不得含原始 SQL/字面量",
                    observable && !leaked && redacted,
                    !observable ? "未观测到 whale.audit MBean 属性，用例无效"
                            : leaked ? "JMX 属性中出现敏感内容" : "属性仅含计数与标识",
                    obs);
        } catch (Exception e) {
            return NfrOut.Case.failed("SEC-JMX", "JMX 属性不得含原始 SQL/字面量", e);
        }
    }

    private static List<NfrJmx.Entry> sensitiveEntries(List<NfrJmx.Entry> dump) {
        List<NfrJmx.Entry> offenders = new ArrayList<NfrJmx.Entry>();
        for (NfrJmx.Entry entry : dump) {
            if (containsAny(Collections.singletonList(entry.render()), CANARY, CANARY_PHONE,
                    CANARY_ID, RAW_SQL_MARK)) {
                offenders.add(entry);
            }
        }
        return offenders;
    }

    private static NfrJson jmxObservations(int beans, int attributes, boolean observable,
                                           boolean redacted, List<NfrJmx.Entry> offenders) {
        NfrJson matched = new NfrJson().arrayStart();
        for (int i = 0; i < offenders.size() && i < 5; i++) {
            // 值本身可能正是敏感内容，证据里只留属性位置
            matched.value(offenders.get(i).redacted());
        }
        return new NfrJson().beginObject()
                .field("beans", beans)
                .field("attributes", attributes)
                .field("observable", observable)
                .field("redactionVerified", redacted)
                .raw("offenders", matched.endArray().toString())
                .endObject();
    }

    /**
     * 脱敏自检：值里同时带 {@code /} 与 {@code =}（SQL 除法、URL、日期都会出现），
     * 若实现是从拼接文本反推分隔符，就会把值的一部分当成定位信息留下来。
     */
    private static boolean redactionKeepsLocation() {
        String objectName = "whale.audit:type=Probe,name=p";
        NfrJmx.Entry entry = new NfrJmx.Entry(objectName, "Url", CANARY + "/" + CANARY + "=1");
        String redacted = entry.redacted();
        return !redacted.contains(CANARY)
                && (objectName + "/Url=<redacted>").equals(redacted);
    }

    // ------------------------------------------------------------ 工具方法

    private static List<String> capture(NfrDb db, ListAppender<ILoggingEvent> appender, String sql) {
        NfrLogs.clear(appender);
        execute(db, sql);
        return NfrLogs.messages(appender, LOG_VIOLATION, LOG_PARSE);
    }

    /**
     * 病态/非法 SQL 的驱动异常是预期结果（用例要的是日志），吞掉后继续，
     * 但把它记录成 observation，避免「SQL 压根没发出去」被误读成通过。
     */
    private static void execute(NfrDb db, String sql) {
        try (Connection connection = db.dataSource().getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute(sql);
        } catch (SQLException e) {
            NfrConsole.print("# expected sql error: " + e.getClass().getSimpleName());
        }
    }

    private static boolean containsAny(List<String> messages, String... needles) {
        for (String message : messages) {
            for (String needle : needles) {
                if (message.contains(needle)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** 日志里出现未转义的 CR/LF 即可伪造下一行，无论内容是什么。 */
    private static boolean containsBreak(List<String> messages) {
        for (String message : messages) {
            if (message.indexOf('\r') >= 0 || message.indexOf('\n') >= 0) {
                return true;
            }
        }
        return false;
    }

    private static NfrJson observations(List<String> messages, boolean leaked) {
        return new NfrJson().beginObject()
                .field("messageCount", messages.size())
                // 失败用例的原文恰恰可能含金丝雀/CRLF，归档前必须掩码并压平
                .field("firstMessage", messages.isEmpty() ? "" : scrub(messages.get(0)))
                .field("leaked", leaked)
                .endObject();
    }

    /** 证据落盘用的二次掩码：金丝雀与换行都不能进入归档文件。 */
    private static String scrub(String message) {
        return message.replace(CANARY, "<redacted>")
                .replace(CANARY_PHONE, "<redacted>")
                .replace(CANARY_ID, "<redacted>")
                .replace('\r', ' ')
                .replace('\n', ' ');
    }

    private static void close(NfrDb db) {
        if (db != null) {
            db.close();
        }
    }
}
