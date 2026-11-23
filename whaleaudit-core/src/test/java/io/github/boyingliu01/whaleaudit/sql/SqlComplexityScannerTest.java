package io.github.boyingliu01.whaleaudit.sql;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link SqlComplexityScanner} 的边界测试（D-07 / issue #50）。
 *
 * <p>核心断言：Phase C 的 D-07 复现样本（{@code SELECT … WHERE id = 1 OR id = 2 …}，
 * 20,000 个 {@code OR}）必须被判定超限——否则该缺陷的修复没有证据。反面断言同样重要：
 * 合规写法（字面量/注释里含 {@code OR}、大 {@code IN} 列表）不得被误判，否则阈值会
 * 让审计对正常业务 SQL 静默失效。</p>
 */
class SqlComplexityScannerTest {

    private static final int MAX_BYTES = 256 * 1024;
    private static final int MAX_TERMS = 10000;
    private static final int MAX_DEPTH = 200;

    /** 复刻 Phase C d-07 探针：20,000 个 OR 项的 WHERE 链。 */
    private static String manyOrTerms(int terms) {
        StringBuilder sb = new StringBuilder("select id from t where id = 0");
        for (int i = 1; i <= terms; i++) {
            sb.append(" or id = ").append(i);
        }
        return sb.toString();
    }

    @Test
    @DisplayName("D-07 复现样本（20,000 个 OR）在仅开项数闸时判项数超限")
    void d07ReproSampleIsOversize() {
        String sql = manyOrTerms(20000);

        assertThat(SqlComplexityScanner.check(sql, 0, MAX_TERMS, 0))
                .as("D-07 的 2 万项 OR 样本必须被项数闸拦截（否则修复无证据）")
                .isEqualTo(SqlComplexityScanner.Reason.BOOLEAN_TERMS);
    }

    @Test
    @DisplayName("默认三闸全开时，D-07 样本由字节闸先命中（两闸互为兜底）")
    void d07ReproSampleCaughtByBytesByDefault() {
        String sql = manyOrTerms(20000);

        assertThat(sql.length()).as("样本字符数应超过 256KiB 阈值").isGreaterThan(MAX_BYTES);
        assertThat(SqlComplexityScanner.check(sql, MAX_BYTES, MAX_TERMS, MAX_DEPTH))
                .as("字节闸在前，先返回 BYTES；项数闸独立时同样命中（见上一用例）")
                .isEqualTo(SqlComplexityScanner.Reason.BYTES);
    }

    @Test
    @DisplayName("项数边界：恰好 10,000 个 OR 放行，10,001 个判超限")
    void booleanTermBoundaryIsInclusive() {
        assertThat(SqlComplexityScanner.check(manyOrTerms(MAX_TERMS), 0, MAX_TERMS, 0))
                .as("恰好等于上限不应超限").isNull();
        assertThat(SqlComplexityScanner.check(manyOrTerms(MAX_TERMS + 1), 0, MAX_TERMS, 0))
                .as("超过上限一个即判超限").isEqualTo(SqlComplexityScanner.Reason.BOOLEAN_TERMS);
    }

    @Test
    @DisplayName("AND 链同样计数（Druid 对 AND 也逐项递归）")
    void andChainIsCounted() {
        StringBuilder sb = new StringBuilder("select id from t where id = 0");
        for (int i = 1; i <= 50; i++) {
            sb.append(" and id = ").append(i);
        }

        assertThat(SqlComplexityScanner.check(sb.toString(), 0, 40, 0))
                .isEqualTo(SqlComplexityScanner.Reason.BOOLEAN_TERMS);
    }

    @Test
    @DisplayName("IN 列表项数计入布尔项；刚好不超限时放行")
    void inListItemsAreCounted() {
        String sql = "select id from t where id in (" + numbers(30) + ")";

        assertThat(SqlComplexityScanner.check(sql, 0, 40, 0)).isNull();
        assertThat(SqlComplexityScanner.check(sql, 0, 10, 0))
                .isEqualTo(SqlComplexityScanner.Reason.BOOLEAN_TERMS);
    }

    @Test
    @DisplayName("字面量/注释/引号标识符里的 OR 与括号不计入（防误判合规 SQL）")
    void lexicalNoiseIsIgnored() {
        String sql = "select id from t where remark = 'a OR b OR c ((((( ' "
                + "and name = \"x OR y\" /* OR OR OR (( */ -- OR OR\n"
                + "and note = 'it''s OR'";

        // 串外 AND 连接词共 2 个（字面量与注释里的 OR 一律不计）
        assertThat(SqlComplexityScanner.check(sql, 0, 2, 2)).as(sql).isNull();
        assertThat(SqlComplexityScanner.check(sql, 0, 1, 2))
                .as("串内留下任意一条 OR/括号未被跳过，阈值 1 就会判超限").isEqualTo(SqlComplexityScanner.Reason.BOOLEAN_TERMS);
        assertThat(SqlComplexityScanner.check(sql, 0, 0, 2))
                .as("阈值 0 = 不限项数，应恒放行（只校验括号深度）").isNull();
    }

    @Test
    @DisplayName("PG dollar-quote 内的 OR/括号不计入")
    void dollarQuotedBodyIsIgnored() {
        String sql = "select $tag$ OR OR (((( $tag$ as body from t where id = 1";

        assertThat(SqlComplexityScanner.check(sql, 0, 1, 2)).isNull();
    }

    @Test
    @DisplayName("JDBC 位置参数 $1 不被当作 dollar-quote 起始")
    void jdbcPlaceholderIsNotDollarQuote() {
        // 两条 OR 连接词：阈值 1 判超限、阈值 2 放行（连接词数 = OR 个数，判超限取 >）
        assertThat(SqlComplexityScanner.check("select id from t where a = $1 or b = $1 or c = $1", 0, 1, 5))
                .as("$1 按普通字符处理，两条 OR 连接词超 1 上限").isEqualTo(SqlComplexityScanner.Reason.BOOLEAN_TERMS);
        assertThat(SqlComplexityScanner.check("select id from t where a = $1 or b = $1 or c = $1", 0, 2, 5)).isNull();
        // $1$ 不是引用起点（PG 的 tag 不能以数字开头，$1 是 JDBC 参数）：其后文本照常参与结构判定，
        // 串内的 OR 因此会被计入 —— 宁可多算，不可漏算；真正的引用体见 dollarQuotedBodyIsIgnored
        assertThat(SqlComplexityScanner.check("select $1$ OR OR $1$ from t where id = 1", 0, 1, 5))
                .as("$1$ 不是引用体，串内 OR 照常计数").isEqualTo(SqlComplexityScanner.Reason.BOOLEAN_TERMS);
    }

    @Test
    @DisplayName("括号深度边界：恰好 200 层放行，201 层判超限")
    void parenDepthBoundary() {
        assertThat(SqlComplexityScanner.check(parens(MAX_DEPTH), 0, 0, MAX_DEPTH)).isNull();
        assertThat(SqlComplexityScanner.check(parens(MAX_DEPTH + 1), 0, 0, MAX_DEPTH))
                .isEqualTo(SqlComplexityScanner.Reason.PAREN_DEPTH);
    }

    @Test
    @DisplayName("未闭合引号/注释/美元引用 → 词法不确定判超限（fail-closed 判定）")
    void unterminatedLexicalStateIsOversize() {
        assertThat(SqlComplexityScanner.check("select id from t where a = 'abc", 0, 10, 0))
                .isEqualTo(SqlComplexityScanner.Reason.PAREN_DEPTH);
        assertThat(SqlComplexityScanner.check("select id from t /* abc", 0, 10, 0))
                .isEqualTo(SqlComplexityScanner.Reason.PAREN_DEPTH);
        assertThat(SqlComplexityScanner.check("select $$abc", 0, 10, 0))
                .isEqualTo(SqlComplexityScanner.Reason.PAREN_DEPTH);
    }

    @Test
    @DisplayName("闭合到达串尾的注释/引号是合法输入，不判超限")
    void closedTrailingLexicalStateIsNotOversize() {
        assertThat(SqlComplexityScanner.check("-- only comment", 0, 10, 0)).isNull();
        assertThat(SqlComplexityScanner.check("select 1 /* c */", 0, 10, 0)).isNull();
        assertThat(SqlComplexityScanner.check("select 'abc'", 0, 10, 0)).isNull();
        assertThat(SqlComplexityScanner.check("select $$abc$$", 0, 10, 0)).isNull();
    }

    @Test
    @DisplayName("字节边界：UTF-8 多字节字符按真实编码长度计")
    void utf8BytesAreCounted() {
        String twoByte = repeat('\u00e9', 10);      // é：2 字节
        String threeByte = repeat('\u4e2d', 10);    // 中：3 字节

        assertThat(SqlComplexityScanner.check(twoByte, 20, 0, 0)).isNull();
        assertThat(SqlComplexityScanner.check(twoByte, 19, 0, 0))
                .isEqualTo(SqlComplexityScanner.Reason.BYTES);
        assertThat(SqlComplexityScanner.check(threeByte, 30, 0, 0)).isNull();
        assertThat(SqlComplexityScanner.check(threeByte, 29, 0, 0))
                .isEqualTo(SqlComplexityScanner.Reason.BYTES);
    }

    @Test
    @DisplayName("所有维度关闭（<=0）时恒放行，且不做词法扫描")
    void allLimitsDisabled() {
        assertThat(SqlComplexityScanner.check(manyOrTerms(50000), 0, 0, 0)).isNull();
    }

    @Test
    @DisplayName("null 输入判超限（fail-closed 防御）")
    void nullIsOversize() {
        assertThat(SqlComplexityScanner.check(null, MAX_BYTES, MAX_TERMS, MAX_DEPTH))
                .isEqualTo(SqlComplexityScanner.Reason.BYTES);
    }

    @Test
    @DisplayName("UPDATE 的 SET 列表逗号不计布尔项，WHERE 区的 OR 才计")
    void updateSetListIsNotCounted() {
        String sql = "update t set a = 1, b = 2, c = 3 where id = 1 or id = 2";

        assertThat(SqlComplexityScanner.check(sql, 0, 1, 0))
                .as("SET 列表 2 个逗号不应计入；WHERE 区只有 1 个 OR 连接词").isNull();
        assertThat(SqlComplexityScanner.check(sql, 0, 0, 0)).isNull();
        // SET 列表 2 个逗号仍不计；WHERE 区 2 个 OR 连接词超 1 上限
        assertThat(SqlComplexityScanner.check(
                "update t set a = 1, b = 2 where id = 1 or id = 2 or id = 3", 0, 1, 0))
                .as("WHERE 区 2 个 OR 连接词超 1 上限；SET 逗号不计").isEqualTo(SqlComplexityScanner.Reason.BOOLEAN_TERMS);
    }

    @Test
    @DisplayName("WHERE 之后的 GROUP BY/ORDER BY 逗号不计入布尔项")
    void groupByCommasOutsideRegion() {
        String sql = "select a, b from t where id = 1 group by a, b, c order by a, b, c";

        assertThat(SqlComplexityScanner.check(sql, 0, 2, 0))
                .as("WHERE 区域内的 OR 只有 1 项，GROUP/ORDER 的逗号不应计入").isNull();
    }

    @Test
    @DisplayName("现有合法 JOIN / IN 写法不被误判（阈值对真实 SQL 无回归）")
    void realisticStatementsAreNotOversize() {
        String join = "select a.id, b.name, c.code from t_a a "
                + "left join t_b b on b.a_id = a.id left join t_c c on c.b_id = b.id "
                + "where a.state in (1, 2, 3, 4, 5) and (b.name like '%x%' or c.code is null) "
                + "group by a.id, b.name, c.code order by a.id limit 100";
        String insert = "insert into t (a, b, c) values (1, 2, 3), (4, 5, 6), (7, 8, 9)";
        String update = "update t set a = 1, b = 2, c = 3 where id in (1, 2, 3, 4, 5, 6, 7, 8) and state = 'X'";

        assertThat(SqlComplexityScanner.check(join, 1024, 100, 50)).isNull();
        assertThat(SqlComplexityScanner.check(insert, 1024, 100, 50)).isNull();
        assertThat(SqlComplexityScanner.check(update, 1024, 100, 50)).isNull();
    }

    // ---------- 构造辅助 ----------

    private static String numbers(int count) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < count; i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append(i);
        }
        return sb.toString();
    }

    private static String parens(int depth) {
        StringBuilder sb = new StringBuilder("select ");
        for (int i = 0; i < depth; i++) {
            sb.append('(');
        }
        sb.append('1');
        for (int i = 0; i < depth; i++) {
            sb.append(')');
        }
        return sb.toString();
    }

    private static String repeat(char c, int count) {
        StringBuilder sb = new StringBuilder(count);
        for (int i = 0; i < count; i++) {
            sb.append(c);
        }
        return sb.toString();
    }
}
