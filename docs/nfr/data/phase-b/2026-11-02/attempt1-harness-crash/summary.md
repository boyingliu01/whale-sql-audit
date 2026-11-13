# Phase B 汇总（自动生成，勿手改）

生成时间：2026-11-02T12:34:12Z

## 饱和吞吐（预热 60s / 测量 30s）

| 条件 | baseline (ops/s) | L2 (ops/s) | TPS 降幅 | CPU 百分点 | 基线漂移 | 有效 |
|---|---|---|---|---|---|---|
| mysql-rtt0 | n/a | n/a | n/a | n/a | 0.00% | 是 |
| mysql-rtt2 | n/a | n/a | n/a | n/a | 0.00% | 是 |
| postgresql-rtt0 | n/a | n/a | n/a | n/a | 0.00% | 是 |
| postgresql-rtt2 | n/a | n/a | n/a | n/a | 0.00% | 是 |

## 开环 p99（预热 60s / 测量 60s / 200 ops/s）

| 条件 | baseline p99 (µs) | L2 p99 (µs) | 增量 (µs) | point | join | range | update | CPU 百分点 | p99 漂移 | 有效 |
|---|---|---|---|---|---|---|---|---|---|---|
| mysql-rtt0 | 11159 | 11271 | +216 | +120 | +122 | +146 | +256 | +1.17 | 4.23% | 是 |
| mysql-rtt2 | 13367 | 18159 | +4848 | +76 | +84 | -12 | +216 | +0.31 | 1.02% | 是 |
| postgresql-rtt0 | 5999 | 5939 | -220 | -34 | +62 | +148 | +44 | +0.93 | 25.00% | 是 |
| postgresql-rtt2 | 8655 | 8455 | -224 | -44 | -44 | -36 | -360 | +0.92 | 2.77% | 是 |

## 按 SQL 类型：增量与 A/A 噪声带（µs）

「基线轮间极差」是同一配置重复测量自身的波动；增量落在该范围内即不可归因于组件。

| 条件 | 类型 | baseline p99 | L2 p99 | 增量 | 基线轮间极差 | 增量在噪声带内 |
|---|---|---|---|---|---|---|
| mysql-rtt0 | point | 2143 | 2163 | +120 | 344 | 是 |
| mysql-rtt0 | join | 2117 | 2291 | +122 | 322 | 是 |
| mysql-rtt0 | range | 2251 | 2445 | +146 | 334 | 是 |
| mysql-rtt0 | update | 13743 | 13999 | +256 | 7088 | 是 |
| mysql-rtt2 | point | 4883 | 4955 | +76 | 72 | 否 |
| mysql-rtt2 | join | 4979 | 4987 | +84 | 116 | 是 |
| mysql-rtt2 | range | 5035 | 5023 | -12 | 96 | 是 |
| mysql-rtt2 | update | 16375 | 22303 | +216 | 10208 | 是 |
| postgresql-rtt0 | point | 2999 | 2975 | -34 | 324 | 是 |
| postgresql-rtt0 | join | 3045 | 3163 | +62 | 362 | 是 |
| postgresql-rtt0 | range | 3269 | 3417 | +148 | 334 | 是 |
| postgresql-rtt0 | update | 7447 | 8103 | +44 | 1908 | 是 |
| postgresql-rtt2 | point | 5751 | 5707 | -44 | 424 | 是 |
| postgresql-rtt2 | join | 5883 | 5863 | -44 | 404 | 是 |
| postgresql-rtt2 | range | 6163 | 6191 | -36 | 724 | 是 |
| postgresql-rtt2 | update | 10351 | 9991 | -360 | 608 | 是 |

## A 模式参考（直连，可阻断）

| 库 | baseline p99 (µs) | A p99 (µs) | 增量 (µs) | 阻断次数 | 内部异常 |
|---|---|---|---|---|---|
| mysql | 11159 | n/a | n/a | 0 | 0 |
| postgresql | 5999 | n/a | n/a | 0 | 0 |

## 复测窗口（mysql-rtt2）

首轮 r1–r3 按预登记判定；r4–r6 是观察到异常后追加的复测，分开披露，不合并掩盖。

| 条件 | 窗口 | 轮数 | baseline p99 | L2 p99 | 增量 | 基线轮间极差 |
|---|---|---|---|---|---|---|
| mysql-rtt0 | 首轮 | 3 | 11159 | 11271 | +216 | 472 |
| mysql-rtt2 | 首轮 | 3 | 13367 | 18159 | +4848 | 136 |
| postgresql-rtt0 | 首轮 | 3 | 5999 | 5939 | -220 | 1500 |
| postgresql-rtt2 | 首轮 | 3 | 8655 | 8455 | -224 | 240 |

## fail-open 故障矩阵

| 库 | 用例 | 期望 | 通过 | 观测 |
|---|---|---|---|---|

## JDBC 语义契约

| 库 | 检查 | 基线观测 | L2 观测 | 一致 |
|---|---|---|---|---|

## 资源生命周期

| 库 | 循环 | 线程 before/after/steady | MBean before/after/steady | destroy 最大(ms) | 四项不变量 | 通过 |
|---|---|---|---|---|---|---|

## L0 发布门禁（真实构建）

| 方向 | 总体 | 逐项 | 退出码 |
|---|---|---|---|

## 预算判定输入

```json
{
  "L2-TPS-DROP": {
    "hardLimit": 0.05,
    "target": 0.02,
    "worstMedian": null,
    "perCondition": {},
    "validConditions": 0,
    "totalConditions": 4
  },
  "L2-P99-DELTA": {
    "hardLimitMs": 2.0,
    "worstMedianUs": 4848,
    "overallPerCondition": {
      "mysql-rtt0": 216,
      "mysql-rtt2": 4848,
      "postgresql-rtt0": -220,
      "postgresql-rtt2": -224
    },
    "firstRunWorstMedianUs": 4848,
    "retestWorstMedianUs": null
  },
  "L2-CPU-DELTA": {
    "hardLimit": 0.05,
    "worstMedian": 0.011696326484959912,
    "basis": "开环同速率组的 avgCoresUsed 差值（绝对百分点）"
  },
  "L2-NO-BLOCK": {
    "allInvariantsOk": true,
    "lateOpsTotal": 843
  }
}
```
