package io.github.boyingliu01.whaleaudit.sql;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.visitor.ParameterizedOutputVisitorUtils;
import io.github.boyingliu01.whaleaudit.attribution.Attribution;
import io.github.boyingliu01.whaleaudit.attribution.SqlMarking;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 自有染色标记剥离：只剥本工具注入的标记，不改写业务 SQL。
 */
class OwnMarkerStripperTest {

    private static final String MARKER = "/* whaleAudit: com.x.OrderDao#findByUser */";

    @Test
    void stripsTailMarker() {
        String sql = "SELECT id FROM t WHERE id = 1" + MARKER;
        assertThat(stripStandard(sql)).isEqualTo("SELECT id FROM t WHERE id = 1");
    }

    @Test
    void stripsMarkerBeforeTrailingSemicolon() {
        String sql = "SELECT id FROM t WHERE id = 1 " + MARKER + ";";
        assertThat(stripStandard(sql)).isEqualTo("SELECT id FROM t WHERE id = 1 ;");
    }

    @Test
    void stripsMultipleMarkers() {
        String sql = "SELECT " + MARKER + " id FROM t WHERE id = 1 " + MARKER;
        assertThat(stripStandard(sql)).isEqualTo("SELECT  id FROM t WHERE id = 1 ");
    }

    @Test
    void keepsMarkerLikeTextInsideStringLiteral() {
        String sql = "SELECT '/* whaleAudit: com.x.OrderDao#findByUser */' FROM t";
        assertThat(stripStandard(sql)).isEqualTo(sql);
    }

    @Test
    void keepsMarkerLikeTextInsideQuotedIdentifier() {
        String sql = "SELECT \"/* whaleAudit: com.x.OrderDao#findByUser */\" FROM t";
        assertThat(stripStandard(sql)).isEqualTo(sql);
    }

    @Test
    void keepsMarkerLikeTextInsideLineComment() {
        String sql = "SELECT 1 -- /* whaleAudit: com.x.OrderDao#findByUser */\nFROM t";
        assertThat(stripStandard(sql)).isEqualTo(sql);
    }

    @Test
    void keepsCommentsThatAreNotOurMarker() {
        String business = "SELECT 1 /* 业务注释 */";
        String samePrefix = "SELECT 1 /* whaleAudit: 这不是类名#方法名 */";
        String trailing = "SELECT 1 /* whaleAudit: com.x.OrderDao#findByUser, extra */";
        assertThat(stripStandard(business)).isEqualTo(business);
        assertThat(stripStandard(samePrefix)).isEqualTo(samePrefix);
        assertThat(stripStandard(trailing)).isEqualTo(trailing);
    }

    @Test
    void keepsUnterminatedComment() {
        String sql = "SELECT 1 /* whaleAudit: com.x.OrderDao#findByUser";
        assertThat(stripStandard(sql)).isEqualTo(sql);
    }

    @Test
    void returnsSameInstanceWhenNoMarkerPresent() {
        String sql = "SELECT id FROM t WHERE id = 1";
        assertThat(stripStandard(sql)).isSameAs(sql);
    }

    @Test
    void normalizationStripsMarkerForEveryDialect() {
        String marked = "SELECT id FROM t WHERE id = 1 " + MARKER;
        assertThat(SqlParser.normalizeForDialect(marked, DbType.mysql))
                .isEqualTo("SELECT id FROM t WHERE id = 1 ");
        assertThat(SqlParser.normalizeForDialect(marked, DbType.postgresql))
                .isEqualTo("SELECT id FROM t WHERE id = 1 ");
        assertThat(SqlParser.normalizeForDialect(marked, DbType.oracle))
                .isEqualTo("SELECT id FROM t WHERE id = 1 ");
    }

    /**
     * 剥离结果必须与 {@link SqlMarking} 的实际注入逐字对应：注入是
     * {@code sql + marker}（MySQL）或锚点插入（PG），剥离后应回到原始 SQL。
     * 这样参数化指纹与模板缓存键不会因染色前后不同而分裂。
     */
    @Test
    void stripsExactlyWhatMarkingInjects() {
        List<Attribution> attributions = Arrays.asList(
                Attribution.of("com.x.OrderDao", "findByUser"),
                Attribution.of("com.x.Outer$Inner", "run"),
                Attribution.of("a.b.C1", "m2"));
        SqlMarking marking = new SqlMarking(true, true,
                Arrays.asList(DbType.mysql, DbType.postgresql, DbType.oracle), 200, null);
        String sql = "SELECT id FROM t WHERE id = 1";
        for (Attribution attribution : attributions) {
            String mysql = marking.apply(sql, attribution, DbType.mysql);
            assertThat(mysql).as("MySQL 应注入标记").isNotEqualTo(sql);
            assertThat(OwnMarkerStripper.strip(mysql, DbType.mysql))
                    .as("MySQL 剥离后必须逐字回到原文: %s", attribution.asText())
                    .isEqualTo(sql);

            String pg = marking.apply(sql, attribution, DbType.postgresql);
            assertThat(pg).as("PostgreSQL 应注入标记").isNotEqualTo(sql);
            assertThat(OwnMarkerStripper.strip(pg, DbType.postgresql))
                    .as("PostgreSQL 剥离后必须逐字回到原文: %s", attribution.asText())
                    .isEqualTo(sql);

            String oracle = marking.apply(sql, attribution, DbType.oracle);
            assertThat(oracle).as("Oracle 应注入标记").isNotEqualTo(sql);
            assertThat(OwnMarkerStripper.strip(oracle, DbType.oracle))
                    .as("Oracle 剥离后必须逐字回到原文: %s", attribution.asText())
                    .isEqualTo(sql);
        }
    }

    /** MySQL 块注释不嵌套：第一个 {@code *}{@code /} 之后是代码，后续标记应被剥离。 */
    @Test
    void mysqlBlockCommentsDoNotNest() {
        String sql = "SELECT 1 /* a /* b */ , /* whaleAudit: C#m */ 2";
        assertThat(OwnMarkerStripper.strip(sql, DbType.mysql))
                .isEqualTo("SELECT 1 /* a /* b */ ,  2");
        assertThat(OwnMarkerStripper.strip(sql, DbType.postgresql))
                .as("PG 允许嵌套，整段都是一个注释，其中的文本不是独立标记")
                .isEqualTo(sql);
    }

    /** MySQL 的 {@code #} 行注释里的同名文本必须原样保留。 */
    @Test
    void mysqlHashCommentKeepsMarkerLikeText() {
        String sql = "SELECT 1 # /* whaleAudit: C#m */\nFROM t";
        assertThat(OwnMarkerStripper.strip(sql, DbType.mysql)).isEqualTo(sql);
        assertThat(OwnMarkerStripper.strip(sql, DbType.postgresql))
                .as("PG 没有 # 注释，块注释按真实位置剥离")
                .isEqualTo("SELECT 1 # \nFROM t");
    }

    /** MySQL 要求 {@code --} 后跟空白才是注释；PG 无此要求。 */
    @Test
    void mysqlDashDashRequiresFollowingWhitespace() {
        String sql = "SELECT 1--/* whaleAudit: C#m */";
        assertThat(OwnMarkerStripper.strip(sql, DbType.mysql))
                .as("MySQL 中 1--/* 是减法表达式，标记仍是块注释")
                .isEqualTo("SELECT 1--");
        assertThat(OwnMarkerStripper.strip(sql, DbType.postgresql))
                .as("PG 中 -- 一律开启行注释，标记文本被行注释吞掉")
                .isEqualTo(sql);
    }

    /** 反斜杠转义按方言生效：PG 普通字符串不转义，MySQL 转义，PG E'' 转义。 */
    @Test
    void backslashEscapesFollowDialectRules() {
        String standard = "SELECT 'x\\' /* whaleAudit: C#m */ '";
        assertThat(OwnMarkerStripper.strip(standard, DbType.mysql))
                .as("MySQL 中 \\' 是转义，标记文本仍在字符串内")
                .isEqualTo(standard);
        assertThat(OwnMarkerStripper.strip(standard, DbType.postgresql))
                .as("PG 标准字符串里反斜杠是普通字符，标记是真实注释")
                .isEqualTo("SELECT 'x\\'  '");

        String escapeString = "SELECT E'x\\' /* whaleAudit: C#m */ '";
        assertThat(OwnMarkerStripper.strip(escapeString, DbType.postgresql))
                .as("PG E'' 字符串里 \\' 是转义，标记文本仍在字符串内")
                .isEqualTo(escapeString);
    }

    /** dollar-quote 内的标记文本不是注释；先改写再剥离也不能误删。 */
    @Test
    void dollarQuotedMarkerTextSurvivesNormalization() {
        String sql = "SELECT $tag$ /* whaleAudit: C#m */ $tag$ FROM t";
        String normalized = SqlParser.normalizeForDialect(sql, DbType.postgresql);
        assertThat(normalized).contains("whaleAudit: C#m");
        assertThat(normalized).isEqualTo("SELECT ' /* whaleAudit: C#m */ ' FROM t");
    }

    /** 位置参数与 dollar-quote 混合时，两者都保持原义。 */
    @Test
    void positionalParameterAndDollarQuoteCoexist() {
        String sql = "SELECT $1, $tag$/* whaleAudit: C#m */$tag$ FROM t";
        assertThat(SqlParser.normalizeForDialect(sql, DbType.postgresql))
                .isEqualTo("SELECT $1, '/* whaleAudit: C#m */' FROM t");
    }

    /**
     * 外层 dollar tag 内部出现另一种 tag 文本时，内层不是新的字符串边界：
     * 整段仍是一个字面量，标记文本必须保留。
     */
    @Test
    void nestedDollarTagTextStaysInsideOuterLiteral() {
        String sql = "SELECT $outer$ a $inner$ /* whaleAudit: C#m */ $inner$ b $outer$ FROM t";
        String normalized = SqlParser.normalizeForDialect(sql, DbType.postgresql);
        assertThat(normalized)
                .as("内层 $inner$ 只是外层字面量的一部分")
                .contains("$inner$ /* whaleAudit: C#m */ $inner$");
        assertThat(normalized).contains("whaleAudit: C#m");
    }

    /**
     * 剥离器的存在前提：Druid 1.2.28 的参数化输出会保留注释（MySQL/PG/Oracle 三方言）。
     *
     * <p>这是第三方行为，不是本工具的实现；用测试把它固定住，Druid 再变时
     * 会立刻失败，而不是让「染色不改变指纹」在不声不响中断掉。</p>
     */
    @Test
    void druidParameterizedOutputKeepsMarkerForEveryDialect() {
        String marked = "SELECT id FROM t WHERE id = 1 " + MARKER;
        for (DbType dbType : Arrays.asList(DbType.mysql, DbType.postgresql, DbType.oracle)) {
            assertThat(ParameterizedOutputVisitorUtils.parameterize(marked, dbType))
                    .as("%s 参数化输出必须保留标记（Druid 1.2.28 行为）", dbType)
                    .contains("whaleAudit: com.x.OrderDao#findByUser");
        }
    }

    /** dollar-quote 内容里的单引号必须双写转义，否则改写后字面量提前闭合、标记丢失。 */
    @Test
    void dollarQuoteContentWithEmbeddedQuoteKeepsMarker() {
        String sql = "SELECT $q$it's /* whaleAudit: C#m */$q$ FROM t";
        assertThat(SqlParser.normalizeForDialect(sql, DbType.postgresql))
                .as("内嵌单引号双写后，标记仍在字面量内")
                .isEqualTo("SELECT 'it''s /* whaleAudit: C#m */' FROM t");
    }

    /**
     * 业务 SQL 恰好写了与我们完全相同的注释时也会被剥离。
     *
     * <p>这是刻意行为：该文本与工具注入的标记不可区分，而注释不参与 SQL 语义；
     * 保留它只会让「同一模板有时带标记、有时不带」产生两个指纹。若未来要区分来源，
     * 需要给标记加不可伪造的前缀，而不是放宽这里的匹配。</p>
     */
    @Test
    void stripsExactMarkerEvenWhenItWasNotWrittenByUs() {
        String sql = "SELECT 1 /* whaleAudit: com.x.OrderDao#findByUser */";
        assertThat(OwnMarkerStripper.strip(sql, DbType.mysql)).isEqualTo("SELECT 1 ");
    }

    /** 标准 SQL 词法（块注释不嵌套、无 # 注释、无反斜杠转义）；生产路径必须带 DbType。 */
    private static String stripStandard(String sql) {
        return OwnMarkerStripper.strip(sql, null);
    }
}
