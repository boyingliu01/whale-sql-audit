package io.github.boyingliu01.whaleaudit.bench.nfr;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * JDBC 语义契约（NFR-05）：Filter 只应改变「是否放行」，不应改变结果集、元数据、
 * 更新计数、生成键、批处理与事务语义。基线态与 L2 态在同一库上跑同一组断言，
 * 逐项比对规范化的观测值。
 */
final class NfrContractCommand {

    private static final String KEYS_TABLE = "nfr_contract_keys";
    /** RETURN_GENERATED_KEYS 的插入条数。 */
    private static final int KEY_INSERT_COUNT = 3;
    private static final String BATCH_TABLE = "nfr_contract_batch";

    private NfrContractCommand() {
    }

    /** 逐项对比 baseline 与 L2 的 JDBC 语义，输出 checks 数组。 */
    private static NfrJson compareAll(Map<String, String> expected, Map<String, String> actual) {
        NfrJson checks = new NfrJson().arrayStart();
        for (Map.Entry<String, String> entry : expected.entrySet()) {
            String observed = actual.get(entry.getKey());
            checks.objectStart()
                    .field("check", entry.getKey())
                    .field("baseline", entry.getValue())
                    .field("l2", observed)
                    .field("same", entry.getValue().equals(observed))
                    .endObject();
        }
        checks.endArray();
        return checks;
    }

    /** 与 baseline 完全一致的检查项数。 */
    private static int countMatched(Map<String, String> expected, Map<String, String> actual) {
        int matched = 0;
        for (Map.Entry<String, String> entry : expected.entrySet()) {
            if (entry.getValue().equals(actual.get(entry.getKey()))) {
                matched++;
            }
        }
        return matched;
    }

    /** 契约一致性证据 JSON。 */
    private static NfrJson buildContractJson(NfrOptions options, NfrDb l2, NfrJson checks,
                                             int total, int matched) {
        return new NfrJson().beginObject()
                .field("kind", "jdbc-contract")
                .raw("env", NfrEnv.fingerprint(options, l2.databaseVersion()).toString())
                .raw("checks", checks.toString())
                .objectStart("summary")
                .field("total", total)
                .field("matched", matched)
                .field("parity", matched == total)
                .endObject()
                .endObject();
    }

    static int run(String[] args) throws Exception {
        NfrOptions options = NfrOptions.parse(args, 1);
        options.override("threads", "1");
        NfrDb baseline = null;
        NfrDb l2 = null;
        try {
            baseline = NfrDb.open(options, NfrDb.Mode.BASELINE);
            baseline.ensureSchema(options.getInt("rows", NfrDb.DEFAULT_ROWS), false);
            Map<String, String> expected = observe(baseline);
            l2 = NfrDb.open(options, NfrDb.Mode.L2);
            Map<String, String> actual = observe(l2);

            NfrJson checks = compareAll(expected, actual);
            int matched = countMatched(expected, actual);
            NfrJson json = buildContractJson(options, l2, checks, expected.size(), matched);
            write(options, json.toString());
            NfrConsole.print(json.toString());
            return matched == expected.size() ? 0 : 2;
        } finally {
            if (baseline != null) {
                baseline.close();
            }
            if (l2 != null) {
                l2.close();
            }
        }
    }

    private static Map<String, String> observe(NfrDb db) throws SQLException {
        Map<String, String> observed = new LinkedHashMap<String, String>();
        observed.put("queryRows", queryRows(db));
        observed.put("metadata", metadata(db));
        observed.put("parameterCount", parameterCount(db));
        observed.put("updateCount", updateCount(db));
        observed.put("generatedKeys", generatedKeys(db));
        observed.put("batchCounts", batch(db));
        observed.put("rollback", rollback(db));
        observed.put("errorSqlState", errorSqlState(db));
        return observed;
    }

    private static String queryRows(NfrDb db) throws SQLException {
        MessageDigest digest = sha256();
        int rows = 0;
        try (Connection c = db.dataSource().getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT id, order_no, customer_id, status, amount FROM nfr_orders"
                             + " WHERE id BETWEEN ? AND ? ORDER BY id")) {
            ps.setLong(1, 1L);
            ps.setLong(2, 200L);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    rows++;
                    StringBuilder row = new StringBuilder()
                            .append(rs.getLong(1)).append('|')
                            .append(rs.getString(2)).append('|')
                            .append(rs.getLong(3)).append('|')
                            .append(rs.getInt(4)).append('|')
                            .append(rs.getBigDecimal(5).toPlainString());
                    digest.update(row.toString().getBytes(Charset.forName("UTF-8")));
                }
            }
        }
        return "rows=" + rows + ";sha256=" + hex(digest.digest());
    }

    private static String metadata(NfrDb db) throws SQLException {
        try (Connection c = db.dataSource().getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT id, order_no, amount FROM nfr_orders WHERE id = ?")) {
            ps.setLong(1, 1L);
            try (ResultSet rs = ps.executeQuery()) {
                ResultSetMetaData meta = rs.getMetaData();
                StringBuilder out = new StringBuilder("columns=").append(meta.getColumnCount());
                for (int i = 1; i <= meta.getColumnCount(); i++) {
                    out.append(';').append(meta.getColumnLabel(i))
                            .append(':').append(meta.getColumnTypeName(i))
                            .append(':').append(meta.isNullable(i));
                }
                return out.toString();
            }
        }
    }

    private static String parameterCount(NfrDb db) throws SQLException {
        try (Connection c = db.dataSource().getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT id FROM nfr_orders WHERE id = ? AND status = ?")) {
            return String.valueOf(ps.getParameterMetaData().getParameterCount());
        } catch (SQLException e) {
            return "unsupported:" + e.getSQLState();
        }
    }

    private static String updateCount(NfrDb db) throws SQLException {
        try (Connection c = db.dataSource().getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "UPDATE nfr_orders SET status = ? WHERE id IN (5001, 5002, 5003)")) {
            ps.setInt(1, 2);
            return String.valueOf(ps.executeUpdate());
        }
    }

    /** 读出一批语句返回的生成键条数。 */
    private static int countGeneratedKeys(PreparedStatement ps) throws SQLException {
        int n = 0;
        try (ResultSet rs = ps.getGeneratedKeys()) {
            while (rs.next()) {
                rs.getLong(1);
                n++;
            }
        }
        return n;
    }

    private static String generatedKeys(NfrDb db) throws SQLException {
        resetKeyTable(db);
        String sql = "INSERT INTO " + KEYS_TABLE + " (payload) VALUES (?)";
        int keys = 0;
        try (Connection c = db.dataSource().getConnection();
             PreparedStatement ps = c.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            for (int i = 0; i < KEY_INSERT_COUNT; i++) {
                ps.setString(1, "k" + i);
                ps.executeUpdate();
                keys += countGeneratedKeys(ps);
            }
        }
        return "generatedKeys=" + keys;
    }

    private static void resetKeyTable(NfrDb db) throws SQLException {
        try (Connection c = db.dataSource().getConnection(); Statement st = c.createStatement()) {
            st.execute("DROP TABLE IF EXISTS " + KEYS_TABLE);
            st.execute("mysql".equals(db.dbType())
                    ? "CREATE TABLE " + KEYS_TABLE
                            + " (id BIGINT AUTO_INCREMENT PRIMARY KEY, payload VARCHAR(32) NOT NULL)"
                    : "CREATE TABLE " + KEYS_TABLE
                            + " (id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,"
                            + " payload VARCHAR(32) NOT NULL)");
        }
    }

    private static String batch(NfrDb db) throws SQLException {
        try (Connection c = db.dataSource().getConnection(); Statement st = c.createStatement()) {
            st.execute("DROP TABLE IF EXISTS " + BATCH_TABLE);
            st.execute("CREATE TABLE " + BATCH_TABLE + " (id BIGINT PRIMARY KEY, payload INT NOT NULL)");
        }
        try (Connection c = db.dataSource().getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "INSERT INTO " + BATCH_TABLE + " (id, payload) VALUES (?, ?)")) {
            for (int i = 1; i <= 50; i++) {
                ps.setLong(1, i);
                ps.setInt(2, i * 2);
                ps.addBatch();
            }
            int[] counts = ps.executeBatch();
            int sum = 0;
            int successNoInfo = 0;
            for (int count : counts) {
                if (count < 0) {
                    successNoInfo++;
                } else {
                    sum += count;
                }
            }
            return "statements=" + counts.length + ";knownSum=" + sum
                    + ";successNoInfo=" + successNoInfo;
        }
    }

    private static String rollback(NfrDb db) throws SQLException {
        long before;
        long after;
        try (Connection c = db.dataSource().getConnection()) {
            before = count(c);
            c.setAutoCommit(false);
            try (Statement st = c.createStatement()) {
                st.executeUpdate("INSERT INTO " + BATCH_TABLE + " (id, payload) VALUES (9999, 1)");
            }
            c.rollback();
            c.setAutoCommit(true);
            after = count(c);
        }
        return "before=" + before + ";after=" + after;
    }

    private static long count(Connection c) throws SQLException {
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + BATCH_TABLE)) {
            return rs.next() ? rs.getLong(1) : -1L;
        }
    }

    private static String errorSqlState(NfrDb db) throws SQLException {
        resetKeyTable(db);
        String sql = "INSERT INTO " + KEYS_TABLE + " (id, payload) VALUES (1, 'dup')";
        try (Connection c = db.dataSource().getConnection(); Statement st = c.createStatement()) {
            st.executeUpdate(sql);
            try {
                st.executeUpdate(sql);
                return "no-error";
            } catch (SQLException e) {
                return "sqlState=" + e.getSQLState() + ";vendorCode=" + e.getErrorCode();
            }
        }
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    private static String hex(byte[] bytes) {
        StringBuilder out = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            out.append(String.format("%02x", b & 0xFF));
        }
        return out.toString();
    }

    private static void write(NfrOptions options, String json) throws IOException {
        String out = options.get("out", "");
        if (out.isEmpty()) {
            return;
        }
        Path path = Paths.get(out);
        if (path.getParent() != null) {
            Files.createDirectories(path.getParent());
        }
        Files.write(path, json.getBytes(Charset.forName("UTF-8")));
    }
}
