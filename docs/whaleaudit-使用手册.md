# whaleAudit 使用手册

> 版本：0.3.3.0（dialog-survey 验证 + RETURNING 解析恢复）· 更新日期：2026-10-20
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

成功后，`whaleaudit-core` 的 jar 会进入本地仓库 `~/.m2/repository/io/github/boyingliu01/whaleaudit-core/0.3.3/`。

> 分发给团队：把 `whaleaudit-core/target/whaleaudit-core-0.3.3.jar` 上传到公司 Nexus/Artifactory 即可，接入方只依赖这一个 jar。

### 2.3 在接入项目中声明依赖

```xml
<dependency>
    <groupId>io.github.boyingliu01</groupId>
    <artifactId>whaleaudit-core</artifactId>
    <version>0.3.3</version>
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
java -jar whaleaudit-demo/target/whaleaudit-demo-0.3.3.jar            # 全部 6 场景
java -jar whaleaudit-demo/target/whaleaudit-demo-0.3.3.jar scenario5  # 只看治理流程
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
- [ ] JMX（jconsole → MBean 页）能看到 `whale.audit:type=Metrics,ds=<dataSourceId>`；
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

热加载：外部配置文件 30s 自动检测；也可 JMX 调 `Metrics` MXBean 的 `reload()` 立即生效。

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

jconsole → MBean → `whale.audit:type=Governance,ds=<dataSourceId>`：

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
| `whale.audit:type=Metrics,ds=<dsId>` | 指标 + `reload()` 手动热加载 |
| `whale.audit:type=Governance,ds=<dsId>` | 治理四步操作（§5） |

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
| `ViolationCounts`（键 `ruleId\|level`） | 各规则违规量 |
| `ShadowCount` / `BlockedCount` | 影子观测数 / 真实阻断数 |
| `ParseFailRate` | **> 5% 是覆盖率塌缩信号**，需排查方言或 SQL 兼容性 |
| `CallbackCoverageGapCount` | 非 0 = 有 SQL 取不到，存在审计盲区 |
| `InternalErrorCount` | 应恒为 0 |
| `ProbeMismatchCount` | 配置方言与真实库不符（如配 mysql 实连 oracle） |
| `UnknownNodeCounts` | 非 0 = 遍历遇未下钻节点（0.3.1 起语义已收窄，详见 §6.2.1） |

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
