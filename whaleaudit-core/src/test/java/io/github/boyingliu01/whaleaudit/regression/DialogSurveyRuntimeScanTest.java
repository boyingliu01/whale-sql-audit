package io.github.boyingliu01.whaleaudit.regression;

/*
 * ═══════════════════════════════════════════════════════════════════════════
 * 【dialog-survey 实测语料 · 套件3：e2e 运行时真实 SQL 收割扫描】
 *
 * 语料来源与套件2 的本质区别：套件2 由 Prisma schema 推导构造；本套件每条
 * SQL 都是 dialog-survey e2e 套件（12 文件 83 用例）真实运行时经 Prisma
 * query event 动态抓取、去重后固化的（845 次执行 → 136 条唯一业务 SQL，
 * 已排除 pglite 驱动层 COMMIT/ROLLBACK 注释行；$n 占位统一转 ?）。
 *
 * 验证目标：whale-audit 规则引擎对「程序真实产生的 SQL」（而非人工构造）
 * 的判定画像——真实运行业务查询会不会被误判、哪些形态真实存在。
 * desc 带真实运行特征（执行次数 / 累计耗时 / worker），热点 SQL 一目了然。
 *
 * 扫描机制与报告格式见 {@link AbstractDialogSurveyScanTest}。
 * 扫描报告落盘 target/dialog-survey-runtime-scan-report.txt。
 * ═══════════════════════════════════════════════════════════════════════════
 */

class DialogSurveyRuntimeScanTest extends AbstractDialogSurveyScanTest {

    @Override
    protected String casesResource() {
        return "/regression/dialog-survey-runtime-cases.properties";
    }

    @Override
    protected String reportPath() {
        return "target/dialog-survey-runtime-scan-report.txt";
    }

    @Override
    protected String reportTitle() {
        return "dialog-survey e2e 运行时真实 SQL 收割扫描报告（dbType=postgresql，全规则 WARN 口径）";
    }
}
