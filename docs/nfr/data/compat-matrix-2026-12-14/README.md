# DB 版本矩阵冒烟（issue #56 判据 3）

> 环境：WSL2 Linux，8 核｜每版本 8 线程 / 15s / L2 模式
> 复测时间：2026-12-14（首次采集因提交受阻丢失，此为重跑）

## 结果：6/6 版本功能全部通过

| 版本键 | 库 | 实测版本 | 功能 | µs/op |
|---|---|---|---|---|
| mysql80 | MySQL | 8.0.46 | ✅ | 252 |
| mysql84 | MySQL | 8.4.13 | ✅ | 300 |
| pg13 | PostgreSQL | 13.23 | ✅ | 104 |
| pg14 | PostgreSQL | 14.24 | ✅ | 146 |
| pg15 | PostgreSQL | 15.19 | ✅ | 82 |
| pg16 | PostgreSQL | 16.15 | ✅ | 85 |

每版本判据：0 失败、L2 0 阻断、0 内部异常、每条 SQL 都被审计、池借出归零、退出码 0。

## 一个测量限制（必须说明）

各组的 `elapsedMs` 不一致（首次采集时 MySQL 8.0 为 15065 ms、8.4 为 12604 ms），
而吞吐 = `completed / elapsedMs`，所以**跨版本的 ops/s 不可直接比**。

正确读法是看 **µs/op 与 p50/p90**（按单次操作计，不受总时长影响）。
两版 MySQL 的 µs/op 是 252 vs 300，说明**审计开销同量级**；
若按 ops/s 直接比会得出「8.4 比 8.0 快近一倍」的错误结论。

若要严格比吞吐，需固定每组实际运行窗口（按 `elapsedMs` 归一化）。
本批没做，因此只给 µs/op 的量级结论。

## 判据 2（JDK 8 运行期）：本机无法完成

issue 要求「JDK 8 运行期冒烟基准」。本机**没有 JDK 8**：

```
$ ls ~/.local/opt/        → jdk21
$ docker images | grep jdk → eclipse-temurin:17-jre
```

且 issue 明确要求「至少覆盖 L2 饱和吞吐与固定开销量级」——那是一次完整的 bench 跑批，
不是启动一下就行。**未完成，如实登记。**

> **2026-12-24 补充（issue #56 收口）**：找到 JDK 8（`~/.local/opt/jdk8`，Corretto 1.8.0_514）。
> **功能冒烟通过**：`~/.local/opt/jdk8/bin/java -jar whaleaudit-demo/target/whaleaudit-demo-0.8.9.jar`
> → 7 个场景全部断言通过、退出码 0。**性能冒烟仍未做**（需完整 bench 跑批 + 低负载机器），
> 如实保留为未完成项；JDK 8 运行期可用的**功能**证据已补上。

判据 1（K8s/CFS）、判据 4（Druid 低版本量化，另见 `../druid-version-2026-12-14/`）、
判据 5（SBOM/Trivy，部分完成见 `../deps-scan-2026-12-14/`）同理。

## 复现

```bash
cd docs/nfr/data/compat-matrix-2026-12-14
bash run-matrix.sh        # 逐版本起容器 → 冒烟 → 清理，约 6 分钟
```

脚本自动清理容器；不依赖机器上已有的数据库。
