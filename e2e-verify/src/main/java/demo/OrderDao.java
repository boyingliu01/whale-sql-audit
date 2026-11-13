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
 * 「业务 DAO」——刻意模仿真实项目里常见的不规范写法。
 *
 * <p>每条方法对应一条 whaleAudit 规则，方法名后缀标注了预期的规则命中。
 * 这里不做任何抽象/封装，因为真实项目里的违规恰恰出现在这种直白的 SQL 拼接里。</p>
 *
 * <p><b>为什么不是 final 类</b>：PostgreSQL 方言的语料（{@link PgOrderDao}）继承本类，
 * 只覆写方言真正不同的那两条用例——两套语料里其余 9 条的 SQL 逐字相同，
 * 抄两遍 JDBC 样板既是复制粘贴门禁的靶子，也让「两次运行的差异只剩方言」这件事失真。</p>
 */
class OrderDao {

    /** 数据源：PG 方言子类覆写用例时复用同一份连接池。 */
    protected final DataSource dataSource;

    OrderDao(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    // ---------------------------------------------------------------
    // WH001：无 WHERE 的 UPDATE / DELETE
    // ---------------------------------------------------------------

    /** 危险：全表 UPDATE。真实项目里「批量初始化状态」最容易这么写。 */
    int resetAllOrderStatus() throws SQLException {
        String sql = "UPDATE orders SET status = 0";
        try (Connection c = dataSource.getConnection(); Statement st = c.createStatement()) {
            return st.executeUpdate(sql);
        }
    }

    /** 危险：全表 DELETE。 */
    int purgeAllOrders() throws SQLException {
        String sql = "DELETE FROM orders";
        try (Connection c = dataSource.getConnection(); Statement st = c.createStatement()) {
            return st.executeUpdate(sql);
        }
    }

    // ---------------------------------------------------------------
    // WH002：裸 SELECT *
    // ---------------------------------------------------------------

    List<String> listAllOrders() throws SQLException {
        String sql = "SELECT * FROM orders";
        List<String> out = new ArrayList<String>();
        try (Connection c = dataSource.getConnection();
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                out.add(rs.getString("order_no"));
            }
        }
        return out;
    }

    // ---------------------------------------------------------------
    // WH003：JOIN 缺显式 ON（隐式笛卡尔积）
    // ---------------------------------------------------------------

    long countCrossJoin() throws SQLException {
        String sql = "SELECT COUNT(*) FROM orders o JOIN users u WHERE o.user_id = u.id";
        try (Connection c = dataSource.getConnection();
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getLong(1) : 0L;
        }
    }

    // ---------------------------------------------------------------
    // WH004：LIKE 前置通配符（索引失效）
    // ---------------------------------------------------------------

    /**
     * WH004 样本：LIKE 前置通配符导致索引失效。
     *
     * <p><b>为什么必须是字面量、不能用 {@code ?} 占位符</b>：WH004 只判字面量模式串，
     * 占位符（绑定变量）在规则口径里不参与检查——参见
     * {@code Whale004LikeLeadingWildcard} 的类注释。若这里写成参数化，规则就
     * 不会命中，本条样本就失去了意义。</p>
     *
     * <p>因此这里保留字面量 LIKE。SQL 文本是编译期常量、不含任何外部输入，
     * 不存在注入面：{@code keyword} 参数仅用于后续的模糊匹配语义演示，不进入 SQL。
     * 把「反例样本」和「真实拼接」区分开，是维护本文件时最容易搞错的地方。</p>
     */
    List<String> searchByKeyword(String keyword) throws SQLException {
        String sql = "SELECT order_no FROM orders WHERE order_no LIKE '%" + keyword + "%'";
        List<String> out = new ArrayList<String>();
        try (Connection c = dataSource.getConnection();
             Statement st = c.createStatement();
             // nosemgrep: java.lang.security.audit.formatted-sql-string.formatted-sql-string
             ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                out.add(rs.getString(1));
            }
        }
        return out;
    }

    // ---------------------------------------------------------------
    // WH005：深分页（LIMIT offset 极大）
    // ---------------------------------------------------------------

    List<String> deepPagination(int offset, int size) throws SQLException {
        String sql = "SELECT order_no FROM orders ORDER BY id LIMIT " + offset + ", " + size;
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
    // WH006：函数包裹 WHERE 列（索引失效，可用执行计划佐证）
    // ---------------------------------------------------------------

    List<String> findByDateIgnoringIndex(String date) throws SQLException {
        String sql = "SELECT order_no FROM orders WHERE DATE(created_at) = ?";
        List<String> out = new ArrayList<String>();
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, date);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(rs.getString(1));
                }
            }
        }
        return out;
    }

    // ---------------------------------------------------------------
    // WH007：IN / ANY / ALL 子查询
    // ---------------------------------------------------------------

    List<String> findBySubQuery() throws SQLException {
        String sql = "SELECT order_no FROM orders WHERE user_id IN (SELECT id FROM users WHERE vip = 1)";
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
    // WH008：OR 连接条件（默认 OFF，需显式打开）
    // ---------------------------------------------------------------

    List<String> findByOrCondition(int userId, int status) throws SQLException {
        String sql = "SELECT order_no FROM orders WHERE user_id = ? OR status = ?";
        List<String> out = new ArrayList<String>();
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setInt(1, userId);
            ps.setInt(2, status);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(rs.getString(1));
                }
            }
        }
        return out;
    }

    // ---------------------------------------------------------------
    // 对照组：完全合规的写法，必须零告警
    // ---------------------------------------------------------------

    String findOrderNoById(long id) throws SQLException {
        String sql = "SELECT order_no FROM orders WHERE id = ?";
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    int updateStatusById(long id, int status) throws SQLException {
        String sql = "UPDATE orders SET status = ? WHERE id = ?";
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setInt(1, status);
            ps.setLong(2, id);
            return ps.executeUpdate();
        }
    }
}
