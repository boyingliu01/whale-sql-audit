# Phase 3/6 摘要 — BUILD

## TDD 过程
- **RED**：先写 Whale002SpecAlignmentTest（15 用例），实测 6 个失败，准确命中预期缺陷点
  （C2 真实表 t.*、C3 规范正例误报、C5 显式子查询、C12 投影标量子查询漏报、C13 事故 SQL、C14 常量投影）
- **GREEN**：实现后 15/15 通过
- **REFACTOR**：按 Gate 3 拆分 5 个高复杂度函数（未改基线），行为零变化（parity + golden 基线不变）

## 实现要点
1. `AstWalker.handleSelectQueryBlock` 增加 selectList / GROUP BY / ORDER BY 三处下钻（F1）
2. `Whale002BareSelectStar` 判定重写：按 FROM 子查询形态 + owner 指向判定（F2/F3/DR-009）
3. `matches` 复用 `RuleConfig.stripIdentifierQuotes` 处理带引号标识符

## 走查后追加修复（4 项）
AR-01 混合 JOIN、FC-03 CTE 误报、FC-02 UNION 排序子查询、TC-01 DML 的 WITH

## 验证
- mvn verify 全 5 模块 BUILD SUCCESS，1884 测试零失败
- Gate 3 Complexity PASS、Gate 4 Principles PASS

## 提交
- 72b77a1 feat(rules): WH002 按规范原文精确对齐
- f55dc27 fix(rules): 修复走查发现的三个判定缺陷
- d9d905a fix(rules): 补齐 DML 上的 CTE 名收集
