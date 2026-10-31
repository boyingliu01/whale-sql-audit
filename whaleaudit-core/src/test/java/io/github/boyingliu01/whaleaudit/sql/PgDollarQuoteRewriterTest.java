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
}
