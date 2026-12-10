# 需求陈述：WH002 裸 SELECT * 按规范原文精确对齐

## 规范依据（原文）
- **Oracle 4061 §4.4【强制】**：禁止 SELECT *，特别是在程序代码内部。
  Note：如果有子查询，而且**子查询有列名的**，可以使用 "select *"（参 4.19 分页举例）。
- **Oracle 4061 §4.19【推荐】分页正例**：三层 ROWNUM 分页，内层 `A.*`、中层裸 `*` 均为正例，必须零命中。
- **PostgreSQL 121316【强制】**：例外场景——对子查询结果集进行的外层嵌套查询可以用 select *。
- **MySQL 4064【强制】**：例外——如果有子查询，而且子查询有列名的，可以使用 SELECT *。

## 用户裁决
- DR-001 严格按规范实现；t.* 属规范豁免范畴，不作为缺陷
- DR-002 Oracle 外层裸*且 FROM 为子查询 → 按 Note 逻辑豁免
- DR-004 框架分页外壳豁免本轮不做，另开 issue
- DR-005 外层豁免要求内层投影有列名（内层不得含裸*）；t.* 算有列名

## 实测缺陷（产品代码验证）
- F1 投影列表中的标量子查询不被遍历：`SELECT (SELECT * FROM E) FROM T` → 0 命中，应 1（critical 漏报）
  根因：AstWalker.handleSelectQueryBlock 只遍历 from/where/having
- F2 判据只看 owner，不区分 FROM 有无子查询：4.19 规范正例被误报 1 条，应 0（critical 误报）
- F3 外层豁免未检查内层是否 explicit（DR-005）
- F4 事故 SQL：现状 3 条，规范口径应为 2 条（子查询包装层 #2 为误报）

## 验收基线
事故 SQL 夹具 `wh002-incident-cursor-exhaustion.sql`：12 个 star site，规范口径 2 条违规
（of_workorder_assign、of_work_order 两处裸表 SELECT *），三方言结果一致。

## 追加裁决（R2 设计评审后）
- DR-006 遍历范围一次改完：selectList + ORDER BY + GROUP BY（消除同一函数内的检查盲区）
- DR-007 `explicit` 采用宽松口径：只把「含裸 *」视为无列名；常量投影亦算有列名（规范未设限）
