package io.github.boyingliu01.whaleaudit.sql;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ReturningStripper 单元测试：顶层 RETURNING 识别 + 保守守卫（issue #12）。
 */
class ReturningStripperTest {

    @Test
    void stripsTopLevelReturning() {
        assertThat(ReturningStripper.stripTopLevelReturning(
                "DELETE FROM \"public\".\"Interview\" WHERE (\"id\" = ? AND 1=1) RETURNING \"id\", \"userId\""))
                .isEqualTo("DELETE FROM \"public\".\"Interview\" WHERE (\"id\" = ? AND 1=1)");
    }

    @Test
    void stripsLowercaseReturningWithTrailingWhitespace() {
        assertThat(ReturningStripper.stripTopLevelReturning("DELETE FROM t WHERE id = ? returning id   "))
                .isEqualTo("DELETE FROM t WHERE id = ?");
    }

    @Test
    void returnsNullWhenNoReturning() {
        assertThat(ReturningStripper.stripTopLevelReturning("DELETE FROM t WHERE id = ?")).isNull();
        assertThat(ReturningStripper.stripTopLevelReturning("SELECT * FROM t")).isNull();
    }

    @Test
    void doesNotStripReturningInsideSubquery() {
        // 括号深度 > 0：子查询内的 RETURNING 不剥（只剥顶层）
        assertThat(ReturningStripper.stripTopLevelReturning(
                "SELECT * FROM (DELETE FROM t RETURNING id) sub")).isNull();
    }

    @Test
    void doesNotStripReturningInsideStringLiteral() {
        assertThat(ReturningStripper.stripTopLevelReturning(
                "DELETE FROM t WHERE note = 'x RETURNING y'")).isNull();
    }

    @Test
    void doesNotStripReturningInsideQuotedIdentifier() {
        assertThat(ReturningStripper.stripTopLevelReturning(
                "DELETE FROM t WHERE \"returningCol\" = 1")).isNull();
    }

    @Test
    void doesNotStripReturningInsideLineComment() {
        assertThat(ReturningStripper.stripTopLevelReturning(
                "DELETE FROM t WHERE id = ? -- RETURNING id\n")).isNull();
    }

    @Test
    void doesNotStripReturningInsideBlockComment() {
        assertThat(ReturningStripper.stripTopLevelReturning(
                "DELETE FROM t /* RETURNING id */ WHERE id = ?")).isNull();
    }

    @Test
    void doesNotStripReturningInsideDollarQuotedBody() {
        assertThat(ReturningStripper.stripTopLevelReturning(
                "SELECT $$ RETURNING x $$ FROM t")).isNull();
        assertThat(ReturningStripper.stripTopLevelReturning(
                "SELECT $tag$ RETURNING x $tag$ FROM t")).isNull();
    }

    @Test
    void bailsOutOnMultiStatement() {
        // 保守守卫：RETURNING 之后还挂着第二条款语句，截断会丢语句，放弃恢复
        assertThat(ReturningStripper.stripTopLevelReturning(
                "DELETE FROM a RETURNING id; DELETE FROM b RETURNING id")).isNull();
        // 分号出现在 RETURNING 之前同样放弃
        assertThat(ReturningStripper.stripTopLevelReturning(
                "DELETE FROM a; DELETE FROM b RETURNING id")).isNull();
    }

    @Test
    void toleratesTrailingSemicolon() {
        // 单语句尾部终止分号：正常剥离（分号后无内容）
        assertThat(ReturningStripper.stripTopLevelReturning(
                "DELETE FROM t WHERE id = ? RETURNING id;"))
                .isEqualTo("DELETE FROM t WHERE id = ?");
    }

    @Test
    void wordBoundaryNotMatchedMidIdentifier() {
        // returningCol / my_returning 都不是 RETURNING 关键字
        assertThat(ReturningStripper.stripTopLevelReturning(
                "DELETE FROM t WHERE returningCol = 1")).isNull();
        assertThat(ReturningStripper.stripTopLevelReturning(
                "DELETE FROM t WHERE my_returning = 1")).isNull();
    }

    @Test
    void doesNotStripReturningInsideNestedBlockComment() {
        // PG 支持嵌套块注释：RETURNING 在嵌套注释内；不计深度会误剥 → WH001 假阳性；修复后返回 null
        assertThat(ReturningStripper.stripTopLevelReturning(
                "DELETE FROM t /* outer /* inner */ RETURNING x */ WHERE id = ?")).isNull();
    }

    @Test
    void doesNotStripReturningInsideBackslashEscapedString() {
        // 反斜杠转义：E'a\' RETURNING x' 整段是字符串，RETURNING 在串内 → 不剥
        assertThat(ReturningStripper.stripTopLevelReturning(
                "UPDATE t SET note = E'a\\' RETURNING x' WHERE id = 1")).isNull();
    }

    @Test
    void doesNotStripReturningInsideBacktickIdentifier() {
        // 反引号标识符内的 RETURNING 字样（MySQL 风格）→ 不剥
        assertThat(ReturningStripper.stripTopLevelReturning(
                "DELETE FROM t WHERE `returning_col` = 1")).isNull();
    }

    @Test
    void stripsReturningPastJdbcDollarParam() {
        // $1 非 dollar-quote（$ 后接数字），正常步进；其后顶层 RETURNING 仍剥（dialog-survey 常见形态）
        assertThat(ReturningStripper.stripTopLevelReturning(
                "DELETE FROM t WHERE x = $1 RETURNING id"))
                .isEqualTo("DELETE FROM t WHERE x = $1");
    }

    @Test
    void nullAndEmptySafe() {
        assertThat(ReturningStripper.stripTopLevelReturning(null)).isNull();
        assertThat(ReturningStripper.stripTopLevelReturning("")).isNull();
    }

    // ------------------------------------------------------------------
    // issue #29：反斜杠的转义语义取决于字面量前缀，而非全局假设
    // ------------------------------------------------------------------

    @Test
    void plainLiteralWithTrailingBackslashIsNotEscapeInPg() {
        // standard_conforming_strings=on（PG 9.1+ 默认）：'a\' 是值为 a\ 的字符串，
        // 其后的 RETURNING 在顶层，必须被剥掉。此前被当成未闭合串，整句原样返回（漏剥）。
        assertThat(ReturningStripper.stripTopLevelReturning(
                "UPDATE t SET note = 'a\\' WHERE id = 1 RETURNING id"))
                .isEqualTo("UPDATE t SET note = 'a\\' WHERE id = 1");
    }

    @Test
    void escapeStringKeepsBackslashMeaning() {
        // E'...' 里反斜杠确实转义：E'a\' RETURNING x' 是一个字符串，
        // 其中的 RETURNING 不是关键字，不得剥离。
        assertThat(ReturningStripper.stripTopLevelReturning(
                "UPDATE t SET note = E'a\\' RETURNING x' WHERE id = 1"))
                .isNull();
    }

    @Test
    void escapedQuoteInsideEscapeStringStillTerminatesCorrectly() {
        // E''' 是「一个单引号」，串在第二个 ' 处结束，顶层 RETURNING 应被剥掉。
        assertThat(ReturningStripper.stripTopLevelReturning(
                "UPDATE t SET note = E'\\'' WHERE id = 1 RETURNING id"))
                .isEqualTo("UPDATE t SET note = E'\\'' WHERE id = 1");
    }

    @Test
    void ePrefixedIdentifierIsNotEscapePrefix() {
        // name'e' 是别名后接字面量，不是 E 串；其中的 \ 按普通字符处理。
        assertThat(ReturningStripper.stripTopLevelReturning(
                "UPDATE t AS name SET note = 'a\\' WHERE id = 1 RETURNING id"))
                .isEqualTo("UPDATE t AS name SET note = 'a\\' WHERE id = 1");
    }
}
