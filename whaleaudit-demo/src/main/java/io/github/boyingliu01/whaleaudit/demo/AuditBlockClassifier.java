package io.github.boyingliu01.whaleaudit.demo;

import java.sql.SQLException;

/**
 * 应用侧示例：区分 whaleAudit 审计阻断与真实数据库故障（设计 §3.5）。
 *
 * <p>审计阻断的 SQLException 携带固定标识：vendorCode=93001、SQLState=WA001、
 * 消息含规则 ID 与参数化指纹。应用捕获 SQLException 后应先做此判定，
 * 审计阻断属于开发期规范问题（改 SQL），DB 故障才走故障处理链路。</p>
 *
 * <p>安全边界（G5）：whaleAudit 是形态门禁，不是值级注入防护——
 * 绑定变量值不参与检查，注入防护由 wall 的文本注入检测按 §4.1 归属矩阵负责。</p>
 */
public final class AuditBlockClassifier {

    /** 审计阻断固定 vendorCode（WhaleAuditFilter.BLOCK_VENDOR_CODE） */
    public static final int AUDIT_VENDOR_CODE = 93001;
    /** 审计阻断固定 SQLState（WhaleAuditFilter.BLOCK_SQLSTATE） */
    public static final String AUDIT_SQLSTATE = "WA001";

    private AuditBlockClassifier() {
    }

    /** 是否为 whaleAudit 审计阻断（遍历异常链，兼容被包装的场景） */
    public static boolean isAuditBlock(SQLException e) {
        SQLException cur = e;
        while (cur != null) {
            if (cur.getErrorCode() == AUDIT_VENDOR_CODE || AUDIT_SQLSTATE.equals(cur.getSQLState())) {
                return true;
            }
            cur = cur.getNextException();
        }
        return false;
    }
}
