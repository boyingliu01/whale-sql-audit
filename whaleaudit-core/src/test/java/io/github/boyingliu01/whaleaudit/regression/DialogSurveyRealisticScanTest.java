package io.github.boyingliu01.whaleaudit.regression;

/*
 * ═══════════════════════════════════════════════════════════════════════════
 * 【dialog-survey 实测语料 · 套件2：真实 SQL 误报扫描（MVP 自测验证）】
 *
 * 把 dialog-survey（PostgreSQL + Prisma，已发版 v1.11.x 的真实业务库）实际
 * 会产生/可能产生的 DML/DQL 逐条喂给全部 8 条规则（全 WARN 口径，含默认 off
 * 的 WH008 —— 本套件验证的是「形态识别能力」，非生产默认级别），
 * 断言「实际命中 == 预期命中」：
 *   多判 = 潜在误报（false positive，若 dialog-survey 是 Java+Druid 应用则
 *          会被审计器冤枉，上线前必须处置）；
 *   少判 = 预期偏差（规则未按设想命中，需复核规则实现或预期）。
 *
 * 扫描机制与报告格式见 {@link AbstractDialogSurveyScanTest}。
 * 扫描报告落盘 target/dialog-survey-scan-report.txt（逐条命中矩阵 + 汇总），
 * 作为 MVP 规则引擎验证报告交付。
 *
 * 与套件3（运行时收割）的区别：本套件语料由 Prisma schema 与代码调用模式
 * 推导构造；套件3 是 e2e 真实运行动态抓取的去重 SQL。
 * ═══════════════════════════════════════════════════════════════════════════
 */

class DialogSurveyRealisticScanTest extends AbstractDialogSurveyScanTest {

    @Override
    protected String casesResource() {
        return "/regression/dialog-survey-realistic.properties";
    }

    @Override
    protected String reportPath() {
        return "target/dialog-survey-scan-report.txt";
    }

    @Override
    protected String reportTitle() {
        return "dialog-survey 真实 SQL 误报扫描报告（dbType=postgresql，全规则 WARN 口径）";
    }
}
