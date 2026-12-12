# issue #23 夹具重采样（2026-12-12）

> 目的：满足 issue #23 建议动作 1「把 `now()` 换成固定时间戳谓词重新采集，
> 使 `Plan Rows` 可复现」。

## 复现原缺陷

环境：PostgreSQL **16.15**，`TimeZone=Etc/UTC`（用仓库自带 bench-kit 启动）。

构造一张 5000 行的 `orders`（`created_at` 从 2026-10-20 到 2026-10-23）：

| 谓词 | `Plan Rows` | 说明 |
|---|---|---|
| `created_at > now() - interval '1 day'` | **1** | `now()` 是 2026-12-12，数据在 10 月，1 天窗口内无数据 |
| `created_at > TIMESTAMP '2026-10-20 00:00:00'` | **5000** | 固定谓词，但覆盖全表 → 计划变成 `Seq Scan` |

第二行说明了一个**issue 没提到的陷阱**：直接把 `now()` 换成「覆盖全表」的固定值，
虽然可复现了，但**计划形态从 `Index Scan` 变成了 `Seq Scan`**——
那会让这份夹具不再覆盖它原本要覆盖的形态。

issue 里提醒过「先确认 `Node Type` 是否仍被覆盖」，实测确认了这个风险是真实的。

## 采用的方案：固定且**有选择性**的谓词

`created_at > TIMESTAMP '2026-10-23 09:00:00'`（数据末尾之前，约 2.8% 的行）：

```
Index Scan idx_orders_created_at  Rows=140   Index Cond=(created_at > '2026-10-23 09:00:00'::timestamp)
CTE Scan recent                   Rows=140
```

同时满足三个条件：

1. **可复现**——连采三次都是 `[140,140]`，不随当前时间变化；
2. **形态保留**——`Index Scan` 与 `CTE Scan` 都还在（`PgPlanNormalizerTest` 断言的正是这两个）；
3. **`Index Cond` 固定**——不再含 `now()`，PG 输出的文本也稳定了。

## 对照

`now()` 版本连采三次也是 `[1,1]`（在**同一天内**它同样稳定），但它的问题不是「采集不稳定」，
而是**跨时间不稳定**：`now()` 随真实时间走，一旦数据分布相对它发生变化，
`Plan Rows` 就变。Phase C 记录到的 1600 → 1400 → 285 正是这条路径。

所以判据不能是「连采几次一样」，而是「与当前时刻无关」。

## 用工具复核

用 `scripts/pg-plan-compare.py`（issue #23 判据 3 的产物）对比新旧夹具：

```
WARN  root/1: Plan Rows 1600 → 140（比值 11.43 > 容差 5.0） —— 估算漂移
结果：契约字段一致（3 个节点已逐节点比对），8 处估算告警
```

**契约字段一致、估算量变化**，正是这次重采样想要的结果：
`Node Type` / `Index Name` 不变（形态没变），`Plan Rows` 变了（数据规模变了）。

若工具把 `Plan Rows` 当契约字段判，这次重采样会被误报成「契约漂移」——
那正是它区分两类字段的意义。

## 仍未完成

issue 的建议动作 2/4 涉及「给 §5.1 来源表增加服务端时区列」「复核时记录
`now()` / `TimeZone` / `max(created_at)`」。那是**验证清单文档**的改动，
本轮只处理了夹具本身。

## 复现

```bash
cd scripts/nfr/bench-kit
docker compose -p wa-verify -f docker-compose.yml -f <override-ports.yml> up -d postgres
# 建表（见 issue #23 正文的 orders 定义）+ ANALYZE
PGPASSWORD=bench psql -h 127.0.0.1 -p 15432 -U bench -d bench -tAc \
  "EXPLAIN (FORMAT JSON) WITH recent AS MATERIALIZED \
   (SELECT id FROM orders WHERE created_at > TIMESTAMP '2026-10-23 09:00:00') \
   SELECT count(*) FROM recent" | jq '.'
```
