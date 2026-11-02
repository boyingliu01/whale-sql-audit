# 压测原始结果格式（v1）

> 所有 Phase B/C 报告的数字必须能从本格式的文件复算。
> 格式变更必须升 `schema_version`，并在变更记录中说明迁移方式。

一个 run 目录至少包含：

```
<run-id>/
├── run.json          # 本文件定义的汇总（必需）
├── timeseries.csv    # 稳态窗口时间序列（浸泡/资源测试必需）
├── env.txt           # collect-env.sh 输出（必需）
├── load.log          # 负载生成器日志（必需）
└── app.log           # 被测应用日志（截取关键窗口）
```

## 1. `run.json`

```json
{
  "schema_version": 1,
  "run_id": "phase-b-2026-11-10-mysql84-01",
  "campaign": "NFR-01B",
  "status": "valid",
  "invalid_reason": null,
  "artifact": {
    "commit": "be5fda3c6b3ee30a11992ca03e1ec5954be8410c",
    "dirty_paths": 0,
    "jar_sha256": "24ee0d21bf3c7071936c79f7a0ad0d73c0653b499dae7dca0033417d327e4394",
    "build_command": "mvn -pl whaleaudit-demo -am package -DskipTests",
    "whaleaudit_version": "0.8.0",
    "druid_version": "1.2.28",
    "jdk": "21.0.12.1"
  },
  "environment": {
    "label": "target-env",
    "os": "Ubuntu 24.04",
    "kernel": "6.8.0-xx-generic",
    "cpu_model": "Example CPU",
    "cpu_logical": 8,
    "memory_total": "16GiB",
    "container": {
      "runtime": "containerd",
      "cpu_limit": "2.0",
      "memory_limit": "2Gi",
      "cfs_quota_us": 200000,
      "cfs_period_us": 100000
    }
  },
  "database": {
    "product": "mysql",
    "version": "8.4.x",
    "rtt_p50_ms": 1.0,
    "rtt_injection": "toxiproxy latency 0.5ms/direction"
  },
  "load": {
    "mode": "open-loop",
    "rate_ops_s": 500,
    "threads": 32,
    "warmup_s": 120,
    "duration_s": 600,
    "seed": 20261110,
    "sql_mix": {
      "pk_select": 0.7,
      "join": 0.2,
      "insert": 0.1
    }
  },
  "groups": [
    {
      "id": "baseline",
      "state": "L0",
      "config": {}
    },
    {
      "id": "l2",
      "state": "L2",
      "config": {
        "whale.audit.enabled": "true",
        "whale.audit.env": "prod",
        "whale.audit.shadow": "(unset -> forced true)"
      }
    }
  ],
  "rounds": [
    {
      "round": 1,
      "order": ["l2", "baseline"],
      "metrics": {
        "baseline": {"tps": 500.0, "p50_ms": 1.02, "p99_ms": 2.10, "p999_ms": 3.40, "error_rate": 0.0, "cpu_ratio": 0.31},
        "l2":       {"tps": 499.0, "p50_ms": 1.03, "p99_ms": 2.12, "p999_ms": 3.55, "error_rate": 0.0, "cpu_ratio": 0.32}
      }
    }
  ],
  "verdicts": [
    {"budget_id": "L2-TPS-DROP", "value": 0.002, "judgement": "PASS", "evidence": "rounds[].metrics"},
    {"budget_id": "L2-P99-DELTA", "value_ms": 0.02, "judgement": "PASS", "evidence": "rounds[].metrics"},
    {"budget_id": "L2-NO-BLOCK", "value": 0, "judgement": "PASS", "evidence": "app.log block count"}
  ]
}
```

### 1.1 字段约束

| 字段 | 约束 |
|---|---|
| `status` | `valid` / `invalid`；`invalid` 必须写 `invalid_reason`，且不得进入报告判定 |
| `artifact.dirty_paths` | 必须为 0；否则报告必须列出手改文件与影响面 |
| `artifact.jar_sha256` | 必填，用于确认「测的就是要发布的」 |
| `environment.label` | `Reference` / `Production-like` / `target-env`；WSL2 只能写 Reference |
| `database.rtt_injection` | 直连写 `none`，注入必须写方法与每方向数值 |
| `load.mode` | 只接受 `open-loop`；`closed-loop` 结果不能用于 p99 承诺 |
| `rounds` | 至少 3 轮；`order` 记录随机化后的实际执行顺序 |
| `verdicts[].budget_id` | 必须存在于 `docs/nfr/nfr-budgets.yaml` |

### 1.2 有效性规则

1. 任一轮 baseline 的 TPS 与三轮中位数偏差 >5% → 整轮作废，重跑。
2. 任一轮出现 `error_rate > 0` 且非预期 → 整轮作废。
3. 应用日志出现 `whaleAudit filter 初始化失败` → 整轮作废（测的是 fail-open 路径）。
4. `status=invalid` 的 run 保留原始数据，但不得引用其数字。

## 2. `timeseries.csv`

稳态窗口每秒一行；用于资源泄漏与漂移判定。

```csv
timestamp_s,group,tps,p50_ms,p99_ms,p999_ms,cpu_ratio,heap_mb,threads,fd,pool_active,pool_wait
0,baseline,500.0,1.01,2.05,3.20,0.30,210,42,180,4,0
0,l2,499.8,1.02,2.07,3.25,0.31,235,43,181,4,0
```

| 列 | 单位 | 说明 |
|---|---|---|
| `timestamp_s` | 秒 | 相对稳态开始 |
| `group` | — | 对应 `run.json.groups[].id` |
| `tps` | ops/s | 该秒完成数（开环下应接近目标速率） |
| `p50_ms` / `p99_ms` / `p999_ms` | ms | HdrHistogram 该秒快照 |
| `cpu_ratio` | ratio | 进程/容器 CPU 使用率（0–1） |
| `heap_mb` | MB | Full GC 后堆占用（无 Full GC 时记录 used） |
| `threads` | count | JVM 线程数 |
| `fd` | count | 打开文件描述符数 |
| `pool_active` / `pool_wait` | count | 连接池活跃/等待数 |

## 3. 命名约定

```
<phase>-<yyyy-mm-dd>-<db><version>-<rtt>ms-<state>-<nn>
例：phase-b-2026-11-10-mysql84-rtt1-l2-01
```

- 同一 run-id 不得覆盖；重跑使用递增序号。
- 目录放在 `docs/nfr/data/<campaign>/<run-id>/`。
- 归档时必须包含 `env.txt`，否则报告不得引用。

## 4. 与报告的关系

报告第 4 节的每一行预算判定，都必须能在 `run.json.verdicts[]` 中找到同 ID 的条目；
报告第 5 节的分层数据来自 `rounds[]` 与 `timeseries.csv`。
不允许在报告中手工计算后直接写数字而不留原始文件。
