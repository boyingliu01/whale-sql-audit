package io.github.boyingliu01.whaleaudit.probe;

import com.alibaba.druid.DbType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;

/**
 * dbType 首连校验，降级链：
 * ① 按 dbType 发版本查询（oracle → SELECT banner FROM v$version...；mysql → SELECT VERSION()；postgresql → SELECT version()）
 * ② 失败回退 {@link java.sql.DatabaseMetaData#getDatabaseProductName()}
 * ③ 全部失败仅 WARN 日志一次 + 计数标志（不抛异常）
 *
 * <p>产品名与配置 dbType 不符返回不匹配结果（调用方告警，不抛异常）。
 * 探测查询在执行时通过 {@link InternalSqlMarker} 标记跳过审计。</p>
 */
public final class DbTypeProbe {

    private static final Logger LOG = LoggerFactory.getLogger(DbTypeProbe.class);

    /**
     * 裸版本串前缀（issue #5）：MySQL 兼容库 {@code SELECT VERSION()} 的
     * 典型形态（{@code 5.6.51} / {@code 5.7.42-log} / {@code 8.0.33}）。
     * 输入先 trim，串首锚定（{@code find()} + {@code ^}）；静态预编译（调用频度=每池每汇总）。
     */
    private static final java.util.regex.Pattern BARE_VERSION_PREFIX =
            java.util.regex.Pattern.compile("^\\d+\\.\\d+");

    private final AtomicBoolean warnLogged = new AtomicBoolean(false);
    private final AtomicLong unknownCount = new AtomicLong();

    @SuppressFBWarnings(value = "CRLF_INJECTION_LOGS", justification = "CRLF_INJECTION_LOGS 日志实参为内部状态/配置值/异常消息，非外部不可信输入，无日志注入面")
    public ProbeResult probe(Connection conn, DbType configured) {
        String productName = null;
        Method method = Method.NONE;
        try {
            productName = probeByVersionQuery(conn, configured);
            if (productName != null) {
                method = Method.VERSION_QUERY;
            }
        } catch (Exception e) {
            if (LOG.isDebugEnabled()) {
                LOG.debug("版本查询探测失败，降级 DatabaseMetaData: {}", e.getMessage());
            }
        }
        if (productName == null) {
            productName = probeByMetadata(conn);
            if (productName != null) {
                method = Method.METADATA;
            }
        }
        if (productName == null) {
            return unknownResult(configured);
        }
        if (matches(configured, productName)) {
            return new ProbeResult(Status.MATCHED, productName, method);
        }
        return new ProbeResult(Status.MISMATCHED, productName, method);
    }

    /** 降级链②：DatabaseMetaData 产品名探测（拆分自 probe，失败返回 null 不抛出） */
    @SuppressFBWarnings(value = "CRLF_INJECTION_LOGS", justification = "CRLF_INJECTION_LOGS 日志实参为内部状态/配置值/异常消息，非外部不可信输入，无日志注入面")
    private String probeByMetadata(Connection conn) {
        try {
            return conn.getMetaData().getDatabaseProductName();
        } catch (Exception e) {
            if (LOG.isDebugEnabled()) {
                LOG.debug("DatabaseMetaData 探测失败: {}", e.getMessage());
            }
            return null;
        }
    }

    /** 降级链③：全部失败——计数 + 仅一次 WARN（拆分自 probe，保持日志内容与级别不变） */
    @SuppressFBWarnings(value = "CRLF_INJECTION_LOGS", justification = "CRLF_INJECTION_LOGS 日志实参为内部状态/配置值/异常消息，非外部不可信输入，无日志注入面")
    private ProbeResult unknownResult(DbType configured) {
        unknownCount.incrementAndGet();
        if (warnLogged.compareAndSet(false, true)) {
            LOG.warn("whaleAudit dbType 探测降级链全部失败，无法校验配置 dbType={}", configured);
        }
        return new ProbeResult(Status.UNKNOWN, null, Method.NONE);
    }

    @SuppressFBWarnings(value = {"SQL_INJECTION_JDBC", "SQL_NONCONSTANT_STRING_PASSED_TO_EXECUTE"}, justification = "版本探测 SQL 由 versionQuery() 返回编译期常量，无参数拼接")
    private String probeByVersionQuery(Connection conn, DbType dbType) throws SQLException {
        String sql = versionQuery(dbType);
        if (sql == null) {
            return null;
        }
        Statement stmt = null;
        ResultSet rs = null;
        // 探测查询标记为内部 SQL，预留给 Filter 链跳过审计
        InternalSqlMarker.mark();
        try {
            stmt = conn.createStatement();
            rs = stmt.executeQuery(sql);
            if (rs.next()) {
                return rs.getString(1);
            }
            return null;
        } finally {
            if (rs != null) {
                try {
                    rs.close();
                } catch (SQLException ignored) {
                    // 探测查询关闭失败按设计忽略：结果已取出，清理失败不影响探测结论
                }
            }
            if (stmt != null) {
                try {
                    stmt.close();
                } catch (SQLException ignored) {
                    // 探测 Statement 关闭失败按设计忽略：同上，清理失败不影响探测结论
                }
            }
            InternalSqlMarker.clear();
        }
    }

    static String versionQuery(DbType dbType) {
        if (dbType == DbType.oracle) {
            return "SELECT banner FROM v$version WHERE ROWNUM = 1";
        }
        if (dbType == DbType.mysql) {
            return "SELECT VERSION()";
        }
        if (dbType == DbType.postgresql) {
            return "SELECT version()";
        }
        return null;
    }

    /**
     * 产品名是否与配置方言匹配（大小写不敏感的包含匹配）。
     *
     * <p>issue #5：MySQL 兼容库的 {@code SELECT VERSION()} 常返回裸版本串
     * （{@code 5.6.51}、{@code 5.7.42-log}、{@code 8.0.33}、{@code 10.5.18-MariaDB}），
     * 不含 "mysql" 字样。case mysql 分支（含 mariadb 匹配语义）额外接受
     * trim 后以两段版本号开头的串；<b>放宽仅限本分支</b>——其他方言判定不变
     * （防 configured 配错 + 数字串误判 MATCHED 的漏判回归，反例测试锁定）。
     * 护栏说明：真实护栏是「非 MySQL 兼容库的产品串均以字母开头」（如
     * {@code PostgreSQL 16.2}、{@code Oracle Database 19c}），不会命中数字前缀判定；
     * 少数数字开头的非 MySQL 串（如 H2 的 {@code SELECT VERSION()} 返回
     * {@code 2.2.224}）会被判 MATCHED——这是显式接受的放宽面（H2 等 MySQL
     * 兼容模式库恰属此类），已有测试锁定。</p>
     */
    static boolean matches(DbType configured, String productName) {
        if (productName == null) {
            return false;
        }
        String p = productName.toLowerCase(Locale.ROOT);
        switch (configured) {
            case oracle:
                return p.contains("oracle");
            case mysql:
                return p.contains("mysql") || p.contains("mariadb")
                        || BARE_VERSION_PREFIX.matcher(p.trim()).find();
            case postgresql:
                return p.contains("postgre");
            default:
                return false;
        }
    }

    /** 全部失败的探测次数（指标） */
    public long getUnknownCount() {
        return unknownCount.get();
    }

    /** 是否已输出过"全部失败"WARN（只告警一次的标志） */
    public boolean isWarnLogged() {
        return warnLogged.get();
    }

    /** 探测结论状态 */
    public enum Status {
        MATCHED,
        MISMATCHED,
        UNKNOWN
    }

    /** 命中的探测方式 */
    public enum Method {
        VERSION_QUERY,
        METADATA,
        NONE
    }

    /** 探测结果（不可变值对象） */
    public static final class ProbeResult {
        private final Status status;
        private final String productName;
        private final Method method;

        ProbeResult(Status status, String productName, Method method) {
            this.status = status;
            this.productName = productName;
            this.method = method;
        }

        public Status getStatus() {
            return status;
        }

        public String getProductName() {
            return productName;
        }

        public Method getMethod() {
            return method;
        }

        @Override
        public String toString() {
            return "ProbeResult{status=" + status + ", productName='" + productName + "', method=" + method + '}';
        }
    }
}
