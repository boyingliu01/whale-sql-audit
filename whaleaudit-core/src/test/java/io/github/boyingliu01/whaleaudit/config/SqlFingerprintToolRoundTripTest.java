package io.github.boyingliu01.whaleaudit.config;

import com.alibaba.druid.DbType;
import io.github.boyingliu01.whaleaudit.fingerprint.SqlFingerprintTool;
import io.github.boyingliu01.whaleaudit.fingerprint.SqlFingerprints;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 指纹小工具字节级闭环（REQ-005 / AC-005-02 / R2 FC-01）。
 *
 * <p>置于 config 包以访问包级私有 {@link ExemptionsParser}（与 ExemptionSetTest 复用 fingerprint 同口径，
 * 测试侧 import 不扩大 main 分层暴露面）。闭环链路：<b>工具输出标量 → 粘贴台账 fingerprint 字段 →
 * ExemptionsParser 接受 → 解析出的指纹逐字符等于 parameterize 输出 → ExemptionSet.match 命中</b>。
 * 以真实解析器作转义逆操作的 oracle，证明「无静默失配」：工具转义恰为解析器双引号标量契约的逆。</p>
 */
class SqlFingerprintToolRoundTripTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 11, 13);
    private static final String APP = "nightly-job";

    /** 7 必填字段台账块（reviewBy 缺省=长期有效）；fingerprint 值直接粘贴工具输出标量。 */
    private static String ledger(String id, String dbType, String rule, String fingerprintScalar) {
        return "- id: \"" + id + "\"\n"
                + "  appName: \"" + APP + "\"\n"
                + "  dbType: \"" + dbType + "\"\n"
                + "  rule: \"" + rule + "\"\n"
                + "  fingerprint: " + fingerprintScalar + "\n"
                + "  reason: \"byte-exact round-trip\"\n"
                + "  owner: \"dba\"\n";
    }

    private void assertRoundTrip(String sql, DbType dbType, String dbTypeName, String rule) {
        String fp = SqlFingerprints.parameterize(sql, dbType);
        assertThat(fp).as("parameterize 应成功").isNotNull();
        String scalar = SqlFingerprintTool.toLedgerScalar(sql, dbType);

        List<ExemptionEntry> entries = ExemptionsParser.parseString(ledger("EX-RT", dbTypeName, rule, scalar));
        assertThat(entries).hasSize(1);
        // 字节级：解析器还原的指纹逐字符等于 parameterize 输出（转义恰为契约逆，无静默失配）
        assertThat(entries.get(0).fingerprint()).isEqualTo(fp);

        ExemptionSet set = ExemptionSet.of(entries);
        assertThat(set.match(APP, fp, rule, dbTypeName, TODAY))
                .as("工具输出经台账解析后应命中四元组").isPresent();
    }

    @Test
    void plainMysqlSelectRoundTripsByteExact() {
        assertRoundTrip("SELECT * FROM t WHERE id = 1", DbType.mysql, "mysql", "WH001");
    }

    @Test
    void inListNormalizationRoundTripsByteExact() {
        assertRoundTrip("SELECT * FROM t WHERE id IN (1, 2, 3)", DbType.mysql, "mysql", "WH001");
    }

    @Test
    void quotedIdentifierFingerprintExercisesQuoteEscaping() {
        // 双引号标识符经 parameterize 保留引号 → 工具必须转义 \" → 解析器还原 → 命中
        String sql = "SELECT \"Col\" FROM t WHERE id = 1";
        String fp = SqlFingerprints.parameterize(sql, DbType.postgresql);
        assertThat(fp).as("postgres 双引号标识符应保留引号（确保本例确实 exercising 引号转义）")
                .contains("\"");
        assertRoundTrip(sql, DbType.postgresql, "postgresql", "WH001");
    }

    @Test
    void toolScalarRoundTripsPerDialect() {
        // 同一 SQL 在不同 dbType 下指纹可能不同；工具输出经真实解析器还原须逐字符等于对应 dbType 的 parameterize
        String sql = "SELECT * FROM t WHERE id = 1";
        DbType[] types = {DbType.mysql, DbType.postgresql, DbType.oracle};
        String[] names = {"mysql", "postgresql", "oracle"};
        for (int i = 0; i < types.length; i++) {
            String fp = SqlFingerprints.parameterize(sql, types[i]);
            assertThat(fp).as("parameterize 应成功").isNotNull();
            String scalar = SqlFingerprintTool.toLedgerScalar(sql, types[i]);
            List<ExemptionEntry> entries = ExemptionsParser.parseString(ledger("EX-D", names[i], "WH001", scalar));
            assertThat(entries).hasSize(1);
            assertThat(entries.get(0).fingerprint()).isEqualTo(fp);
        }
    }
}
