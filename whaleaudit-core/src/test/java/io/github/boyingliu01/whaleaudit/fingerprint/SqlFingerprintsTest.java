package io.github.boyingliu01.whaleaudit.fingerprint;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.SQLUtils;
import com.alibaba.druid.sql.ast.SQLStatement;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class SqlFingerprintsTest {

    @Test
    void sameLiteralDifferentFingerprintSame() {
        String f1 = SqlFingerprints.parameterize("SELECT * FROM t WHERE id = 1", DbType.mysql);
        String f2 = SqlFingerprints.parameterize("SELECT * FROM t WHERE id = 2", DbType.mysql);
        assertThat(f1).isNotNull();
        assertThat(f1).isEqualTo(f2);
    }

    @Test
    void differentTableDifferentFingerprint() {
        String f1 = SqlFingerprints.parameterize("SELECT * FROM t1 WHERE id = 1", DbType.mysql);
        String f2 = SqlFingerprints.parameterize("SELECT * FROM t2 WHERE id = 1", DbType.mysql);
        assertThat(f1).isNotEqualTo(f2);
    }

    @Test
    void statementDirectUpdateSameKey() {
        String f1 = SqlFingerprints.parameterize("UPDATE t SET a = 1 WHERE id = 2", DbType.mysql);
        String f2 = SqlFingerprints.parameterize("UPDATE t SET a = 9 WHERE id = 7", DbType.mysql);
        String f3 = SqlFingerprints.parameterize("UPDATE t SET b = 1 WHERE id = 2", DbType.mysql);
        assertThat(f1).isEqualTo(f2);
        assertThat(f1).isNotEqualTo(f3);
    }

    @Test
    void statementOverloadEqualsStringOverload() {
        SQLStatement stmt = SQLUtils.parseStatements("SELECT * FROM t WHERE id = 42", DbType.mysql).get(0);
        String fromStmt = SqlFingerprints.parameterize(stmt, DbType.mysql);
        String fromSql = SqlFingerprints.parameterize("SELECT * FROM t WHERE id = 42", DbType.mysql);
        assertThat(fromStmt).isEqualTo(fromSql);
    }

    @Test
    void invalidSqlDoesNotThrow() {
        // Druid 1.2.25 实测行为：无法解析的输入原样返回（不抛异常、不返回 null）；
        // 解析失败的 SQL 在调用方走负缓存路径，指纹兜底由 NegativeCache.keyOf(SHA-256) 提供
        assertThat(SqlFingerprints.parameterize("### not a sql ###", DbType.mysql))
                .isEqualTo("### not a sql ###");
        assertThat(SqlFingerprints.parameterize("", DbType.mysql)).isNullOrEmpty();
    }

    @Test
    void nullStatementReturnsNull() {
        assertThat(SqlFingerprints.parameterize((SQLStatement) null, DbType.mysql)).isNull();
    }

    @Test
    void sha256HexIs64CharsDeterministicAndDistinct() {
        String k1 = SqlFingerprints.sha256Hex("SELECT * FROM broken");
        String k2 = SqlFingerprints.sha256Hex("SELECT * FROM broken");
        String k3 = SqlFingerprints.sha256Hex("SELECT * FROM broken2");

        assertThat(k1).hasSize(64).matches("[0-9a-f]{64}");
        assertThat(k1).isEqualTo(k2);
        assertThat(k1).isNotEqualTo(k3);
    }

    @Test
    void parameterizeExceptionReturnsNull() {
        // Druid 1.2.25 实测：null 输入抛 NPE，残缺注释（SELECT /*+ */）抛 EOFParserException。
        // 这两类都会进入 parameterize 的 catch 分支返回 null —— 调用方据此走负缓存路径。
        // 若不返回 null 而是把异常抛出去，一条畸形 SQL 就会打断整条审计链路。
        assertThat(SqlFingerprints.parameterize((String) null, DbType.mysql))
                .as("null SQL 应被吞掉返回 null，而非抛 NPE")
                .isNull();
        assertThat(SqlFingerprints.parameterize("SELECT /*+ */", DbType.mysql))
                .as("Druid 解析异常应被吞掉返回 null")
                .isNull();
    }

    @Test
    void sha256HexOfEmptyAndUnicodeAreStable() {
        // 空串与多字节字符都要得到确定的 64 hex：SHA-256 不依赖具体字节内容
        assertThat(SqlFingerprints.sha256Hex("")).hasSize(64).matches("[0-9a-f]{64}");
        assertThat(SqlFingerprints.sha256Hex("SELECT * FROM 表 WHERE 名 = '中文'"))
                .hasSize(64)
                .matches("[0-9a-f]{64}");
        // 空串与任意非空串必须不同（负缓存键的唯一性前提）
        assertThat(SqlFingerprints.sha256Hex("")).isNotEqualTo(SqlFingerprints.sha256Hex(" "));
    }
}
