package io.github.boyingliu01.whaleaudit.sql;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link SqlLexicalSkipper} 单元测试：注释 / 引号串 / dollar-quote 的词法跳过。
 *
 * <h3>为什么单独测</h3>
 * <p>本类承担「哪些区间不参与结构判定」的词法知识。它一旦跳过范围算错，
 * 后果不是「少判一条规则」，而是<b>在字符串字面量里误判关键字</b>（如把
 * {@code 'RETURNING x'} 当成 RETURNING 子句剥离）。这类错误在端到端用例里
 * 很难被看见，因此逐个形态钉死。</p>
 */
class SqlLexicalSkipperTest {

    // ---------- isCommentStart ----------

    @Test
    void commentStartDetectsLineAndBlockComments() {
        assertThat(SqlLexicalSkipper.isCommentStart("-- x", 0)).isTrue();
        assertThat(SqlLexicalSkipper.isCommentStart("/* x */", 0)).isTrue();
        assertThat(SqlLexicalSkipper.isCommentStart("SELECT 1", 0)).isFalse();
    }

    @Test
    void commentStartRejectsQuotesAndDollar() {
        assertThat(SqlLexicalSkipper.isCommentStart("'x'", 0)).isFalse();
        assertThat(SqlLexicalSkipper.isCommentStart("\"x\"", 0)).isFalse();
        assertThat(SqlLexicalSkipper.isCommentStart("`x`", 0)).isFalse();
        assertThat(SqlLexicalSkipper.isCommentStart("$$x$$", 0)).isFalse();
    }

    @Test
    void commentStartRejectsSingleHyphenAndSlash() {
        assertThat(SqlLexicalSkipper.isCommentStart("- x", 0)).isFalse();
        assertThat(SqlLexicalSkipper.isCommentStart("/ x", 0)).isFalse();
    }

    // ---------- skipNonStructural ----------

    @Test
    void skipsLineCommentToLineEnd() {
        // 行注释跳到换行符之前（换行符留给主循环步进）
        assertThat(SqlLexicalSkipper.skipNonStructural("-- abc\nSELECT", 0)).isEqualTo(6);
    }

    @Test
    void skipsBlockComment() {
        assertThat(SqlLexicalSkipper.skipNonStructural("/* abc */SELECT", 0)).isEqualTo(9);
    }

    @Test
    void skipsNestedBlockComment() {
        // PG 支持嵌套块注释：不计深度会在首个闭合符提前结束
        String sql = "/* a /* b */ c */SELECT";
        assertThat(SqlLexicalSkipper.skipNonStructural(sql, 0)).isEqualTo(17);
    }

    @Test
    void skipsQuotedStringWithDoubledQuote() {
        assertThat(SqlLexicalSkipper.skipNonStructural("'a''b'X", 0)).isEqualTo(6);
    }

    @Test
    void skipsQuotedStringWithBackslashEscape() {
        assertThat(SqlLexicalSkipper.skipNonStructural("'a\\'b'X", 0)).isEqualTo(6);
    }

    @Test
    void skipsDollarQuotedBlock() {
        assertThat(SqlLexicalSkipper.skipNonStructural("$$abc$$X", 0)).isEqualTo(7);
    }

    @Test
    void skipsTaggedDollarQuotedBlock() {
        assertThat(SqlLexicalSkipper.skipNonStructural("$tag$abc$tag$X", 0)).isEqualTo(13);
    }

    @Test
    void dollarSignPlaceholderIsNotDollarQuote() {
        // $1 是 JDBC 占位符，不是 dollar-quote 起始
        assertThat(SqlLexicalSkipper.skipNonStructural("$1 ", 0)).isEqualTo(1);
    }

    @Test
    void dollarTagMayNotStartWithDigit() {
        // PG 的 dollar-quote tag 形似标识符，不能以数字开头：$1$ 不是 dollar-quote
        assertThat(SqlLexicalSkipper.skipNonStructural("$1$2", 0)).isEqualTo(1);
        // tag 可以含数字（但首字符仍须是字母/下划线）
        assertThat(SqlLexicalSkipper.skipNonStructural("$tag1$abc$tag1$X", 0)).isEqualTo(15);
    }

    @Test
    void unclosedConstructSkipsToEnd() {
        assertThat(SqlLexicalSkipper.skipNonStructural("/* unclosed", 0)).isEqualTo(11);
        assertThat(SqlLexicalSkipper.skipNonStructural("'unclosed", 0)).isEqualTo(9);
    }

    @Test
    void plainCharacterIsNotSkippable() {
        assertThat(SqlLexicalSkipper.skipNonStructural("SELECT", 0)).isEqualTo(-1);
    }

    // ---------- hasNonWhitespaceAfter / hasMoreStatementsAfter ----------

    @Test
    void hasNonWhitespaceAfterDetectsContent() {
        assertThat(SqlLexicalSkipper.hasNonWhitespaceAfter("SELECT 1", 7)).isTrue();
        assertThat(SqlLexicalSkipper.hasNonWhitespaceAfter("SELECT 1", 8)).isFalse();
    }

    @Test
    void hasMoreStatementsAfterDetectsTrailingStatement() {
        assertThat(SqlLexicalSkipper.hasMoreStatementsAfter("SELECT 1; SELECT 2", 0)).isTrue();
        assertThat(SqlLexicalSkipper.hasMoreStatementsAfter("SELECT 1;   ", 0)).isFalse();
        assertThat(SqlLexicalSkipper.hasMoreStatementsAfter("SELECT 1", 0)).isFalse();
    }
}
