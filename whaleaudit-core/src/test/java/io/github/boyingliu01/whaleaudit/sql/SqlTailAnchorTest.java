package io.github.boyingliu01.whaleaudit.sql;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link SqlTailAnchor} 单元测试：尾部锚点的插入位置与「尾部是否只有装饰」判定。
 *
 * <h3>为什么要有独立测试</h3>
 * <p>锚点规则同时牵动两件事：标记插在哪（{@link SqlTailAnchor#anchorIndex}），
 * 以及「已染色」如何判定（{@link SqlTailAnchor#isTailOnly}）。后者决定幂等，
 * 一旦把「标记后面还有代码」误判成「只有装饰」，业务 SQL 里恰好带了同名注释的
 * 形态就会被误判为已染色而漏染。这类判定必须逐形态钉死，不能只靠端到端用例
 * 间接覆盖。</p>
 */
class SqlTailAnchorTest {

    // ---------- anchorIndex ----------

    @Test
    void noDecorationAnchorsAtEnd() {
        String sql = "SELECT id FROM orders";
        assertThat(SqlTailAnchor.anchorIndex(sql)).isEqualTo(sql.length());
    }

    @Test
    void trailingSemicolonAnchorsBeforeIt() {
        String sql = "SELECT id FROM orders;";
        assertThat(SqlTailAnchor.anchorIndex(sql)).isEqualTo(sql.indexOf(';'));
    }

    @Test
    void trailingSpacesAfterSemicolonAnchorsBeforeIt() {
        String sql = "SELECT id FROM orders ;  ";
        assertThat(SqlTailAnchor.anchorIndex(sql)).isEqualTo(sql.indexOf(';'));
    }

    @Test
    void trailingLineCommentAnchorsBeforeIt() {
        String sql = "SELECT id FROM orders -- note";
        assertThat(SqlTailAnchor.anchorIndex(sql)).isEqualTo(sql.indexOf("--"));
    }

    @Test
    void trailingBlockCommentAnchorsBeforeIt() {
        String sql = "SELECT id FROM orders /* c */";
        assertThat(SqlTailAnchor.anchorIndex(sql)).isEqualTo(sql.indexOf("/*"));
    }

    @Test
    void semicolonThenBlockCommentAnchorsBeforeSemicolon() {
        // 分号是「有效末尾」，优先于尾部注释
        String sql = "SELECT id FROM orders; /* c */";
        assertThat(SqlTailAnchor.anchorIndex(sql)).isEqualTo(sql.indexOf(';'));
    }

    @Test
    void semicolonInsideStringLiteralIsNotASeparator() {
        String sql = "SELECT ';' FROM orders";
        assertThat(SqlTailAnchor.anchorIndex(sql)).isEqualTo(sql.length());
    }

    @Test
    void semicolonInsideBlockCommentIsNotASeparator() {
        String sql = "SELECT id FROM orders /* ; */";
        assertThat(SqlTailAnchor.anchorIndex(sql)).isEqualTo(sql.indexOf("/*"));
    }

    @Test
    void semicolonInsideLineCommentIsNotASeparator() {
        String sql = "SELECT id FROM orders -- ;";
        assertThat(SqlTailAnchor.anchorIndex(sql)).isEqualTo(sql.indexOf("--"));
    }

    @Test
    void emptySqlAnchorsAtZero() {
        assertThat(SqlTailAnchor.anchorIndex("")).isZero();
    }

    @Test
    void whitespaceOnlySqlAnchorsAtEnd() {
        String sql = "   ";
        assertThat(SqlTailAnchor.anchorIndex(sql)).isEqualTo(sql.length());
    }

    // ---------- isTailOnly ----------

    @Test
    void tailOnlyAcceptsWhitespaceCommentsAndSemicolons() {
        assertThat(SqlTailAnchor.isTailOnly("  ", 0)).isTrue();
        assertThat(SqlTailAnchor.isTailOnly(";", 0)).isTrue();
        assertThat(SqlTailAnchor.isTailOnly(" /* c */ ", 0)).isTrue();
        assertThat(SqlTailAnchor.isTailOnly("; /* c */ -- x", 0)).isTrue();
    }

    @Test
    void tailOnlyRejectsCodeAfterFrom() {
        assertThat(SqlTailAnchor.isTailOnly("SELECT 1", 0)).isFalse();
        assertThat(SqlTailAnchor.isTailOnly("/* c */ SELECT 1", 0)).isFalse();
    }

    @Test
    void tailOnlyRejectsStringLiteralAfterFrom() {
        // 字符串字面量是代码：其后还有「数据」，不能算「只有装饰」
        assertThat(SqlTailAnchor.isTailOnly("'x'", 0)).isFalse();
    }

    @Test
    void tailOnlyAcceptsFromAtEnd() {
        assertThat(SqlTailAnchor.isTailOnly("SELECT 1", 8)).isTrue();
    }
}
