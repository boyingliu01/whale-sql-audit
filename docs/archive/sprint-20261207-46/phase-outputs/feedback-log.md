# VERIFY 阶段反馈记录

## 已执行的验证

| 验证项 | 结果 | 证据 |
|---|---|---|
| `mvn verify` 全 5 模块 | **BUILD SUCCESS** | whaleaudit-core 1884 测试 + e2e 57 测试，零失败 |
| Gate 3 Complexity | **PASS** | `xp-gate check . --changed` |
| Gate 4 Principles | **PASS** | 同上 |
| Gate 5 覆盖率棘轮 | **PASS**（且验证其能红） | 强制 0.999 时 BUILD FAILURE，实际 93.8% |
| Delphi 代码走查 | 2 轮，未达 90% | 实质缺陷全部修复并补用例，详见 blind-review-report.md |
| 测试-规格对齐 | 既有失败（60 项），非本次引入 | 与干净基线 f33198e 结果完全一致 |

## 关键发现与处置

1. **覆盖率棘轮可信性**：按 CONTEXT.md §3.4 纪律验证"它能红"——强制 0.999 时确实失败，
   说明门禁在真实判定，不是恒绿。
2. **既有 flaky 测试**：`MySqlReportBaselineTest.reportIsDeterministicAcrossRuns` 在完整
   `mvn verify` 下偶发失败。根因是 `VerifyMain.assertPlanCollection` 中
   `if (rejected > 0)` 才输出「采集失败/丢弃/限流计数」那行，而 `rejected` 是限流计数（负载相关）。
   隔离运行与干净基线均通过，重跑完整 verify 亦通过。**与本次改动无关**，建议后续把该行纳入
   `ENVIRONMENT_VOLATILE_PATTERNS` 或改为恒定输出。
3. **Druid 1.2.28 Oracle 方言的两个限制**（已记入设计文档 §8）：
   - UNION 的 ORDER BY 被丢弃（`getOrderBy()==null`）
   - `WITH ... UPDATE` 被解析成 2 条语句

## 规范层面的结论（本次最重要的产出）

复核 WH002 时发现的并非"规则写得不够严"，而是**规则与规范原文双向偏差**：

- 规范 4.4 的 Note 明确豁免「子查询有列名」的外层 `*`，而旧规则按 owner 是否为 null 一律判裸星号，
  导致 **4061 §4.19 的分页正例被误报**。
- 旧规则从不遍历投影列表，导致事故 SQL 中 20+ 个标量子查询里的裸星号**完全不可见**。

即：规范本身对 `al.*`、`e.*` 这类"星号穿透"是**放行**的。事故 SQL 的 9 处限定星号按规范合规，
本次不改变这一判定。若要管控"多层星号穿透"本身，需要**新增规范条款**，而不是修改 WH002 的解释。
