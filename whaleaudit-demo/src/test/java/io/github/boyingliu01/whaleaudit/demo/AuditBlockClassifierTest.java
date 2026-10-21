package io.github.boyingliu01.whaleaudit.demo;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.SQLException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * {@link AuditBlockClassifier} 的单元测试。
 *
 * <p><b>为什么需要</b>：该类是给应用侧的示例——应用捕获 {@code SQLException} 后据此
 * 区分「审计阻断」与「真实数据库故障」，前者属于开发期规范问题（改 SQL），
 * 后者才走故障处理链路。判定错了会把 DB 故障当规范问题上报，或反之把
 * 规范拦截当故障掩盖，因此异常链遍历的边界必须有测试固定。
 *
 * <p>此前该类无任何测试（XP-Gate 源文件/测试配对检查报出，且经核对确为真实缺口）。
 */
class AuditBlockClassifierTest {

    private static final int VENDOR_CODE = 93001;
    private static final String SQL_STATE = "WA001";

    @Test
    @DisplayName("vendorCode=93001 判定为审计阻断")
    void vendorCodeIdentifiesAuditBlock() {
        assertThat(AuditBlockClassifier.isAuditBlock(new SQLException("blocked", "42000", VENDOR_CODE)))
                .isTrue();
    }

    @Test
    @DisplayName("SQLState=WA001 判定为审计阻断（即便 vendorCode 不是 93001）")
    void sqlStateIdentifiesAuditBlock() {
        assertThat(AuditBlockClassifier.isAuditBlock(new SQLException("blocked", SQL_STATE, 0)))
                .isTrue();
    }

    @Test
    @DisplayName("普通数据库故障不判为审计阻断")
    void ordinaryDatabaseFailureIsNotAuditBlock() {
        assertThat(AuditBlockClassifier.isAuditBlock(
                new SQLException("connection refused", "08001", 1040)))
                .isFalse();
    }

    @Test
    @DisplayName("异常链中任一层命中即判定为审计阻断（兼容被包装的场景）")
    void wrappedAuditBlockIsDetected() {
        SQLException auditBlock = new SQLException("blocked", SQL_STATE, VENDOR_CODE);
        SQLException wrapper = new SQLException("wrapped by app layer", "42000", 0);
        wrapper.setNextException(auditBlock);

        assertThat(AuditBlockClassifier.isAuditBlock(wrapper)).isTrue();
    }

    @Test
    @DisplayName("异常链中无命中项时不判为审计阻断")
    void chainWithoutAuditSignatureIsNotAuditBlock() {
        SQLException first = new SQLException("first", "08006", 0);
        first.setNextException(new SQLException("second", "08001", 1040));

        assertThat(AuditBlockClassifier.isAuditBlock(first)).isFalse();
    }

    @Test
    @DisplayName("vendorCode 与 SQLState 双命中时仍只返回真值（幂等）")
    void bothSignaturesMatch() {
        assertThat(AuditBlockClassifier.isAuditBlock(new SQLException("blocked", SQL_STATE, VENDOR_CODE)))
                .isTrue();
    }

    @Test
    @DisplayName("常量与 WhaleAuditFilter 的阻断标识一致（防止两处漂移）")
    void constantsMatchFilterContract() {
        assertThat(AuditBlockClassifier.AUDIT_VENDOR_CODE).isEqualTo(VENDOR_CODE);
        assertThat(AuditBlockClassifier.AUDIT_SQLSTATE).isEqualTo(SQL_STATE);
    }
}
