package io.github.boyingliu01.whaleaudit.sql;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.SQLUtils;
import com.alibaba.druid.sql.ast.SQLStatement;

import java.util.List;

/**
 * 带方言盲区恢复的 SQL 解析入口（issue #12）。
 *
 * <p>直接解析（{@link SQLUtils#parseStatements}）失败时，若语句含<b>顶层</b>
 * {@code RETURNING} 子句，则剥离后重试一次（见 {@link ReturningStripper}）。
 * 恢复成功走正常评估流程；恢复不适用或二次失败 → 原样外抛解析异常，
 * 由调用方按 fail-open 既有链路处置（负缓存 + parseFail 计数 + 上报）。</p>
 *
 * <p><b>缓存语义说明</b>：恢复路径的参数化指纹由剥离后的 AST 计算，与不带
 * RETURNING 的同形态语句共键。当前 WH001–WH008 无一规则检查 RETURNING 列表，
 * 结论一致，共键无害；若未来新增 RETURNING 相关规则，必须同步修订
 * {@code SqlFingerprints} 将 RETURNING 纳入指纹。</p>
 */
public final class SqlParser {

    private SqlParser() {
    }

    /** 解析结果：语句列表 + 是否走了 RETURNING 剥离恢复（观测用）。 */

    /**
     * 两段式解析：先直接解析；失败且含顶层 RETURNING 时剥离重试。
     *
     * <p><b>方言限定</b>：恢复路径仅在 {@link DbType#postgresql} 下启用。该盲区是
     * Druid 1.2.28 PG 方言仍只接受裸 {@code RETURNING *}（列清单需恢复）；其他方言的
     * 解析失败成因不同，盲目剥离 RETURNING 会把串内/转义引号中的 RETURNING 字样误当
     * 关键字（如 MySQL {@code 'a\' RETURNING x'}），造成 WH001 假阳性拦截。限定 PG
     * 后该整类误判被排除，非 PG 方言的解析失败直接走 fail-open 原链路。</p>
     *
     * @throws Exception 直接解析异常（恢复不适用或二次失败时外抛的均为首次异常）
     */
    public static ParseResult parse(String sql, DbType dbType) throws Exception {
        String normalized = normalizeForDialect(sql, dbType);
        try {
            return new ParseResult(SQLUtils.parseStatements(normalized, dbType), false);
        } catch (Exception original) {
            return recoverOrRethrow(normalized, dbType, original);
        }
    }

    /**
     * 解析与指纹共用的入参归一化：
     * <ol>
     *   <li>{@link DbType#postgresql} 把 dollar-quote 改写为单引号字面量
     *       （Druid 1.2.25 会把 {@code $$...$$} 拆成取模表达式；1.2.28 已原生支持，保留改写是为让指纹输入跨版本稳定）；</li>
     *   <li>剥离本工具自己的染色注释（{@link OwnMarkerStripper}）。Druid 1.2.28 起
     *       PG/Oracle 的参数化输出会保留注释，不剥离会让染色前后产生两个指纹。</li>
     * </ol>
     *
     * <p>解析与指纹共用此入口，保证二者看到同一文本；指纹走
     * {@code SqlFingerprints.parameterize(String, DbType)} → 本方法（ADR-001 唯一链路）。</p>
     *
     * <p><b>只用于解析与指纹，绝不用于下发执行</b>：返回值已被改写（dollar-quote、
     * 自有标记），把它当作业务 SQL 发给数据库会改变实际执行文本，并丢掉归因注释。
     * 执行链路必须始终使用原始 SQL。</p>
     */
    public static String normalizeForDialect(String sql, DbType dbType) {
        String normalized = dbType == DbType.postgresql
                ? PgDollarQuoteRewriter.rewrite(sql)
                : sql;
        return OwnMarkerStripper.strip(normalized, dbType);
    }

    /**
     * 恢复路径：仅在 PG 方言且能剥离出顶层 RETURNING 时重试一次，否则原样外抛首次异常。
     *
     * <p>从 {@link #parse} 的主流程中拆出，使「直接解析」与「恢复重试」两条路径各自扁平
     * （消除 clean-code.deep-nesting 告警，嵌套层级由 5 降至 2），同时保证：
     * 无论恢复是否适用、重试是否失败，外抛的始终是<b>首次</b>异常。</p>
     */
    private static ParseResult recoverOrRethrow(String sql, DbType dbType, Exception original)
            throws Exception {
        if (dbType != DbType.postgresql) {
            throw original;
        }
        String stripped = ReturningStripper.stripTopLevelReturning(sql);
        if (stripped == null) {
            throw original;
        }
        try {
            return new ParseResult(SQLUtils.parseStatements(stripped, dbType), true);
        } catch (Exception retryFailure) {
            // 剥离后仍失败：按首次异常外抛（fail-open 链路口径不变）
            throw original; // NOPMD PreserveStackTrace 有意保留/转发原始异常，首因不丢失
        }
    }

    /** 多语句解析（恢复语义同 {@link #parse}，丢弃 recovered 标记）。 */
    public static List<SQLStatement> parseStatements(String sql, DbType dbType) throws Exception {
        return parse(sql, dbType).getStatements();
    }

    /** 单语句解析（恢复语义同 {@link #parse}）；语句数不为 1 时抛 IllegalArgumentException。 */
    public static SQLStatement parseSingleStatement(String sql, DbType dbType) throws Exception {
        List<SQLStatement> statements = parseStatements(sql, dbType);
        if (statements.size() != 1) {
            throw new IllegalArgumentException("expect single statement but got " + statements.size());
        }
        return statements.get(0);
    }

    // ---------- 嵌套类型（置于类末尾以满足 InnerTypeLast；Java 前向引用无需前置声明） ----------

    public static final class ParseResult {
        private final List<SQLStatement> statements;
        private final boolean recovered;

        ParseResult(List<SQLStatement> statements, boolean recovered) {
            this.statements = statements;
            this.recovered = recovered;
        }

        public List<SQLStatement> getStatements() {
            return statements;
        }

        /** true = 直接解析失败、剥离顶层 RETURNING 后重试成功 */
        public boolean isRecovered() {
            return recovered;
        }
    }
}
