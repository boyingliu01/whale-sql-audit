package io.github.boyingliu01.whaleaudit.sql;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.SQLUtils;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * dollar-quote 改写器单元测试（AC-008）：只改结构上的 dollar-quote，
 * 字符串/注释/位置参数/未闭合形态一律原样保留。
 */
class PgDollarQuoteRewriterTest {

    @Test
    void emptyAndNullUnchanged() {
        assertThat(PgDollarQuoteRewriter.rewrite(null)).isNull();
        assertThat(PgDollarQuoteRewriter.rewrite("")).isEmpty();
    }

    /**
     * 推进量必须严格大于当前位置：返回值不前进或倒退时一律按字符步进。
     *
     * <p>本改写器跑在<b>解析路径</b>上（每条 PG SQL 都过一遍）。主循环若拿到一个
     * 不前进的返回值就会原地打转，把请求线程挂死——这类缺陷不会报错，只会超时，
     * 因此必须在结构上挡住，而不是依赖被调方「保证」返回大于当前位置。</p>
     */
    @Test
    void advanceNeverStallsOrGoesBackwards() {
        assertThat(PgDollarQuoteRewriter.nextAdvance(5, 9)).isEqualTo(9);
        assertThat(PgDollarQuoteRewriter.nextAdvance(5, -1))
                .as("负数=普通字符，按字符步进")
                .isEqualTo(6);
        assertThat(PgDollarQuoteRewriter.nextAdvance(5, 5))
                .as("返回值不前进时必须步进，否则主循环原地打转")
                .isEqualTo(6);
        assertThat(PgDollarQuoteRewriter.nextAdvance(5, 3))
                .as("返回值倒退时必须步进，否则主循环往回走")
                .isEqualTo(6);
    }

    /**
     * 被调方的契约：{@code skipNonStructural} 对结构字符的返回值必须严格大于起点。
     *
     * <p>这是「推进守卫」所依赖的前提。把它钉成测试，是为了在契约漂移时
     * <b>先</b>看到失败，而不是等到线上某条 PG SQL 把解析线程挂死。</p>
     */
    @Test
    void skipNonStructuralNeverReturnsStalledPosition() {
        String[] inputs = {"-- c\nx", "/* c */x", "'str'x", "\"id\"x", "`id`x", "$$d$$x", "$tag$d$tag$x", "$1x"};
        for (String in : inputs) {
            int end = SqlLexicalSkipper.skipNonStructural(in, 0);
            assertThat(end == -1 || end > 0)
                    .as("skipNonStructural(\"%s\", 0) 必须前进或返回 -1，实际 %d", in, end)
                    .isTrue();
        }
    }

    @Test
    void untaggedDollarQuoteBecomesQuotedLiteral() {
        assertThat(PgDollarQuoteRewriter.rewrite("SELECT $$abc$$"))
                .isEqualTo("SELECT 'abc'");
    }

    @Test
    void taggedDollarQuoteBecomesQuotedLiteral() {
        assertThat(PgDollarQuoteRewriter.rewrite("SELECT $tag$abc$tag$"))
                .isEqualTo("SELECT 'abc'");
    }

    @Test
    void contentIsPreservedIncludingLeadingPercent() {
        assertThat(PgDollarQuoteRewriter.rewrite("SELECT * FROM t WHERE c LIKE $$%abc$$"))
                .isEqualTo("SELECT * FROM t WHERE c LIKE '%abc'");
    }

    @Test
    void innerSingleQuotesAreDoubled() {
        assertThat(PgDollarQuoteRewriter.rewrite("SELECT $$it's$$"))
                .isEqualTo("SELECT 'it''s'");
    }

    @Test
    void multipleOccurrencesAreAllRewritten() {
        assertThat(PgDollarQuoteRewriter.rewrite("SELECT $$a$$, $x$b$x$"))
                .isEqualTo("SELECT 'a', 'b'");
    }

    @Test
    void positionalParameterIsNotRewritten() {
        assertThat(PgDollarQuoteRewriter.rewrite("SELECT * FROM t WHERE id = $1"))
                .isEqualTo("SELECT * FROM t WHERE id = $1");
        assertThat(PgDollarQuoteRewriter.rewrite("SELECT * FROM t WHERE a = $1 AND b = $2"))
                .isEqualTo("SELECT * FROM t WHERE a = $1 AND b = $2");
    }

    @Test
    void tagMustStartWithLetterOrUnderscore() {
        // $1$ 不是合法 tag 起始 → 不是 dollar-quote，原样保留
        assertThat(PgDollarQuoteRewriter.rewrite("SELECT $1$abc$1$"))
                .isEqualTo("SELECT $1$abc$1$");
    }

    @Test
    void dollarQuoteInsideSingleQuotedStringIsUntouched() {
        assertThat(PgDollarQuoteRewriter.rewrite("SELECT '$$abc$$'"))
                .isEqualTo("SELECT '$$abc$$'");
    }

    @Test
    void dollarQuoteInsideDoubleQuotedIdentifierIsUntouched() {
        assertThat(PgDollarQuoteRewriter.rewrite("SELECT \"$$abc$$\" FROM t"))
                .isEqualTo("SELECT \"$$abc$$\" FROM t");
    }

    @Test
    void dollarQuoteInsideLineCommentIsUntouched() {
        assertThat(PgDollarQuoteRewriter.rewrite("SELECT 1 -- $$abc$$\nFROM t"))
                .isEqualTo("SELECT 1 -- $$abc$$\nFROM t");
    }

    @Test
    void dollarQuoteInsideBlockCommentIsUntouched() {
        assertThat(PgDollarQuoteRewriter.rewrite("SELECT 1 /* $$abc$$ */ FROM t"))
                .isEqualTo("SELECT 1 /* $$abc$$ */ FROM t");
    }

    @Test
    void unclosedDollarQuoteIsLeftForParserFallback() {
        assertThat(PgDollarQuoteRewriter.rewrite("SELECT $$abc"))
                .isEqualTo("SELECT $$abc");
        assertThat(PgDollarQuoteRewriter.rewrite("SELECT $tag$abc"))
                .isEqualTo("SELECT $tag$abc");
    }

    @Test
    void escapedQuoteInsideSingleQuotedStringDoesNotStartDollarQuote() {
        assertThat(PgDollarQuoteRewriter.rewrite("SELECT 'it\\'s $$abc$$'"))
                .isEqualTo("SELECT 'it\\'s $$abc$$'");
    }

    @Test
    void textWithoutDollarQuoteIsReturnedAsIs() {
        String sql = "SELECT * FROM t WHERE a = 1 AND b = 'x'";
        assertThat(PgDollarQuoteRewriter.rewrite(sql)).isSameAs(sql);
    }

    @Test
    void normalizeForDialectOnlyRewritesPostgresql() {
        String sql = "SELECT * FROM t WHERE c LIKE $$%abc$$";
        assertThat(SqlParser.normalizeForDialect(sql, DbType.postgresql))
                .isEqualTo("SELECT * FROM t WHERE c LIKE '%abc'");
        assertThat(SqlParser.normalizeForDialect(sql, DbType.mysql)).isEqualTo(sql);
        assertThat(SqlParser.normalizeForDialect(sql, DbType.oracle)).isEqualTo(sql);
        // 既有 E-string 形态不得被改写（反斜杠转义引号是合法 PG 字面量）
        assertThat(SqlParser.normalizeForDialect("SELECT E'it\\'s'", DbType.postgresql))
                .isEqualTo("SELECT E'it\\'s'");
    }

    @Test
    void parseSeesNormalizedDollarQuoteForPostgresql() throws Exception {
        SqlParser.ParseResult pr = SqlParser.parse(
                "SELECT * FROM t WHERE c LIKE $$%abc$$", DbType.postgresql);
        assertThat(pr.isRecovered()).isFalse();
        assertThat(pr.getStatements()).hasSize(1);
        assertThat(SQLUtils.toSQLString(pr.getStatements().get(0), DbType.postgresql))
                .contains("'%abc'");
    }

    /**
     * dollar-quote 体内的分号留在字面量里，不变成语句分隔符。
     *
     * <p>不做归一化时 Druid 解析 {@code $$a;b$$} 直接失败（实测
     * {@code ParserException: not supported.pos}）。归一化后它是单引号字面量，
     * 解析得到<b>一条</b>语句——这条用例把「体内分号」钉在单语句一侧，
     * 否则采集侧会把它误判成多语句而跳过。</p>
     */
    @Test
    void semicolonInsideDollarQuoteStaysInsideTheLiteral() {
        assertThat(PgDollarQuoteRewriter.rewrite("SELECT id FROM t WHERE name = $$a;b$$"))
                .isEqualTo("SELECT id FROM t WHERE name = 'a;b'");
    }

    @Test
    void semicolonInsideDollarQuoteIsNotTreatedAsMultipleStatements() throws Exception {
        SqlParser.ParseResult pr = SqlParser.parse(
                "SELECT id FROM t WHERE name = $$a;b$$", DbType.postgresql);

        assertThat(pr.isRecovered()).as("归一化后应直接解析成功").isFalse();
        assertThat(pr.getStatements()).as("体内分号不得把一条语句拆成两条").hasSize(1);
    }

    /**
     * 压力形态：超长 SQL + 密集特殊字符 + 大量 dollar-quote，必须终止且语义不漂移。
     *
     * <p>改写器是逐字符扫描的自研词法器，理论上存在「扫描指针不前进」的缺陷面。
     * 常规用例都是短串，看不出这种缺陷；本用例用 200 段拼接体把扫描路径拉长，
     * 再断言三件事：① 一定返回（不抛异常、不死循环）；② 段数一一对应
     * （每一段都被改写成单引号字面量，没有漏改写）；③ 改写后仍能解析成一条语句。</p>
     *
     * <p><b>为什么用带 tag 的 {@code $sN$…$sN$} 而不是 {@code $$…$$}</b>：
     * 无 tag 的 {@code $$} 遇下一个 {@code $$} 即闭合（见
     * {@link #untaggedDollarQuoteEndsAtFirstClosingMarker}），段内嵌套 {@code $$} 会让
     * 闭合点落在段内，段落边界随之错位。带 tag 的写法才有确定的段边界。</p>
     */
    @Test
    void longDenseInputTerminatesAndKeepsSegmentCount() throws Exception {
        StringBuilder sb = new StringBuilder("SELECT ");
        int segments = 200;
        for (int i = 0; i < segments; i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append("$s").append(i).append("$seg").append(i)
                    .append("; it's % \\ -- /* x").append(i).append("$s").append(i).append("$");
        }
        sb.append(" FROM t");
        String sql = sb.toString();

        String rewritten = PgDollarQuoteRewriter.rewrite(sql);

        assertThat(rewritten).isNotNull();
        assertThat(rewritten).as("每一段都应被改写成单引号字面量")
                .doesNotContain("$s0$");
        assertThat(rewritten.split("'seg", -1)).as("改写后的段数应与输入段数一一对应")
                .hasSize(segments + 1);
        SqlParser.ParseResult pr = SqlParser.parse(rewritten, DbType.postgresql);
        assertThat(pr.isRecovered()).as("改写结果应可直接解析").isFalse();
        assertThat(pr.getStatements()).hasSize(1);
    }

    /**
     * 无 tag 的 {@code $$} 遇下一个 {@code $$} 即闭合（PG 语义）。
     *
     * <p>这条语义决定了「段边界在哪」：{@code $$a$$b$$} 是「字面量 a」+「文本 b」+
     * 「<b>未闭合</b>的 {@code $$}」，不是「字面量 a」+「字面量 b」。末尾那个 {@code $$}
     * 因为没有配对的闭合标记，按「未闭合原样保留」的既定口径留给解析器兜底
     * （见 {@link #unclosedDollarQuoteIsLeftForParserFallback}）——改写器不替它猜闭合点。</p>
     */
    @Test
    void untaggedDollarQuoteEndsAtFirstClosingMarker() {
        assertThat(PgDollarQuoteRewriter.rewrite("SELECT $$a$$b$$"))
                .isEqualTo("SELECT 'a'b$$");
    }

    // ---- 归一化链路：dollar-quote 改写后再剥离自有染色标记 ----

    /*
     * 以下用例走 SqlParser.normalizeForDialect（改写 + 剥离的完整链路），因此放在
     * 改写器测试里：改写边界一旦出错，会先在这里以「标记丢失」的形式失败；
     * 剥离器本身的方言词法由 OwnMarkerStripperTest 覆盖。
     */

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

    /** dollar-quote 内容里的单引号必须双写转义，否则改写后字面量提前闭合、标记丢失。 */
    @Test
    void dollarQuoteContentWithEmbeddedQuoteKeepsMarker() {
        String sql = "SELECT $q$it's /* whaleAudit: C#m */$q$ FROM t";
        assertThat(SqlParser.normalizeForDialect(sql, DbType.postgresql))
                .as("内嵌单引号双写后，标记仍在字面量内")
                .isEqualTo("SELECT 'it''s /* whaleAudit: C#m */' FROM t");
    }

    /**
     * dollar-quote 内容含反斜杠时，PG 标准语义下反斜杠是普通字符；这里只锁定
     * 「标记不会被当作注释剥离」。该形态改写后 Druid 可能解析失败，但染色前后
     * 都走同一条 fail-open 路径，不产生指纹漂移。
     */
    @Test
    void dollarQuoteContentWithBackslashKeepsMarker() {
        String sql = "SELECT $q$a\\' /* whaleAudit: C#m */$q$ FROM t";
        assertThat(SqlParser.normalizeForDialect(sql, DbType.postgresql))
                .as("反斜杠形态下的标记仍在字面量内，不被剥离")
                .contains("whaleAudit: C#m");
    }
}
