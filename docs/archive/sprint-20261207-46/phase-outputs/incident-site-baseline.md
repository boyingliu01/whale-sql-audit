# 事故 SQL 星号投影基线（实测固化）

- 夹具：`whaleaudit-core/src/test/resources/regression/wh002-incident-cursor-exhaustion.sql`
- 测量工具：产品代码 `SqlParser` + Druid 1.2.28
- 三方言（oracle / mysql / postgresql）结果**完全一致**

| # | 块序 | 类型 | FROM 来源 | FROM 为裸表 | 规范结论 |
|---|---|---|---|---|---|
| 1 | 0 | 限定 al.* | JOIN[子查询(al) \| 表 of_change] | 否 | 豁免 |
| 2 | 12 | 裸 * | 子查询(bb) | 否 | 豁免 |
| 3 | 13 | 限定 xxx.* | 子查询(xxx) | 否 | 豁免 |
| 4 | 14 | 限定 xx.* | 子查询(xx) | 否 | 豁免 |
| 5 | 15 | 限定 a.* | JOIN[JOIN[子查询\|子查询] \| 子查询] | 否 | 豁免 |
| 6 | 18 | 限定 a.* | 子查询(a) | 否 | 豁免 |
| 7 | 19 | 限定 pp.* | 子查询(pp) | 否 | 豁免 |
| 8 | 20 | 限定 oo.* | JOIN[子查询(oo) \| 表 of_request_ctt] | 否 | 豁免 |
| 9 | 22 | 限定 e.* | 表 of_request | 是 | 豁免（限定星号） |
| 10 | 24 | 限定 x.* | 表 of_request | 是 | 豁免（限定星号） |
| 11 | 26 | 裸 * | 表 of_workorder_assign | 是 | ★违规 |
| 12 | 28 | 裸 * | 表 of_work_order | 是 | ★违规 |

**合计：12 个 star site，规范口径下 2 条违规。**

## 与现状的差异（本 sprint 必须修正）

| 项 | 现状 WH002 | 规范要求 | 类型 |
|---|---|---|---|
| #2（子查询包装层裸 *） | 报违规 | 豁免 | **误报** |
| #11、#12（裸表 SELECT *） | 报违规 | 违规 | 一致 ✓ |
| 现状命中总数 | **3** | **2** | — |

## 另一处独立缺陷（不在此语句内）

`SELECT (SELECT * FROM E) FROM T` → 现状 0 命中（投影列表标量子查询不被遍历），应 1。
根因：`AstWalker.handleSelectQueryBlock` 只遍历 from / where / having。
