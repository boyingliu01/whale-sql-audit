package io.github.boyingliu01.whaleaudit.fingerprint;

import com.alibaba.druid.DbType;

import java.util.Arrays;
import java.util.Locale;

/**
 * SQL 指纹小工具（REQ-005 / REQ-EX-13）：输入 SQL + dbType，输出可直接粘贴例外台账
 * {@code fingerprint} 字段的双引号转义标量，降低人工录入歧义。
 *
 * <p><b>本类是运维工具入口（{@link #main}），非公共 API</b>：签名与输出格式可能随版本变化，
 * 不保证向后兼容；程序化指纹计算请直接用 {@link SqlFingerprints#parameterize}。本工具直接复用
 * {@link SqlFingerprints#parameterize}（同 fingerprint 包 / cache 层，非跨层 import），
 * 不扩大 cache 层对外暴露面（收口 R2 mC-01）。</p>
 *
 * <p>转义契约是 {@code config.ExemptionsParser} 双引号标量的<b>精确逆</b>：先翻反斜杠
 * （{@code \}→{@code \\}）再转引号（{@code "}→{@code \"}），并把换行/回车/制表符转为
 * {@code \n}/{@code \r}/{@code \t}——parameterize 输出是多行文本，须经这些转义压成单行标量才能粘贴台账，
 * 解析器再逐字符还原（字节级往返，无静默失配）。其余 ISO 控制字符受限子集无法表示，<b>显式拒绝</b>（fail-loud）；
 * parameterize 返回 {@code null}（SQL 解析失败）同样显式拒绝——指纹不可得的 SQL 不可豁免（REQ-EX-03）。
 * 字节级闭环（工具输出→台账→解析→match 命中）由 config 包 SqlFingerprintToolRoundTripTest 守卫。</p>
 */
public final class SqlFingerprintTool {

    private SqlFingerprintTool() {
    }

    /**
     * 生成可直接粘贴台账 {@code fingerprint} 字段的双引号转义标量。
     *
     * @throws IllegalArgumentException SQL 解析失败（指纹不可得）或指纹含受限子集无法表示的控制字符
     */
    public static String toLedgerScalar(String sql, DbType dbType) {
        String fingerprint = SqlFingerprints.parameterize(sql, dbType);
        if (fingerprint == null) {
            throw new IllegalArgumentException(
                    "无法生成指纹：SQL 解析失败（parameterize 返回 null），指纹不可得的 SQL 不可豁免");
        }
        return escape(fingerprint);
    }

    /**
     * 把指纹原文转义为台账双引号标量（{@code config.ExemptionsParser} 契约的精确逆）。
     * 包级私有：仅本包测试直接验证转义；跨包闭环经 {@link #toLedgerScalar} 走真实 SQL。
     */
    static String escape(String fingerprint) {
        String escaped = fingerprint.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "\\r")
                .replace("\t", "\\t");
        for (int i = 0; i < escaped.length(); i++) {
            if (Character.isISOControl(escaped.charAt(i))) {
                throw new IllegalArgumentException(
                        "指纹含受限 YAML 子集无法表示的控制字符，无法生成可粘贴标量");
            }
        }
        return "\"" + escaped + "\"";
    }

    /** 工具入口：{@code SqlFingerprintTool <mysql|postgresql|oracle> <sql...>}，标量打印到 stdout。 */
    public static void main(String[] args) {
        if (args.length < 2) {
            // stdout 是工具输出通道；用 printf 规避 checkstyle RegexpSinglelineJava（与 p99 基准同口径）
            System.out.printf("usage: SqlFingerprintTool <mysql|postgresql|oracle> <sql...>%n"
                    + "输出可直接粘贴例外台账 fingerprint 字段的双引号转义标量。%n");
            return;
        }
        DbType dbType = parseDbType(args[0]);
        String sql = String.join(" ", Arrays.copyOfRange(args, 1, args.length));
        System.out.printf("%s%n", toLedgerScalar(sql, dbType));
    }

    private static DbType parseDbType(String raw) {
        String s = raw.trim().toLowerCase(Locale.ROOT);
        if ("mysql".equals(s)) {
            return DbType.mysql;
        }
        if ("postgresql".equals(s)) {
            return DbType.postgresql;
        }
        if ("oracle".equals(s)) {
            return DbType.oracle;
        }
        throw new IllegalArgumentException("不支持的 dbType: \"" + raw + "\"（支持 mysql/postgresql/oracle）");
    }
}
