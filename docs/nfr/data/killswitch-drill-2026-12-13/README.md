# 止血四项演练实测（issue #54 / NFR-09·R11）

> 目的：满足 issue #54 关闭判据 2/3/4。
> 实测时间：2026-12-13，WSL2 + JDK 21。

## 为什么必须运行时实测

这四项是**运维承诺**：出事时改一个配置，多久能止血。承诺的对象是**墙钟时间**与
「旧配置是否仍生效」这样的运行时状态，不是某个方法返回了什么。
断言 `reload() == true` 不能回答「30 秒内真的短路了吗」。

## 结果

| ID | 名称 | 预算 | 实测 | 判定 |
|---|---|---|---|---|
| **KS-FILE** | 文件通道生效 | 30 s | **7 ms** | ✅ |
| **KS-API** | 程序化 reload | 1 s | **8 ms** | ✅ |
| **KS-DESTROY** | destroy 回收 | 1 s | **1 ms** | ✅ |
| **KS-CONFIG-CORRUPT** | 配置损坏 | keep_last_known_good | `reload()=false` + 旧配置保留 | ✅ |

数值来自 `KillSwitchDrillTest` 的 stdout（连跑三次均通过）。

### 怎么判定「审计是否在工作」

用 **JMX `ViolationCounts`** 的**每个 key 的计数值**比较，不是只看总和、也不是只看 key 集合：

- 只看总和：计数只增不减，`enabled=false` 后旧值仍在，会把「已止血」误读成「还在工作」；
- 只看 key 集合：两次探测都命中 `WH001|ERROR`，集合不变，会把「在工作」误判成「没工作」；
- 正确做法：比较 **key → count** 的完整映射，看是否有增长。

每次探测用**不同的表名**，确保是新的违规形态而不是复用上一次的统计。

## R12：关闭态 + 非法配置的启动行为

| 场景 | 行为 |
|---|---|
| A 关闭态 + 非法 `enabled` | **fail-fast**：`IllegalArgumentException: whale.audit.enabled 非法布尔值` |
| B 开启态 + 非法 `enabled` | **fail-fast**（同上） |
| C 关闭态 + 非法 `dbtype` | **fail-fast**：`IllegalArgumentException: whale.audit.dbtype 非法值` |
| D 合法关闭态 | 正常启动，`enabled=false` |

**口径：非法配置一律 fail-fast，与开启/关闭态无关。**
关闭态不会让非法配置变成「静默忽略」——这是刻意的：
一份写坏的配置如果只在开启后才报错，那运维在关闭态改配置时就没有任何反馈。

## 踩到的三个坑（都是实测出来的，不是照文档猜的）

### 1. `ViolationCounts` 是 `TabularData`，不是 `java.util.Map`

JMX 把 Map 暴露成 `javax.management.openmbean.TabularData`。
`instanceof java.util.Map` 恒为假 → 违规数永远是 0 → 前置断言「审计应在工作」直接失败。

### 2. 配置路径读的是 **System property**，不是构造参数

`RuleConfigLoader.doLoad()` 用 `System.getProperty(SYS_PROP_CONFIG_PATH)`。
若通过构造参数里的 `Properties` 设置路径，**外部文件根本不会被读取**——
于是「损坏配置」测的其实是「没配置」。

### 3. **JDBC 参数覆盖文件内容**（最容易漏的一条）

`doLoad()` 的三步覆盖顺序是：classpath 默认 → 外部文件 → **JDBC 参数**。
若测试同时在 `connectProperties` 里写了 `whale.audit.enabled=true`，
那么之后往文件里写 `enabled=false` **永远不会生效**——
演练测的就成了「JDBC 参数比文件优先」，而不是「文件通道的止血延迟」。

这条也解释了为什么真实部署里「改文件不生效」可能发生在 JDBC 参数也设了同名键的场景。

## 复现

```bash
mvn -o -pl whaleaudit-core test -Dtest=KillSwitchDrillTest
# 观察 stdout 的 KS-* 行
```

## 仍未完成

issue #54 判据 1 要求「在**实际运行试用的机器/集群**上做开关生效冒烟」。
本轮是**本机**实测，不替代目标环境验证——两者的差别在于网络、容器编排、
配置下发通道都与本机不同。
