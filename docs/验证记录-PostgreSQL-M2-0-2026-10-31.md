# PostgreSQL 支持 M2-0 验证记录（真实 PG 环境确认，2026-10-31）

> 对应设计：[设计-PostgreSQL 支持](plans/2026-10-31-postgresql-support-design.md)，切片 M2-0（`slice-7`）。
> 本记录只写**实测数字**与**实测结论**：没验的写「未验证」，不写「应该没问题」。
> 本记录同时承担 **AC-021（夹具来源登记）** 与 **AC-025(b)（环境可用性结论）** 两项交付。

## 1. 结论（AC-025(b)）

| 项 | 结论 |
|---|---|
| PG ≥13 实例是否可用 | **可用**：PostgreSQL 14.24，监听 `127.0.0.1:5437` |
| 是否需要发布「内部试用」口径 | **不需要**：真实 PG 环境就绪，AC-025(b) 的降级分支不触发 |
| 夹具是否来自真实 PG | **6/7 来自真实 PG 采集**（逐字节可复现，见 §4）；`plan-60-nodes.json` 为合成夹具（已显式标注） |

## 2. 环境事实

| 项 | 值 |
|---|---|
| PG 版本 | `PostgreSQL 14.24 (Ubuntu 14.24-0ubuntu0.22.04.1) on x86_64-pc-linux-gnu` |
| 宿主 | WSL2 Ubuntu-22.04（用户 `bull`），数据目录 `/var/lib/postgresql/14/main` |
| 监听 | `127.0.0.1:5437`（Windows 侧 JVM 可直连，Windows↔WSL TCP 通） |
| 认证 | `trust`（本机开发环境，不含真实口令） |
| 角色 / 库 | `whaleaudit` / `whaleaudit` |
| JDBC | `jdbc:postgresql://127.0.0.1:5437/whaleaudit`，驱动 `org.postgresql:postgresql:42.7.11` |
| 库体积 | 16 MB，3 张业务表 |

### 2.1 表结构（`\d` 实测）

```
orders(id bigint PK, customer_id bigint, amount numeric(12,2), status text, created_at timestamp)
  idx_orders_created_at btree(created_at) / idx_orders_customer btree(customer_id)
order_items(id bigint PK, order_id bigint FK→orders, sku text, qty int)
  idx_order_items_order btree(order_id)
customers(id bigint PK, name text, city text)
  idx_customers_city btree(city)
```

### 2.2 数据形状（影响计划估算，故一并登记）

| 表 | 行数 | 关键分布 |
|---|---|---|
| `orders` | 20000 | `status`：`NEW`=13334 / `PAID`=6666；`created_at` 落在 2026-10-18 … 2026-10-31；`customer_id=42` 命中 10 行 |
| `order_items` | 40000 | `order_id` 均匀落到 `orders` |
| `customers` | 2000 | 50 个不同 `city` |

> **统计信息状态**：三张表均已 `ANALYZE`。这一点必须登记 —— 计划里的
> `Plan Rows` / `Total Cost` 依赖统计快照，同一条语句在 `ANALYZE` 前后可能给出不同的计划形态
> （例：`customer_id = 42` 在 `ANALYZE` 前估 12000 行、走 Bitmap Heap Scan；`ANALYZE` 后估 10 行、走 Index Only Scan）。
> §4 的「复现校验」结论均以**当前统计状态**为准。

## 3. 采集命令（可复制执行）

```bash
# 统一入口：WSL2 内的 PG 客户端 + 本机实例
PSQL=/usr/lib/postgresql/14/bin/psql
$PSQL -h 127.0.0.1 -p 5437 -U whaleaudit -d whaleaudit -At -f <sql文件> > <输出.json>
```

Git Bash 下调用需 `MSYS_NO_PATHCONV=1 wsl.exe -u bull bash -lc "…"`（否则 `/usr/lib/...` 会被
MSYS 路径改写；且 `export PATH=…` 在 `wsl.exe bash -lc` 内会被注入的 Windows PATH 破坏，
故一律使用 psql 绝对路径）。

`EXPLAIN (FORMAT JSON)` 的输出本身就是 2 空格缩进的 JSON，**直接落盘即为夹具文件**
（不需要二次格式化；不要用 `JSON.parse`/`JSON.stringify` 往返 —— 那会把
`"Startup Cost": 58.00` 变成 `58`，与原始采集不一致）。

## 4. 夹具来源登记（AC-021）

字段：文件 / 来源类型 / PG 主版本 / 语句 / 命令 / 日期 / 复现校验。

| 文件 | 类型 | PG | 语句 | 命令 | 日期 | 复现校验（2026-10-31 重跑） |
|---|---|---|---|---|---|---|
| `plan-hash-join.json` | 真实采集 | 14.24 | `SELECT o.id, c.name FROM orders o JOIN customers c ON o.customer_id = c.id WHERE o.status = 'PAID'` | `EXPLAIN (FORMAT JSON) <语句>` | 2026-10-31 | **逐字节一致** |
| `plan-merge-join.json` | 真实采集 | 14.24 | `SELECT o.id, oi.sku FROM orders o JOIN order_items oi ON o.id = oi.order_id ORDER BY o.id, oi.sku` | `EXPLAIN (FORMAT JSON) <语句>` | 2026-10-31 | **逐字节一致**（本文件已按当前统计状态重新采集） |
| `plan-gather.json` | 真实采集 | 14.24 | `SELECT count(*) FROM order_items oi JOIN orders o ON oi.order_id = o.id` | 先 `SET max_parallel_workers_per_gather=4; SET parallel_setup_cost=0; SET parallel_tuple_cost=0; SET min_parallel_table_scan_size=0;` 再 `EXPLAIN (FORMAT JSON) <语句>` | 2026-10-31 | **逐字节一致** |
| `plan-subquery-scan.json` | 真实采集 | 14.24 | `SELECT orders.id FROM orders WHERE customer_id IN (SELECT c.id FROM customers c GROUP BY c.id, c.city HAVING count(*) > 1)` | `EXPLAIN (FORMAT JSON) <语句>` | 2026-10-31 | **逐字节一致** |
| `plan-cte-scan.json` | 真实采集 | 14.24 | `WITH recent AS MATERIALIZED (SELECT id FROM orders WHERE created_at > now() - interval '1 day') SELECT count(*) FROM recent` | `EXPLAIN (FORMAT JSON) <语句>` | 2026-10-31 | **逐字节一致** |
| `plan-mixed-seq-index.json` | 真实采集 | 14.24 | `SELECT amount FROM orders o WHERE o.id = 42 UNION ALL SELECT amount FROM orders o2 WHERE o2.status = 'NEW'` | `EXPLAIN (FORMAT JSON) <语句>` | 2026-10-31 | **逐字节一致** |
| `plan-60-nodes.json` | **合成** | 14.24（基座） | 基座取自真实计划的两个片段：`Bitmap Heap Scan(customer_id = 42, idx_orders_customer)` 与 `Seq Scan(status = 'NEW')`；由一次性脚本扩展为 60 节点 / 深度 6 | 一次性生成脚本（已删除，不复用） | 2026-10-31 | 节点数 60 / 深度 6 由单测锁定 |

### 4.1 合成夹具为什么必须显式标注

`plan-60-nodes.json` 的用途是**规模边界**（60 节点、深度 6 → 验证节点数与深度上限的
接受/拒绝边界），不是「真实计划长什么样」。它的前两层来自真实 PG 计划，其余节点是生成的
（含刻意置空的 `Plans` 数组与按比例缩放的 `Plan Rows`）。

把合成夹具混进「真实采集」会造成两种误读：

1. 读者以为 PG 会产出 `Nested Loop` 带 3 个子节点（真实 PG 的 Nested Loop 只有 2 个）；
2. 后续有人拿它当「PG 计划形态」写断言，把生成器的产物当成契约。

因此它的来源类型在 §4 表格里写「合成」，且生成脚本**不复用**（一次性脚本已删除）：
边界测试只需要「一个足够大且结构已知」的计划，不需要可再生的生成器。

### 4.2 「逐字节一致」怎么验的

```bash
# 对每个夹具：重跑 §4 表中的命令 → 与仓库内文件做字节比较
node -e "const fs=require('fs');\
  const a=fs.readFileSync(process.argv[1],'utf8'), b=fs.readFileSync(process.argv[2],'utf8');\
  console.log(a===b?'IDENTICAL':'DIFF')" <重跑输出> <仓库夹具>
```

结果：`6/6` 真实夹具 `IDENTICAL`。

## 5. 本切片的边界

| 项 | 状态 |
|---|---|
| 真实 PG 实例 | 已就绪（`127.0.0.1:5437`） |
| 采集侧接入真实 PG | **未接入**：M2-B 才引入 `pg-real` Maven profile 做真实库冒烟 |
| `whale.audit.explain.enabled` | 仍默认关闭；M2-C 之前 PG 不进入采集路径 |
| 真实 PG 的失败路径（权限不足 / 查询超时） | **未验证**：留给 M2-C 的失败分类用例 |
