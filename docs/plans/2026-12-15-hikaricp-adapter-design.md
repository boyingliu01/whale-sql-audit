# HikariCP 连接池适配器 — 设计文档（定稿 v6）

> Sprint：`sprint/2026-12-15-hikari`｜基线 `f624b7d`
> 需求来源：Q1–Q34 访谈结论（用户逐条确认，非推断）
> 评审：delphi 五轮；**架构席第 4 轮起 APPROVED**，明确「无架构级阻塞项」
> 状态：**定稿 v8**（回退到 Q5-A）；验收标准 AC-HK-01..20

# HikariCP 连接池适配器 — 设计 v6（定稿）

> v8：**回退到 Q5-A（`addBatch` 当场审计并抛）**——删除 8 条规则的批处理状态机。
> 依据：7 轮评审中过半意见落在该状态机上，而其目的仅为"不破坏批量累积"。
> 用户裁定回退（Q38-B）。
>
> **评审历程**：delphi 五轮，架构席第 4 轮起 APPROVED 并明确「无架构级阻塞项」。
> 剩余项按用户裁决（"能在 BUILD 阶段被工具/测试发现的，不再耗评审"）在本 v6 中一次性闭合，进 BUILD 由 AC 兜住。

## §A 批处理：`addBatch` 当场审计并抛出（**无缓存，无状态机**）

### 规则（1 条，替代 v6 的 R1–R8）

`Statement.addBatch(String sql)`：

```java
SQLException block = engine.audit(sql);
if (block != null) { throw block; }      // 违规：当场抛，不转发
target.addBatch(engine.applyMarking(sql)); // 通过：转发
```

`executeBatch()` / `executeLargeBatch()`：**直接委托**，不做任何审计或状态管理。

`PreparedStatement.addBatch()`（无参）：直接委托 —— 审计作用于 **SQL 模板**，已在 `prepare` 时审过。

### 为什么删掉状态机（第 7 轮评审的结论）

第 2 轮评审认为"`addBatch` 当场抛违反 JDBC 契约，会破坏 `JdbcTemplate` 的批量累积"，
于是引入了一个 **8–9 条规则的状态机**（缓存/溢出/过期/复位/异常分类）。

**7 轮评审之后，这个状态机本身成了最大的问题源**：

| 轮次 | 状态机暴露的问题 |
|---|---|
| R2 | 需要 R5「非 BatchUpdateException 保留缓存」 |
| R4 | R5 保留 → 无界保留（TC-01）；突发溢出无复位 → 池化语句被永久毒化（TC-02） |
| R5 | 溢出时仍转发 → 上限不约束真实内存（FC-01） |
| R6 | R8 触发器写在 executeBatch 之后 → **永不重试场景永不触发**（AR-01） |
| R7 | R8 惰性判定在 R1 清空 + `expired` 置位 → **复位路径不可达**（TC-01）；R5 的"重试 0 更新"假设**不被 JDBC 契约保证**（TC-02） |

**超过一半的评审意见落在这个状态机上**，而它的全部目的只是「让 `addBatch` 不破坏批量累积」。

### 回退后这些全部消失

| v6 的规则 | 回退后的状态 |
|---|---|
| R2–R8 状态机（8 条） | **删除** |
| `pendingBatchSqls` / `batchCacheOverflowed` / `batchCacheExpired` / `lastAddBatchNanos` | **不存在** |
| 溢出上限、复位路径、保留期、WARN 一次性 | **不存在** |
| `executeLargeBatch` 的缓存同步（FC-01） | **不存在**（不缓存无需同步） |

### 代价（如实登记）

- **与 Druid 行为不一致**：Druid 是 `executeBatch` 才阻断（它由 SPI 拿到整个 batch 的 SQL 列表），
  Hikari 侧是 `addBatch` 当场抛。**同一段代码换池后，报错时机不同。**
- **`JdbcTemplate` 等批量累积模式**：第 2 轮就此反对过。但：
  - `addBatch` 声明 `throws SQLException` → **抛是合法的**；
  - `JdbcTemplate.batchUpdate` 遇 `SQLException` 会失败退出（不是静默继续）；
  - 错误**定位到具体那条 `addBatch`**，比 `executeBatch` 说"整批失败"更好排查。
- **文档必须显著标注**差异（AC-HK-20）。

### 若将来确需「不打断批量累积」

需要一个**显式 enum**（如 `BatchMode_EARLY_THROW` / `BatchMode_DEFER`），而**不是**一个默认开启的状态机；
届时那个缓存模式的完整规格可从此文档的历史评审记录中重建。

## §B 引擎不接收被装饰的连接（**不变量**）

**唯一的架构要求**：`AuditEngine` 只接收**原始**的 `Connection`，绝不接收装饰后的 `Connection`。

由适配器保证：
- `runDbTypeProbe(Connection)` 传入 `delegate` 取到的原始连接；
- 计划采集的 `dataSourceObject = delegate`（非 `this`），所以 `PlanCollectorFactory.assemble`
  调 `delegate.getConnection()` 拿到的也是未装饰连接。

> **这条不变量怎么验证（守卫的具体实现）已降级为「测试规格」**，不参与设计评审 ——
> 它是测试断言怎么写的问题（包含哪些类型、按包名还是按 `Wrapper` 判定、扫描范围等），
> 在 BUILD 阶段写出来跑一遍即可自证。
> 详见本文档 §G「测试规格（非设计评审对象）」。

## §C 完备性守卫（与 v5 一致）

| 层 | 判定 | 通过条件 |
|---|---|---|
| **编译期测试** | 按**签名**（名称+参数类型）比对 4 个接口全部方法 | **缺一即红**（AC-11 的执行者） |
| **运行期自检** | `wrap()` 首次对运行期 JDK 同样比对 | 缺方法 → WARN 一次 + `decoratorCompletenessDirty=true`（暴露只读视图，**有消费者**）；不抛 |

方法数量**不写常量**，运行时反射推导（换 JDK 测试自然红）。

## §D JMX（同 v5）

`queryNames("com.zaxxer.hikari:*")` + 按 **poolName 精确过滤**；多池不聚合。
`poolMetricsAvailable` ∈ {`true`, `false`}；`false` 时 reason 为闭集：
`NOT_YET_PROBED` / `MBEANS_NOT_REGISTERED` / `POOL_NAME_NOT_FOUND` / `MBEAN_NOT_FOUND` / `QUERY_FAILED`。
首次 `false` → WARN 一次（提示 `registerMbeans=true`）。

## §E 验收标准（21 条）

| ID | 标准 |
|---|---|
| 01 | PS/CS/Statement 三类执行均被审计 |
| 02 | 违规阻断返回 WA001 / 93001 |
| 03 | **`Statement.addBatch(String)` 违规当场抛且不转发**；抛出的 SQLException 消息须含被阻断的 SQL 文本与规则 ID |
| 04 | 染色开启时 SQL 被正确染色 |
| 05 | 计划采集可用，内部 SQL 不被审计/染色 |
| 06 | 首连方言探测生效，探测 SQL 不计入审计指标 |
| 07 | unwrap 后拿到底层连接 |
| 08 | main scope 依赖树无 `com.zaxxer.hikari` |
| 09 | L0 能检出 `HikariAuditDataSource` 与 `pool` 包 |
| 10 | MySQL + PG 两条真实链路 e2e 通过 |
| 11 | **编译期**签名完备（4 接口全部方法，含 default） |
| 12 | `getConnection(user,password)` 两参被审计 |
| 13 | `addBatch(String)` 当场审计：违反立即抛且不转发；通过则转发染色后 SQL |
| 14 | `executeBatch()`/`executeLargeBatch()` 直接委托，不做审计或状态管理 |
| 15 | `PreparedStatement.addBatch()`（无参）直接委托（模板已在 prepare 时审） |
| 16 | 文档显著标注：「Hikari 在 addBatch 抛、Druid 在 executeBatch 抛」的行为差异 |
| 17 | 引擎 JDBC 入口集合由测试断言（命中条件见 §G，**新增即红**）；源码扫描守泛型盲区 |
| 18 | 运行期完备性自检 → WARN 一次 + `decoratorCompletenessDirty`（有消费者） |
| 19 | JMX 缺失 → WARN 一次 + `poolMetricsAvailable=false` + 闭集 reason |
| 20 | 多池按 poolName 精确绑定 |
| 21 | **`Connection.prepareStatement/prepareCall`（全部重载）转发前必须 `audit(sql)`**，违反则抛 |

## §F 待确认
TBD-2 是否 Spring Boot；TBD-3 test-scope HikariCP；TBD-4 demo 示例。

## §G 测试规格（非设计评审对象）

> 契约：本节是实现细节（测试断言怎么写），**不参与设计评审**。
> 判断标准来自用户：能在 BUILD 阶段被测试/工具发现和拦截的，不必在设计阶段耗评审。

### G-1 `engineNeverReceivesDecoratedConnection`

断言 `AuditEngine` 的每个方法里，一个 `Connection` 参数走的只能是 `delegate`。

### G-2 `engineEntryPointsAcceptOnlyRawJdbc`（命中集合断言）

反射扫描 `AuditEngine` 全部 `Method` 的**参数类型与返回类型**，命中条件为下列任一条（已用 javac 实测）：

1. 包名 `== "java.sql"` 或 以 `"java.sql."` 开头；
2. 包名 `== "javax.sql"` 或 以 `"javax.sql."` 开头；
3. `java.sql.Wrapper.class.isAssignableFrom(type)`（覆盖不在 java.sql 包里的厂商代理类，如 Hikari 代理）。

断言：命中集合 **恰好等于** `{runDbTypeProbe(java.sql.Connection)}` → 新增即红。

- **为什么不用「以 `java.sql.` 开头」**：实测 JDBC 接口的包名就是 `java.sql`（**后面没有点**），
  前缀写错的话规则永不命中（R8 的发现）。
- **为什么不把 `java.lang.AutoCloseable` 当命中根**：会误伤 `InputStream` 等非 JDBC 参数。
- **已知盲区**：泛型擦除（`<T extends Connection>` 表现为 `Object`）、数组与 raw 类型。
  由 G-3 的源码扫描兜住；本条不假装覆盖。

### G-3 源码扫描守卫

在 `AuditEngine` 源码上做文本扫描（与 `PoolSeamBoundaryTest` 同手法），
禁止 JDBC 句柄以「参数以外」的形式出现（如 `Map<Connection, ...>`）。**具体正则表达式在 BUILD 时确定。**

### G-4 完备性守卫

编译期按签名（名称 + 参数类型）比对 4 个接口的全部方法，缺一即红；
运行期 `wrap()` 首次同样比对，缺方法 WARN 一次 + `decoratorCompletenessDirty=true`（不抛）。
方法数量运行时反射推导，不写常量。
