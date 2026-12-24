# whaleAudit 使用手册

> 版本：0.8.9.0（HikariCP 适配版）· 更新日期：2026-12-17
> 适用对象：需要在 Java + 数据库项目中接入 SQL 审计的开发/运维人员。
> 本手册自包含：安装、接入、功能开关、分阶段治理、排障，不依赖其他文档即可上手。

---

## 1. whaleAudit 是什么 / 不是什么

**是**：SQL 审计组件。Druid 通过 Filter 链接入，HikariCP 通过显式 `DataSource` 包装接入；对**程序发出的 SQL 模板**做语法树（AST）级形态检查（规则 WH001–WH009），支持三种处置：

| 级别 | 行为 |
|---|---|
| `warn` | 记告警日志（5 分钟窗口限流），不拦截 |
| `shadow`（影子） | error 级规则只计数、不真实阻断（灰度观测用） |
| `error`（非 shadow） | 抛 `SQLException`（vendorCode=93001，SQLState=WA001）**真实阻断**该 SQL |

**不是**：值级注入防护（不检查绑定变量值）；防注入归 Druid WallFilter 负责，两者并存互补，推荐链序 `stat,whaleAudit,wall`（whaleAudit 在 wall 之前，wall 拦的 SQL 也先被审计观测）。其中 `stat`/`wall` 是 Druid 扩展短名，需 classpath 上有 `druid-spring-boot-starter` 或全量包；只依赖核心包时用 `whaleAudit` 单挂即可（见 §3.1）。

**覆盖边界**：覆盖经 Druid Filter 或本手册 §3.4 Hikari 显式包装器提交的程序侧 SQL 模板。原生 JDBC 直连、非 Java 应用、定时任务/ETL、库内存储过程等不在覆盖范围内。Hikari 模式不检查绑定变量值；通过 `unwrap(...)` 取得底层对象后会绕过审计。

---

## 2. 安装

### 2.1 环境要求

| 项 | 要求 |
|---|---|
| Java | 编译 target 1.8，**任意 ≥ 8 的运行时均可**（CI 以 JDK 21 验证） |
| 连接池 | **Alibaba Druid ≥ 1.2.28**（以 1.2.28 构建/验证）——必须使用 Druid 才能接入；低版本启动时告警，且 L2 兜底的 ≤5% 性能承诺不成立 |
| 日志 | SLF4J 1.7.36（应用里通常已有；1.7.x 系列均可） |

### 2.2 获取 jar

whaleAudit 未发布到中央仓库，需先从项目源码构建并安装到本地 Maven 仓库（或推到公司私服）：

```bash
# 在 whaleAudit 项目根目录执行（构建需 JDK 9+，以 --release 8 面向 Java 8 编译；运行时 Java 8+。Maven 3.6+）
mvn install -DskipTests
```

成功后，`whaleaudit-core` 的 jar 会进入本地仓库 `~/.m2/repository/io/github/boyingliu01/whaleaudit-core/0.8.9/`。

> 分发给团队：把 `whaleaudit-core/target/whaleaudit-core-0.8.9.jar` 上传到内部制品库/Artifactory 即可，接入方只依赖这一个 jar。

### 2.3 在接入项目中声明依赖

```xml
<dependency>
    <groupId>io.github.boyingliu01</groupId>
    <artifactId>whaleaudit-core</artifactId>
    <version>0.8.9</version>
</dependency>
```

运行时传递依赖为 **Druid ≥1.2.28 + SLF4J 1.7.36 + commons-lang3 3.12.0**。

> commons-lang3 并非多余依赖：Druid 1.2.28 的 `SQLExprParser.parseSelectItemIdentifier` 方法体内
> 使用了 `org.apache.commons.lang3.tuple.Pair`，但 Druid 把这个依赖声明为 `optional`。缺少它时，
> 特定 select-item 解析路径（含 Oracle ROWNUM 三层包裹——WH005 必须识别的形态）会抛
> `NoClassDefFoundError`。**做依赖收敛/mvn dependency:analyze 时请勿剔除 commons-lang3。**

### 2.4 验证安装是否成功（不接入也能跑）

```bash
# 构建 demo 后运行：7 个场景全部自动断言，失败退出码非 0
# （场景 5 = 分阶段治理端到端，场景 6 = dialog-survey 真实 SQL 端到端，
#   场景 7 = PostgreSQL 方言端到端）
mvn -pl whaleaudit-demo package -DskipTests

# jar 名用 pom 的三段式版本（如 0.8.9），而 VERSION 是四段式（0.8.9.0），故先裁掉末段
V=$(cut -d. -f1-3 VERSION)
java -jar whaleaudit-demo/target/whaleaudit-demo-$V.jar            # 全部 7 场景
java -jar whaleaudit-demo/target/whaleaudit-demo-$V.jar scenario5  # 只看治理流程
```

退出码语义：`0`=全部断言通过；非 `0`=失败。拼错场景名会明确报错并列出
合法值（`scenario1`~`scenario7`），**不会**静默跳过全部场景。

---

## 3. 接入（Java + 数据库项目）

**前提**：支持 Druid 与 HikariCP 两种连接池。Druid 使用 Filter 方式；HikariCP 使用 §3.4 的显式 `DataSource` 包装方式。其他连接池（如 DBCP2）当前不在支持范围内。

核心机制：core 的 `META-INF/druid-filter.properties` 已把短名 `whaleAudit` 注册进 Druid，所以 Druid 接入**只要在 `filters` 里加上 `whaleAudit` 就完成接入**，无需手工 new Filter。

### 3.1 方式 A：`filters=` 短名（最简，非 Spring 通用）

凡是能配 Druid `filters` 的地方（properties、yml、XML、代码）：

```properties
# 推荐链序：stat,whaleAudit,wall
druid.filters=stat,whaleAudit,wall
# Druid 默认 testWhileIdle=true 但无 validationQuery，会打 ERROR；补上这一行
druid.validation-query=SELECT 1
```

> **`stat` / `wall` 并非总是可用。** 它们属于 Druid 的扩展模块，只有引入
> `druid-spring-boot-starter` 或 `druid` 全量包时才在 classpath 上。
> 若项目只依赖 `com.alibaba:druid` 核心包，启动时会看到：
>
> ```
> 严重: load filter error, filter not found : stat
> ```
>
> 这不影响 whaleAudit 工作，把不存在的短名去掉即可：
>
> ```properties
> druid.filters=whaleAudit
> ```
>
> 判断办法：看依赖树里有没有 `druid-spring-boot-starter`；
> 或直接只写 `whaleAudit`——它是本组件自带的，一定存在。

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
      validation-query: SELECT 1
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
    ds.setFilters("whaleAudit");                 // 只挂 whaleAudit：一定存在，无短名缺失风险
    ds.setValidationQuery("SELECT 1");           // 消除 testWhileIdle 无 validationQuery 的 ERROR
    Properties p = new Properties();
    p.setProperty("whale.audit.env", "dev");                       // 必配：环境
    p.setProperty(WhaleAuditFilter.KEY_DATA_SOURCE_ID, "myapp");   // 可选：JMX 区分多数据源
    p.setProperty("whale.audit.rule.WH001.level", "warn");         // 可选：规则覆盖
    ds.setConnectProperties(p);
    ds.init();
    return ds;
}
```

> 需要 Druid 自带的统计/防火墙时再加回短名：
> `ds.setFilters("stat,whaleAudit,wall")`——前提是 classpath 上有
> `druid-spring-boot-starter` 或 `druid` 全量包，否则 `stat` 会加载失败（见 3.1 说明）。

等价写法：`new WhaleAuditFilter()` 后 `druidDataSource.addFilter(filter)` 手工挂链（适合需要自定义 filter 顺序的场景）。

### 3.4 HikariCP：显式包装（模板级）

HikariCP 没有 Druid Filter SPI，使用 `HikariAuditDataSource` 显式包装已有 `DataSource`：

```java
Properties p = new Properties();
p.setProperty("whale.audit.env", "dev");
p.setProperty("whale.audit.dataSourceId", "orders");
HikariAuditDataSource audited = HikariAuditDataSource.wrap(hikariDataSource, p);
// 将 audited 注入 DAO / ORM
```

完整入口：`io.github.boyingliu01.whaleaudit.pool.HikariAuditDataSource.wrap(DataSource, Properties)`。
包装器不接管底层池的所有权：调用 `audited.close()` **只停止审计（销毁审计引擎）**，不会关闭 `hikariDataSource`；应用仍须按原生命周期关闭底层池。

包装器审计 SQL-bearing 模板入口（例如 `execute*` 与 `addBatch(String)`），不检查绑定变量值。Hikari 模式在 `addBatch(String)` 调用时立即检查，可能当场抛审计异常；Druid Filter 通常在 `executeBatch()` 阶段检查，同一段代码的报错时机不同。通过 `Connection`/`Statement.unwrap(...)` 取得底层实现后，后续调用会绕过包装器审计。

当前版本提供 Hikari 的 H2 单元/集成测试、demo、真实 MySQL/PostgreSQL smoke e2e 与池指标测试；但这些验证不授予生产灰度或真实阻断许可，生产发布仍需通过 L0 门禁。

### 3.5 接入验证清单

接入后逐项确认（以下清单对 Druid 与 Hikari 两种接入均适用；Hikari 的包装方式和关闭语义见 §3.4）：

- [ ] 启动无 `whale.audit` 相关 ERROR 日志（非法配置会 **fail-fast 拒绝启动**，报错信息会指明哪个键非法）；
- [ ] 启动无 `filter not found` 报错（有的话见 3.1，把缺失的短名去掉）；
- [ ] 启动无 `testWhileIdle is true, validationQuery not set`（补 `validationQuery` 即可）；
- [ ] JMX（jconsole → MBean 页）能看到 `whale.audit:type=Metrics,ds="<dataSourceId>"`；
- [ ] 触发一条已知违规 SQL（如无 WHERE 的 UPDATE），WARN 日志 `whale.audit.violation` 出现；
- [ ] 5 分钟一次的汇总日志 `whaleAudit metrics[ds=...]` 正常输出。

> **看到 `dbType 探测不匹配` 怎么办**：这是 WARN，不是故障。
> 它表示 `whale.audit.dbtype` 配置值与数据库实际产品不符（如配置 `mysql` 实际是 `H2`）。
> 常见于「用 H2 先跑通链路、生产再切 MySQL」的接入做法与单元测试环境。
> 处置：确认该配置项是否写错；若确实要用 H2/PG 等跑，把 `whale.audit.dbtype` 改成对应值。
> 不影响启动与连接，也不影响 whaleAudit 按配置的方言做解析。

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

### 4.5 规则清单（WH001–WH009）

| 规则 | 检查内容 | 默认级别 |
|---|---|---|
| WH001 | 无 WHERE 的 UPDATE/DELETE | error |
| WH002 | 裸 SELECT * / 真实表的 `t.*` | warn |
| WH003 | JOIN 缺显式 ON | error |
| WH004 | LIKE 前置通配符 | warn |
| WH005 | 深分页（大 OFFSET） | warn |
| WH006 | WHERE 列被函数包裹（索引失效） | warn |
| WH007 | IN/ANY/ALL 子查询 | warn |
| WH008 | OR 连接条件 | off |
| WH009 | 全表扫描（基于 EXPLAIN 执行计划） | off |

> **WH009 说明**：与 WH001–WH008 的**纯静态**判定不同，WH009 依据**真实执行计划**
> （`EXPLAIN` 的 `type` 列）判定：`type=ALL`（全表扫描）且预估行数 ≥ 阈值时告警。
> 它需要旁路采集开启（`whale.audit.explain.enabled=true`）才可能产出；采集关闭时恒不产出。
> 默认 `off`，与采集开关构成**双闸门**：采集供给 与 规则产出 各自独立可回滚。
> 详见 §4.7「基于执行计划的深度分析（WH009）」。

> **WH007 覆盖边界**（issue #19 L-09）：判定面是**子查询**——
> `IN (SELECT ...)` / `ANY (SELECT ...)` / `ALL (SELECT ...)`。
> **不覆盖** PG 的 `= ANY(数组表达式)` 形态（如 `WHERE id = ANY($1)`，
> 参数是数组而不是子查询）：它在语义上不是子查询，属另一类问题
> （通常与数组列索引策略有关），不在本规则判定范围内。
> 同理不覆盖 `EXISTS` / `NOT EXISTS`（那属于另一种执行语义）。


#### WH002 判定口径（依据 Oracle 4061 §4.4/§4.19、PostgreSQL 121316、MySQL 4064）

三份规范的豁免理由同源：**列名由内层显式决定 ⇒ 外层 `*` 可控**。故判定不按"内层/外层"分层，而按 FROM 数据源形态：

| 写法 | 结论 |
|---|---|
| 裸 `*`，FROM 为真实表 / 裸表 JOIN / 无 FROM | **违规** |
| 裸 `*`，FROM 含子查询，且**所有**子查询块投影都不含裸 `*`（有列名） | 豁免 |
| 裸 `*`，FROM 含子查询，但某个子查询块投影含裸 `*`（无列名） | **违规** |
| `t.*`，owner 指向**真实表** | **违规**（等价 `SELECT *`，规范要求列出字段名） |
| `t.*`，owner 指向**子查询别名** | 豁免（否则会误伤 §4.19 分页正例 `SELECT A.*`） |
| `COUNT(*)` 等函数实参 | 不判 |

示例（均已在三方言下验证）：

```sql
-- 合规：规范 4.19 分页正例，外层裸 * 的源是有列名的子查询
SELECT * FROM (SELECT A.*, ROWNUM RN
                 FROM (SELECT OWNER, CREATED FROM T1 WHERE OWNER = 'SYS' ORDER BY OBJECT_ID DESC) A
                WHERE ROWNUM <= 20)
 WHERE RN > 10;

-- 违规：内层直接对裸表 SELECT *
SELECT * FROM of_work_order WHERE workorder_state = '1';

-- 违规：t.* 指向真实表
SELECT e.* FROM of_request e;
```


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

### 4.7 缓存与解析容错参数（很少需要改）

这几个键决定「同一个 SQL 会不会被重复解析」以及「解析不了时怎么办」。
**默认值适用于绝大多数场景，只有在指标显示异常时才需要调。**

| 键 | 默认 | 说明 |
|---|---|---|
| `whale.audit.cacheMaxEntries` | `10000` | 审计结论缓存条数（LRU）。**远小于峰值 SQL 模板数会推高重复解析率**，表现为 CPU 升高而 `TotalEvaluations` 正常 |
| `whale.audit.negativeCacheMaxEntries` | `1000` | 负缓存条数：记住「解析失败过」的 SQL 模板，避免反复解析同一个坏 SQL |
| `whale.audit.negativeCacheTtlSeconds` | `300` | 负缓存存活秒数。到期后重新尝试解析——所以修好方言配置后**最多 5 分钟生效**，不必重启 |
| `whale.audit.parseFailAction` | `ALLOW` | 解析失败时的动作：`ALLOW`（放行并打 WARN）或 `BLOCK`（阻断）。**默认放行**——不认识语法就拦业务是误伤 |
| `whale.audit.maxSqlBytes` | `262144` | 单条 SQL 的 UTF-8 字节上限（D-07 / #50）：超限**不进解析器**，fail-open 放行并计 `OversizeSkipCount`。`<=0` 表示不限 |
| `whale.audit.maxBooleanTerms` | `10000` | 单条 SQL 的 OR/AND 连接词数 + IN 列表项数上限（D-07 / #50）。Druid 对布尔项**逐项递归**，20,000 项的 `OR` 链会 `StackOverflowError`。`<=0` 表示不限 |
| `whale.audit.maxParenDepth` | `200` | 单条 SQL 的括号嵌套深度上限（D-07 / #50）。未闭合的引号/块注释/dollar-quote 一律判超限（宁可放行不解析，不冒险送解析器）。`<=0` 表示不限 |

> **三个预检阈值的代价**：预检排在负缓存之前，**每条 SQL 都要过**。实测普通语句约 0.9µs、
> 走到底的 150 字节语句约 7µs，与一次解析同量级（数据见 Phase A 报告 §5.1 的 2026-11-22 复测）。
> 这意味着预检不是免费的，但也不是主路径的税；把阈值调到极小会让大量正常语句落到
> 「超限跳过」，`OversizeSkipCount` 会立刻反映出来。

> **`parseFailAction=BLOCK` 请慎用**：它会让「whaleAudit 解析不了的 SQL」直接失败。
> 只在你能确认识别覆盖足够（`ParseFailRate` 长期 < 1%）时才考虑，
> 且要在 dev/test 验证过全部业务 SQL 形态。配成 `BLOCK` 后
> 归因与染色也拿不到可解析的 SQL（染色要求 `isParsable`），行为会叠加变化。

> 这三个缓存都是**有界 LRU**，不会无限增长。若 `NegativeCacheTtlSeconds` 调得过大，
> 修复方言配置后的生效时间也会相应变长。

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

whaleAudit 一共只注册 **3 个 ObjectName**（`ds` 值带双引号，见下方说明）：

| ObjectName | 用途 | 何时注册 |
|---|---|---|
| `whale.audit:type=Metrics,ds="<dsId>"` | 审计指标（只读属性）+ `logSummary()`（立即输出一次汇总日志） | 总是 |
| `whale.audit:type=Governance,ds="<dsId>"` | 治理四步操作（§5） | 总是 |
| `whale.audit:type=PlanMetrics,ds="<dsId>"` | 执行计划采集指标（§8.5） | `explain.enabled=true` |
| `whale.audit:type=Attribution,ds="<dsId>"` | 归因与染色指标（§9.6） | 归因或染色启用时 |

> **`ds` 值带双引号**：代码用 `ObjectName.quote()` 生成，实际是 `ds="myapp"`。
> 用 `ds=myapp`（不带引号）在 jconsole 里**搜不到**——两者是不同的 ObjectName。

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
| `OversizeSkipCount` | **病态 SQL 超限跳过数**（D-07 / #50）。与 `ParseFailCount` **分开计**：这里代表「我们主动决定不解析」，不是「解析器出错」。持续非 0 = 阈值可能过紧（动态拼超长 `OR`/`IN` 链），或确有病态语句在被挡；首次出现会打一条 WARN（每类原因每实例一次），持续观测看本指标 |
| `CallbackCoverageGapCount` | 非 0 = 有 SQL 取不到，存在审计盲区 |
| `InternalErrorCount` | 应恒为 0 |
| `ProbeMismatchCount` | 配置方言与真实库不符（如配 mysql 实连 oracle） |
| `UnknownNodeCounts` | 非 0 = 遍历遇未下钻节点（0.3.1 起语义已收窄，详见 §6.2.1） |
| `ExemptionHits`（键 `ruleId`） | 例外（豁免）命中放行数（0.7 新增）。与 `ViolationCounts` **互斥**：命中例外的违规不计入违规量，单独计这里。详见 §11 |
| `ExemptionExpired`（键 `ruleId`） | 例外到期「失效回阻断」的**逐次命中**数（0.7 新增）。非 0 = 有台账条目已过 `reviewBy`，需复核更新或删除。详见 §11 |

> **`ParseRecoveredCount` 怎么读**：它记录「直接解析失败 → 剥离顶层 `RETURNING`
> 后重试成功」的次数。和 `ParseFailCount` 是**互斥的两个结局**——同一条语句
> 先尝试恢复，恢复成功记 `ParseRecoveredCount`，失败才记 `ParseFailCount`，
> 所以两者不会同时增长。
>
> 该值**稳定非 0 不是故障**：说明业务里确实存在 `DELETE ... RETURNING` 形态
> （PG 生态里 Prisma / Hibernate 的 delete 常用，Druid 1.2.28 的 PG 方言仍只接受裸 `RETURNING *`）。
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

**未识别容器**（仍计入 unknownNodes，需关注）：上述清单之外的、持有子结构的节点类型——骨架对其「不下降、只计数」，是覆盖观测信号（宁可漏判走观测，不可误判）。典型触发：Druid 升级引入新语法节点。已知不计入的合法容器（作为容器**下钻**，非叶子）：`SQLIntervalExpr`（`INTERVAL n UNIT`，0.3.1 起下钻其值子表达式）、`PGTypeCastExpr`（PG `::type`，经 CAST 条目下钻内部表达式）、`SQLArrayExpr`（PG `ARRAY[...]`，元素按表达式遍历）、LATERAL 表源（`JOIN LATERAL (...)`，下钻其函数参数与子查询）、`SQLInsert` 的 `ON CONFLICT ... DO UPDATE SET/WHERE` 与 RETURNING 表达式。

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
druid.filters=whaleAudit                     # 只挂 whaleAudit 最稳；要 stat/wall 需 starter
druid.validation-query=SELECT 1              # 消除 testWhileIdle 的 ERROR（Druid 自身行为）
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
| **MySQL / MariaDB** | ✅ 完整支持 | 执行计划侧采集 `EXPLAIN` 的多列表格形状（`type`/`key`/`rows`） |
| **PostgreSQL** | ✅ 支持（**0.7 M2 起**） | 采集 `EXPLAIN (FORMAT JSON)` 的节点树，解析后同样产出访问类型/索引证据。**实测记录见[验证清单-真实PG](验证清单-真实PG-2026-10-31.md)** |
| Oracle / SQLServer | ❌ **不支持**（执行计划侧） | 配置了也不会采集，只计数 `UnsupportedDialect`。Oracle 的可行性评估结论为**暂不支持**（需 `PLAN_TABLE` 写入/`V$SQL_PLAN` 权限与 OPERATION/OPTIONS 映射，见 issue #82），静态规则（WH001–WH008）不受影响 |
| `UPDATE` / `DELETE` 的计划 | ❌ 不采集 | 只对 `SELECT` 发起 `EXPLAIN`（见 §8.7 安全） |
| H2 / 其他内存库 | ⚠️ 不适用 | H2 的 `EXPLAIN` 是无 `type`/`key` 列的文本树，结构上无法判定 |

> **为什么只做这两种方言**：MySQL 返回 `id/select_type/table/type/possible_keys/key/key_len/ref/rows/Extra` 多列表格，
> PostgreSQL 返回一棵 JSON 节点树——两者形状完全不同，但**都能映射到同一组语义**
> （访问类型 / 是否走索引 / 预估行数），因此规则层无需分叉。
> Oracle 要 `PLAN_TABLE`、SQLServer 是 XML/文本，强行统一会产出一个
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
| ~~`whale.audit.explain.dialect`~~ | — | **已删除**（0.8.8.0，issue #31）。计划的方言**唯一来源是 `whale.audit.dbtype`**；本键即使存在也被忽略 |
| `whale.audit.explain.query-timeout-seconds` | `0` | `EXPLAIN` 的查询超时秒数。`0` = 用驱动默认（**不调用** `setQueryTimeout`）；有效范围 **1..86400**。非法值（负数、小数、科学计数法、空白、`>86400`、超出 int）**回落 0** 并计 `QueryTimeoutInvalid` + 一条 WARN。**生产建议 5–30 秒**；86400 仅作上限保护 |
| `whale.audit.explain.sample-threshold` | `10` | 同一 SQL 模板被观测到多少次后开始采样计划 |
| `whale.audit.explain.rate-limit` | `10` | 限流：每秒最多发起多少次 `EXPLAIN` |
| `whale.audit.explain.queue-size` | `1024` | 采样队列容量，满则丢弃并计数 |
| `whale.audit.explain.cache-ttl-seconds` | `300` | 计划缓存有效期（5 分钟） |
| `whale.audit.explain.cache-max-entries` | `2000` | 计划缓存条目上限 |
| `whale.audit.explain.negative-memory-ttl-seconds` | `1800` | 悲观记忆有效期（30 分钟），**必须 > cache-ttl-seconds** |
| `whale.audit.explain.max-tracked-fingerprints` | `10000` | 指纹表容量上限 |
| `whale.audit.explain.rule.full-scan-rows-threshold` | `10000` | **WH009 阈值**：全表扫描预估行数 ≥ 此值才告警（≤0 收敛为默认）。非正数按默认处理 |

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
| 结果 | `Succeeded` `Failed` `FailedByKind`（按失败类型细分，含 `PARAMETERIZED_UNSUPPORTED`） |
| 缓存 | `CacheHits` `CacheMisses` |
| 保护 | `CircuitOpen`（熔断次数）`RateLimited`（限流跳过） |
| 跳过原因 | `UnsupportedDialect`（方言不可采集）`NonSelectSkipped`（非 SELECT）`SqlUnavailable`（拿不到 SQL 摘要）`MultiStatementSkipped`（PG 多语句，不提交采集） |
| 配置问题 | `QueryTimeoutInvalid`（超时键非法）。~~`DialectMismatch`~~ 已于 0.8.8.0 移除（#31） |
| 护栏失效 | `QueryTimeoutGuardrailDisabled`（超时配了但驱动不接受 `setQueryTimeout`，EXPLAIN 可能长时间跑） |
| 指纹表 | `FingerprintTableEvicted` `FingerprintCountsDiscarded` |
| 延迟 | `CollectLatencyCount` `LastCollectLatencyMillis` `AverageCollectLatencyMillis` `P95CollectLatencyMillis` |
| 降级 | `Downgraded` |

**两个「配置问题」计数器必须与「跳过原因」分开看**：

| 计数器 | 含义 | 处置 |
|---|---|---|

| `UnsupportedDialect` | **方言不可采集**：Oracle / SQLServer 等尚未支持采集的方言 | 静态规则不受影响；执行计划侧对这些方言恒不采集 |
| `QueryTimeoutInvalid` | `whale.audit.explain.query-timeout-seconds` 取值非法，已回落 0 | 改成 `0`（用驱动默认）或 1..86400 的整数（**每 Filter 实例一次**） |
| `QueryTimeoutGuardrailDisabled` | **超时护栏装不上**：配置本身合法，但驱动拒绝 `setQueryTimeout`（不支持该方法的驱动） | 采集照样成功（不受影响），但 `EXPLAIN` 可能长时间跑、占住采样线程。换驱动/连接池，或把 `whale.audit.explain.query-timeout-seconds` 摘掉改用驱动默认；每次发生计一次（**累计频次**），日志只提示一次 |

> **指标保真度说明（issue #19 L-01 / L-02，已登记的已知边界）**：
> - `Succeeded` 表示「`EXPLAIN` 执行成功且拿到了计划文本」，**不保证计划可解析**。
>   若计划 JSON 有行但解析不出节点，仍计入 `Succeeded`（此时访问类型落到 `UNKNOWN`，
>   下游按「无证据」处理、不降级）。接入方看到 `Succeeded` 增长不代表 WH006 一定能佐证。
> - PG 下纯索引计划的 `AccessType` 可能落到 `UNKNOWN`（PG 节点类型与 MySQL 的 `type` 列无
>   一一对应）。**`AccessType` 只有 MySQL 口径有意义；PG 的降级判定以下游 `IndexUsage` 为准**，
>   不要把 `AccessType` 当作跨方言的通用字段。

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
   对目标表**没有 SELECT 权限**，会报权限拒绝错误——
   MySQL 是 `1044`/`1142`（SQLState `42000`），**PostgreSQL 是 `42501`
   （insufficient_privilege）**。这属于权限配置问题，不是 bug；
   采集侧会把它归类为 `PERMISSION_DENIED` 并**只 WARN 一次**，不影响业务 SQL。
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
7. **日志里有且只有一个例外：驱动自述的异常消息可能含 SQL 片段。**
   采集侧写日志前会对**每条文本实参**过 `sanitizeForLog`（CR/LF 替换为空格），
   防的是日志注入，**不是脱敏**——它不剥离驱动消息里的 SQL 原文。
   例如 MySQL 的 `You have an error in your SQL syntax ... near '<SQL 片段>'`
   会把片段带进日志。

   这与 0.6.x 的 MySQL 口径一致，不是本功能引入的（issue #19 L-04 已登记）。
   **如果你的日志管道按"不得出现业务 SQL"做合规要求，需要自行在此处加脱敏**，
   或在日志采集端过滤 `whaleAudit` 的记录器。

### 8.7.1 参数化 SQL 如何采集（0.8.7.0 起）

业务 DAO 里的 SQL 大多带 `?` 占位符。MySQL / PostgreSQL 的 `EXPLAIN` **不接受**
未绑定的占位符，所以老版本对这类 SQL 必然采集失败。

现在的做法：检测到语句含 `?` 时，改用 `PreparedStatement` 执行
`EXPLAIN <sql>`，并把每个占位符**绑定为固定占位值**（整数 `1`）。

**这是否违反「证据不含字面量」的脱敏契约？不违反。** 绑的是固定常量，不是业务真实参数：
业务参数从未进入 `EXPLAIN`，也不进入任何证据（证据只存 `sqlDigest`，即 `sha256` 摘要）。
绑定常量只影响「谓词是否恒定」，而计划形态由语句结构、索引与统计决定——

> 若绑定后**仍然**采集失败（驱动不支持、语句本身有问题），该次采集归入
> `FailedByKind=PARAMETERIZED_UNSUPPORTED`，**不计入熔断连续失败**。
> 这条设计的理由：真实项目里参数化 SELECT 占多数，如果它们能推 open 熔断器，
> 就会连带压制本来能成功的字面量 SQL 的 WH009 采集。
> 该计数**非 0 时值得排查**：说明这批 SQL 的计划分析仍是盲区。

### 8.8 失败排查

| 现象 | 原因 | 处置 |
|---|---|---|
| `Enabled=false` 但配了 `true` | 装配失败（数据源不是 `javax.sql.DataSource`，或配置非法） | 开 DEBUG 日志看 `whaleAudit 计划采集未启用: <原因>`。注意 `whale.audit.dbtype` 只接受 `oracle/mysql/postgresql` |
| `Failed` 持续增长，`FailedByKind` 指向权限 | 采集账号缺目标表 `SELECT` 权限 | 授权或换账号；这是预期内的降级，不影响审计。PG 的权限拒绝是 SQLState `42501`，MySQL 是 `1044`/`1142` |
| `UnsupportedDialect` 增长 | 采集方言不可采集（Oracle / SQLServer 等） | **执行计划侧**只支持 MySQL/MariaDB 与 PostgreSQL；其它方言会一直计这个数（静态规则不受影响，见 §12） |
| `ProbeMismatchCount` 增长 | `whale.audit.dbtype` 配成了与真实库不符的值 | 改成真实方言。这是**唯一**能发现 dbType 配错的指标——规则层与计划层共用同一来源，配错时两层一致地错，不会有冲突告警 |
| `QueryTimeoutInvalid` > 0 | `whale.audit.explain.query-timeout-seconds` 取值非法 | 改成 `0`（驱动默认）或 1..86400 的整数；该键**不支持热加载**，改后需重建数据源 |
| `QueryTimeoutGuardrailDisabled` > 0 | 超时配了但驱动不接受 `setQueryTimeout`，护栏没生效 | 采集与审计都不受影响，但 `EXPLAIN` 无超时保护、大计划可能长时间占用采样线程。换驱动/连接池，或摘掉 `whale.audit.explain.query-timeout-seconds` 改用驱动默认 |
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


## 9. 归因与染色（0.5 新功能）

### 9.1 这两个能力分别解决什么问题

**归因（attribution）**：违规日志告诉你「这条 SQL 违反了 WH003」，
但不告诉你「它是谁写的」。归因让日志多一个字段，直接指出是哪个 DAO 方法发的：

```
whaleAudit violation | ruleId=WH001 | level=ERROR | fingerprint="UPDATE t SET name = ?"
  | dbType=mysql | tables=[t] | desc="UPDATE 语句缺少 WHERE 条件，涉及表: [t]"
  | attribution="com.acme.dao.UserDao#updateName" | suppressedBefore=0
```

有了它，「谁在发慢 SQL」这个问题从「翻代码找」变成「搜索日志」。

**染色（marking）**：把同一个信息写进**真实下发的 SQL** 里：

```sql
SELECT id FROM t_order WHERE user_id = ? /* whaleAudit: com.acme.dao.OrderDao#findByUser */
```

这样 DBA 在 `SHOW PROCESSLIST`、`performance_schema.events_statements_current`
里看到慢 SQL 时，**直接就知道是哪个方法发的**，不需要回来找研发问。

### 9.2 两个开关为什么是分开的

| 开关 | 默认 | 它改了什么 | 风险 |
|---|---|---|---|
| `whale.audit.attribution.enabled` | **`true`** | 只改**日志** | 极低（一次抓栈，按指纹缓存） |
| `whale.audit.attribution.marking.enabled` | **`false`** | 改**真实下发的 SQL** | 需要评估（注释可能影响某些中间件/代理） |

把它们合成一个开关是错误的产品决策：那会迫使用户「为了看到归因信息，而被迫接受改 SQL 的风险」。
实际使用时通常是：**先只开归因**（零风险地拿到信息），确认价值后再考虑开染色。

> `attribution.enabled=false` 时，**染色也一并失效**（没有归因文本就无从染色）。
> 反之 `marking.enabled=true` 但 `attribution.enabled=false` 时，**不会染色**。

### 9.3 配置项

| 键 | 默认 | 说明 |
|---|---|---|
| `whale.audit.attribution.enabled` | `true` | 归因总开关 |
| `whale.audit.attribution.cacheMaxEntries` | `2000` | 归因缓存容量（按 SQL 指纹缓存） |
| `whale.audit.attribution.maxStackDepth` | `64` | 抓栈最大深度 |
| `whale.audit.attribution.skipPackages` | 空 | **追加**的框架跳过前缀（逗号分隔） |
| `whale.audit.attribution.marking.enabled` | `false` | 染色开关 |
| `whale.audit.attribution.marking.dialects` | `mysql` | 允许染色的方言白名单 |
| `whale.audit.attribution.marking.anchor-dialects` | `postgresql` | **走锚点语义的方言**（issue #15）。锚点把标记插在**尾分号之前 / 尾部注释之前**，标记在数据库侧可见；默认只有 PG，**MySQL 需显式加入才会获得该修复**（见下方说明） |
| `whale.audit.attribution.marking.maxLength` | `200` | 归因文本最大长度 |
| `whale.audit.attribution.marking.dml` | `false` | 是否也染 UPDATE/DELETE/INSERT |

**内置跳过的框架前缀**（永远生效，无法通过配置移除）：
`io.github.boyingliu01.whaleaudit.`、`com.alibaba.druid.`、`java.`、`javax.`、`sun.`、`jdk.`、
`org.springframework.`、`org.apache.ibatis.`、`org.mybatis.`、`org.hibernate.`、
`jakarta.persistence.`、`javax.persistence.`

`skipPackages` 只能**追加**不能删减，这是刻意的：如果允许用户清空默认列表，
配置一次错误就会让归因永远指向 Druid 或 Spring 的内部帧，而用户很难看出是自己配错了。

**非法值 fail-fast**：`cacheMaxEntries=0`、`maxStackDepth=-1`、
`marking.dialects=mysq1`（把 l 打成 1）都会**拒绝启动**并给出明确报错。

#### 锚点语义与 `anchor-dialects`（issue #15）

染色标记的插入位置有两种语义：

| 语义 | 插入位置 | `SELECT 1;` | `SELECT 1 -- c` |
|---|---|---|---|
| **末尾追加**（旧） | SQL 文本最末 | `SELECT 1;/* mark */` | `SELECT 1 -- c/* mark */` ← **被行注释吞掉** |
| **锚点**（新） | 尾分号之前 / 尾部注释之前 | `SELECT 1/* mark */;` | `SELECT 1 /* mark */-- c` ← 可见 |

末尾追加有两个问题：标记落在**分号之后**（语义上不属于这条语句）、
落在**行注释之后**（数据库只看得到注释内容，慢日志里找不到归因）。

**为什么 MySQL 默认不启用**：锚点语义会**逐字改变下发的 SQL 文本**。
对既有用户而言这是行为变更，因此按方言灰度——升级不改变任何输出，
需要修复时显式配置：

```properties
whale.audit.attribution.marking.anchor-dialects=mysql,postgresql
```

> 两个例外：`-- + DEL(0x7F)` 的形态下 Druid 与 MySQL 服务器词法不一致（#34，已登记为已知边界）；
> 以及锚点语义本身仍在 `SqlMarking` 的幂等判定上共享同一套逻辑（#15 已处理）。
不静默纠正的原因：静默纠正会让用户以为配的生效了，直到某天发现行为不对却找不到原因。

### 9.4 染色安全吗？三条硬约束

**① 染色发生在指纹计算之后，所以不影响指纹。**

这是整件事成立的前提。指纹（`fingerprint`）用于模板聚类、缓存键、限流，
如果染色改变了指纹，同一个模板会被当成两个不同的 SQL，缓存命中率直接腰斩。

代码上的保证是顺序：`audit(sql)` 先跑完（内部已算好指纹并写入缓存键），
**然后**才 `applyMarking(sql)`，染色结果只流向数据库，不回流到审计判定。
`SqlMarkingIntegrationTest` 里有专门的用例断言「日志中的 fingerprint 不含注释」。

> **一个容易误解的点**：Druid 的 `parameterize` 是把 SQL 解析成 AST 再格式化输出，
> 而追加的注释**本身也是一个 AST 节点**。所以对**已染色的 SQL** 再算一次指纹，
> 结果会和原始 SQL 的指纹**不一样**（差在空白与注释）。
> 这不是 bug，而是「必须先算指纹再染色」这条顺序约束的由来。
> 换句话说：**JD 那篇文章里「染色插件不改变 SQL 指纹」的说法，前提也是这个顺序**。

**② 运行时拦截高熵值，防止打爆 prepared statement 缓存。**

如果归因文本里含**每次都变**的值（UUID、traceId、时间戳、长数字串），
染色后的 SQL 就每次都不同，会：
- 让 MySQL 的 prepared statement 缓存**每次都 miss**；
- 极端情况下打满 `max_prepared_stmt_count`（默认 **16384**），
  后果是**全库所有连接都建不了新的 prepared statement**。

这是把日志里的花样直接搬进 SQL 的经典事故。所以代码层面强制拦截：
归因文本匹配 UUID / 10 位以上连续数字 / 16 位以上十六进制串时，**拒绝染色**并计数
（`HighEntropyRejected`）。这条约束不靠文档约定、不靠 code review，靠代码强制。

**③ 只染 SELECT，且必须能解析。**

- 默认只染 SELECT（`marking.dml=false`）。DML 往往带事务与副作用，改动风险更高。
- 即使 `dml=true`，也**仍要求 SQL 能被当前方言完整解析为恰好一条语句**。
  解析失败的 SQL 不染色 —— 连语句边界都不知道的时候往后拼注释，
  可能落进字符串字面量或未闭合的结构里。
- PG 的**数据修改型 CTE**（`WITH x AS (DELETE ...) SELECT ...`）即使顶层类型是
  SELECT 也不染色——它会写数据。
- 已经带本组件注释的 SQL 不重复染（判定口径：最后一处 `/* whaleAudit: ... */`
  之后只有空白/注释/分号）。

**④ 标记插在「尾部锚点」，不是无脑拼在末尾（0.7 M1 起，PG 生效）。**

把注释直接拼在 SQL 末尾，在两种常见形态下会**白染**：

| 原始 SQL | 旧行为（拼末尾） | PG 现在的行为 |
|---|---|---|
| `SELECT 1 -- note` | `SELECT 1 -- note/* whaleAudit: ... */` → **被行注释吞掉**，慢日志看不到归因 | 插在注释之前：`SELECT 1/* whaleAudit: ... */ -- note` |
| `SELECT 1;` | `SELECT 1;/* whaleAudit: ... */` → 标记落在分号之外，不属于这条语句 | 插在分号之前：`SELECT 1/* whaleAudit: ... */;` |

锚点规则：从尾部向前跳过空白与尾部注释后，有效末尾是分号则插在分号之前；
否则有尾部注释则插在注释之前；否则追加到末尾。分号与注释按**词法**判断——
字符串字面量里的 `;` 是数据、注释里的 `;` 是装饰，都不是语句分隔符。

该规则**按方言为门**：**只有 PostgreSQL 走尾部锚点**，MySQL/MariaDB 仍沿用 0.6.x 的
「标记追加在 SQL 末尾」。MySQL 侧的标记文本、幂等判定与参数化指纹逐字节不变
（护栏：`MySqlBehaviourBaselineTest` 与 `SqlMarkingAnchorTest` 的 MySQL 金样用例）。
MySQL 若要迁移到锚点语义，需要独立变更评审（会改变既有部署产出的 SQL 文本）。

### 9.5 怎么验证染色真的生效了

**第一步：确认配置被读到了。** 启动日志里会有一行：

```
whaleAudit 归因已启用: cacheMaxEntries=2000, maxStackDepth=64, 染色=开启([mysql])
```

如果看到 `染色=关闭`，说明 `marking.enabled` 没生效。

**第二步：看 SELECT 语句的真实 SQL。** 在 MySQL 里执行：

```sql
SELECT SQL_TEXT FROM performance_schema.events_statements_current;
```

`SQL_TEXT` 里应该能看到 `/* whaleAudit: 你的类#你的方法 */`。

**第三步：看 JMX 计数**（见 §9.6）。`Marked` 应在增长；如果 `SkippedDisabled` 在涨，
说明开关没开；`HighEntropyRejected` 在涨说明归因里混进了高熵值（需要修正）。

### 9.6 指标（JMX）

当归因**或**染色任一启用时注册 MBean：`whale.audit:type=Attribution,ds="<数据源ID>"`

> 两者都关闭时不注册（计数器恒为 0，注册出来只会误导）。
> 注册失败只记一行 WARN 并降级为「指标不可见」——**归因与染色本身不依赖 JMX，照常工作**。

| 属性 | 含义 | 排查意义 |
|---|---|---|
| `StackCaptureCount` | 抓栈次数 | 应**远小于** SQL 总数（因为按指纹缓存） |
| `StackCaptureAvgMicros` | 平均单次抓栈耗时 | 实测应在 **2–5 µs** 量级；明显变大说明栈太深 |
| `CacheHitCount` | 归因缓存命中 | 与 `StackCaptureCount` 的比例反映缓存有效性 |
| `UnknownCount` | 栈里找不到业务帧 | **持续增长说明归因失效**，见 §9.7 |
| `MarkedCount` | 实际染色次数 | 应接近 SELECT 的 prepare 次数 |
| `SkippedDisabledCount` | 因开关关闭跳过 | 说明 `marking.enabled` 没开 |
| `SkippedDialectCount` | 因方言不在白名单跳过 | 说明 `marking.dialects` 没包含目标库 |
| `SkippedNonSelectCount` | 因非 SELECT 跳过 | 正常现象（DML 默认不染） |
| `AlreadyMarkedCount` | 已染色跳过 | 幂等保护生效 |
| `HighEntropyRejectedCount` | 高熵值拒绝 | **非 0 需处理**：有人把每请求变化的值塞进了归因 |
| `InvalidTextCount` | 归因不可用跳过 | 可能是 `skipPackages` 需要调整 |
| `SkippedUnparsableCount` | SQL 无法被当前方言解析而跳过染色 | **非 0 时应排查**：方言不支持、语法新特性或 SQL 本身有问题（与 `SkippedNonSelectCount` 的「正常」语义不同） |
| `ErrorCount` | 内部异常（已 fail-open） | 应恒为 **0** |

### 9.7 排查

| 现象 | 原因 | 处置 |
|---|---|---|
| 日志里没有 `attribution` 字段 | `attribution.enabled=false`，或归因初始化失败 | 看启动日志「归因已启用/未启用」；`UnknownCount` 是否在涨 |
| `attribution` 指向 Spring/MyBatis 内部帧 | 业务调用栈太深，超过了 `maxStackDepth` | 调大 `maxStackDepth`（如 128） |
| `attribution="unknown"` 或恒为 UNKNOWN | 栈里全是框架帧（可能是异步线程池发起的 SQL） | 检查是否在 `@Async` / 线程池里调 DAO；异步场景栈里没有业务帧是正常局限 |
| 染色开了但 SQL 里没注释 | ① 不是 SELECT（`dml=false`）② 方言不在白名单 ③ SQL 解析失败 | 看 `SkippedNonSelectCount` / `SkippedDialectCount` / `SkippedUnparsableCount` |
| `HighEntropyRejectedCount` 增长 | 归因文本含 UUID / 长数字串 | 检查是否有包装层在方法名里拼了 traceId |
| 开启染色后某些中间件报错 | 中间件不认 `/* */` 注释（少见） | 立即 `marking.enabled=false`，只保留归因 |

### 9.8 已知局限

1. **异步执行场景归因不到**。SQL 在独立线程池里执行时，当前线程栈里没有业务帧，
   只能归因到线程池的提交点或得到 UNKNOWN。这是抓栈归因的固有局限。
2. **代理/中间件可能丢弃注释**。部分数据库代理或连接池会重写 SQL 并丢掉注释，
   此时染色在应用侧生效、但到库端已不可见。先用 §9.5 第二步确认真实可见性。
3. **归因值是「第一个业务帧」，不一定是直接调用者**。如果业务方法层层调用，
   得到的是最外层非框架帧。想要更精确的调用点需要额外配置 `skipPackages`。
4. **不支持跨数据源共享归因缓存**。每个数据源的归因器、缓存、指标完全独立
   （与其它组件一致的设计）。
5. **染色不做语法树级别改写**。它是字符串末尾追加，不改动 SQL 原结构 ——
   这是刻意选择：AST 改写的出错面远大于字符串追加。

---


## 10. 基于执行计划的深度分析（0.6 新功能，WH009 默认关闭）

WH001–WH008 都是**纯静态**规则：只看 SQL 文本形态，不看数据库实际怎么执行。
WH009 则依据**真实执行计划**（`EXPLAIN` 的 `type` 列）判定「是否全表扫描」——
这能发现静态规则看不见的问题：一条写得「很规范」的 SQL，只要没走索引、又扫了大表，
WH009 就会告警。

### 10.1 它解决什么问题

静态规则判「写法」，执行计划判「实际」。二者互补：

- 静态规则漏报的例子：`SELECT id FROM t WHERE status = 1`，写法挑不出毛病，
  但 `status` 没索引 → `type=ALL` 全表扫描百万行。WH001–WH008 全部沉默，WH009 命中。
- 执行计划误报的例子：`WHERE DATE(created_at) = ?` 静态看是 WH006，但数据库可能
  已经把条件下推、`type=range, key=idx_created`，索引实际有效（这正是 §8 的降级机制）。

WH009 只做**加法**（多报一类真实问题），不改动任何静态规则的判定。

### 10.2 双闸门（两个开关，缺一不可）

WH009 要产出违规，必须**同时**满足：

1. **采集供给开**：`whale.audit.explain.enabled=true`（§8.3），否则没有计划可查；
2. **规则产出开**：`whale.audit.rule.WH009.level=warn`（或 `error`），默认 `off`。

这两个开关**独立回滚**：可以先开采集、观察计划质量，再单独决定是否让 WH009 产出；
出问题时可只关其中一个，不影响另一个。

### 10.3 判定规则（只有一种情况告警）

| 观测到的计划 | 是否告警 WH009 | 理由 |
|---|---|---|
| `type=ALL` **且** 预估行数 ≥ 阈值 | **是** | 真·全表扫描且扫描量大 |
| `type=ALL` 但预估行数 < 阈值 | 否 | 小表全扫无所谓，避免噪声 |
| `type` ∈ ref/range/eq_ref/const/system 等 | 否 | 走了索引，不是全表扫描 |
| `UNKNOWN`（方言不支持 / 解析不出 `type` 列） | 否 | **拿不到可信证据就不报**（fail-open） |
| 无证据（未采样 / 缓存未命中） | 否 | 同上，没有证据绝不臆测 |

> **为什么 `UNKNOWN` 不告警**：MySQL 的 `EXPLAIN` 有 `type` 列，PostgreSQL 的节点树有
> `Node Type`，两者都能映射出访问类型；H2、Oracle 等方言解析不出访问类型时，
> `accessType` 是 `UNKNOWN`。若把 `UNKNOWN` 当作「全表扫描」，会在这些库上系统性误报。
> 所以判据**严格要求「全表扫描」这一种访问类型**，`UNKNOWN` 一律不产出。
> 这是「宁可漏报，不可误报」的取舍。

> **PostgreSQL 的等价判据**：PG 的 `Seq Scan` → `type=ALL`（判全表扫描）；
> `Index Scan` / `Index Only Scan` / `Bitmap Index Scan` → 走了索引（不判）。
> PG 侧还需满足「预估行数 ≥ 阈值」，判定口径与 MySQL 一致（实测见
> [验证清单-真实PG](验证清单-真实PG-2026-10-31.md) §2 P0-4）。

### 10.4 指标（JMX）

WH009 命中数计入既有 `PlanMetrics` MBean 的 `RuleViolations` 属性
（`whale.audit:type=PlanMetrics,ds="<数据源ID>"`，见 §8.5）：

| 属性 | 含义 | 怎么看 |
|---|---|---|
| `RuleViolations` | WH009 累计命中数 | 从 0 稳步上升说明确有全表扫描；突增需排查是否有新 SQL 未加索引 |

> 该计数只增不减（进程生命周期内累计）。重置需重启数据源。

### 10.5 上线建议

1. 先按 §8 打开 `enabled=true`，观察一两天计划采集质量（`Failed=0`）；
2. 保持 `WH009=off`，用 JMX 观察 `RuleViolations` 是否会命中（此时恒 0，因为规则没开）——
   这一步是确认采集本身健康；
3. 设 `whale.audit.rule.WH009.level=warn`，观察 `RuleViolations` 增长与日志里 WH009 的内容，
   逐条核对是否属实；
4. 确认无误后，可纳入 §5 的分阶段治理流程（先告警、后阻断）。

### 10.6 已知局限

1. **MySQL/MariaDB 与 PostgreSQL 有效**。PG 的 `Seq Scan` 映射为全表扫描，
   走索引的 `Index Scan`/`Index Only Scan`/`Bitmap Index Scan` 不产出；
   其它方言解析不出访问类型 → `UNKNOWN` → 永不产出。
2. **依赖采样**。同一 SQL 模板要被观测到 `sample-threshold` 次后才会采集计划，
   低频 SQL 可能长期采不到。
3. **只判「全表扫描」一种形态**。`type=index`（全索引扫描）刻意不报（见 §8.4 同理）。

---

## 11. 违规例外/豁免机制（0.7 新功能，默认不启用）

规则一刀切阻断在真实业务里并不现实：半夜跑的 job 就是要遍历全表做批处理，
「实例表禁止全表扫描」对 OLTP 是金科玉律，对这类 job 却是误伤。例外机制让
**经人工分析审批确认安全**的特定违规可以放行，而不是把整条规则关掉。

它是 **opt-in** 的：不配 `whale.audit.exemptions.path` 就没有任何例外，行为与 0.6 完全一致。
规则层零改动——例外只在处置点生效，不改变任何规则的判定。

### 11.1 四元组契约（精确匹配，v1 无通配）

一条例外精确放行「**某个应用**的**某条 SQL**对**某条规则**在**某种数据库**上」的违规，
四个维度缺一不可、全部必填：

| 维度 | 字段 | 取值 | 归一口径 |
|---|---|---|---|
| 应用身份 | `appName` | 各程序注册的有含义应用名（如 `nightly-job`） | trim + 转小写 |
| SQL 指纹 | `fingerprint` | `SqlFingerprints.parameterize` 的输出**文本**（绑定变量归一为 `?`），**不是哈希** | **严格逐字符相等**，不做额外归一 |
| 规则编号 | `rule` | `WH001`–`WH009` | trim + 转大写 |
| 数据库类型 | `dbType` | `mysql` / `postgresql` / `oracle` | trim + 转小写 |

> **为什么是指纹文本而不是哈希**：指纹是参数化后的 SQL 模板（如 `UPDATE orders\nSET status = ?`），
> 运维能直接读懂、能从违规日志里原样复制。匹配时严格逐字符比较；IN 列表元素个数、注释、
> 大小写、空白经 parameterize 归一后落到同一模板即同键。
>
> **appName 不是安全边界**（威胁模型见 §11.10）：它只是「哪个程序」的归因标签，由配置自报，
> 不做鉴权——任何能改配置的人都能改 appName。例外的安全性靠**台账审批 + 文件权限**保证，不靠 appName。

### 11.2 两个配置键

```properties
# 应用身份：每个程序注册自己的有含义应用名（不要用无意义 ID / jar 哈希）
whale.audit.appName=nightly-job
# 例外台账路径（独立 YAML 文件）；不配 = 例外特性不启用
whale.audit.exemptions.path=/etc/whaleaudit/exemptions.yaml
```

- 两键都走 §4.1 的三级覆盖（classpath → 外部文件 → JDBC 参数），随外部文件 **30s 热加载**，
  也可 `WhaleAuditFilter.reload()` 立即生效。
- **未配 `appName`（null/空白）→ 所有例外一律不生效**（fail-closed），并打**一次性 WARN**（见 §11.6）。
- 台账路径未配 → 空台账，特性 opt-in，非错误。

#### 11.2.1 台账健康度观测（issue #71）

例外台账是**放行开关**：它坏掉不会让业务报错，只会让审计**悄悄多放行**。
因此健康度单独暴露成 JMX 属性（`whale.audit:type=Metrics,ds=<id>`）：

| 属性 | 含义 |
|---|---|
| `ExemptionLoadFailureCount` | 台账加载累计失败次数 |
| `LastExemptionSuccessEpochMillis` | **当前路径**最后一次成功解析时间；0 = 从未成功 |
| `LastExemptionSuccessAgeMillis` | 距上次成功的毫秒数；**-1 = 无从比较**（不是「很旧」） |
| `ExemptionEntryCount` | 当前生效条目数 |
| `LastExpiredExemptionCount` | 最近一次过期扫描发现的已过期条目数 |
| `ExemptionHealth` | 粗判：`OK` / `STALE` / `NEVER_LOADED` / `ALL_FAILING` |
| `StaleThresholdMillis` | `STALE` 的判据阈值 |

`ExemptionHealth` 的判定顺序（写死在实现里，看板可对读）：
① 成功时间为 0 → `NEVER_LOADED`；② 年龄 > 阈值 → `STALE`；
③ 有效条目为 0 → `ALL_FAILING`；④ 其余 `OK`。

> **为什么先判「从未成功」再判「陈旧」**：0 这个值同时意味着「没有成功记录」和
> 「年龄为负」。若先算年龄，会落到一个无意义的负数分支，把「刚换路径」误报成「台账很旧」。

阈值默认 **7 天**，可调：

```properties
# 台账多久没成功重载就告警（小时）；非正数/非数字一律回落默认 7 天并 WARN
whale.audit.exemptions.staleAlertHours=168
```

> 这条阈值管的是 `reviewBy` 过期扫描**覆盖不到**的情况：文件被删、挂载丢失、权限变更
> 导致台账**长时间没能重载**——此时实际生效的是同路径 last-good 的旧内容。
> 过期扫描只对**已经加载进来**的条目生效。

### 11.3 台账格式：受限 YAML 子集（手写解析器，零新依赖）

台账是**独立 YAML 文件**，但只支持一个**严格受限子集**（项目不引入 SnakeYAML，
fail-closed by construction）。schema 外任何结构都抛异常带 1-based 行号，**绝不静默放行**：

- 每条以 `- id: "..."` 开头，后续字段**两空格缩进**、**固定键序**：
  `id → appName → dbType → rule → fingerprint → reason → owner → reviewBy`
- 值**一律双引号标量**；引号内 `\"` `\\` `\n` `\r` `\t` 转义合法
  （后三者承载 parameterize 的**多行指纹**，压成单行标量粘贴，解析时逐字符还原）；
  冒号/井号在引号内合法
- **仅整行 `#` 注释**；禁行内注释；**禁 tab**；剥 UTF-8 BOM；CRLF 兼容
- 前 7 字段必填，`reviewBy` 可选

字段表：

| 字段 | 必填 | 含义 |
|---|---|---|
| `id` | 是 | 例外唯一编号（台账内唯一，重复=硬错误） |
| `appName` | 是 | 应用名，须与 `whale.audit.appName` 一致 |
| `dbType` | 是 | `mysql`/`postgresql`/`oracle` |
| `rule` | 是 | `WH001`–`WH009`，未知编号=硬错误 |
| `fingerprint` | 是 | 参数化指纹文本（用 §11.4 工具生成，勿手敲） |
| `reason` | 是 | 豁免理由（人工审批结论，留痕用） |
| `owner` | 是 | 责任人/审批人 |
| `reviewBy` | 否 | ISO 日期 `YYYY-MM-DD`（UTC 口径）；**不填=长期有效**，填了到期失效回阻断 |

示例（一条夜间 job 的全表 UPDATE 豁免）：

```yaml
# 夜间 job 合法全表 UPDATE，经 DBA 审批豁免
- id: "EX-2026-001"
  appName: "nightly-job"
  dbType: "mysql"
  rule: "WH001"
  fingerprint: "UPDATE orders\nSET status = ?"
  reason: "夜间批处理需遍历全表重置状态，经审批确认安全"
  owner: "dba"
  reviewBy: "2027-11-13"
```

> **四元组重复**：归一后四元组相同的两条 → **first-wins + WARN**（带两 id + 行号，不阻断加载）；
> `id` 重复 → **硬错误**（整份台账拒绝，保留上一份有效）。

### 11.4 指纹小工具（输入 SQL + dbType，输出可粘贴标量）

指纹是 parameterize 的多行输出，手敲极易因空白/换行差异失配。用工具生成：

```bash
# 主类 io.github.boyingliu01.whaleaudit.fingerprint.SqlFingerprintTool
# classpath 需含 whaleaudit-core + Druid + commons-lang3 + slf4j-api。
# 最省事：用 e2e-verify 的 fat jar（已含全部依赖）：
java -cp e2e-verify/target/whaleaudit-e2e-verify-0.8.9-jar-with-dependencies.jar \
  io.github.boyingliu01.whaleaudit.fingerprint.SqlFingerprintTool \
  mysql "UPDATE orders SET status = 0"
# 输出（含外层双引号，可直接粘贴台账 fingerprint 字段）：
# "UPDATE orders\nSET status = ?"
```

- 工具输出是 `config.ExemptionsParser` 双引号标量契约的**精确逆**：先翻 `\`→`\\`、
  再转 `"`→`\"`，并把换行/回车/制表符转 `\n`/`\r`/`\t`。字节级往返由
  `SqlFingerprintToolRoundTripTest` 守卫（工具输出→台账→解析→match 命中）。
- **指纹不可得**（SQL 解析失败，parameterize 返回 null）或含受限子集无法表示的控制字符
  → 工具**显式报错**（fail-loud），不产出标量。指纹不可得的 SQL 不可豁免。
- 违规日志（`whale.audit.violation`）已带 `ruleId` + `fingerprint` + `dbType`，
  可直接复制生成台账条目；工具用于从原始 SQL 重新生成或核对。

### 11.5 处置点与顺序（单点收口）

例外匹配在 `ViolationDisposer.dispose` 循环里，是「规则结论 → 处置动作」的唯一收口点。
顺序固定：

```
治理封顶（BASELINE 未提升规则 ERROR→WARN）
  → 执行计划佐证（WH006 降级）
  → 例外匹配（tryWaive）
  → 计数 / 上报 / 阻断
```

`tryWaive` 判定（任一不满足即**不豁免**，维持原处置）：

1. 规则有效级别 `OFF` → 不评估例外（本就不产违规）；
2. `appName == null` → 不豁免（fail-closed，一次性 WARN 在配置侧）；
3. 四元组在台账中**找不到** → 不豁免；
4. 找到但 `reviewBy` **已过期** → **失效回阻断** + `ExemptionExpired` + 过期 WARN；
5. 找到且有效 → **豁免命中**：不阻断、**不计正常违规指标**、`ExemptionHits`+1、WAIVED 留痕。

> **指纹不可得**（parameterize 失败，ctx 指纹为 null）→ 第 3 步必然不匹配 → 维持阻断（fail-closed）。
> **豁免不计违规**：命中例外的违规不进 `ViolationCounts`、不进 `whale.audit.violation` 流，
> 单独计 `ExemptionHits` 并走独立 `whale.audit.waived` 流——违规取证断言不回归。

### 11.6 到期语义（UTC）与 WARN 去重

- `reviewBy` 是 **UTC 口径**的失效日：**当日 inclusive 有效、次日 UTC 失效**。不填 = 长期有效。
- 处置点按注入 `Clock` **每批算一次「今天」**，整批违规共用同一个今天——
  批处理跨 UTC 零点不会出现「一批里前后不一致」。
- **过期 WARN 按 entry 去重**：同一过期条目高频命中只打 1 条 WARN（`whale.audit.exemption` 流），
  但 `ExemptionExpired` 指标**逐次累加**（去重的是日志噪音，不是观测）。
- **reload 周期过期扫描**：每次热加载按 UTC 当日统计已过期条目，>0 时打 WARN
  「N 条 reviewBy 已过期（失效回阻断），请复核并更新或删除条目」，并更新程序化 gauge
  `RuleConfigLoader.getLastExpiredExemptionCount()`——**过期但无流量的条目也暴露**，避免台账腐化不可见。
- **appName 缺失一次性 WARN**：per-JVM `AtomicBoolean`，进程内至多一次；
  置位后永久静默，**appName 配置后再移除不重新告警**（v1 锁定语义）。

### 11.7 留痕日志（WAIVED 不触发告警）

| logger | 级别 | 限流 | 用途 |
|---|---|---|---|
| `whale.audit.waived` | **INFO** | **不限流** | 豁免命中留痕（经审批的预期正常路径，非异常） |
| `whale.audit.exemption` | WARN | entry 级去重 | 过期失效回阻断告警 |

WAIVED 用 **INFO** 而非 WARN：豁免是预期正常路径，INFO 避免触发应用侧 WARN 告警联动。
独立 logger 保证 `whale.audit.violation` 流语义纯净（被豁免违规不污染阻断类断言）。

WAIVED 格式（与 e2e-verify 取证正则 `ruleId=(WH\d{3})` 兼容；指纹按解码后原文输出，故可跨行）：

```
whaleAudit waived | ruleId=WH001 | fingerprint="UPDATE orders
SET status = ?" | dbType=mysql | exemptionId=EX-2026-001 | reason="..." | owner=dba | reviewBy=2027-11-13 | attribution="demo.OrderDao#resetAllOrderStatus"
```

过期 WARN 格式（末字段固定 `action=失效回阻断`）：

```
whaleAudit exemption-expired | ruleId=WH001 | fingerprint="..." | dbType=mysql | exemptionId=EX-2026-001 | reviewBy=2026-11-12 | owner=dba | reason="..." | action=失效回阻断
```

### 11.8 fail-closed 全分支（绝不解析失败即放行）

| 场景 | 行为 |
|---|---|
| 台账语法错 / 未知 ruleId / 非法字段 / 非法日期 / id 重复 | 整份拒绝，**保留上一份有效台账** + ERROR（带 path/exceptionType/reusedLastGood/firstLoad）；首次加载失败→空台账。**rules 热加载不受影响**（坏台账爆炸半径仅限例外） |
| 台账文件缺失 / IO 失败 | 同上隔离（复用旧值或首次空台账 + ERROR），不外抛 |
| `appName` 未配置 / 与台账不匹配 | 所有例外不生效，维持阻断 + 一次性 WARN |
| 指纹不可得（parameterize 失败） | 不匹配，维持阻断 |
| 四元组未命中 | 维持原处置（该阻断阻断） |
| `reviewBy` 过期 | 失效回阻断 + ExemptionExpired + WARN |

> ERROR 日志结构化字段区分「I/O 瞬时不可达 vs 配置错误」「首次失败 vs 曾成功后退化」，
> 便于运维判断。**fail-closed 体现在保留旧台账绝不放行，而非冻结整个配置**。

### 11.9 回滚路径（无需 redeploy）

例外随外部文件 30s 热加载，增删例外**无需重启、无需清模板缓存**（匹配在 dispose 阶段，
不在解析/缓存阶段）：

- **撤销单条豁免**：从台账删除该条目 → 下个 reload 周期该违规恢复阻断。
- **整体关闭例外**：移除 `whale.audit.exemptions.path`（或置空）→ 空台账，所有违规恢复原处置。
- **应急止血**：`whale.audit.enabled=false` 热生效（关整个审计），或单规则 `level=off`。

### 11.10 完整性边界与补偿控制（必读）

**威胁模型**：`appName` 由配置自报、不做鉴权，**不是安全边界**；台账是运维配置文件，
v1 **无校验和/签名**等密码学完整性校验。能改配置/台账的人就能放行违规。因此完整性靠
**补偿控制**保证，而非技术校验：

- **版本控制 + PR 审批**：台账纳入 Git，每次增删改走 PR 评审（理由/责任人/到期日必填），
  审批留痕在 commit 历史。审批模板见 `docs/例外豁免审批模板.md`。
- **文件权限基线 0640 + 属主**：台账文件推荐 `0640`（属主可写、属组可读、其他无权限），
  属主为审计运维账号，限制谁能改。
- **parameterize 漂移 fail-safe**：指纹严格逐字符相等。若升级 Druid 导致 parameterize
  输出形态变化（空白/换行/归一口径），旧台账指纹将**失配 → 维持阻断**（fail-closed），
  **不会静默放行**。升级后应复核 `ExemptionHits` 是否归零、违规是否重新出现，必要时用工具重新生成指纹。
- **WH005 模板级豁免 = 豁免该指纹下所有绑定值**：WH005（深分页/大 OFFSET，值敏感）的例外
  登记在**模板级指纹**上，一旦命中即豁免该模板的**所有绑定值**（不同 OFFSET/LIMIT 值都放行）。
  审批时须显式确认「豁免的是整条模板，不是某个具体值」。审批模板里有专门勾选项。

### 11.11 指标与观测（JMX）

`whale.audit:type=Metrics,ds="<dsId>"` 新增两个只读属性（Map，键 `ruleId`）：

| 属性 | 含义 | 怎么看 |
|---|---|---|
| `ExemptionHits` | 各规则豁免命中放行数 | 与 `ViolationCounts` 互斥；稳步上升说明台账在生效 |
| `ExemptionExpired` | 各规则过期失效回阻断的逐次命中数 | 非 0 = 有条目过期，需复核 |

另有 reload 周期过期扫描 WARN + 程序化 gauge `getLastExpiredExemptionCount()`（§11.6），
暴露「过期但无流量」的腐化条目。

### 11.12 已知局限

1. **v1 无通配**：四元组全必填、精确匹配，不支持 `appName=*` 或指纹前缀通配。
2. **仅覆盖 Druid 程序侧 SQL**：与审计本身同边界（原生 JDBC/CLI/存储过程内部 SQL 不覆盖）。
3. **appName 自报非鉴权**：见 §11.10，安全性靠台账审批 + 文件权限，不靠 appName。
4. **无密码学完整性校验**：见 §11.10，靠版本控制 + PR 审批 + 0640 权限补偿。
5. **指纹依赖 parameterize 稳定性**：Druid 升级可能漂移，fail-safe 回阻断但需人工复核重生成。

---

## 12. PostgreSQL 支持（0.7 新增）

> 0.7 分两段交付：**M1** = 静态审计能力（WH001–WH008）；
> **M2** = 执行计划能力（`EXPLAIN (FORMAT JSON)` 采集、WH006 佐证、WH009 全表扫描）。
> 本文描述的是 **M2 完整口径**；M1 的能力在 M2 中**结论不变**。

### 12.1 M1：静态审计能力

WH001–WH008 在 PG 语法下按 PG 的语义判定，不是「按 MySQL 语法勉强解析」：

| 能力 | 说明 |
|---|---|
| 方言配置与探测 | `whale.audit.dbtype=postgresql` 已受支持；`DbTypeProbe` 会核对配置值与真实产品是否一致 |
| 缓存键 | 指纹缓存键含方言段，PG 与 MySQL 的同一段 SQL **不会**互相污染 |
| CTE / 数据修改型 CTE | `WITH x AS (...)` 与 `WITH x AS (DELETE/UPDATE/INSERT ...)` 都进入遍历 |
| PG 的 `RETURNING` 投影 | `UPDATE/INSERT/DELETE ... RETURNING *` 会被 WH002 判出裸星号 |
| `LATERAL` 子查询 | `JOIN LATERAL (...) x ON true` 作为容器下钻，子查询里的规则会生效；`ON true` 视为惯用占位而非「缺连接条件」 |
| dollar-quote 指纹归一化 | `LIKE $$%x$$` 与 `LIKE $$%y$$` 指纹一致（否则同一模板被当成两条 SQL，缓存命中率腰斩） |
| SQL 染色锚点 | 归因注释插在尾部锚点而非无脑拼末尾（见 §9.4 ④），PG 方言需显式加入 `marking.dialects` |

**fail-open 语义不变**：解析不了的 SQL 放行并计数，不会因为「PG 支持」把业务打挂。

### 12.2 M2：执行计划能力

| 能力 | 说明 |
|---|---|
| `EXPLAIN (FORMAT JSON)` 采集 | PG 走 JSON 节点树，与 MySQL 的多列表格形状不同，但**映射到同一组语义**（访问类型 / 是否走索引 / 预估行数） |
| 内置 JSON 解析 | 解析器固定在 `explain` 层，只解析 EXPLAIN JSON 子集；格式变化时**降级为「无证据」**（fail-open），不阻塞发布。输入上限 1 MiB / 10000 节点 / 深度 100 |
| WH006 佐证 | PG 的 `Index Scan`/`Index Only Scan`/`Bitmap Index Scan` → 索引有效 → WH006 可降为 INFO；`Seq Scan` → 保持 WARN |
| WH009 全表扫描 | PG 的 `Seq Scan` 映射为「全表扫描」，且预估行数 ≥ 阈值才告警（默认 10000） |
| 有效方言推导 | **唯一来源是 `whale.audit.dbtype`**（0.8.8.0 起，issue #31）：`postgresql` → PG 采集，`mysql`/`mariadb` → MySQL。`explain.dialect` 已删除 |
| 多语句保护 | PG 的 `EXPLAIN (FORMAT JSON)` 只接受单语句；多语句 SQL 在**提交前**跳过（计 `MultiStatementSkipped`），不发起采集 |
| 查询超时 | `whale.audit.explain.query-timeout-seconds`（默认 `0` = 驱动默认）；非法值回落 0 并计 `QueryTimeoutInvalid` |
| 权限/超时分类 | PG 权限拒绝 `42501` → `PERMISSION_DENIED`（只 WARN 一次）；超时/取消 `57014` → `COLLECT_ERROR`（不与权限拒绝混淆） |

> **实测证据**：真实 PostgreSQL 14.24 上的执行记录（P0 九项全过）见
> [验证清单-真实PG](验证清单-真实PG-2026-10-31.md)。

### 12.3 明确**不**覆盖什么

| 项 | 状态 | 处置 |
|---|---|---|
| 表值函数 / `VALUES` 表源（`FROM generate_series(...)`） | ❌ 不下降 | 计入 `UnknownNodeCounts` |
| `WITH x AS (DELETE ... RETURNING id) SELECT ...` | ❌ RETURNING 不参与判定 | Druid 1.2.28 仍只接受裸 `RETURNING *`，该形态走剥离恢复；观测信号是 `ParseRecoveredCount` +1（**不是** `ParseFailCount`） |
| Oracle / SQLServer 的执行计划侧 | ❌ 不支持 | 计 `UnsupportedDialect`（能力边界，非配置错误；见 §8.5）。Oracle 可行性评估见 issue #82：结论为暂不支持，静态规则 WH001–WH008 仍可用 |
| PG 13 / 15 / 16 的真机验证 | ⚠️ 未执行 | 本轮实测仅覆盖 **PG 14.24**；README 声明支持 **PG 13–16**，跨版本差异未在验证清单中逐版执行 |

> **「零告警」仍不等于「SQL 完全合规」**：上表 ❌ 项里的 SQL 没被检查过。
> 这是本项目一贯的立场，PG 上同样适用。

### 12.4 怎么接

```properties
whale.audit.dbtype=postgresql    # 声明真实方言（探测不一致时会 WARN，见 §3.4）
whale.audit.env=dev              # PG 接入建议先在 dev/test 影子观测
# 执行计划侧（M2 起支持 PG；不配置 explain.dialect 时按 dbtype 自动推导）：
whale.audit.explain.enabled=true
whale.audit.explain.corroborate=false         # 阶段一：只采集，不降级
whale.audit.explain.query-timeout-seconds=10  # 生产建议 5–30 秒
# 染色需显式加入方言白名单（默认只有 mysql）：
whale.audit.attribution.marking.dialects=mysql,postgresql
```

> `explain.*` 系列键**只从 JDBC 连接参数读取且不支持热加载**（见 §8.3），
> 改完必须重建数据源。

### 12.5 怎么验证接对了

1. 启动日志里 `dbType` 相关不再出现 `MISMATCHED`（§3.4 的处置说明）；
2. 触发一条已知违规 SQL，确认 `whale.audit.violation` 日志出现且 `dbType=postgresql`；
3. JMX `whale.audit:type=Metrics,ds="<dataSourceId>"` 的 `ParseFailCount` 不异常增长
   （PG 特有语法解析失败会计入这里）；
4. 开启 `explain.enabled=true` 后，`whale.audit:type=PlanMetrics,ds="<dataSourceId>"`
   的 `Succeeded` 增长、`Failed` 为 0；若 `ProbeMismatchCount` 增长则说明 `whale.audit.dbtype` 配错（§8.8）；
5. 用 `pg_stat_statements` 或慢日志抽查，确认 `/* whaleAudit: ... */` 注释按预期出现
   （仅当显式开启染色时）；
6. 按 [验证清单-真实PG](验证清单-真实PG-2026-10-31.md) 的 P0 九项在自己的库上复跑一遍。
