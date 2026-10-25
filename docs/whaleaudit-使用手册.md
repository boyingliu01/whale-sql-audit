# whaleAudit 使用手册

> 版本：0.4.3.0（技术债清理 + 覆盖率棘轮上调）· 更新日期：2026-10-25
> 适用对象：需要在 Java + 数据库项目中接入 SQL 审计的开发/运维人员。
> 本手册自包含：安装、接入、功能开关、分阶段治理、排障，不依赖其他文档即可上手。

---

## 1. whaleAudit 是什么 / 不是什么

**是**：Druid 连接池 Filter 形态的 SQL 审计组件。它挂在 Druid filter 链上，对**程序发出的 SQL** 做语法树（AST）级形态检查（规则 WH001–WH008），支持三种处置：

| 级别 | 行为 |
|---|---|
| `warn` | 记告警日志（5 分钟窗口限流），不拦截 |
| `shadow`（影子） | error 级规则只计数、不真实阻断（灰度观测用） |
| `error`（非 shadow） | 抛 `SQLException`（vendorCode=93001，SQLState=WA001）**真实阻断**该 SQL |

**不是**：值级注入防护（不检查绑定变量值）；防注入归 Druid WallFilter 负责，两者并存互补，推荐链序 `stat,whaleAudit,wall`（whaleAudit 在 wall 之前，wall 拦的 SQL 也先被审计观测）。

**覆盖边界**：只覆盖「Java + Druid 连接池」通道的程序侧 SQL。原生 JDBC 直连、非 Java 应用、定时任务/ETL、库内存储过程等**不在覆盖范围**。

---

## 2. 安装

### 2.1 环境要求

| 项 | 要求 |
|---|---|
| Java | 编译 target 1.8，**任意 ≥ 8 的运行时均可**（CI 以 JDK 21 验证） |
| 连接池 | **Alibaba Druid ≥ 1.2.25**（以 1.2.25 验证）——必须使用 Druid 才能接入 |
| 日志 | SLF4J 1.7.36（应用里通常已有；1.7.x 系列均可） |

### 2.2 获取 jar

whaleAudit 未发布到中央仓库，需先从项目源码构建并安装到本地 Maven 仓库（或推到公司私服）：

```bash
# 在 whaleAudit 项目根目录执行（构建需 JDK 9+，以 --release 8 面向 Java 8 编译；运行时 Java 8+。Maven 3.6+）
mvn install -DskipTests
```

成功后，`whaleaudit-core` 的 jar 会进入本地仓库 `~/.m2/repository/io/github/boyingliu01/whaleaudit-core/0.4.3/`。

> 分发给团队：把 `whaleaudit-core/target/whaleaudit-core-0.4.3.jar` 上传到公司 Nexus/Artifactory 即可，接入方只依赖这一个 jar。

### 2.3 在接入项目中声明依赖

```xml
<dependency>
    <groupId>io.github.boyingliu01</groupId>
    <artifactId>whaleaudit-core</artifactId>
    <version>0.4.3</version>
</dependency>
```

运行时传递依赖为 **Druid 1.2.25 + SLF4J 1.7.36 + commons-lang3 3.12.0**。

> commons-lang3 并非多余依赖：Druid 1.2.25 的 `SQLExprParser.parseSelectItemIdentifier` 方法体内
> 使用了 `org.apache.commons.lang3.tuple.Pair`，但 Druid 把这个依赖声明为 `optional`。缺少它时，
> 特定 select-item 解析路径（含 Oracle ROWNUM 三层包裹——WH005 必须识别的形态）会抛
> `NoClassDefFoundError`。**做依赖收敛/mvn dependency:analyze 时请勿剔除 commons-lang3。**

### 2.4 验证安装是否成功（不接入也能跑）

```bash
# 构建 demo 后运行：6 个场景全部自动断言，失败退出码非 0
# （场景 5 = 分阶段治理端到端，场景 6 = dialog-survey 真实 SQL 端到端）
mvn -pl whaleaudit-demo package -DskipTests

# jar 名用 pom 的三段式版本（如 0.4.3），而 VERSION 是四段式（0.4.3.0），故先裁掉末段
V=$(cut -d. -f1-3 VERSION)
java -jar whaleaudit-demo/target/whaleaudit-demo-$V.jar            # 全部 6 场景
java -jar whaleaudit-demo/target/whaleaudit-demo-$V.jar scenario5  # 只看治理流程
```

退出码语义：`0`=全部断言通过；非 `0`=失败。拼错场景名会明确报错并列出
合法值（`scenario1`~`scenario6`），**不会**静默跳过全部场景。

---

## 3. 接入（Java + 数据库项目）

**前提**：项目的数据库连接使用 Druid 连接池（`DruidDataSource` / druid-spring-boot-starter）。不是 Druid 的连接池（HikariCP、DBCP 等）无法接入本组件。

核心机制：core 的 `META-INF/druid-filter.properties` 已把短名 `whaleAudit` 注册进 Druid，所以**只要在 Druid 的 `filters` 里加上 `whaleAudit` 就完成接入**，无需手工 new Filter。

### 3.1 方式 A：`filters=` 短名（最简，非 Spring 通用）

凡是能配 Druid `filters` 的地方（properties、yml、XML、代码）：

```properties
# 推荐链序：stat,whaleAudit,wall
druid.filters=stat,whaleAudit,wall
```

whaleAudit 的配置通过 **Druid ConnectProperties**（连接属性）注入：

```properties
whale.audit.env=dev
whale.audit.dataSourceId=app1
whale.audit.rule.WH001.level=warn
```

### 3.2 方式 B：Spring Boot（druid-spring-boot-starter）

```yaml
spring:
  datasource:
    druid:
      filters: stat,whaleAudit,wall
      connection-properties: whale.audit.env=dev;whale.audit.dataSourceId=myapp;whale.audit.rule.WH001.level=warn
```

> `connection-properties` 多个键用 `;` 分隔。也可在 `@Configuration` 里用代码方式（见 3.3）。

> ⚠️ **验证状态说明**：方式 B 依赖 `druid-spring-boot-starter` 的属性绑定，
> 而本仓库的 demo 并未使用该 starter（走的是 3.3 的 `@Bean` + `setConnectProperties`，
> 有集成测试覆盖）。因此**上面这段 YAML 未经本仓库实测**，是按 starter 的常规属性名写的。
>
> 用方式 B 时请**务必确认配置真的生效**：启动后看日志里打印的最终生效配置
> （含 `env` / `shadow` 与实际规则级别），或按 3.4 清单逐项核对。
> 若 `whale.audit.*` 没被送进 Druid 的 connectProperties，组件会**静默使用出厂默认值**
> ——不会报错，只是你的配置没起作用。

### 3.3 方式 C：Spring `@Bean`（代码级，控制力最强）

```java
@Bean(destroyMethod = "close")
public DruidDataSource dataSource() throws SQLException {
    DruidDataSource ds = new DruidDataSource();
    ds.setUrl("jdbc:mysql://..."); ds.setUsername(...); ds.setPassword(...);
    ds.setFilters("stat,whaleAudit,wall");       // 短名注册，无需手工 addFilter
    Properties p = new Properties();
    p.setProperty("whale.audit.env", "dev");                       // 必配：环境
    p.setProperty(WhaleAuditFilter.KEY_DATA_SOURCE_ID, "myapp");   // 可选：JMX 区分多数据源
    p.setProperty("whale.audit.rule.WH001.level", "warn");         // 可选：规则覆盖
    ds.setConnectProperties(p);
    ds.init();
    return ds;
}
```

等价写法：`new WhaleAuditFilter()` 后 `druidDataSource.addFilter(filter)` 手工挂链（适合需要自定义 filter 顺序的场景）。

### 3.4 接入验证清单

启动应用后逐项确认：

- [ ] 启动无 `whale.audit` 相关 ERROR 日志（非法配置会 **fail-fast 拒绝启动**，报错信息会指明哪个键非法）；
- [ ] JMX（jconsole → MBean 页）能看到 `whale.audit:type=Metrics,ds="<dataSourceId>"`；
- [ ] 触发一条已知违规 SQL（如无 WHERE 的 UPDATE），WARN 日志 `whale.audit.violation` 出现；
- [ ] 5 分钟一次的汇总日志 `whaleAudit metrics[ds=...]` 正常输出。

---

## 4. 功能开关：怎么开、怎么关

### 4.1 配置从哪里读（三级覆盖，低 → 高）

1. classpath 的 `whale-audit.properties`；
2. 外部文件（系统属性 `-Dwhale.audit.config.path=/path/to/file` 指定，**支持热加载**）；
3. JDBC 连接属性同名键（优先级最高，即 §3 里的注入方式）。

非法值一律 **fail-fast 拒绝启动**；外部文件热加载失败则保留旧配置继续运行。

### 4.2 全局开关

| 想做什么 | 配置 | 生效方式 |
|---|---|---|
| **整体关闭**（止血） | `whale.audit.enabled=false` | 热加载即时生效，全部 SQL 直接放行 |
| 彻底移除 | 从 `filters` 链里去掉 `whaleAudit` | 重启生效 |
| 关闭周期指标日志 | `whale.audit.summaryLogEnabled=false` | 启动时 |

### 4.3 环境与影子模式（最重要的一组开关）

| 键 | 默认 | 说明 |
|---|---|---|
| `whale.audit.env` | `prod`（保守） | dev / test / prod。**建议接入时显式配置**，忘了配按 prod 处理 |
| `whale.audit.shadow` | `true` | 影子模式：error 级规则只计数不阻断。**出厂默认 true** |

**安全底线（G1，不可配置绕过）**：`env=prod` 时 shadow **强制 true**——生产环境永远只观测不阻断；显式配 `prod + shadow=false` 会 fail-fast 拒绝启动。真实阻断只可能发生在 dev/test。

推荐接入节奏（三阶段）：

| 阶段 | 配置 | 目的 |
|---|---|---|
| ① 影子观测 | 默认（shadow=true） | 只看指标不动线上，观察误报率 |
| ② 全量告警 | 保持观测 ≥ 2 周：parse-fail 率 < 5% 且 error 规则误报连续 7 天为 0 | 量化达标后进入下一步 |
| ③ 逐规则切 error | dev/test 中单规则 `level=error`、`shadow=false` 灰度 | 每条规则误报清零后再切下一条 |

### 4.4 单规则开关

```properties
whale.audit.rule.WH001.level=warn          # warn / error / off
whale.audit.rule.WH001.enabled=false       # 规则开关
whale.audit.rule.WH001.shadow=true         # 规则级影子
whale.audit.rule.WH001.tableWhitelist=t_log,t_history   # 表白名单（逃生门）
whale.audit.rule.WH005.maxOffset=10000     # 规则参数（示例：深分页阈值）
```

热加载：外部配置文件 30s 自动检测；也可在代码中调 `WhaleAuditFilter.reload()` 立即生效（**JMX 未暴露该操作**）。

### 4.5 规则清单（WH001–WH008）

| 规则 | 检查内容 | 默认级别 |
|---|---|---|
| WH001 | 无 WHERE 的 UPDATE/DELETE | error |
| WH002 | 裸 SELECT * | warn |
| WH003 | JOIN 缺显式 ON | error |
| WH004 | LIKE 前置通配符 | warn |
| WH005 | 深分页（大 OFFSET） | warn |
| WH006 | WHERE 列被函数包裹（索引失效） | warn |
| WH007 | IN/ANY/ALL 子查询 | warn |
| WH008 | OR 连接条件 | off |

### 4.6 应用侧如何区分「审计阻断」和「数据库故障」

```java
try {
    stmt.executeUpdate("DELETE FROM t");   // WH001=error 且非 shadow 时被阻断
} catch (SQLException e) {
    if (e.getErrorCode() == 93001 || "WA001".equals(e.getSQLState())) {
        // whaleAudit 审计阻断：SQL 形态不规范，改 SQL，不要走 DB 故障重试/告警链路
        // e.getMessage() 含 ruleId + 参数化指纹，可定位到具体规则
    } else {
        // 真实数据库故障：按既有故障处理链路
    }
}
```

---

## 5. 分阶段治理（0.2 新功能）：先告警 → 归并 → 清除 → 阻断

存量不合规 SQL 量大、不能一刀切全阻断时的推进工具。**默认关闭（`off`）**，开启后 v0.1 行为完全不变。

### 5.1 四步操作

**第 1 步：打开治理（先告警）**

```properties
whale.audit.governance.mode=baseline
```

所有未提升规则的有效级别封顶 WARN——即使配置了 error 也只告警不阻断。`off`（默认）时一切治理行为关闭，行为与 v0.1 一致。

**第 2 步：按类型归并告警总数（JMX 查看现状）**

jconsole → MBean → `whale.audit:type=Governance,ds="<dataSourceId>"`：

- `getGovernanceStatus()` —— 每规则状态一览；
- `getGovernanceRollupReport()` —— 汇总报告（总计 / 已清零 / 已提升 + 每规则状态）。

**第 3 步：按类型逐个清除告警（拍基线）**

- 点 `captureBaseline()` 拍基线快照（以当前各规则 WARN 计数为基线；`resetBaseline()` 可重拍）；
- 规则「已清除」 = 基线以来该规则新增 WARN 为 0；再产生新告警自动回到未清除。

**第 4 步：按类型打开阻断（热提升，无需重启）**

对已清除的类型，在 JMX 上执行：

```
setRuleGovernance("WH001", "enforced")   // 解除封顶，达到配置真实级别
```

回退与恢复：

```
setRuleGovernance("WH001", "baseline")   // 热退回告警态
setRuleGovernance("WH001", "auto")       // 清除 override，恢复跟随配置文件
```

> 提醒：`enforced` 后是否真实阻断仍受 §4.3 的 G1 约束——**prod 永远只观测**，真实阻断只发生在 dev/test 且该规则 `shadow=false`。

### 5.2 治理状态持久化（可选）

默认纯内存，重启后治理状态丢失、计数清零。需要跨重启保留时，加 JVM 系统属性：

```
-Dwhale.audit.governance.state.path=/data/whaleaudit/governance-{ds}.state
```

- `{ds}` 占位符按数据源展开，多数据源互不串味（**多数据源必须带占位符**）；
- 内容为运行期 override + 基线值，临时文件 + 原子写；
- 文件损坏 / 写失败自动降级为仅内存生效 + WARN 日志，不影响业务；
- **重启加载后自动以当前计数重拍基线**（旧基线仅留审计），防止「旧基线 × 零计数」的假 cleared 诱导误开阻断。

### 5.3 关闭治理

`whale.audit.governance.mode=off`（默认值）——屏蔽一切治理行为，包括运行期 JMX override。

off 模式下调用 `setRuleGovernance(...)` 设置 `baseline`/`enforced` 会**直接抛
`IllegalStateException`**（而不是写入一个永不生效的值）。这是有意为之：off 期间写入的 override
既不生效又会无界累积，运维容易误以为设置成功。需要设置请先把 `governance.mode` 切到
`baseline`/`enforced`；`auto`（清除 override）在 off 下始终可用。

---

## 6. 运维与排障

### 6.1 JMX 入口

| ObjectName | 用途 |
|---|---|
| `whale.audit:type=Metrics,ds="<dsId>"` | 指标（只读属性）+ `logSummary()`（立即输出一次汇总日志） |
| `whale.audit:type=Governance,ds="<dsId>"` | 治理四步操作（§5） |

> **JMX 上没有热加载操作。** `AuditMetricsMXBean` 只暴露只读属性与 `logSummary()`，
> 不提供 `reload()`。热加载请调用 Java API `WhaleAuditFilter.reload()`
> （外部配置文件另有 30s 定时检测自动触发）。
> 计划采集（`explain.*`）的配置**不支持热加载**，修改后需重建数据源。

多数据源靠 `whale.audit.dataSourceId` 区分（默认 `default`）；JMX 注册失败自动降级为仅周期日志，不影响业务。

> ⚠️ **多数据源必须为每个连接池配置不同的 `dataSourceId`。**
>
> MBean 名称内嵌 `dataSourceId`，两个连接池若配了相同的值，**后注册的那个会失败**，
> 该数据源将**永久无法通过 JMX 做治理操作**（切治理阶段、清基线等全部失效，治理只能按
> 内存态运行），而日志里只有一行 WARN。这类问题在实际排查中常被误判成"JMX 操作没反应"，
> 所以务必在配置阶段就保证 `dataSourceId` 唯一。

### 6.2 关键指标（Metrics MXBean）

| 指标 | 关注点 |
|---|---|
| `TotalEvaluations` | 审计过的语句总数。**判断其它计数是否有意义的分母**：为 0 说明审计没生效（查配置与 filter 装配） |
| `ViolationCounts`（键 `ruleId\|level`） | 各规则违规量 |
| `ShadowCount` / `BlockedCount` | 影子观测数 / 真实阻断数 |
| `ParseFailRate` | **> 5% 是覆盖率塌缩信号**，需排查方言或 SQL 兼容性 |
| `ParseFailCount` / `ParseRecoveredCount` | 解析失败数 / 解析恢复数（互斥结局，详见下方说明） |
| `CallbackCoverageGapCount` | 非 0 = 有 SQL 取不到，存在审计盲区 |
| `InternalErrorCount` | 应恒为 0 |
| `ProbeMismatchCount` | 配置方言与真实库不符（如配 mysql 实连 oracle） |
| `UnknownNodeCounts` | 非 0 = 遍历遇未下钻节点（0.3.1 起语义已收窄，详见 §6.2.1） |

> **`ParseRecoveredCount` 怎么读**：它记录「直接解析失败 → 剥离顶层 `RETURNING`
> 后重试成功」的次数。和 `ParseFailCount` 是**互斥的两个结局**——同一条语句
> 先尝试恢复，恢复成功记 `ParseRecoveredCount`，失败才记 `ParseFailCount`，
> 所以两者不会同时增长。
>
> 该值**稳定非 0 不是故障**：说明业务里确实存在 `DELETE ... RETURNING` 形态
> （PG 生态里 Prisma / Hibernate 的 delete 常用，Druid 1.2.25 的 PG 方言不支持）。
> 但要知道审计此时**在依赖恢复路径**：若某天升级 Druid 后该值不降反升，
> 说明恢复逻辑没跟上新语法，需复核。

#### 6.2.1 `UnknownNodeCounts` 指标语义与处置口径（0.3.1 起）

`UnknownNodeCounts` 是**遍历骨架未下钻的 AST 节点类型计数**：

- 非 0 **不等于误判**，含义是「这些位置的 SQL 结构规则没有检查到」——只代表覆盖盲区，不代表判定错误；
- **处置动线**：先看键里的节点类型是否在下表「已知叶子」中（不应出现，出现即报 issue）；若是「未识别容器」类新节点（通常是 Druid 升级引入），带 SQL 样例提 issue，由维护方评估是否需要纳入规则检查；
- **0.3.1 语义变更**：普通表源（`FROM t` / `FROM db.t`）与 `SQLIntervalExpr`（时间区间）不再计入——这是**一次性基线重置**，基于「非 0 即告警」的看板需重新拍基线；本表与代码白名单由 `MetricsDocConsistencyTest` 双向锁定，出现漂移会在 `mvn verify` 直接失败。

#### 已知叶子分类表（与 `RuleSupport.KNOWN_LEAF_TYPES` 同源，勿手改漂移）

<!-- known-leaf:start -->
以下类型是遍历骨架的**设计叶子**（按叶子处理、无需下钻，不计入 unknownNodes）：
`SQLLiteralExpr`（字面量族，含整型/字符串/十六进制等全部实现）、`SQLIdentifierExpr`（标识符，同时是 `FROM t` 表源叶子的判定域）、`SQLPropertyExpr`（属主引用，同时是 `FROM db.t` 表源叶子的判定域）、`SQLVariantRefExpr`（变量引用）、`SQLAllColumnExpr`（`*` 列）、`SQLDefaultExpr`（DEFAULT）、`SQLBooleanExpr`（布尔字面量）、`OracleOuterExpr`（Oracle `(+)` 外连接标记）。
<!-- known-leaf:end -->

**未识别容器**（仍计入 unknownNodes，需关注）：上述清单之外的、持有子结构的节点类型——骨架对其「不下降、只计数」，是覆盖观测信号（宁可漏判走观测，不可误判）。典型触发：Druid 升级引入新语法节点。已知不计入的合法容器：`SQLIntervalExpr`（`INTERVAL n UNIT`，0.3.1 起下钻其值子表达式）。

#### `ProbeMismatchCount` 告警处置 playbook

| 状态 | 含义 | 处置动线 |
|---|---|---|
| `MISMATCHED`（probeMismatch） | 探测**成功**拿到产品串，但与配置方言不匹配 | **核对 `whale.audit.dbtype` 配置与真实库是否一致**（这是配置正确性信号）。MySQL 兼容库（含 TiDB / OceanBase MySQL 模式）返回裸版本串（如 `5.6.51`、`5.7.42-log`、`10.5.18-MariaDB`）自 0.3.1 起正常判 MATCHED，不再刷计数 |
| `UNKNOWN`（probeUnknown） | 探测降级链（版本查询 → JDBC 元数据）**全部失败**，拿不到产品名 | **排查探测查询连通性/权限**（如 `SELECT VERSION()` 被拦截、账号无权限）——这是基础设施/可观测缺口信号，与 dbType 配置无关，**不要去改配置** |

两个计数器语义不同、动线不同，不可混同排查。

### 6.3 常见问题

| 现象 | 原因与处置 |
|---|---|
| 启动直接失败，报 whale.audit 配置错 | 配置值非法是 fail-fast 设计，按报错修正键值；不想要某规则用 `level=off` 而不是写非法值 |
| 生产出现 SQL 被阻断 | 不可能由本组件引起——prod 强制 shadow（G1）；检查 `whale.audit.env` 是否被误配为非 prod |
| 误伤止血 | `whale.audit.enabled=false` 热生效；或单规则 `level=warn` / `tableWhitelist` 逃生门 |
| 告警日志刷屏 | 设计上同模板 5 分钟窗口限流 1 条；仍嫌多可将该规则降 `warn`→`off` |
| 治理 rollup 全是未清除 | 基线之后仍有新告警产生，先消存量再拍基线；enforced 规则 cleared=N/A 不参与统计 |
| 重启后治理状态没了 | 未配 `whale.audit.governance.state.path`，见 §5.2 |
| Druid 升级后规则不判了 | 看 `UnknownNodeCounts`，非 0 说明新 AST 节点未覆盖，跑 `mvn -pl whaleaudit-core test` 回归用例集排查 |

---

## 7. 接入一个新项目的最短路径（速查）

```properties
# 1. pom 加依赖（§2.3）
# 2. Druid 配置加一行 filter + 两个必读键：
druid.filters=stat,whaleAudit,wall
whale.audit.env=dev                          # 显式声明环境
whale.audit.shadow=true                      # 默认就是 true，先影子观测
# 3. 启动，按 §3.4 清单验证
# 4. 观察达标后按 §4.3 三阶段逐步放开
# 5. 存量治理需求出现时，按 §5 四步推进
```

---

## 8. 执行计划辅助审计（0.4 新功能，默认关闭）

### 8.1 它解决什么问题

WH006 是**纯静态**规则：WHERE 条件里列被函数包裹（如 `WHERE DATE(created_at) = ?`）就报 WARN。
但**静态判据不等于索引真的失效** —— 实测 MySQL 优化器会把 `DATE(created_at) = '常量'`
下推成 `type=range, key=idx_created`，索引**实际有效**，此时 WH006 是**误报**。

本功能让 whaleAudit 在旁路**异步采集真实执行计划（`EXPLAIN`）**，当计划确认
"索引确实被用于定位"时，把该条 WH006 从 **WARN 降为 INFO**。

**重要定位**：这是**降噪**功能，不是新规则。它只做一件事——
**把确认过的误报从告警降成提示**。它不会新增任何告警，也不会删除任何违规。

### 8.2 明确不支持的场景（先看清再开）

| 项 | 支持情况 | 说明 |
|---|---|---|
| **MySQL / MariaDB** | ✅ 完整支持 | 本版本唯一支持的方言 |
| PostgreSQL / Oracle / SQLServer | ❌ **不支持** | 配置了也不会采集，只计数 `UnsupportedDialect` |
| `UPDATE` / `DELETE` 的计划 | ❌ 不采集 | 只对 `SELECT` 发起 `EXPLAIN`（见 §8.7 安全） |
| H2 / 其他内存库 | ⚠️ 不适用 | H2 的 `EXPLAIN` 是无 `type`/`key` 列的文本树，结构上无法判定 |

> **为什么只做 MySQL**：不同方言的 `EXPLAIN` 输出列差异极大（PG 是节点树、
> Oracle 要 `PLAN_TABLE`、SQLServer 是 XML/文本）。强行统一会产出一个
> "看起来支持、实际判定不准"的假能力，比不支持更危险。

### 8.3 配置项

> ⚠️ **这一类键只从 JDBC 连接参数（Druid `connectProperties`）读取。**
> 放进 `whale-audit.properties` 或外部配置文件**不会生效**，且不会报错。
> 另外它们**不支持热加载**：计划采集在数据源 `init()` 时整体装配，之后不再读取配置，
> 修改后必须重建数据源。
>
> 键名统一前缀 `whale.audit.explain.`，**多词用中划线**（不是驼峰）。

| 键 | 默认值 | 说明 |
|---|---|---|
| `whale.audit.explain.enabled` | `false` | **总开关**。`false` 时零线程、零连接、零 I/O |
| `whale.audit.explain.corroborate` | `false` | **降级开关**。`true` 才真正把 WH006 降为 INFO |
| `whale.audit.explain.dialect` | `mysql` | 目标方言。目前只支持 `mysql` |
| `whale.audit.explain.sample-threshold` | `10` | 同一 SQL 模板被观测到多少次后开始采样计划 |
| `whale.audit.explain.rate-limit` | `10` | 限流：每秒最多发起多少次 `EXPLAIN` |
| `whale.audit.explain.queue-size` | `1024` | 采样队列容量，满则丢弃并计数 |
| `whale.audit.explain.cache-ttl-seconds` | `300` | 计划缓存有效期（5 分钟） |
| `whale.audit.explain.cache-max-entries` | `2000` | 计划缓存条目上限 |
| `whale.audit.explain.negative-memory-ttl-seconds` | `1800` | 悲观记忆有效期（30 分钟），**必须 > cache-ttl-seconds** |
| `whale.audit.explain.max-tracked-fingerprints` | `10000` | 指纹表容量上限 |

> **TTL 约束不放宽，但失败方式是 fail-open 而非启动失败**：
> 若 `negative-memory-ttl-seconds <= cache-ttl-seconds`，装配阶段会抛
> `IllegalArgumentException`，但该异常被 `PlanCollectorFactory.assemble()` 捕获，
> **最终结果是「计划采集降级为不采集」+ 一行 WARN 日志**，数据源正常启动。
> 理由：计划采集是旁路能力，任何装配异常都不得打断 Filter 初始化（HC-1 fail-open）。
>
> 这个约束保证「缓存存活期内悲观记忆一定存活」（否则同一份缓存计划会
> 时而抑制、时而允许降级）。**排查方式**：若开启了 `enabled=true` 却看不到
> `PlanMetrics` MBean，先搜日志中的「装配失败」。

**两个开关是分开的**，这是刻意的：

- `enabled=true, corroborate=false` → **只采集、不改判定**。用途：先观察计划质量
  （看 JMX 里的 `Succeeded` / `CacheHits` / 采集耗时），确认没问题再开降级。
- `enabled=false, corroborate=true` → **等同全关**。没有计划来源就不可能有佐证。

> **推荐上线顺序**：先 `enabled=true` 观察一两天 → 确认 `Failed` 为 0、
> 采集耗时正常 → 再 `corroborate=true` 开启降级。

### 8.4 降级判定规则（只有一种情况会降级）

| 观测到的计划 | 是否降级 | 理由 |
|---|---|---|
| `EFFECTIVE`（`type` ∈ ref/range/eq_ref/const/system **且** `key` 非空） | **是** | 索引确实在定位，WH006 判据不成立 |
| `FULL_INDEX_SCAN`（`type=index`） | 否 | 扫了整棵索引树，仍可能很慢 |
| `NONE`（`type=ALL` 或无证据） | 否 | 真的没用索引，WH006 是对的 |
| 无证据（未采样 / 缓存未命中 / 解析失败） | 否 | 没有证据就不降级（fail-closed） |
| **悲观记忆命中**（该 SQL 曾观测到不走索引） | 否 | 一次成功不推翻曾经的坏计划（SF-3） |

**"悲观记忆"是什么**：某条 SQL 只要**曾经**被观测到不走索引，30 分钟内即使
后来采样到"走索引"也**不再允许降级**。因为同一条 SQL 换一组参数就可能换一份计划，
用"这次好了"去推翻"曾坏过"正是要防的漏报。

记忆 30 分钟自动过期，也支持手动清除（见 §8.6）。

### 8.5 指标与观测（JMX）

开启后注册 MBean：`whale.audit:type=PlanMetrics,ds="<数据源ID>"`

**最重要的 4 个属性**：

| 属性 | 含义 | 怎么看 |
|---|---|---|
| `Enabled` | 是否真的启用 | 配了 `enabled=true` 却读到 `false` → 见 §8.8 |
| `Failed` | `EXPLAIN` 失败次数 | **应为 0**。非 0 见 §8.8 |
| `Downgraded` | WH006 被降级的累计次数 | 从 0 突增说明降级面失控，需复核 |
| `P95CollectLatencyMillis` | `EXPLAIN` 耗时 P95 | 实测热路径应在 1 ms 量级；明显变大说明库负载或计划复杂度异常 |

**全部属性**：

| 分组 | 属性 |
|---|---|
| 流量 | `Submitted`（提交）`Dropped`（队列满丢弃）`Eligible`（达阈值）`Sampled`（实际执行） |
| 结果 | `Succeeded` `Failed` `FailedByKind`（按失败类型细分） |
| 缓存 | `CacheHits` `CacheMisses` |
| 保护 | `CircuitOpen`（熔断次数）`RateLimited`（限流跳过） |
| 跳过原因 | `UnsupportedDialect` `NonSelectSkipped` `SqlUnavailable` |
| 指纹表 | `FingerprintTableEvicted` `FingerprintCountsDiscarded` |
| 延迟 | `CollectLatencyCount` `LastCollectLatencyMillis` `P95CollectLatencyMillis` |
| 降级 | `Downgraded` |

周期汇总日志默认每 **5 分钟**输出一次（INFO 级），走 `PlanMetrics` 的类 logger
（即 `io.github.boyingliu01.whaleaudit.explain.PlanMetrics`）。想单独调它的级别用：

```properties
logging.level.io.github.boyingliu01.whaleaudit.explain.PlanMetrics=INFO
```

**降级后的违规长这样**（级别 INFO，带 `planEvidence`）：

```
whaleAudit violation | ruleId=WH006 | level=INFO | fingerprint="..." | dbType=mysql
  | tables=[t_order] | desc="WHERE 条件中列被函数 DATE() 包裹，索引失效"
  | planEvidence="计划确认索引有效：type=RANGE, indexUsage=EFFECTIVE, key=idx_created, rows=42, samples=1"
```

> **`planEvidence` 是脱敏的**：只含访问类型、索引名、估算行数、采样次数，
> **不含 SQL 文本、不含任何字面量**（不泄露业务数据）。可安全落库/展示。

### 8.6 手动干预

| 操作 | 方式 |
|---|---|
| 全局停用采集 | `whale.audit.explain.enabled=false`，**重建数据源**（不支持热加载） |
| 只停降级、保留采集 | `whale.audit.explain.corroborate=false`，**重建数据源**（不支持热加载） |
| 立即清除悲观记忆 | **本版本未暴露 JMX 操作**，等 TTL（默认 30 分钟）自然过期 |

> **关于"立即清除悲观记忆"**：设计里预留了 `clearNegativePlanningMemory()`
> 这个入口，但当前 `PlanMetricsMXBean` 只暴露**只读属性**，没有操作方法
> （写操作会给审计组件开一个"运行期改判定行为"的口子，需要单独评审）。
> 因此确认某条 SQL 已修好时，实际做法是：重建数据源（让悲观记忆随采集整体重建），
> 或等 30 分钟 TTL 过期。`NegativePlanMemory.clear()` / `clear(digest)` 的
> 能力已在代码中就绪，后续接入 JMX 即可用。

### 8.7 安全注意事项（必读）

1. **采集账号只需 `SELECT` 权限**。`EXPLAIN` 不需要额外权限；但若采集账号
   对目标表**没有 SELECT 权限**，会报 `1044`/`1142`（SQLState `42000`），
   这属于权限配置问题，不是 bug。
2. **不会对 DML 发起 `EXPLAIN`**。只读账号对 `UPDATE`/`DELETE` 发 `EXPLAIN`
   会因需要写权限而必然失败，因此代码层面直接跳过（计入 `NonSelectSkipped`）。
3. **建议使用只读账号**。虽然 `EXPLAIN SELECT` 本身不改数据，但审计组件
   拿到写权限会给误操作留下空间。
4. **`EXPLAIN` 有成本**：实测热路径 0.33–0.85 ms/次。因此本功能：
   - 只在**旁路线程**执行，**绝不阻塞业务 SQL**（业务路径零等待）；
   - 有**阈值**（同模板观测 N 次才采）、**限流**（每秒 N 次）、**熔断**；
   - 队列满时**直接丢弃**（`Dropped`+1），不排队等。

   **熔断参数（固定，不可配）**：连续失败 **5** 次即打开熔断，
   初始退避 **30 秒**，最高退避 **300 秒**（指数退避）。熔断期间跳过采集并计
   `CircuitOpen`，避免在数据库故障时用 `EXPLAIN` 继续加压。
5. **连接池不会泄漏**：每次采集借一个连接、用完必还（`try-with-resources`
   兜底），并把连接标记为 **read-only**。端到端用例已验证 `activeCount` 归零。
6. **失败一律不影响业务**：采集是 fail-open 的 —— 任何异常都只计数、
   降级为"无证据"，绝不让业务 SQL 因此报错或变慢。

### 8.8 失败排查

| 现象 | 原因 | 处置 |
|---|---|---|
| `Enabled=false` 但配了 `true` | 装配失败（数据源不是 `javax.sql.DataSource`，或配置非法） | 开 DEBUG 日志看 `whaleAudit 计划采集未启用: <原因>`。注意 `whale.audit.dbtype` 只接受 `oracle/mysql/postgresql` |
| `Failed` 持续增长，`FailedByKind` 指向权限 | 采集账号缺目标表 `SELECT` 权限（`1044`/`1142`） | 授权或换账号；这是预期内的降级，不影响审计 |
| `UnsupportedDialect` 增长 | `whale.audit.dbtype` 不是 `mysql` | 本版本只支持 MySQL；PG/Oracle 会一直计这个数 |
| 一直是 `Sampled=0` | 同 SQL 模板没达到 `sampleThreshold` | 调低阈值，或再多跑一阵 |
| `Downgraded` 从 0 突增 | 降级面失控（可能解析器异常把计划全判成 `EFFECTIVE`） | 立即 `corroborate=false`，查 `Failed`/解析结果后再开 |
| 同一 SQL 时而 WARN 时而 INFO | 计划缓存过期但悲观记忆仍在（属设计行为） | 见 §8.4"悲观记忆"；30 分钟内为保守状态，属正常 |
| 降级没生效，日志还是 WARN | 可能命中悲观记忆，或计划不是 `EFFECTIVE` | 开 DEBUG 看 `whaleAudit WH006 不降级: <原因>`，原因会直接说明 |

**排查第一步永远是开 DEBUG**：

```properties
logging.level.io.github.boyingliu01.whaleaudit.explain=DEBUG
logging.level.io.github.boyingliu01.whaleaudit.filter=DEBUG
```

每个不降级的决定都会打印理由（无证据 / 记忆命中 / 计划未走索引），
不需要猜。

### 8.9 已知局限

1. **同一条 SQL 不同参数可能不同计划**。计划取决于参数选择性，本功能采到的是
   "某一次执行"的计划。这也是悲观记忆存在的理由（宁可少降级）。
2. **`NegativePlanMemory` 不区分 schema/config 版本**。它按 SQL 指纹记忆，
   若表结构变了导致计划变化，要等记忆 TTL（30 分钟）过期才生效。
3. **不支持分库分表感知**。每个数据源的采集、缓存、指标完全独立。
4. **`planEvidence` 不含 `Extra` 列**。`Extra` 可能回显 SQL 片段，
   出于脱敏考虑刻意不采集。

---

