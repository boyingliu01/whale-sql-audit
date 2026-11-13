# Phase B 汇总（自动生成，勿手改）

生成时间：2026-11-02T16:08:18Z
性能数据制品 SHA（共 60 个结果文件）：f5e20c5d304efc0381c4572f265ea0b657c689a4c9038fd95a04f7285989d906×60；一致性：是
功能证据制品 SHA（共 6 个结果文件）：d59a5f1ad1da9e91394f6839a373c9f765df1cab4e28af818d7a7068ab3796ce×6；一致性：是

## 饱和吞吐（预热 60s / 测量 30s）

| 条件 | baseline (ops/s) | L2 (ops/s) | TPS 降幅 | CPU 百分点 | 基线漂移 | 有效 |
|---|---|---|---|---|---|---|
| mysql-rtt0 | 1964.3 | 1897.9 | 9.66% | +2.35 | 18.80% | 否 |
| mysql-rtt2 | 1257.2 | 1229.0 | 0.66% | +2.01 | 3.00% | 是 |
| postgresql-rtt0 | 4732.6 | 4641.7 | 1.92% | +11.39 | 13.06% | 否 |
| postgresql-rtt2 | 2051.0 | 2042.1 | 0.71% | +5.42 | 2.29% | 是 |

## 开环 p99（首轮 r1–r3，预热 60s / 测量 60s / 200 ops/s）

判定窗口是预登记的首轮；追加的复测只用于回答「异常是否可复现」，见下方复测窗口。

| 条件 | baseline p99 (µs) | L2 p99 (µs) | 增量 (µs) | point | join | range | update | CPU 百分点 | 基线漂移 | 有效 |
|---|---|---|---|---|---|---|---|---|---|---|
| mysql-rtt0 | 11887 | 11935 | -120 | -98 | -152 | -56 | -856 | +0.68 | 5.72% | 是 |
| mysql-rtt2 | 14895 | 14255 | -472 | -148 | -208 | +48 | -7824 | +1.05 | 12.84% | 是 |
| postgresql-rtt0 | 6095 | 7115 | -104 | +34 | -12 | +2 | -356 | +0.30 | 172.01% | 是 |
| postgresql-rtt2 | 8679 | 21407 | +13248 | +484 | -20 | +452 | +22384 | +1.32 | 7.37% | 是 |

## 按 SQL 类型：增量与 A/A 噪声带（µs）

「基线轮间极差」是同一配置重复测量自身的波动；增量落在该范围内即不可归因于组件。

| 条件 | 类型 | baseline p99 | L2 p99 | 增量 | 基线轮间极差 | 增量在噪声带内 |
|---|---|---|---|---|---|---|
| mysql-rtt0 | point | 2255 | 2157 | -98 | 549 | 是 |
| mysql-rtt0 | join | 2335 | 2183 | -152 | 381 | 是 |
| mysql-rtt0 | range | 2297 | 2241 | -56 | 445 | 是 |
| mysql-rtt0 | update | 14815 | 13959 | -856 | 4200 | 是 |
| mysql-rtt2 | point | 5043 | 4963 | -148 | 364 | 是 |
| mysql-rtt2 | join | 4975 | 4999 | -208 | 400 | 是 |
| mysql-rtt2 | range | 5115 | 5163 | +48 | 392 | 是 |
| mysql-rtt2 | update | 23727 | 15863 | -7824 | 13416 | 是 |
| postgresql-rtt0 | point | 2603 | 2945 | +34 | 1077 | 是 |
| postgresql-rtt0 | join | 2869 | 3067 | -12 | 1126 | 是 |
| postgresql-rtt0 | range | 3289 | 3291 | +2 | 1050 | 是 |
| postgresql-rtt0 | update | 7579 | 11079 | -356 | 18360 | 是 |
| postgresql-rtt2 | point | 5711 | 5803 | +484 | 532 | 是 |
| postgresql-rtt2 | join | 5839 | 5819 | -20 | 456 | 是 |
| postgresql-rtt2 | range | 5995 | 6447 | +452 | 224 | 否 |
| postgresql-rtt2 | update | 10015 | 31711 | +22384 | 1320 | 否 |

## A 模式参考（直连，可阻断）

| 库 | baseline p99 (µs) | A p99 (µs) | 增量 (µs) | 阻断次数 | 内部异常 |
|---|---|---|---|---|---|
| mysql | 11887 | 17183 | +5184 | 0 | 0 |
| postgresql | 6095 | 8295 | +2104 | 0 | 0 |

## 复测窗口

首轮 r1–r3 按预登记判定；rN（N>3）是观察到异常后追加的复测，分开披露，不合并掩盖。 复测只回答「异常是否可复现」，不改写首轮判定。

| 条件 | 窗口 | 轮数 | baseline p99 | L2 p99 | 增量 | 基线轮间极差 |
|---|---|---|---|---|---|---|
| mysql-rtt0 | 首轮 | 3 | 11887 | 11935 | -120 | 680 |
| mysql-rtt2 | 首轮 | 3 | 14895 | 14255 | -472 | 1912 |
| postgresql-rtt0 | 首轮 | 3 | 6095 | 7115 | -104 | 10484 |
| postgresql-rtt2 | 首轮 | 3 | 8679 | 21407 | +13248 | 640 |
| postgresql-rtt2 | 复测 | 3 | 10879 | 10999 | +120 | 13344 |

## fail-open 故障矩阵

| 库 | 用例 | 期望 | 通过 | 观测 |
|---|---|---|---|---|
| mysql | FI-SHADOW-FORCED | env=prod 下 error 级违规只记录不阻断 | 是 | 违规被记为 shadow，业务 SQL 正常返回 |
| mysql | FI-EXPLAIN-QUEUE | EXPLAIN 队列饱和不阻塞、不影响业务结果 | 是 | 队列满时 submit 仍立即返回 |
| mysql | FI-EXPLAIN-DIALECT | 不支持的 EXPLAIN 方言只关闭旁路，不影响主 SQL | 是 | 在 mysql 上配置 postgresql 方言，主查询正常 |
| mysql | FI-CONFIG-MISSING | 外部配置不存在时跳过并继续审计 | 是 | 缺失文件只告警，审计链路正常 |
| mysql | FI-CONFIG-INVALID | 配置非法导致 Filter 初始化失败时整体 fail-open | 是 | 配置被拒绝，连接池与业务 SQL 仍可用 |
| mysql | FI-CONFIG-RELOAD-KEEP-LAST | 损坏配置 reload 失败时保留旧配置 | 是 | reload 返回 false，旧配置与版本号不变 |
| mysql | FI-DB-ERROR | 数据库错误原样抛给业务，不被审计吞掉 | 是 | SQLState 42S02 正常传播 |
| mysql | A-BLOCK-WORKS | env=dev + shadow=false + error 时违规确实被阻断 | 是 | 违规抛 SQLException，合规 SQL 不受影响 |
| postgresql | FI-SHADOW-FORCED | env=prod 下 error 级违规只记录不阻断 | 是 | 违规被记为 shadow，业务 SQL 正常返回 |
| postgresql | FI-EXPLAIN-QUEUE | EXPLAIN 队列饱和不阻塞、不影响业务结果 | 是 | 队列满时 submit 仍立即返回 |
| postgresql | FI-EXPLAIN-DIALECT | 不支持的 EXPLAIN 方言只关闭旁路，不影响主 SQL | 是 | 在 postgresql 上配置 oracle 方言，主查询正常 |
| postgresql | FI-CONFIG-MISSING | 外部配置不存在时跳过并继续审计 | 是 | 缺失文件只告警，审计链路正常 |
| postgresql | FI-CONFIG-INVALID | 配置非法导致 Filter 初始化失败时整体 fail-open | 是 | 配置被拒绝，连接池与业务 SQL 仍可用 |
| postgresql | FI-CONFIG-RELOAD-KEEP-LAST | 损坏配置 reload 失败时保留旧配置 | 是 | reload 返回 false，旧配置与版本号不变 |
| postgresql | FI-DB-ERROR | 数据库错误原样抛给业务，不被审计吞掉 | 是 | SQLState 42P01 正常传播 |
| postgresql | A-BLOCK-WORKS | env=dev + shadow=false + error 时违规确实被阻断 | 是 | 违规抛 SQLException，合规 SQL 不受影响 |

## JDBC 语义契约

| 库 | 检查 | 基线观测 | L2 观测 | 一致 |
|---|---|---|---|---|
| mysql | queryRows | rows=200;sha256=5e7a71dec75ef0ef9d72ed4a99c98a33565c691c4d9bbc81de40815b1840d553 | rows=200;sha256=5e7a71dec75ef0ef9d72ed4a99c98a33565c691c4d9bbc81de40815b1840d553 | 是 |
| mysql | metadata | columns=3;id:BIGINT:0;order_no:VARCHAR:0;amount:DECIMAL:0 | columns=3;id:BIGINT:0;order_no:VARCHAR:0;amount:DECIMAL:0 | 是 |
| mysql | parameterCount | 2 | 2 | 是 |
| mysql | updateCount | 3 | 3 | 是 |
| mysql | generatedKeys | generatedKeys=3 | generatedKeys=3 | 是 |
| mysql | batchCounts | statements=50;knownSum=0;successNoInfo=50 | statements=50;knownSum=0;successNoInfo=50 | 是 |
| mysql | rollback | before=50;after=50 | before=50;after=50 | 是 |
| mysql | errorSqlState | sqlState=23000;vendorCode=1062 | sqlState=23000;vendorCode=1062 | 是 |
| postgresql | queryRows | rows=200;sha256=5e7a71dec75ef0ef9d72ed4a99c98a33565c691c4d9bbc81de40815b1840d553 | rows=200;sha256=5e7a71dec75ef0ef9d72ed4a99c98a33565c691c4d9bbc81de40815b1840d553 | 是 |
| postgresql | metadata | columns=3;id:int8:0;order_no:varchar:0;amount:numeric:0 | columns=3;id:int8:0;order_no:varchar:0;amount:numeric:0 | 是 |
| postgresql | parameterCount | 2 | 2 | 是 |
| postgresql | updateCount | 3 | 3 | 是 |
| postgresql | generatedKeys | generatedKeys=3 | generatedKeys=3 | 是 |
| postgresql | batchCounts | statements=50;knownSum=50;successNoInfo=0 | statements=50;knownSum=50;successNoInfo=0 | 是 |
| postgresql | rollback | before=50;after=50 | before=50;after=50 | 是 |
| postgresql | errorSqlState | sqlState=23505;vendorCode=0 | sqlState=23505;vendorCode=0 | 是 |

## 资源生命周期

| 库 | 循环 | 线程 before/after/steady | MBean before/after/steady | 稳态峰值 线程/MBean | destroy 最大(ms) | 四项不变量 | 通过 |
|---|---|---|---|---|---|---|---|
| mysql | 10 × 30s | 0 / 0 / 0 | 0 / 0 / 0 | 1 / 3 | 0 | 全部成立 | 是 |
| postgresql | 10 × 30s | 0 / 0 / 0 | 0 / 0 / 0 | 1 / 3 | 0 | 全部成立 | 是 |

## L0 发布门禁（真实构建）

| 方向 | 总体 | 逐项 | 退出码 |
|---|---|---|---|
| 正向（prod 制品） | PASS | L0-DEP-TREE=PASS; L0-ARTIFACT=PASS; L0-FILTERS=PASS; L0-STARTUP-LOG=PASS; L0-RUNTIME=PASS; L0-SBOM=PASS | 0 |
| 反向（dev 冒充 prod） | FAIL | L0-DEP-TREE=FAIL; L0-ARTIFACT=FAIL; L0-FILTERS=FAIL; L0-STARTUP-LOG=FAIL; L0-RUNTIME=FAIL; L0-SBOM=FAIL | 1 |

## 预算判定输入

```json
{
  "L2-TPS-DROP": {
    "hardLimit": 0.05,
    "target": 0.02,
    "worstMedian": 0.007097427798940847,
    "perCondition": {
      "mysql-rtt2": 0.006602827505750142,
      "postgresql-rtt2": 0.007097427798940847
    },
    "validConditions": 2,
    "totalConditions": 4
  },
  "L2-P99-DELTA": {
    "hardLimitMs": 2.0,
    "worstMedianUs": 22384,
    "overallPerCondition": {
      "mysql-rtt0": -120,
      "mysql-rtt2": -472,
      "postgresql-rtt0": -104,
      "postgresql-rtt2": 13248
    },
    "firstRunWorstMedianUs": 22384,
    "retestWorstMedianUs": 444,
    "judgedWorstMedianUs": 22384,
    "basis": "判定取预登记首轮 3 轮（overall + 4 类 SQL 的最差中位数）；复测窗口只作可复现性披露"
  },
  "L2-CPU-DELTA": {
    "hardLimit": 0.05,
    "worstMedian": 0.013234242153592798,
    "basis": "开环同速率组的 avgCoresUsed 差值（绝对百分点），取预登记首轮 3 轮"
  },
  "L2-NO-BLOCK": {
    "allInvariantsOk": true,
    "lateOpsTotal": 3228
  }
}
```
