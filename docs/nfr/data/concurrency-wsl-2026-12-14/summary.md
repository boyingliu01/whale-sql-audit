# 并发扫描复测汇总（issue #55 / R03）

> 生成于 2026-12-14T00:31:01Z｜WSL2 Linux（非共享核的目标环境近似）｜轮次 3

## 环境

| 项 | 值 |
|---|---|
| 提交 | `eac10ff1f309381b2af65133b1f6a55feaf6ab9b`（gitDirty=True） |
| OS | Linux 6.18.58.1-microsoft-standard-WSL2 amd64 |
| 核数 | 8 |
| JDK / Druid | 21.0.13.1 / 1.2.28 |
| 数据库 | 8.4.13, PostgreSQL 16.15 (Debian 16.15-1.pgdg13+2) on x86_64-pc-linux-gnu, compiled by gcc (Debian 14.2.0-19) 14.2.0, 64-bit |

## 验收

**60/60 组通过**

## L2/baseline 吞吐比 vs A/A 噪声带

> `withinNoise=true` 表示该比值落在**同一配置重复运行**的波动范围内，
> 即「看不出审计的系统性影响」——这比拿一个固定百分比当阈值更诚实。

| 库 | 线程 | L2/baseline | A/A 噪声带 | 落在噪声内 |
|---|---|---|---|---|
| mysql | 1 | 1.084 | ±80.49% | ✅ |
| mysql | 8 | 1.068 | ±30.39% | ✅ |
| mysql | 32 | 1.0614 | ±63.35% | ✅ |
| mysql | 64 | 1.0877 | ±60.44% | ✅ |
| mysql | 128 | 1.0552 | ±51.17% | ✅ |
| postgresql | 1 | 0.8718 | ±53.5% | ✅ |
| postgresql | 8 | 0.9297 | ±84.67% | ✅ |
| postgresql | 32 | 0.9446 | ±10.13% | ✅ |
| postgresql | 64 | 0.9576 | ±9.54% | ✅ |
| postgresql | 128 | 0.9804 | ±8.55% | ✅ |

