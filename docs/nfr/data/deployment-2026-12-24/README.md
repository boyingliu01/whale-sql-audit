# 多数据源 / 部署形态验证（issue #58 / R13·R01·R05）

> 环境：本地（WSL2 + JDK 21）｜ H2 内存库（MySQL/PG 兼容模式）+ 真实 Spring 上下文（demo 模块）
> 时间：2026-12-24
> 本目录**只登记已验证的结论与对应测试**（可复跑），不另存原始数据。

| # | issue 判据 | 结论 | 证据（可复跑测试） |
|---|---|---|---|
| 1 | 多副本共享状态文件：证明不互相覆盖，或落实「每 Pod 独立路径 / 纯内存」 | **同一路径（无 `{ds}`）会互相覆盖**——两个 ds 都写同一文件时，后写方覆盖前写方（实测 `governance.state` 只剩后写方的 override）。**控制要求：每 Pod 独立路径（`{ds}` 占位符）或纯内存**（不配路径即不持久化）。`{ds}` 展开后两副本各自独立文件，互不影响 | `DeploymentLifecycleTest#sharedStateFileWithoutDsPlaceholderIsSharedAcrossReplicas` |
| 2 | 只读根文件系统：写失败降级为内存态、业务不受影响、有明确告警 | **通过**：状态目录 chmod 555 后 `GovernanceStateStore.persist` 捕获 `AccessDeniedException`，打 WARN「治理状态文件写入失败，仅内存生效」，不抛异常；override 仍在内存生效；业务 SQL 正常执行 | `DeploymentLifecycleTest#readOnlyStateDirDegradesToMemoryAndBusinessStillWorks` |
| 3 | `dsId` 冲突后业务 SQL 仍正常执行（可用性断言，不只是告警断言） | **通过**：两个 ds 同 `dsId`，第二个 JMX 注册冲突告警；两者业务 SQL 均正常执行并返回结果 | `DeploymentLifecycleTest#duplicateDsIdStillServesBusinessSql` |
| 4 | Spring 上下文销毁顺序：容器关闭后 0 线程 / 0 MBean / 0 残留连接 | **通过**：真实 Spring 上下文（`DemoDataSourceConfig`，`@Bean(destroyMethod=close)` + whaleAudit filter）关闭后：whale 线程 = 0、`whale.audit:*` MBean = 0、`activeCount = 0` | `whaleaudit-demo`：`SpringContextDestroyOrderTest#contextCloseReleasesThreadsBeansAndConnections` |
| 5 | 热重载（重新部署 / classloader 更换）后残值不累积 | **本地近似通过**：连续 5 轮 init/destroy 后 whale 线程 = 0、MBean = 0（无累积） | `DeploymentLifecycleTest#repeatedInitDestroyLeavesNoResidual` |
| 6 | 多数据源容量放大：给出 N 数据源下的开销与内存实测 | **结构维度**：N=3 个数据源 → whale 调度线程数 = 3（每 ds 1 个）、MBean 数 ≥ 2N（每 ds Metrics + Governance）。**逐语句开销不随 N 放大**（一条语句只经过它所用数据源的 filter）；容量放大体现在「每 ds 1 个调度线程 + 每 ds 的缓存/MBean」 | `DeploymentLifecycleTest#multiDataSourceCapacityIsLinearInN` |

## 复跑

```bash
# core：只读降级 / 共享状态文件 / dsId 冲突可用性 / 重复 init-destroy / N 数据源结构
mvn -o -pl whaleaudit-core test -Dtest=DeploymentLifecycleTest

# demo：Spring 上下文关闭后 0 线程 / 0 MBean / 0 连接
mvn -o -pl whaleaudit-demo test -Dtest=SpringContextDestroyOrderTest
```

## 已知限制（如实登记）

- **目标环境项仍待**：多副本在真实 K8s（多 Pod 共享卷 / 只读根 FS 挂载）上的形态未执行（本机无 K8s）；
  「只读根文件系统」以 chmod 555 目录模拟；
- **热重载 classloader 残留**以「多次 init/destroy」近似，未做真实容器重部署的 classloader 卸载观测
  （与 72h 浸泡的长稳项一并延后，见 #53）；
- **容量放大的逐语句微秒数**未在本机测（机器负载不稳，且一条语句只过一个数据源的 filter）；
  结构维度（线程 / MBean）已实测。
