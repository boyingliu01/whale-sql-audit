package io.github.boyingliu01.whaleaudit.bench;

import com.alibaba.druid.DbType;

/**
 * 基准使用的固定 SQL 样本。
 *
 * <p>样本只追求形态覆盖（简单查询、JOIN、批量写入、子查询），不追求业务真实性；
 * 解析代价主要由 AST 节点数量与方言决定，具体表名/列名不影响量级。</p>
 *
 * <p>刻意使用<b>唯一</b> SQL 文本集合：每组基准内部反复解析同一条语句，
 * 这样测量的是「同一模板的重复解析」而不是「不同模板的缓存未命中」。
 * 高基数/缓存抖动由 NFR-02 的负载测试覆盖，不在微基准里模拟。</p>
 */
final class SqlFixtures {

    static final String[] SHAPES = {"simple", "join", "insert", "subquery"};

    private SqlFixtures() {
    }

    static String byShape(String shape) {
        if ("simple".equals(shape)) {
            return "SELECT id, name FROM orders WHERE id = 1";
        }
        if ("join".equals(shape)) {
            return "SELECT o.id, c.name FROM orders o JOIN customers c ON o.customer_id = c.id "
                    + "WHERE o.status = 'PAID' AND c.region = 'CN'";
        }
        if ("insert".equals(shape)) {
            return "INSERT INTO orders (id, customer_id, amount, status, created_at) "
                    + "VALUES (1, 2, 99.50, 'PAID', '2026-11-01 10:00:00')";
        }
        if ("subquery".equals(shape)) {
            return "SELECT id FROM orders WHERE customer_id IN "
                    + "(SELECT id FROM customers WHERE region = 'CN' AND level > 3) "
                    + "AND status = 'PAID'";
        }
        throw new IllegalArgumentException("unknown shape: " + shape);
    }

    static DbType dbType(String dialect) {
        if ("postgresql".equals(dialect)) {
            return DbType.postgresql;
        }
        return DbType.mysql;
    }
}
