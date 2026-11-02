# whaleAudit 可移植压测包

> 状态：Phase B 的负载程序与跑批脚本已补齐（Reference Environment 已执行）；
> 权威生产结论仍需在独立 Linux / 目标环境执行。

这套文件用于把 Phase A 的微基准结论带到真实数据库与容器环境复测。
它**不替代** `docs/nfr/00-总纲与风险登记册.md` 的预算定义，只负责：
准备同构环境、采集环境指纹、产出可归档的原始结果。

## 1. 包里有什么

| 文件 | 用途 |
|---|---|
| `docker-compose.yml` | MySQL 8.4 / PostgreSQL 16 / Toxiproxy 的标准拓扑 |
| `collect-env.sh` | 采集环境指纹（OS/CPU/内存/JDK/DB/容器/网络） |
| `toxiproxy-init.sh` | 幂等创建 MySQL/PG 代理，可选注入 RTT |
| `fixtures/*.sql` | MySQL 8.4 / PostgreSQL 16 的最小压测表结构 |
| `RESULT-SCHEMA.md` | 原始结果 `run.json` 的字段约定 |
| `README.md` | 本文件：执行流程与边界 |

负载程序在 `whaleaudit-bench` 的 `nfr` 子命令中（Phase B 补齐）：

| 子命令 | 用途 | 产物 |
|---|---|---|
| `bench` | 真库 A/B 开环负载与饱和吞吐 | `kind=l2-ab` JSON（含审计计数与 CPU） |
| `fault` | fail-open 故障矩阵（8 个场景） | `kind=fault-matrix` JSON |
| `contract` | JDBC 语义契约（结果集/元数据/批处理/事务） | `kind=jdbc-contract` JSON |
| `lifecycle` | 打开/关闭与稳态线程、MBean 观察 | `kind=resource-lifecycle` JSON |

`bench` 用**字面量 SQL**（`Statement`）而不是 `PreparedStatement`：Druid 会按 SQL 文本
缓存预编译语句，缓存命中时 Filter 链不再执行，用 PS 会把「每语句审计」测成「每模板一次」。
审查预编译路径的固定开销用 Phase A 的 `FilterOverheadBenchmark`。

开环比率用 `--rate=<ops/s>`；`--rate=0` 表示不设速率（闭环饱和），只用于 TPS 对比，
不用它的 p99 做承诺。`--rtt-ms=N` 通过本机 TCP 代理给每方向注入 N/2 ms 延迟，
注入值会写入结果文件的 `env.injectedRttMs`。

## 2. 前置条件

- Linux x86_64（独立机器或 WSL2；WSL2 结果必须标注 **Reference**）
- Docker 24+ 与 Compose v2
- JDK 21（构建/运行基准）+ Maven 3.9+
- 4GB 以上空闲内存；数据库数据卷可丢弃
- 建议关闭 CPU 节能调频，固定 `powersave`/`performance` 策略并记录

### 2.1 WSL2 无 JDK 时的最小运行时（无 root）

不安装系统包也能得到 Linux 参考值：用 `apt-get download` 取 JRE deb 并解包到用户目录。

```bash
mkdir -p ~/wa-tools/debs ~/wa-tools/jdk21
cd ~/wa-tools/debs
apt-get download openjdk-21-jre-headless
dpkg-deb -x openjdk-21-jre-headless_*.deb ~/wa-tools/jdk21
# deb 内的安全配置是绝对路径符号链接，需要指向解包出来的 etc 目录
JDK=~/wa-tools/jdk21/usr/lib/jvm/java-21-openjdk-amd64
ETC=~/wa-tools/jdk21/etc/java-21-openjdk/security
for f in java.security java.policy nss.cfg default.policy blocked.certs public_suffix_list.dat; do
  [ -f "$ETC/$f" ] && rm -f "$JDK/conf/security/$f" && cp "$ETC/$f" "$JDK/conf/security/$f"
done
"$JDK/bin/java" -version
```

> 这是「能跑基准」的最小集，不是可用的开发 JDK；需要编译时请安装完整 JDK + Maven。
> WSL2 结果必须标注 **Reference**，不能作为生产结论。

## 3. 快速开始

```bash
cd scripts/nfr/bench-kit

# 1. 采集环境指纹（在任何压测之前）
./collect-env.sh > env.txt

# 2. 启动数据库（首次会拉镜像）
docker compose up -d mysql postgres toxiproxy

# 3. 等待健康检查通过
docker compose ps

# 4. 初始化测试表
docker compose exec -T mysql mysql -uroot -pbench_root bench < fixtures/mysql-init.sql
docker compose exec -T postgres psql -U bench -d bench < fixtures/postgres-init.sql

# 5. 初始化 Toxiproxy 代理（可选：WHALE_BENCH_RTT_MS=2 注入约 2ms RTT）
#    应用改连 localhost:13306 / localhost:15432
WHALE_BENCH_RTT_MS="${WHALE_BENCH_RTT_MS:-}" ./toxiproxy-init.sh

# 6. 运行真实库 A/B（示例；完整矩阵见 Phase B 的 run-campaign.sh）
java -Xms1g -Xmx1g -jar whaleaudit-bench/target/whaleaudit-bench.jar bench \
  --db=mysql --mode=l2 --threads=8 --rate=200 --rtt-ms=2 \
  --warmup=60 --duration=60 --reset --out=run.json

# 7. 归档：把 run.json + 环境指纹放入
#    docs/nfr/data/<campaign>/<run-id>/
```

## 4. 拓扑与端口

| 服务 | 镜像 | 端口 | 用途 |
|---|---|---|---|
| `mysql` | `mysql:8.4` | `3306` | MySQL LTS |
| `postgres` | `postgres:16` | `5432` | PostgreSQL LTS |
| `toxiproxy` | `ghcr.io/shopify/toxiproxy:2.9.0` | `8474` / `13306` / `15432` | 注入 RTT/抖动/断连 |

Toxiproxy 默认监听 `13306`（→ mysql）与 `15432`（→ postgres）。
需要真实 RTT 时，让被测应用连接 Toxiproxy 端口，而不是数据库直连端口。

> Phase B 实际执行时，压测机上的 3306/5432 已被其他项目占用，因此使用了
> 独立容器 `wa-bench-mysql84`（3308）与 `wa-bench-pg16`（5438），
> 并以 `--rtt-ms` 的进程内 TCP 代理注入延迟（不依赖 Toxiproxy 镜像）。
> 参数与端口记录在该次跑批的 `environment.txt` 与结果文件 `env` 字段中；
> 换环境复测时按本节拓扑重建即可，不要沿用端口号本身当作结论。

## 5. 必须记录的环境变量

| 变量 | 说明 |
|---|---|
| `WHALE_BENCH_DB` | `mysql` / `postgresql` |
| `WHALE_BENCH_RTT_MS` | 目标网络 RTT（0 表示直连） |
| `WHALE_BENCH_DURATION` | 每轮稳态时长（秒） |
| `WHALE_BENCH_RATE` | 开环目标速率（ops/s） |
| `WHALE_BENCH_THREADS` | 并发线程数 |
| `WHALE_BENCH_SEED` | 负载随机种子 |

未设置时，`collect-env.sh` 会记录为 `unset`，报告必须如实披露。

## 6. 与其他产物的关系

- 预算与判定：[`docs/nfr/nfr-budgets.yaml`](../../../docs/nfr/nfr-budgets.yaml)
- 报告模板：[`docs/nfr/templates/report-template.md`](../../../docs/nfr/templates/report-template.md)
- Phase A 参考基线：
  [`docs/nfr/reports/Phase-A-基准与预算冻结-2026-11-02.md`](../../../docs/nfr/reports/Phase-A-基准与预算冻结-2026-11-02.md)
- L0 发布门禁：[`scripts/release-gate/`](../../release-gate/)

## 7. 边界

1. 本包只提供环境与结果格式，**不提供「通过」结论**；结论必须由 Phase B/C 报告给出。
2. Docker 默认桥接网络不是生产网络；RTT 必须用 Toxiproxy 显式注入。
3. 容器 CPU limit 下的 CFS 节流必须在目标 K8s 环境单独验证，compose 结果不能替代。
4. 数据库数据卷与镜像标签固定，升级版本必须新建 run-id，不得覆盖历史数据。
5. 当前 `docker-compose.yml` 不含应用容器：被测应用以接入方真实构建方式启动，
   避免「压测包自带的应用」掩盖依赖冲突。
