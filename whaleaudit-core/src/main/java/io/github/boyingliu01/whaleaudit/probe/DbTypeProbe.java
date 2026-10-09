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

    private final AtomicBoolean warnLogged = new AtomicBoolean(false);
    private final AtomicLong unknownCount = new AtomicLong();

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
    private ProbeResult unknownResult(DbType configured) {
        unknownCount.incrementAndGet();
        if (warnLogged.compareAndSet(false, true)) {
            LOG.warn("whaleAudit dbType 探测降级链全部失败，无法校验配置 dbType={}", configured);
        }
        return new ProbeResult(Status.UNKNOWN, null, Method.NONE);
    }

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

    /** 产品名是否与配置方言匹配（大小写不敏感的包含匹配） */
    static boolean matches(DbType configured, String productName) {
        if (productName == null) {
            return false;
        }
        String p = productName.toLowerCase(Locale.ROOT);
        switch (configured) {
            case oracle:
                return p.contains("oracle");
            case mysql:
                return p.contains("mysql") || p.contains("mariadb");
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
