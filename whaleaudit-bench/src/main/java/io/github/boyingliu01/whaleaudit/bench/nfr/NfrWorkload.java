package io.github.boyingliu01.whaleaudit.bench.nfr;

import java.sql.Timestamp;
import java.util.Random;

/**
 * 压测 SQL 组合：点查、等值 JOIN、范围查、按主键更新。
 *
 * <p>刻意全部写成无违规形态（无 SELECT *、无无 WHERE 的 DML、无前导通配 LIKE），
 * 让测量值反映「审计正常判定一次」的成本；违规与阻断由故障矩阵单独覆盖。
 * 四种形态轮流执行，使指纹缓存命中率与真实业务接近，而不是只测单条 SQL 的热缓存。</p>
 *
 * <p><b>为什么用字面量 SQL + Statement 而不是 PreparedStatement</b>：
 * Filter 的审计入口在 {@code statement_execute*}（每次执行）与
 * {@code connection_prepareStatement}（每次创建）。实测 Druid 会按 SQL 文本缓存
 * PreparedStatement，命中缓存时不再经过 Filter 链，复用/重建同一条 SQL 都只有第一次
 * 被审计 —— 用它测 L2 开销会得到接近 0 的假象。字面量 Statement 每次执行都走审计入口，
 * 是 Phase A {@code executeQuery} 基准的同形度量，也是无法使用参数化 SQL 的
 * 遗留/动态拼接场景的真实形态。</p>
 */
final class NfrWorkload {

    static final int OP_POINT = 0;
    static final int OP_JOIN = 1;
    static final int OP_RANGE = 2;
    static final int OP_UPDATE = 3;

    static final String[] NAMES = {"point", "join", "range", "update"};

    private NfrWorkload() {
    }

    static int size() {
        return NAMES.length;
    }

    static boolean isUpdate(int op) {
        return op == OP_UPDATE;
    }

    /** 渲染一条带字面量的 SQL；每次调用都产生新文本，但归一化指纹相同。 */
    static String render(int op, long rows, Random random) {
        int max = (int) rows;
        long id = 1L + random.nextInt(max);
        switch (op) {
            case OP_POINT:
                return "SELECT id, order_no, customer_id, status, amount FROM nfr_orders WHERE id = " + id;
            case OP_JOIN:
                return "SELECT o.id, o.order_no, d.status FROM nfr_orders o"
                        + " JOIN nfr_orders d ON d.customer_id = o.customer_id"
                        + " WHERE o.id = " + id + " LIMIT 5";
            case OP_RANGE:
                long start = NfrDb.BASE_EPOCH_MILLIS + random.nextInt(max) * 60000L;
                long end = start + 60L * 60000L;
                return "SELECT id, order_no, created_at FROM nfr_orders"
                        + " WHERE created_at >= '" + new Timestamp(start) + "'"
                        + " AND created_at < '" + new Timestamp(end) + "'"
                        + " AND status = " + random.nextInt(5)
                        + " ORDER BY created_at DESC LIMIT 20";
            case OP_UPDATE:
                return "UPDATE nfr_orders SET status = " + random.nextInt(5)
                        + " WHERE id = " + id;
            default:
                throw new IllegalArgumentException("未知操作: " + op);
        }
    }
}
