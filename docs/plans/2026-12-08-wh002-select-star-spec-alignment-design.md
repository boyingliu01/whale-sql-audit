# WH002 裸 SELECT * 规则按规范原文精确对齐 — 设计

- **Sprint**: sprint-20261207-46 / 分支 `sprint-2026-12-07-01`
- **R1 需求评审**: APPROVED 100%（3/3，4 轮）
- **R2 设计评审**: 12 轮停在 33%，经 **DR-008 流程例外**以 TDD 实证替代（详见 `.sprint-state/decisions.md`）

---

## 1. 背景

生产事故：一条 Oracle SQL 启动大量游标导致实例游标耗尽。要求以 `didc7db6N/4.4`
（禁止 `SELECT *`）复核 WH002。复核发现规则与规范原文**双向偏差**：既漏报也误报。

## 2. 规范依据（三份原文）

| 规范 | 要点 |
|---|---|
| Oracle 4061 §4.4【强制】 | 禁止 `SELECT *`，特别是程序代码内部。**Note：如果有子查询，而且子查询有列名的，可以使用 "select *"** |
| Oracle 4061 §4.19【推荐】 | 分页正例：内层 `SELECT A.*`、中层裸 `*`、外层裸 `*`，**必须零命中** |
| PostgreSQL 121316【强制】 | 例外：对子查询结果集进行的外层嵌套查询可以用 `select *` |
| MySQL 4064【强制】 | 例外：如果有子查询，而且子查询有列名的，可以使用 `SELECT *` |

三份规范的豁免理由同源：**列名由内层显式决定 ⇒ 外层 `*` 可控**。故判定不按"内层/外层"分层
（规范无此维度），而按 **FROM 数据源形态** 划分。

## 3. 方案取舍

- **A 按层级判定（L0 豁免 / L≥1 违规）— 否决**：与 §4.19 正例冲突（正例中 `A.*` 在 L≥1 会被判违规）。
- **B 仅按 owner 是否为 null（现状）— 否决**：误报 §4.19 外层裸 `*`；漏报投影内标量子查询。
- **C 按「FROM 子查询 + 列名可控」判定 — 采纳**。

## 4. 判定规则

### 4.1 原语

```
P1 leaves(q)
   SQLSelectQueryBlock      -> [q]
   SQLUnionQuery            -> leaves(left) ++ leaves(right)
   其它 / null              -> []

P2 subqueryBlocks(ts)          # FROM 子树中的子查询叶子块
   SQLSubqueryTableSource   -> leaves(select.query)
   SQLUnionQueryTableSource -> leaves(union)
   SQLJoinTableSource       -> left ++ right
   SQLExprTableSource       -> []
   null / 其它              -> []

P3 explicit(b)                 # 查询块是否"有列名"（DR-007 宽松口径）
   = b.selectList 中不存在 (SQLAllColumnExpr 且 owner == null)
   对 UNION：leaves(u) 中每个块都 explicit

P4 ownerKind(b, site)          # 限定星号的 owner 指向什么（DR-009）
   在 b 的 FROM 树中按别名/表名查找 owner：
     命中真实表        -> REAL
     命中子查询别名    -> SUBQUERY
     未命中            -> UNKNOWN
```

### 4.2 判定函数

```
违规(块 B, site s):
  # DR-009：限定星号按 owner 指向区分
  if s.owner != null:
        return ownerKind(B, s.owner) == REAL

  # 裸星号
  subs = subqueryBlocks(B.from)
  if subs 为空:              return true          # 裸表 / 裸表JOIN / 无 FROM / null
  return not all(explicit(x) for x in subs)
```

**说明**

- 外层 site 的判定**只读自身 FROM 子树**，不读内层已产出的违规 ⇒ 不重复计数。
- 混合 JOIN（`真实表 JOIN (子查询) b`）时 `subs` 非空但含非 explicit 块 ⇒ 外层违规；
  其规范依据是：外层列集包含真实表的全部列，该部分列名不受内层控制。
- `subs` 为空与"块是标量子查询"无关：C12 的违规来自**内层块自身的 FROM 是裸表**，
  与它被谁的投影承载无关。

### 4.3 去重论证

Druid AST 是树：每个 `SQLObject` 有唯一父节点。查询块的父节点只可能是
① 语句根 ② FROM 表源 ③ UNION 节点 ④ 表达式容器 ⑤ CTE 条目，五类互斥；
遍历器对每类只有一个派发入口，故深度优先遍历每个节点恰好访问一次。

**实测佐证**：`SELECT * FROM (SELECT * FROM T) A, (SELECT * FROM T) B` 产生 **3 个独立块**
（Druid 为每次出现建独立节点，不共享 AST）。

### 4.4 遍历入口

| 入口 | 现状 | 本 sprint |
|---|---|---|
| 语句根 / FROM 子查询 / UNION 分支 / JOIN 两侧 / WHERE 中 IN·EXISTS·ANY·ALL / HAVING / CTE 定义体 | 已覆盖 | — |
| 投影列表表达式 | 未遍历 | **新增**（F1） |
| ORDER BY 表达式 | 未遍历 | **新增**（DR-006） |
| GROUP BY 表达式 | 未遍历 | **新增**（DR-006） |

新增项均走既有 `RuleSupport.walkExpr`；`RuleSupport` 的入口签名不改。

## 5. 判定用例（三方言一致，已预演 18/18 通过）

| # | SQL | 期望 |
|---|---|---|
| C1 | `SELECT * FROM CUST WHERE CUST_ID=1` | 1 |
| C2 | `SELECT t.* FROM CUST t`（真实表） | **1**（DR-009） |
| C3 | Oracle 4061 §4.19 正例原文 | **0** |
| C4 | `SELECT * FROM (SELECT * FROM T1) A` | 2 |
| C5 | `SELECT * FROM (SELECT a,b FROM T1) A` | 0 |
| C6 | `SELECT * FROM T1 a JOIN (SELECT * FROM T2) b ON a.id=b.id` | 2 |
| C7 | `SELECT * FROM (SELECT * FROM A UNION SELECT * FROM B) z` | 3 |
| C8 | `INSERT INTO T SELECT * FROM SRC` | 1 |
| C9 | `WITH x AS (SELECT * FROM T) SELECT id FROM x` | 1 |
| C10 | `SELECT id FROM T WHERE id IN (SELECT * FROM U)` | 1 |
| C11 | `SELECT * FROM T1 a, T2 b WHERE a.id=b.id` | 1 |
| C12 | `SELECT (SELECT * FROM E) FROM T` | **1**（现状 0） |
| C13 | 事故 SQL 夹具 | **4** |
| C14 | `SELECT * FROM (SELECT 1 FROM T) A` | 0（DR-007） |
| C15 | `SELECT * FROM T1 ORDER BY (SELECT * FROM T2)` | 1（DR-006） |
| C16 | `SELECT A.* FROM (SELECT id FROM T) A` | **0**（DR-009 子查询别名豁免） |

## 6. 事故 SQL 基线（三方言实测一致）

12 个 star site（限定 9 + 裸 3），规范口径 **4 条违规**：
`e.*`、`x.*`（指向真实表 `of_request`）+ `of_workorder_assign`、`of_work_order` 两处裸表 `SELECT *`。
现状 3 条。

## 7. 影响面

| 文件 | 改动 |
|---|---|
| `AstWalker.handleSelectQueryBlock` | +3 处 walkExpr（selectList / orderBy / groupBy） |
| `Whale002BareSelectStar` | 判定改为 §4.2 |
| 测试 | C1–C16 三方言用例 + 事故 SQL 逐 site 断言 + 其它 7 条规则回归 |

## 8. 已知边界

0. **混合 JOIN（R2 走查修复 AR-01）**：FROM 中只要还有**真实表**，即使子查询有列名，
   外层裸 `*` 也判违规——该真实表的全部列仍不受内层控制。`FROM t, (SELECT a FROM x) s` ⇒ 违规。
1. **CTE 引用（R2 走查修复 FC-03）**：Druid 把 `FROM cteName` 解析成 `SQLExprTableSource`（与真实表同型），
   若不排除 CTE 名会把 `c.*` 误判为真实表。已按语句根 `WITH` 条目名排除。
2. **DML 上的 WITH（R2 走查 TC-01）**：CTE 名收集已覆盖 `SQLSelectStatement` 与
   `SQLUpdateStatement`/`SQLDeleteStatement`/`SQLInsertStatement`（WITH 挂在语句根，
   不在 `SQLSelect` 上）。但实测 Druid 1.2.28 的 **Oracle 方言把 `WITH ... UPDATE` 解析成 2 条语句**
   （首条为 `SQLSelectStatement`），`parseSingleStatement` 会失败——属解析器限制，
   C20 用例仅在 MySQL/PG 下断言。
3. **UNION 自身 ORDER BY（R2 走查 FC-02）**：已纳入遍历。但**实测 Druid 1.2.28 的 Oracle 方言会丢弃
   UNION 的 ORDER BY**（`getOrderBy()==null`，子查询不在 AST 中），该形态在 Oracle 侧无法判定，
   属解析器限制而非遍历缺口。MySQL / PG 正常检出。
4. 框架分页外壳豁免（MySQL「框架侧可例外」）— 另开 issue（DR-004）。
5. 行为变更：外层子查询包装层裸 `*` 由"报"改"不报"（规范正例纠正）；
   真实表 `t.*` 由"不报"改"报"（DR-009）。两者均需在 CHANGELOG 明示。
6. `OwnerKind.UNKNOWN`（owner 无法在 FROM 中解析）采取**保守豁免**。取舍理由：无法解析时若判违规，
   会把解析器的未知形态变成误报；而漏报可由后续补充解析规则收敛。该方向与项目
   「宁可漏判走观测计数，不可误判」的既有原则一致（见 `AstWalker` 类注释）。
