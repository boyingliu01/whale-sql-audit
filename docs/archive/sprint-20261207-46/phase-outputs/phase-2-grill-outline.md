# Phase 2 DESIGN — 需求收敛（依据三份规范原文）

## 规范依据（原文位置）
- Oracle 4061 §4.4【强制】+ §4.19 分页正例（内层 A.* 与中层裸 * 均为正例）
- PostgreSQL 121316【强制】：例外场景——对子查询结果集进行的外层嵌套查询可以用 select *
- MySQL 4064【强制】：例外——子查询有列名可用 SELECT *；框架分页包装层必须 select *，框架侧可例外

## 用户已裁决
- DR-001 严格按规范实现
- DR-002 Oracle 外层裸*且源为子查询 → 按 Note 逻辑豁免
- DR-003 增加框架分页外壳可配置豁免

## 探查发现的真实缺陷（已实测）
- F1 投影列表中的标量子查询完全不被遍历：`SELECT (SELECT * FROM E) FROM T` 零命中（critical 漏报）
  根因：AstWalker.handleSelectQueryBlock 只遍历 from/where/having
- F2 现有判据只看 owner 是否为 null，4061 §4.19 规范正例被误报 1 条
- F3 无框架外壳豁免

## 待裁决的规范边界（阻塞项）
1. `SELECT * FROM (SELECT * FROM T1) A`：外层豁免是否要求"内层投影是显式列名"
   - 规范 Note：「如果有子查询，而且子查询有列名的，可以使用 select *」
   - 两条读法：(a) 只要 FROM 是子查询即可豁免；(b) 内层必须显式列名（内层裸*则外层不得豁免）
2. 若取 (b)，则 SQL 可写性：内层裸*时外层 `SELECT *` 还能否命名式展开？-> 需实测 AST
