# 并发扫描复测（issue #55 / R03 / NFR-02）

> 环境：WSL2 Linux，8 核
> 与 Phase C（2026-11-03）的关键差别：**多轮**（用于算 A/A 噪声带）

## 为什么需要多轮

Phase C 是**单轮**筛查，结论 `PARTIAL`，R03 不关闭。原因不是数据不好，而是
**单轮数据无法回答「分层增量是否大于噪声」**：

- 若只用单轮算出一个 L2/baseline 比值（如 0.915），读者无法判断
  「这 8.5% 是审计造成的，还是同一配置重复跑本来就有 ±8.5% 的波动」；
- 本批跑 3 轮，用**同一配置重复运行之间的极差**作为噪声带，
  再把 L2/baseline 比值与之并列——比值落在噪声带内就说「看不出系统性影响」。

这比拿一个固定百分比当阈值更诚实，也是 issue #55 关闭判据第 3 条要的
「分层增量需与 A/A 轮间极差比较（不要另起算法）」。

## 环境前提（issue 要求披露）

| 项 | 值 |
|---|---|
| 内核 | WSL2（`6.18.58.1-microsoft-standard-WSL2`） |
| 核数 | 8 |
| MySQL | 8.4.13，`max_connections=500` |
| PostgreSQL | 16.15，`max_connections=500` |

**128 线程需要 132 条连接**（池容量 = threads + 4）。两个库都上调到 500，
因此 128 档不会被连接数限制掩盖。若目标环境仍是默认（PG 100 / MySQL 151），
128 档必须先上调，否则测出来的是连接数瓶颈而不是并发扩展性。

## 关于「WSL2 是否算目标环境」

issue 原文要求「非 WSL2 共享核」的目标环境。**WSL2 不是目标环境**，
但它是 Linux，比原 Phase C 的 Windows 环境更接近目标。本批的价值在于：

- 补齐了**多轮 + A/A 噪声带**这个方法论缺口（原单轮没有）；
- 在 Linux 内核上复核了 20 组验收判据。

**它仍不能替代目标环境复测**——网络、容器编排、配置下发通道都与目标不同。
本批结论写作 `PARTIAL (Linux confirmed, target-cluster pending)`，不声称关闭 R03。

## 结果

**60/60 组验收通过**（3 轮 × 2 库 × 2 模式 × 5 档），全部退出码 0、
0 失败、L2 0 阻断、0 内部异常、池借出归零。

| 库 | 线程 | L2/baseline | A/A 噪声带（含首轮） | 排除首轮 |
|---|---|---|---|---|
| mysql | 1 | 1.084 | ±80.49% | 1.177 / ±55.84% |
| mysql | 8 | 1.068 | ±30.39% | 1.079 / ±23.48% |
| mysql | 32 | 1.061 | ±63.35% | 1.050 / ±48.82% |
| mysql | 64 | 1.088 | ±60.44% | 1.055 / ±55.06% |
| mysql | 128 | 1.055 | ±51.17% | 1.025 / ±24.23% |

（PG 见 `summary.md`；全部 10 个档位在两种口径下都 `withinNoise=true`。）

### 一个必须说清的方法论问题：噪声带太宽

首轮明显更慢（如 MySQL t=32：`2930 / 4209 / 4828` ops/s），
成因是 JIT 预热与冷页缓存。把首轮纳入 A/A 噪声带会**人为放大噪声**，
使「落在噪声内」变得太容易成立——那会让结论看起来比实际更强。

所以 `summary.json` 同时给出两套曲线：
`throughputCurves`（含首轮）与 `throughputCurvesExcludingFirstRound`（排除首轮）。
**两套都显示 withinNoise=true**，但即使排除了首轮，噪声带仍有 ±24%~±56%，
这个宽度不足以支撑「审计完全无影响」这样的强结论。

**诚实的结论是**：在本环境下、按本口径，**看不出随并发放大的审计特有拐点**；
但噪声带宽度意味着**小幅系统性影响（<10%）无法被本实验分辨**。
这不足以关闭 R03——它需要噪声更小的目标环境（独占核、稳定负载）。

## 复现

```bash
# 1. 起库（仓库自带 bench-kit）
cd scripts/nfr/bench-kit
docker compose -p wa-verify -f docker-compose.yml -f <override-ports.yml> up -d mysql postgres

# 2. 跑批（约 40 分钟）
cd docs/nfr/data/concurrency-wsl-2026-12-14
DURATION=30 WARMUP=10 ROUNDS=3 bash run-sweep.sh

# 3. 汇总
python3 analyze-concurrency.py
```

## 文件

| 文件 | 内容 |
|---|---|
| `run-sweep.sh` | 跑批脚本（多轮 × 2 库 × 2 模式 × 5 档） |
| `analyze-concurrency.py` | 汇总 + A/A 噪声带计算 |
| `analyze-concurrency_test.py` | 复算测试（5 例） |
| `r{轮}-{模式}-{库}-t{线程}.json` | 每组的原始结果 |
| `summary.json` / `summary.md` | 汇总（由脚本生成，`pytest docs` 逐字比对） |
