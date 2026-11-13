package demo;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * PostgreSQL 方言的「业务 DAO」——同一份 DAO 的 PG 方言版本。
 *
 * <p><b>为什么继承 {@link OrderDao} 而不是另写一份</b>：本程序的两套语料里，
 * 11 条用例中有 9 条的 SQL 在两种方言下<b>逐字相同</b>（规则本身与方言无关），
 * 真正需要分方言的只有 2 条：深分页写法（{@code LIMIT offset, size} vs
 * {@code LIMIT size OFFSET offset}）与函数包裹列的函数名（{@code DATE()} vs
 * {@code LOWER()}）。两份平行 DAO 会把同一段 JDBC 样板抄两遍——复制粘贴门禁
 * （simian）正是因此命中「38 行重复」。让 PG 侧继承并只覆写这 2 条，
 * 重复从根上消失，同时让两次运行<b>只有方言这一个变量</b>：同一条 SQL 在两种
 * 方言下的规则结论必须一致，这正是「PG 是一等公民方言」最该被验证的事。</p>
 *
 * <p><b>WH003（JOIN 缺显式 ON）在 PG 侧没有合法触发面</b>：PostgreSQL 语法不允许
 * {@code FROM a JOIN b WHERE ...} 这种隐式笛卡尔积——实测真实 PostgreSQL 14.24 直接报
 * {@code syntax error at or near "WHERE"}。PG 模式因此不调用继承来的
 * {@code countCrossJoin}；规则本身在 MySQL 侧照常生效。</p>
 *
 * <p><b>归因说明</b>：未被覆写的方法沿用父类实现，其栈帧指向<b>声明类</b>
 * {@code demo.OrderDao}——归因记录的是「代码写在哪」，不是「这次跑的是哪个方言」。</p>
 */
final class PgOrderDao extends OrderDao {

    PgOrderDao(DataSource dataSource) {
        super(dataSource);
    }

    // ---------------------------------------------------------------
    // WH005：深分页（LIMIT ... OFFSET 极大）
    // ---------------------------------------------------------------

    /** PG 写法：{@code LIMIT size OFFSET offset}（MySQL 是 {@code LIMIT offset, size}）。 */
    @Override
    List<String> deepPagination(int offset, int size) throws SQLException {
        String sql = "SELECT order_no FROM orders ORDER BY id LIMIT " + size + " OFFSET " + offset;
        List<String> out = new ArrayList<String>();
        try (Connection c = dataSource.getConnection();
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                out.add(rs.getString(1));
            }
        }
        return out;
    }

    // ---------------------------------------------------------------
    // WH006：函数包裹 WHERE 列（索引失效）
    // ---------------------------------------------------------------

    /** 用 {@code LOWER()} 触发 WH006：H2 的 PostgreSQL 兼容模式没有 {@code DATE()}。 */
    List<String> findByLowerNo(String orderNo) throws SQLException {
        String sql = "SELECT order_no FROM orders WHERE LOWER(order_no) = ?";
        List<String> out = new ArrayList<String>();
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, orderNo);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(rs.getString(1));
                }
            }
        }
        return out;
    }
}
