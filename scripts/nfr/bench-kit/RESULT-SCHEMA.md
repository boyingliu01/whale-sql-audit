# 压测原始结果格式（v2）

> 适用于 Phase B 起 `whaleaudit-bench` 的 `nfr` 子命令输出。
> v1 的 `run.json` 是 Phase A 的骨架约定，实际从未产出；v2 以本文件为准，
> 差异见 §5。格式变更必须升版本号，并在报告变更记录中说明。

所有报告数字必须能从本目录的原始文件复算；报告不得手写未落盘的中间计算。

---

## 1. 原始文件

每个子命令输出一个 JSON 文件，顶层 `kind` 标识类型：

| `kind` | 来源 | 用途 |
|---|---|---|
| `l2-ab` | `bench` | A/B 延迟、吞吐、审计计数、CPU |
| `fault-matrix` | `fault` | fail-open 故障矩阵 |
| `jdbc-contract` | `contract` | JDBC 语义契约 |
| `resource-lifecycle` | `lifecycle` | 开关与稳态资源观察 |

### 1.1 `l2-ab`

```json
{
  "kind": "l2-ab",
  "mode": "l2",
  "env": {
    "capturedAt": "2026-11-02T11:43:10Z",
    "commit": "<git sha>",
    "gitDirty": true,
    "artifactSha256": "<bench jar sha256>",
    "druidVersion": "1.2.28",
    "jdkVersion": "17.0.20.1",
    "javaVm": "OpenJDK 64-Bit Server VM 17.0.20.1+1",
    "jvmArgs": "-Xms1g -Xmx1g -XX:+AlwaysPreTouch",
    "os": "Linux ... WSL2 amd64",
    "processors": 8,
    "maxHeapBytes": 1073741824,
    "db": "mysql",
    "dbVersion": "8.4.13",
    "injectedRttMs": 2.0,
    "loadSeed": 20261102
  },
  "config": {
    "threads": 8, "rateOpsPerSec": 200.0,
    "warmupSeconds": 60, "durationSeconds": 60,
    "rows": 10000, "seed": 20261102, "injectedRttMs": 2
  },
  "result": {
    "completed": 12008, "failed": 0, "lateOps": 13, "elapsedMs": 60308,
    "throughputOpsPerSec": 199.1,
    "p50Us": 3779, "p90Us": 10391, "p99Us": 13607,
    "p999Us": 14079, "maxUs": 23103
  },
  "ops": { "point": {"...": "同 result"}, "join": {}, "range": {}, "update": {} },
  "audit": {
    "auditEnabled": true,
    "evaluationsBefore": 12012, "evaluationsAfter": 24020,
    "evaluationsDelta": 12008,
    "blockedDelta": 0, "shadowDelta": 0, "internalErrorsDelta": 0,
    "allEvaluated": true, "noBlock": true, "noInternalError": true
  },
  "cpu": {
    "cpuAvailable": true,
    "processCpuSeconds": 4.24,
    "avgCoresUsed": 0.0703,
    "cpuMicrosPerOp": 353.1
  }
}
```

字段约束：

| 字段 | 约束 |
|---|---|
| `env.commit` / `env.gitDirty` | 容器内无 git 时由跑批脚本从宿主机注入；dirty 必须在报告列出手改文件 |
| `env.artifactSha256` | 被测 bench jar 的 SHA-256；与构建产物对不上则整份证据无效 |
| `env.injectedRttMs` | 直连为 0；注入时记录标称值（实现见 bench-kit README） |
| `config.rateOpsPerSec` | `>0` 为开环恒定速率；`0` 为不设速率的闭环饱和，只用于 TPS 对比 |
| `result.p99Us` | HdrHistogram 的 p99；禁止用平均值替代 |
| `result.lateOps` | 发起时刻晚于计划时刻超过 1ms 的次数；开环下应接近 0 |
| `audit.evaluationsDelta` | 测量窗口内的审计判定次数；L2 下应 ≥ `completed` |
| `audit.blockedDelta` | 测量窗口内被阻断的 SQL 次数；L2 必须为 0 |
| `audit.internalErrorsDelta` | 审计器自身异常次数；必须为 0 |
| `audit.allEvaluated` | JMX 不可读或计数倒退时为 false，整轮作废 |

### 1.2 `fault-matrix`

`scenarios[]` 每项含 `id`、`expected`、`passed`、`detail`、`observations`；
`summary` 给出 `total/passed/allPassed`。任一场景 `passed=false` 即整份失败。

### 1.3 `jdbc-contract`

`checks[]` 每项含 `id`、`baseline`、`l2`、`matched`；`summary.parity` 为全等判定。
覆盖结果集行与哈希、元数据、参数个数、更新计数、自增键、批处理、回滚、错误 SQLState。

### 1.4 `resource-lifecycle`

`observations` 含 `threadsBefore/AfterCycles/AfterSteady`、`mbeans*`、
`maxThreadsDuringSteady`、`destroyMillisMax/Avg`、`queryFailures`；
`invariants` 给出 `passed` 与逐项 `passed` 原因。

---

## 2. 聚合结果

`analyze-phase-b.py` 只接受本次跑批参数（`warmupSeconds` 匹配）的文件，
按「每轮配对 delta → 3 轮取中位数」生成：

- `summary.json`：机器可读，含每个条件的 baseline/L2 中位数、逐轮配对值、预算输入；
- `summary.md`：人手读表，报告第 4/5 节直接引用。

配对口径：

| 指标 | 计算 |
|---|---|
| TPS 降幅 | `1 - L2_tps / baseline_tps`，逐轮配对后取中位数 |
| p99 增量 | `L2_p99 - baseline_p99`（µs），整体与四种 SQL 分别计算 |
| CPU 增量 | `(L2_cpuMicrosPerOp - baseline_cpuMicrosPerOp) / baseline_cpuMicrosPerOp` |

---

## 3. 有效性规则

1. **基线漂移**：同一条件的 baseline 吞吐在三轮间的 `(max-min)/median > 5%` → 该条件判 INVALID，
   不得引用其数字。p99 漂移只作质量披露，不触发作废（预算的 `invalid_if` 只约束吞吐）。
2. **失败**：任一轮 `failed > 0`、`blockedDelta > 0`、`internalErrorsDelta > 0` 或
   `allEvaluated=false` → 该条件判 INVALID。
3. **轮次不足**：少于 3 轮配对 → 判 INVALID，不得用 1–2 轮结果下结论。
4. **参数不匹配**：`warmupSeconds` 与全量跑批不一致的文件（如冒烟残留）由聚合脚本排除。
5. **开环迟到**：`lateOps` 非 0 时必须在报告披露比例；迟到已计入延迟（intended-start），
   不会低估尾部。

---

## 4. 命名与归档

- 延迟/吞吐：`latency-<db>-rtt<ms>-<mode>-r<round>.json`、
  `saturation-<db>-rtt<ms>-<mode>-r<round>.json`；
- A 模式参考：`a-mode-<db>-r<round>.json`；
- 故障/契约/生命周期：`fault-<db>.json`、`contract-<db>.json`、`lifecycle-<db>.json`；
- 目录固定为 `docs/nfr/data/<campaign>/<date>/`，不得覆盖历史跑批；
- 同目录保留 `run-campaign.sh`、`environment.txt`、`campaign.log` 与分析脚本。

---

## 5. 与 v1 骨架的差异

| v1 设想 | v2 实际 | 原因 |
|---|---|---|
| 每 run 一个目录、`run.json` 汇总 | 每条件每轮一个 JSON | 原始粒度更细，聚合可复算 |
| `timeseries.csv` | 仅 `lifecycle` 采样 | Phase B 不做 72h 浸泡，时间序列属 Phase C |
| 目录含 `env.txt` | 指纹内嵌在每份 JSON | 避免结果与指纹分离后错配 |
| `load.mode` 只允许 open-loop | 增加 `rate=0` 饱和组 | TPS 预算需要无速率上限的对照 |
| `verdicts[]` 写在 run 内 | 由 `analyze-phase-b.py` 生成 | 判定口径集中一处，避免手填 |
