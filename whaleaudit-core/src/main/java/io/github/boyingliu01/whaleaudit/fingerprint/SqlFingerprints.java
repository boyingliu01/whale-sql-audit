package io.github.boyingliu01.whaleaudit.fingerprint;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.visitor.ParameterizedOutputVisitorUtils;
import io.github.boyingliu01.whaleaudit.sql.SqlParser;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * SQL 指纹工具。
 *
 * <p>解析成功的 SQLStatement 用 Druid 自带 {@link ParameterizedOutputVisitorUtils#parameterize}
 * 生成参数化指纹（字面量掩码：Statement 直传 WHERE id=1 与 =2 归同键）；
 * 负缓存键 = SHA-256(原始 SQL) 截断 64 hex。</p>
 *
 * <p><b>方言归一化</b>：字符串入口先经 {@link SqlParser#normalizeForDialect} 改写
 * （PG dollar-quote → 单引号字面量），与解析入口看到同一文本；这是 cache 层对 sql 层的
 * <b>唯一</b>依赖（ADR-001），不得直接引用 sql 包内其他类。</p>
 */
public final class SqlFingerprints {
    /** 指纹取前 64 个十六进制字符（256 bit）：碰撞概率可忽略，同时不至于太长而不便人工比对。 */
    private static final int FINGERPRINT_HEX_LEN = 64;

    private SqlFingerprints() {
    }

    /**
     * 参数化 SQL 字符串（内部会重新解析）；解析失败返回 null。
     */
    public static String parameterize(String sql, DbType dbType) {
        try {
            return ParameterizedOutputVisitorUtils.parameterize(
                    SqlParser.normalizeForDialect(sql, dbType), dbType);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 对已解析的语句根做参数化输出；失败返回 null。
     */
    public static String parameterize(SQLStatement stmt, DbType dbType) {
        try {
            return ParameterizedOutputVisitorUtils.parameterize(stmt, dbType);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 负缓存键：SHA-256(原始 SQL) 的 hex（64 字符）。
     */
    public static String sha256Hex(String sql) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(sql.getBytes(StandardCharsets.UTF_8));
            return toHex(hash).substring(0, FINGERPRINT_HEX_LEN);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JVM 缺少 SHA-256 支持", e);
        }
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            String h = Integer.toHexString(0xff & b);
            if (h.length() == 1) {
                sb.append('0');
            }
            sb.append(h);
        }
        return sb.toString();
    }
}
