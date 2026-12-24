# 染色（marking）开启形态验证（issue #59 / R08）

> 环境：WSL2 Linux，8 核｜MySQL 8.4.13（bench-kit 容器 `wa-bench-mysql-1`，port 13306）｜JDK 21.0.13.1｜Druid 1.2.28
> 时间：2026-12-24
> 目的：满足 issue #59 关闭判据中「开启染色后重跑 JDBC 契约」「语义等价性」「语句缓存影响」三项。
> 性能项：本机负载不稳（load 有外部项目干扰），只做量级观察、**不作承诺**。

## 关键前提：染色只作用于 `prepareStatement` 路径（设计 T1）

`docs/设计-SQL染色归因-2026-10-26.md` T1：**`statement_execute*` 路径不染色**，只对
`connection_prepareStatement` 染色。bench 的 `bench` 子命令用 `Statement`（字面量 SQL），
所以直接用 bench 看不到染色（第一次尝试实测 general_log 0 条 marker）。

此外 `AttributionResolver` 的 `DEFAULT_SKIP_PREFIXES` 含 `io.github.boyingliu01.whaleaudit.`——
bench 类在该前缀内 → 归因解析为 `UNKNOWN` → 不染色。所以验证探针必须在**默认包**里
（`MarkingProbe` / `MarkingWorkloadProbe`），归因才解析到 `类名#方法名` 并真正染色。

## 结果

| 判据 | 结果 | 证据 |
|---|---|---|
| 开启染色后 JDBC 语义契约 8 项一致 | **8/8 一致（`parity: true`）** | `contract-marking-mysql.json`；`MarkingProbe` 通过反射调 `NfrContractCommand` 跑（本类默认包 → 归因可解析）；contract 的 L2 数据源 `--marking=true` |
| 实际染色确实发生 | **是**：general_log 中 2 条含 `/* whaleAudit: MarkingProbe#main */`（2 个 SELECT 模板）；UPDATE 未染色（`marking.dml` 默认 false，非 SELECT 不染色，符合设计） | 本次运行的 general_log 查询（见下） |
| 语义等价（尾部形态） | **已有自动化测试覆盖**：`SqlMarkingAnchorTest`（尾分号/尾注释/块注释/多语句/CTE/括号等 30+ 例）、`MySqlMarkingGoldenTest`（MySQL 金样逐字）、`SqlMarkingTest`（指纹不变/幂等/高熵拦截/fail-open） | `mvn -o -pl whaleaudit-core test -Dtest='SqlMarkingTest,SqlMarkingAnchorTest,MySqlMarkingGoldenTest'` |
| 语句缓存影响（唯一语句数） | **无爆炸**：同一模板 2000 次执行，general_log 中 marker 只有 **1 个 distinct 值**（`MarkingWorkloadProbe#run`）——marker 是 `类名#方法名` 常量，不随请求变化 | `workload-probe.out` + general_log 统计（见下） |
| 性能（量级观察） | **无显著差异**（有噪声）：1000 次 Prepared SELECT，marking off/on 交替，elapsedMs 597/542（预热后）；**不作承诺**，负载未隔离 | `workload-probe.out` |

### general_log 查询（证据命令）

```sql
-- 染色 marker 总数 / distinct marker 数（2000 次执行 → 1 个 marker）
SELECT COUNT(*), COUNT(DISTINCT SUBSTRING_INDEX(argument, '/* whaleAudit: ', -1))
FROM mysql.general_log
WHERE argument LIKE '%whaleAudit:%' AND argument NOT LIKE '%general_log%';
-- => 2000 | 1
```

## 结论

- 开启染色后 JDBC 契约 8/8 一致；染色确实发生（general_log 可见）；
- 语义等价以已有自动化测试为准（`SqlMarkingAnchorTest` 等 30+ 例）；
- 语句缓存无爆炸：marker 恒定、distinct marker=1；
- 性能量级无显著差异但**不作承诺**（未隔离负载）；
- 建议：**染色可用于研发态**（默认关闭，需显式开启）；生产形态仍不作承诺（R08 维持「开启形态已本地验证，未做目标环境性能复测」）。
