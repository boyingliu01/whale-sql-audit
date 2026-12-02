package demo;

import java.util.Properties;
import io.github.boyingliu01.whaleaudit.filter.WhaleAuditFilter;

/**
 * e2e 验证用的审计配置构造。
 *
 * <p>2026-12-02 从 {@code VerifyMain} 抽出（原文件超过 1150 行上限）。
 * 抽出的只是「把验证场景翻译成 Properties」这一组纯函数；台账路径与
 * 应用名作为参数传入，不再依赖 VerifyMain 的静态字段。</p>
 */
final class VerifyConfig {

    /** PG 侧的数据源标识（JMX 对象名与配置里的 dataSourceId 都用它）。 */
    static final String DS_ID_PG = "verify-app-pg";

    /** 豁免场景使用的应用名（台账四元组的 appName 维）。 */
    static final String WAIVER_APP_NAME = "nightly-job";

    /** 验证场景名（-Dgate.mode 的取值）。 */
    private static final String MODE_WAIVER = "waiver";
    private static final String MODE_ENFORCED = "enforced";

    /** 审计配置里的重复字面量。 */
    private static final String KEY_ENV = "whale.audit.env";
    private static final String ENV_DEV = "dev";
    private static final String KEY_WH001_GOVERNANCE = "whale.audit.rule.WH001.governance";
    private static final String STAGE_ENFORCED = "enforced";

    private VerifyConfig() {
    }

    static Properties auditProperties(String mode, String waiverLedgerPath) {
        Properties p = new Properties();
        p.setProperty(KEY_ENV, ENV_DEV);
        p.setProperty(WhaleAuditFilter.KEY_DATA_SOURCE_ID, "verify-app");
        // 全局治理模式只有 off|baseline；enforced 是「规则级」阶段（见下方 WH001）
        p.setProperty("whale.audit.governance.mode", "baseline");
        applyEnforcedStage(p, mode);
        if (MODE_WAIVER.equals(mode)) {
            // 豁免阶段同样要 WH001 enforced + 可阻断，才能证明「未命中台账的违规仍被拦」。
            p.setProperty("whale.audit.shadow", "false");
            p.setProperty(KEY_ENV, ENV_DEV);
            p.setProperty(KEY_WH001_GOVERNANCE, STAGE_ENFORCED);
            // dbType 显式钉死 mysql：处置点指纹用 ac.getDbType() 参数化，台账指纹用
            // SqlFingerprintTool(mysql) 计算，两者同源才能字节级命中（四元组的 dbType 维）。
            p.setProperty("whale.audit.dbtype", "mysql");
            p.setProperty("whale.audit.appName", WAIVER_APP_NAME);
            p.setProperty("whale.audit.exemptions.path", waiverLedgerPath);
        }
        // WH008 默认 OFF，这里显式打开以便验证该规则确实工作
        p.setProperty("whale.audit.rule.WH008.level", "warn");
        // 执行计划采集默认关闭，打开以验证 EXPLAIN 链路（H2 上会诚实落为 UNKNOWN）
        p.setProperty("whale.audit.explain.enabled", "true");
        return p;
    }

    /** PG 版审计配置：方言切 postgresql，数据源标识与 MySQL 模式区分。 */
    static Properties pgAuditProperties(String mode) {
        Properties p = new Properties();
        p.setProperty(KEY_ENV, ENV_DEV);
        p.setProperty(WhaleAuditFilter.KEY_DATA_SOURCE_ID, DS_ID_PG);
        p.setProperty("whale.audit.governance.mode", "baseline");
        applyEnforcedStage(p, mode);
        p.setProperty("whale.audit.rule.WH008.level", "warn");
        p.setProperty("whale.audit.explain.enabled", "true");
        // 方言：PG 一等公民（ADR-004 的有效方言在装配期由 dbType 定下）
        p.setProperty("whale.audit.dbtype", "postgresql");
        return p;
    }

    /**
     * enforced 阶段的开关组合（三重条件缺一不可，见 {@code ViolationDisposer.disposeError}）：
     * 1) shadow=false —— 出厂默认 true，会让一切阻断降级为只告警；
     * 2) env != PROD —— prod 环境强制观测不阻断；
     * 3) 规则治理阶段 = enforced。
     */
    private static void applyEnforcedStage(Properties p, String mode) {
        if (MODE_ENFORCED.equals(mode)) {
            p.setProperty("whale.audit.shadow", "false");
            p.setProperty(KEY_ENV, ENV_DEV);
            p.setProperty(KEY_WH001_GOVERNANCE, STAGE_ENFORCED);
        }
    }
}
