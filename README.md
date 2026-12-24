# whaleAudit

[![Java 8+](https://img.shields.io/badge/Java-8%2B-blue.svg)](#环境要求)
[![Druid 1.2.28](https://img.shields.io/badge/Druid-1.2.28-orange.svg)](#环境要求)
[![License](https://img.shields.io/badge/license-Apache--2.0-green.svg)](LICENSE)

> **把 SQL 规范检查从「代码评审时靠人看」变成「运行时由连接池自动拦」。**

whaleAudit 是一个 **SQL 审计组件**：通过 Druid Filter 链或 HikariCP 显式 DataSource 包装接入，
对**程序侧提交的 SQL 模板**做 AST 级规范检查（WH001–WH009），
在脏 SQL 到达数据库**之前**就把它拦住或记录下来。

```java
stmt.executeUpdate("DELETE FROM orders");   // ← 没有 WHERE
// 抛出 SQLException: vendorCode=93001, SQLState=WA001
// 消息含 WH001 + 参数化指纹，直接指到出问题的代码位置
```

## 为什么不用静态代码扫描？

| | 静态扫描（Sonar/PMD/自定义规则） | whaleAudit |
|---|---|---|
| 检查对象 | **源码里的 SQL 字符串字面量** | **运行时真正执行的 SQL**（含 MyBatis 动态拼接、字符串拼装、ORM 生成） |
| 拼接 SQL | ❌ 看不到真实语句 | ✅ 拿到的是拼好的完整 SQL |
| 阻断能力 | ❌ 只能事后报 | ✅ 可在执行前抛异常阻断 |
| 误报治理 | 只能改代码或加白名单 | ✅ shadow 影子模式 + 分阶段治理（见下方「四步收敛」） |

静态扫描管不到的那些 SQL——`StringBuilder` 拼的、MyBatis `<if>` 动态拼的、ORM 生成的——
恰恰是线上最危险的部分，因为它们**绕过了所有代码评审**。whaleAudit 工作在连接池这一层，
拿到的是已经拼装完成、即将发送给数据库的那条语句。

## 30 秒接入

如果你用 Druid，只有两步：

```properties
# 1. 加依赖（Java 8+ 运行时均可）
#    io.github.boyingliu01:whaleaudit-core:0.8.9

# 2. 在 filters= 里加上 whaleAudit，放在 wall 之前
druid.filters=stat,whaleAudit,wall
druid.validation-query=SELECT 1
```

> **关于 `filters=` 里的其他短名**：`stat` 与 `wall` 来自 Druid 自身的扩展模块，
> 只有在引入 `druid-spring-boot-starter`（或 `druid` 全量包）时才可用。
> 若你的项目只依赖 `com.alibaba:druid` 核心包，启动时会看到
> `load filter error, filter not found : stat` —— 此时把 `stat` / `wall` 去掉即可，
> 只留 `druid.filters=whaleAudit`，whaleAudit 的功能不受影响。
>
> **`validation-query`**：Druid 默认 `testWhileIdle=true` 但未配 `validationQuery`，
> 启动时会打一条 `testWhileIdle is true, validationQuery not set` 的 ERROR。
> 这是 Druid 自身的行为，补上上面那行即可消除。

**出厂默认 `shadow=true`（只观测、不阻断）**，接入后行为可控、零风险。
观察一段时间确认无误后，再按「四步收敛」逐个规则开启阻断。

完整的接入方式（Spring Boot / `@Bean` / 非 Spring）、配置项、排障手册：
**[`docs/whaleaudit-使用手册.md`](docs/whaleaudit-使用手册.md)** ← 在别的项目接入时从这里开始。

要把本工具推给别的团队先试用？先看 [工程质量报告](#工程质量报告) 里的门禁与实测证据，
再看 **[`docs/试用指引-产品线-2026-10-25.md`](docs/试用指引-产品线-2026-10-25.md)**
——它讲清了不接业务库怎么先看效果、试用期盯什么、以及**哪些结论现在还下不了**。

### HikariCP：显式包装接入

HikariCP 没有 Druid 的 Filter SPI；请在创建连接池后显式包装：

```java
Properties p = new Properties();
p.setProperty("whale.audit.env", "dev");
HikariAuditDataSource audited = HikariAuditDataSource.wrap(hikariDataSource, p);
DataSource applicationDataSource = audited;
```

入口为 `io.github.boyingliu01.whaleaudit.pool.HikariAuditDataSource.wrap(DataSource, Properties)`。
`audited.close()` **只停止审计，不关闭底层 Hikari 池**；底层池仍由原所有者关闭。
仅审计通过包装器提交的 SQL 模板，不检查绑定参数值；通过 `unwrap(...)` 获取底层对象后，后续调用会绕过审计。
Hikari 在 `addBatch(String)` 时立即检查并可能抛异常；Druid Filter 通常在 `executeBatch()` 时检查，报错时机可能不同。
生产发布采用 **L0 门禁**：确保发布制品不包含组件；不要将此接入方式视为生产灰度或真实阻断许可。

## 四步收敛：不让存量不合规 SQL 一次打死你

存量系统里不合规 SQL 动辄上万条，全量阻断等于让业务停摆。whaleAudit 的设计前提是
**渐进式收敛**，每一步都可停在原地观察：

| 步骤 | 动作 | 配置 |
|---|---|---|
| 1️⃣ 先告警 | 所有规则只打 WARN、不阻断，先看清存量有多大 | `governance.mode=baseline` |
| 2️⃣ 归并 | 按规则类型聚合当前告警数，拍基线快照 | JMX `Governance` 的 `captureBaseline()` |
| 3️⃣ 清除 | 逐类型改 SQL，增量归零即视为「该类已清除」 | JMX rollup 看增量 |
| 4️⃣ 阻断 | 对已清除的类型单独开启阻断，其余继续只告警 | `setRuleGovernance(ruleId, "enforced")` |

关键约束：**prod 环境恒不真实阻断**（`env=prod` 强制 `shadow=true`）。
生产上违规只会变成 ERROR 级**观测**，不会拦住业务；真实阻断只在 dev/test 生效。
这条 fail-closed 规则写在代码里，不靠配置纪律保证。

## 能力一览

- **9 条规则**：无 WHERE 的 UPDATE/DELETE、裸 `SELECT *`、JOIN 缺 ON、LIKE 前导通配符、
  深分页、WHERE 列被函数包裹、IN/ANY/ALL 子查询、OR 连接条件、全表扫描（执行计划）。
  默认级别 WH001/WH003=error，其余 warn，WH008/WH009=off。
- **三种处置**：WARN 记日志（带 5 分钟窗口限流）、shadow 计数、ERROR 抛 93001/WA001 阻断。
- **与 WallFilter 互补**：whaleAudit 管「SQL 写得规范不规范」，wall 管「注入攻击」，
  职责不重叠。建议链序 `stat,whaleAudit,wall`（`stat`/`wall` 需 classpath 上有
  `druid-spring-boot-starter` 或全量包，否则去掉它们、只留 `whaleAudit`）。
- **3 级配置覆盖**：classpath → 外部文件（热加载 30s 检测）→ JDBC 参数。
- **JMX 指标**：命中率、解析失败率、**审计盲区计数**（`UnknownNodeCounts` / `CallbackCoverageGapCount`）。
  最后两个是本项目最特别的地方——它不只报「发现了什么」，还报「**没看到什么**」。
- **0.4 新增（默认关闭）**：旁路采集 `EXPLAIN` 执行计划，用真实索引使用情况消除 WH006 误报
  （WARN→INFO，只降级不删除）。**支持 MySQL/MariaDB 与 PostgreSQL**（PG 自 0.7 M2 起），
  默认零线程零连接零 I/O。
- **0.5 新增 —— SQL 归因与染色**：违规日志附带 `attribution="类名#方法名"`，
  直接指出是哪个 DAO 方法发的 SQL（**默认开启**，只写日志不改 SQL）；
  可选在真实下发的 SQL 里插入 `/* whaleAudit: 类名#方法名 */` 注释，
  让 DBA 在 `performance_schema` 里一眼看出慢 SQL 的来源方法（**默认关闭**）。
  染色有运行时高熵值拦截，防止每请求变化的注释打爆 `max_prepared_stmt_count`。

  ```properties
  whale.audit.attribution.enabled=true        # 归因（默认 true）
  whale.audit.attribution.marking.enabled=true  # 染色（默认 false，会改写业务 SQL）
  ```

  其余 6 个键（`cacheMaxEntries` / `maxStackDepth` / `skipPackages` / `marking.dialects` /
  `marking.maxLength` / `marking.dml`）见手册 §9.3；
  运行时指标见 JMX `whale.audit:type=Attribution,ds="<dsId>"`（手册 §9.6）。
- **0.6 新增 —— 基于执行计划的深度分析（WH009，默认关闭）**：不止看 SQL 怎么写，
  还看数据库**实际怎么执行**。WH009 依据 `EXPLAIN` 的 `type` 列判定**全表扫描**：
  `type=ALL` 且预估行数 ≥ 阈值（默认 10000）时告警 WARN。能发现静态规则看不见的问题
  （写法规范但没走索引扫大表）。同时修复了「采集供给从未接线」的缺陷——此前 v0.4 的计划
  采集在生产从未真正提交过 SQL，导致计划缓存恒空、WH006 佐证恒不命中。
  **双闸门**：`whale.audit.explain.enabled`（采集）与 `whale.audit.rule.WH009.level`
  （产出）各自独立可回滚，默认均关，零回归。支持 MySQL/MariaDB 与 PostgreSQL（见手册 §10）。
- **0.7 新增 —— PostgreSQL 一等公民方言支持**：WH001–WH008 的**静态规则**在 PG 语法下可用
  （M1：方言配置与探测、缓存键、CTE / 数据修改型 CTE、PG 的 `RETURNING` 投影、
  `$$...$$` dollar-quote 指纹归一化、SQL 染色锚点，逐形态解析矩阵固化，Druid 形状变了会显式变红）；
  **执行计划侧自 M2 起也支持**——采集 `EXPLAIN (FORMAT JSON)`、内置 JSON 解析（fail-open）、
  PG 的 `Seq Scan` → 全表扫描（WH009）、`Index Scan`/`Index Only Scan`/`Bitmap Index Scan`
  → WH006 佐证降级。**方言只有一个配置来源：`whale.audit.dbtype`**（issue #31 起
  `whale.audit.explain.dialect` 已删除，配了也无效）。旧版本允许两个键分别配置，
  不一致时会造出「规则层按 MySQL 解析、计划层按 PG 采集」的混合状态——消除重复配置即消除该状态。
  若实际库与 `dbtype` 不符，`ProbeMismatchCount` 会增长（配置值与真实库产品的运行时比对）。**真实 PG 14.24 上的 P0 九项实测记录见
  [验证清单-真实PG](docs/验证清单-真实PG-2026-10-31.md)**。PG 13–16 声明支持：
  跨大版本矩阵已于 2026-11-02 在 PG 13.23 / 14.24 / 15.19 / 16.15 上实测，
  四版本的观测一致（同一清单 §2.2）。
  **PG 13 的 1,856 B 差已查实**（2026-11-02 补测）：成因是 PG 13 的计划 JSON
  **每个节点少一个 `Async Capable` 字段**（PG 14 起引入），34 节点 × 含缩进行文本
  恰为 1,856 B，删掉该字段后 PG 13 与 PG 14 **逐字节相同**；该字段**不参与解析**
  （解析器只读 `Node Type` / `Plan Rows` / `Index Name` / `Index Cond` / `Plans`）。
  源库与容器之间的 1 字节差也**已定位为末尾换行**——按统一口径归一化后
  源库 ≡ PG 14 ≡ PG 15 ≡ PG 16 **逐字节相同**（21,419 B）。
  PG 上尚未覆盖的语法见下文「语法覆盖边界」。
- **新增 —— 违规例外/豁免机制**：一刀切阻断不现实（如夜间 job 合法全表扫描）。
  经人工分析确认安全的 SQL，可登记到独立 YAML 台账放行。按**四元组**精确匹配：
  应用名 `appName` × SQL 参数化指纹 × 规则编号（WH001–WH009）× 数据库类型。
  命中例外**不阻断、不计正常违规指标**，改记 `ExemptionHits` 并输出独立 `whale.audit.waived`
  留痕日志（带例外 id/reason/owner/指纹/归因）。台账**fail-closed 解析**（语法错/未知
  ruleId/非法字段 → 保留上一份有效台账 + ERROR，绝不解析失败即放行）；未配置 `appName`
  时所有例外一律不生效（fail-closed）+ 一次性 WARN。`reviewBy` 可选到期日（UTC，当日含），
  过期即**失效回阻断** + WARN + `ExemptionExpired` 指标。规则层零改动，热加载随现有 30s
  周期，增删例外无需清模板缓存（见手册 §11 与[审批模板](docs/例外豁免审批模板.md)）。

## 诚实的边界

这个工具**不宣称**能覆盖一切，文档里也照实写：

- 只覆盖 **Druid 连接池的程序侧 SQL**。原生 JDBC 直连、CLI、存储过程内部 SQL、
  定时任务/ETL 走别的通道，需要线下审查补偿。
- 已知语法盲区（CTE / MERGE / RETURNING 多数已修复，**PG 的 `DELETE ... RETURNING *`
  已于 0.7 M1 纳入检查**；仍不检查的是**表值函数**（如 `FROM generate_series(...)`）
  与 **PG 的 `WITH x AS (DELETE ... RETURNING id) SELECT ...`**（Druid 解析失败，
  fail-open 放行））明确列在 README 下方，并给出观测信号。
- 「零告警」**不等于**「SQL 完全合规」——盲区部分的 SQL 没有被检查过。
- **反斜杠的词法口径按方言区分**（0.8.7.0 起，issue #29）：
  - PG 侧：**只有 `E'...'` 开启反斜杠转义**；普通字面量 `'...'` 与双引号标识符里的
    `\` 是普通字符，与 `standard_conforming_strings=on`（PG 9.1+ 默认）一致。
    RETURNING 剥离路径因此能正确处理 `'a\'` 这类字面量（此前会漏剥、进而 fail-open）。
  - MySQL 侧：默认 sql_mode 下 `\` 是转义，按旧口径处理（行为未变）。
  - **仍有边界**：若业务库显式设置了 `standard_conforming_strings=off`（PG）或
    开启了 `NO_BACKSLASH_ESCAPES`（MySQL），本工具的词法口径与该会话不一致。
    该参数是会话级的、工具无从得知；命中时表现为**漏检而非误报**。

> 一个审计工具最危险的状态，是让使用者误以为它什么都看得到。
> 所以本项目把「没检查到什么」也做成了一等公民指标。

## 工程质量报告

> 面向对象：正在评估「要不要拿一个非生产环境试一下」的产品线 / 架构同学。
> 复核日期：2026-12-24 ｜ 对应版本：0.8.9.0（真库 NFR 证据基线：0.8.4.0）。
> 一句话：**工程质量有据可查，能力边界如实标注；当前定位是「可内部试用」，不是「生产验收完成」。**

### 先回答三个担心

| 担心 | 事实 | 证据 |
|---|---|---|
| 是不是临时拼凑的？ | 每个版本有 CHANGELOG，关键能力有设计文档与人工验收清单；11 个架构层由测试强制约束，新增包不归层、跨层依赖、层图成环都会让构建变红 | `architecture.yaml` + `ArchitectureConstraintTest`、[CHANGELOG](CHANGELOG.md) |
| 质量是不是靠人自觉？ | 覆盖率、复杂度、重复代码、静态告警、豁免登记、关键文档数字都有门禁；规则判定变化必须显式评审 | 下文「质量是怎么被锁住的」 |
| 出问题会不会拖垮业务？ | 真库故障矩阵 16/16 通过：配置/EXPLAIN/方言/数据库错误/生产强制影子等场景都只让审计自己降级，业务 SQL 正常返回；另有一例反向证明阻断确实生效 | [Phase B 报告](docs/nfr/reports/Phase-B-真库L2与fail-open-2026-11-02.md) |

设计取舍也写进了代码，而不是只写在文档里：出厂默认 `shadow=true`；`env=prod` 强制不阻断，
显式 `prod + shadow=false` 直接拒绝启动；解析失败默认放行；审计盲区
（`UnknownNodeCounts` / `CallbackCoverageGapCount`）作为一等指标上报；存量 SQL 用四步治理逐步收敛。

### 当前状态（0.8.9.0 · 2026-12-24 本机实跑）

> 下列数字来自干净工作区上 `WHALEAUDIT_GATE_ENV=local-dev mvn -B -ntp verify` 与 `pytest docs -q` 的现场输出；
> 环境变更或版本升级后以复跑结果为准，不在文档中写死为长期承诺。

| 维度 | 结果（0.8.9.0） | 权威来源（可复跑） |
|---|---|---|
| 构建 / 发布 | BUILD SUCCESS；`VERSION` 0.8.9.0 ↔ `pom.xml` 0.8.9 ↔ tag / Release `v0.8.9.0` | `mvn -B -ntp verify`、`cat VERSION`、`gh release list` |
| 测试 | **2045 例**（core 1962 / demo 18 / e2e 65），0 失败 / 0 错误 / 5 跳过 | surefire 报告 |
| 覆盖率 | core 行 92.63% / 分支 83.50%；demo 行 91.39% / 分支 63.07%（均高于 `pom.xml` 棘轮） | `whaleaudit-core/target/site/jacoco/jacoco.csv` |
| 证据可复算 | `pytest docs -q` **57 passed** | `pyproject.toml`、`docs/nfr/data/` |
| 端到端 | demo 7 场景全部 PASS，退出码 0 | `java -jar whaleaudit-demo/target/whaleaudit-demo-0.8.9.jar` |
| 真库 NFR / 人工验收 | **仍以 0.8.4.0 基线为准，未在 0.8.9.0 上全量复验**；35 项真实 MySQL 专项清单与生产验收缺口未闭环 | 下表「历史快照」、[试用指引 §五](docs/试用指引-产品线-2026-10-25.md#五试用能验证什么不能验证什么请务必读完) |

### 质量快照（0.8.4.0 发布验收 — **历史快照，非当前状态**）

> **下表的数字属于 0.8.4.0 那一次发布验收，不代表当前版本。**
> 当前版本状态见上一节；随时可用下方「你可以自己复核」现场复跑。
> 之所以保留这张表而不是删掉：它是**已签署的验收记录**，需要可追溯；
> 之所以标注「非当前」，是因为过时的数字比没有数字更容易误导。

| 维度 | 结果（0.8.4.0 时） | 权威来源（可复跑） |
|---|---|---|
| 构建 | BUILD SUCCESS | `mvn -B -ntp verify` |
| 测试 | 1665 例（core 1595，其中 3 例 PG 真库 profile 跳过；demo 17；e2e 53），无失败 | [`人工验收清单-0.8.4.0`](docs/人工验收清单-0.8.4.0.md)、surefire 报告 |
| 覆盖率 | core 行 94.21% / 分支 84.83%；demo 行 91.96% / 分支 63.07% | `whaleaudit-core/target/site/jacoco/jacoco.csv` |
| 覆盖率棘轮 | core / demo 均高于 `pom.xml` 约定水位，不达标构建失败 | `pom.xml`、`DocNumericConsistencyTest` |
| 静态分析 | `wc-java-lint check` 0 error；Semgrep blocking 0 | [`人工验收清单-0.8.4.0`](docs/人工验收清单-0.8.4.0.md) |
| 证据可复算 | `pytest docs` 13 例通过（Phase B 4 + Phase C 9），覆盖 94.48%（Phase B 95% / Phase C 92%；干净证据不再走补丁分支） | `pyproject.toml`、`docs/nfr/data/phase-b/`、`docs/nfr/data/phase-c/` |
| 真实库 NFR | 2ms RTT 饱和吞吐 MySQL −0.66% / PostgreSQL −0.71%；Filter 固定成本 19–31µs/句 | [Phase B 报告](docs/nfr/reports/Phase-B-真库L2与fail-open-2026-11-02.md) + 原始数据 |
| 安全与容量 | 安全日志 12/12、DoS 8/8、多数据源 8/8、EXPLAIN 池 2/2、高基数缓存 2/2 | [Phase C 报告](docs/nfr/reports/Phase-C-本地六项安全与容量-2026-11-03.md) + 原始数据 |
| 端到端 | demo 7 场景 + e2e-verify 53 例，退出码即结论 | `whaleaudit-demo`、[e2e-verify](e2e-verify/README.md) |

> 这是一次发布验收的快照，不是长期承诺。用例数与覆盖率**不在 README 写死**，
> 版本升级后以构建产物为准（原因见 [§7](#7-测试与构建)）。

### 质量是怎么被「锁住」的

不是发版前人工检查一遍，而是把每条质量要求变成会让构建变红的门禁：

| 门禁 | 它防止什么 | 失败表现 |
|---|---|---|
| 架构分层约束 | 新增包不归层、跨层依赖、层图成环 | `ArchitectureConstraintTest` 直接报出 `sql -> rules (...)` |
| 判定一致性快照 | 改遍历骨架导致规则判定静默变化 | `RuleSupportParityTest` 的 digest 与基线不一致；改基线必须显式 `-Dparity.regenerate=true` 并随 diff 评审（CI 环境硬拒该开关） |
| 覆盖率棘轮 | 覆盖率悄悄下降 | `jacoco:check` 低于约定水位直接失败；执行数据落 ASCII 目录，避免 JaCoCo 在中文路径下静默跳过 |
| 复杂度 ratchet | 已记录函数变得更复杂 | `.ccn-baseline.json` 记录的 CCN 不得变差，超标要靠拆方法解决 |
| 静态分析 + 豁免双向核对 | 告警被随手屏蔽、豁免登记与源码不一致 | `wc-java-lint check` 0 error；`ExemptionReviewTest` 双向核对源码标记与登记表 |
| 文档⇄代码同源 | 版本号、覆盖率阈值、指标名、验证清单结构写错 | `DocNumericConsistencyTest` / `MetricsDocConsistencyTest` / `PostgresChecklistConsistencyTest` |
| 归档数据可复算 | 报告数字被手改，或生成器改坏没重跑 | `pytest docs` 用原始数据重算并逐字比对 `summary.json` / `summary.md` |
| 发布门禁 L0 | 组件被误带进生产发布包 | `scripts/release-gate/check-l0.sh` 检查依赖树、制品/镜像、生效配置、启动日志、线程/JMX、SBOM 六项；缺证据即失败 |

### 缺陷不是「修了就算」，而是「修完留下回归证据」

[2026-10-20 的全量质量扫描](docs/quality-scan-2026-10-20.md) 不是走过场：它当场找出
CTE / MERGE 整体漏判、demo 无效场景名静默通过等 P0/P1 问题，并给出可复现证据。
这些问题现在各自有具名回归：

- CTE 漏判 → `CteTraversalTest`
- MERGE 漏判 → `MergeTraversalTest`（含「WH001 不得误报 MERGE」）
- PG `RETURNING *` 漏判 → `ReturningStarTest`
- demo 场景名校验 → 拼错场景名会明确报错并列出合法值，不再静默跳过全部场景

同类闭环也发生在版本演进中：

- 0.8 系列两次发布失败不是「改到绿为止」，而是把偶发失败的用例改成确定性断言
  （等价比较 / 不拉起消费者 / 测试线程同步执行），根因写进 CHANGELOG；
- 0.8.3 把 Phase B 汇总改成「可由原始数据重算 + 逐字比对」，手改一个数字测试就红。

### 真实库上验证过什么（以及没验证什么）

Phase B 在 0.8.2 的产品代码上测量、随 0.8.3.0 归档（两者主代码逐字相同），
在真实 MySQL 8.4 / PostgreSQL 16 上做了四类验证，原始数据全部入库、可复算：

| 验证 | 结果 | 说明 |
|---|---|---|
| 故障注入（fail-open） | 16/16 通过 | 配置缺失/非法/热加载损坏、EXPLAIN 队列满、方言不支持、数据库报错、生产强制影子、审计目标不可达……每一种都只让审计自己降级，业务 SQL 正常返回 |
| JDBC 语义契约 | 16/16 一致 | 结果集内容与元数据、批处理、事务回滚、生成键、异常 `SQLState` 等 8 项 × 2 个库，与无 Filter 基线逐项一致 |
| 资源生命周期 | 10 次 init/destroy + 30s 稳态观察 | 线程 / MBean 回到基线，`destroy()` 未观察到残留 |
| 性能 | 2ms RTT 饱和吞吐 −0.66% / −0.71% | Filter 固定成本 19–31µs/句；**「≤5%」只对 RTT ≥0.5ms 成立**（盈亏平衡 RTT 约 0.4–0.6ms），同机 / 0-RTT 场景不承诺 |

Phase C 在同类真库上补齐了安全与容量边界（0.8.4.0 代码提交 `de2c736` 上以干净工作区重跑，**`PASS_WITH_DEFECT`**：
32/32 断言通过，30 例 clean / 2 例 degraded）：

| 验证 | 结果 | 说明 |
|---|---|---|
| 安全日志 | 字面量 / CRLF / JMX 全 0 命中 | 修复了「解析失败日志原样打印 SQL」与「指纹/归因可注入 CRLF」两个问题（D-06）；生产日志管道未测 |
| 病态 SQL | 业务 8/8 正常返回，上界已量化 | 2026-11-03 跑的是修复前代码：269KB 的 `OR` 链让审计解析每次执行抛 `StackOverflowError`。现已加解析前规模预检（`maxSqlBytes`/`maxBooleanTerms`/`maxParenDepth`，超限 fail-open 放行 + `OversizeSkipCount`，issue #50），**两库复测（MySQL 8.4.13 / PG 16.15）已从 degraded 变 clean pass**，D-07 已关闭、R14 关闭（2026-12-12） |
| 多数据源 | 8/8 通过 | 计数隔离、销毁隔离、`dsId` 冲突告警降级；多副本共享状态未测 |
| EXPLAIN 池 | 旁路峰值 6.25% | 池容量 16、负载停止后连接归零、0 错误 |
| 高基数缓存 | 20,000 模板 / 上限 1,000 | 淘汰 19,004 次，堆增量约 1.38MiB；长跑稳定性未测 |
| 依赖 CVE | Critical/High 0 | commons-lang3 的 1 条 MODERATE 已升级修复（D-08）；镜像/传递依赖未扫 |

**没验证的也写在这里**，因为「质量有保证」不等于「什么都已验证」：

- p99 有一项按预登记首轮判 FAIL（PostgreSQL 写路径 +22.4ms），复测不可复现、
  基线自身出现同量级尖峰，登记为 D-04 未关闭；
- 同机部署（RTT≈0）两组因基线漂移判废，没有吞吐结论；**同机 / 0-RTT 场景明确不承诺「≤5%」**（D-03 / issue #52 已接受这一限定，不另测）；
- 运行期测过 JDK 17（Phase B）与 JDK 21（Phase C），字节码目标仍是 Java 8；JDK 8 运行期未测；
- Phase C 只完成了本地六项：**72 小时浸泡 / 并发扫描 / K8s/CFS / 止血演练 / 目标环境 p99 复测仍未执行**，
  生产灰度条件不变；
- 真实 MySQL 的 35 项验证清单仍未执行——Phase B 跑的是性能/故障/契约，
  不替代那份清单里的优化器、权限、长稳与熔断项；这是「内部试用」与「生产验收」的分界线。

完整口径见 [Phase B 报告](docs/nfr/reports/Phase-B-真库L2与fail-open-2026-11-02.md)、
[Phase C 报告](docs/nfr/reports/Phase-C-本地六项安全与容量-2026-11-03.md)
与 [研发视角性能报告](docs/nfr/reports/性能测试报告-研发视角-2026-11-03.md)。

### 你可以自己复核

不需要相信本文档的任何一句话，按下面命令复跑即可：

```bash
export WHALEAUDIT_GATE_ENV=local-dev                         # 本地复核；CI 为 ci / Release 为 release，缺失即红
mvn -B -ntp verify                                          # 全量测试 + 覆盖率棘轮
wc-java-lint check                                          # 静态分析（xp-gate 工具链，需单独安装；预期 0 error）
python -m pip install pytest                                 # 证据工具依赖（一次性，环境未必预装）
pytest docs -q                                              # 证据可复算，预期 57 例
V=$(cut -d. -f1-3 VERSION)
java -jar whaleaudit-demo/target/whaleaudit-demo-$V.jar     # 7 场景端到端，退出码即结论
```

> 环境前置（JDK 21 构建、ASCII 覆盖率目录、`.java` 先 `git add` 等）见
> [CONTRIBUTING.md](CONTRIBUTING.md) 与 [§7](#7-测试与构建)。

### 质量结论

- **可以放心做的**：在非生产环境接入试用；用 shadow 模式观察真实 SQL；用 demo / e2e 复现能力；按四步收敛逐步打开阻断。
- **现在还不能承诺的**：生产灰度、生产真实阻断、真实 MySQL 上的性能与权限边界。
- 一句话：**这个项目不是「功能跑通就交付」，而是「每条质量要求都有门禁、每个缺陷都有回归、每个结论都有原始数据」。**

## 文档导航

| 文档 | 用途 |
|---|---|
| [工程质量报告](#工程质量报告) | **给试用方的质量证据索引**：门禁、测试、真实库验证与未验证边界 |
| [试用指引-产品线](docs/试用指引-产品线-2026-10-25.md) | **要把本工具推给别的团队试用时从这里开始**：不接业务库先看效果、接入步骤、试用期盯什么、能验证/不能验证什么 |
| [使用手册](docs/whaleaudit-使用手册.md) | 安装、接入、开关、治理、排障——**接入方从这里开始** |
| [例外豁免审批模板](docs/例外豁免审批模板.md) | **0.7 违规例外/豁免**：登记一条放行前必填的人工审批单（四元组/reason/owner/reviewBy），含 WH005 模板级豁免声明与台账权限/PR 审批要求 |
| [e2e-verify](e2e-verify/README.md) | **端到端验证程序**：真实 Druid 连接池 + 真实 SQL 跑一遍，退出码即结论（0 通过 / 1 不通过） |
| [设计-执行计划慢SQL审计](docs/设计-执行计划慢SQL审计-2026-10-22.md) | 0.4 执行计划能力的完整设计 |
| [设计-SQL归因与染色](docs/设计-SQL染色归因-2026-10-26.md) | 0.5 归因/染色能力的完整设计（抓栈策略、指纹不变性证明、高熵值拦截） |
| [设计-PostgreSQL 支持](docs/plans/2026-10-31-postgresql-support-design.md) | 0.7 PostgreSQL 支持的完整设计（方言矩阵、RETURNING/dollar-quote 口径、染色锚点、计划链路 M2 设计） |
| [验证记录-PostgreSQL M1](docs/验证记录-PostgreSQL-M1-2026-10-31.md) | 0.7 M1 静态能力的实测验证记录（覆盖率棘轮实测值、门禁结论、已知环境缺陷） |
| [验证清单-真实PG](docs/验证清单-真实PG-2026-10-31.md) | 0.7 M2 计划能力的**真实 PostgreSQL** 手工验证清单（P0 九项 / P1 十条目、命令与预期、fixture 来源登记） |
| [社区分享-大厂慢SQL治理实践](docs/社区分享-大厂慢SQL治理实践-2026-10-26.md) | 腾讯/阿里/字节/京东/美团等 11 家公司的慢 SQL 治理方案调研，含横向对比与团队自查清单 |
| [CONTEXT.md](CONTEXT.md) | 项目上下文与决策记录 |
| [CONTRIBUTING.md](CONTRIBUTING.md) | 参与开发、本地门禁怎么跑 |
| [CHANGELOG.md](CHANGELOG.md) | 版本变更历史 |

<!-- 本行以下至 legacy-refs:end 之间的旧命名空间字面量是迁移说明的必要引用；
     该哨兵对由 whaleaudit-core 的 ResidualNamespaceTest 门禁校验（成对/不嵌套/未闭合即失败），请勿删除或移作他用 -->
<!-- legacy-refs:start -->
### 从 0.2.x 升级到 0.3.0（BREAKING：包名/坐标中性化）

| 旧 | 新 |
|---|---|
| `import com.hj.whaleaudit.**` | `import io.github.boyingliu01.whaleaudit.**` |
| groupId `com.hj.whaleaudit` | groupId `io.github.boyingliu01` |

```xml
<dependency>
  <groupId>io.github.boyingliu01</groupId>
  <artifactId>whaleaudit-core</artifactId>
  <version>0.8.9</version>
</dependency>
```

Druid filter 短名 `whaleAudit` 与全部 `whale.audit.*` 配置键保持不变，无需改动。
<!-- legacy-refs:end -->

### 环境与模块
- 模块：`whaleaudit-core`（Filter/SPI/规则/缓存/配置/指标，运行时依赖 Druid 1.2.28 + SLF4J，外加一个**有据偏离**的 commons-lang3——原因见下）、`whaleaudit-demo`（Spring Boot 2.7.18 + H2，7 场景可重放 harness，可本地一键重放）。
  - **Druid 版本要求：≥ 1.2.28**。1.2.25 的 `SQLDialect.of` 每次调用都重读方言与关键字资源（约 130µs/句），
    L2 兜底场景的「性能损耗 ≤5%」（且仅 RTT ≥0.5ms 时成立）不成立；1.2.28 改为静态缓存后约 2µs/句。版本低于下限时
    `WhaleAuditFilter` 会在启动日志打印 WARN（不阻断连接池），见 `config.DruidVersionGuard`。
    升级 Druid 后请重跑 `PostgresParseMatrixTest`——1.2.28 把数组切片从盲区变为了可解析。
  - commons-lang3 说明：Druid 1.2.28 的 `SQLExprParser.parseSelectItemIdentifier` 仍在方法体内使用 `org.apache.commons.lang3.tuple.Pair`，但该依赖在其 pom 中被声明为 `optional`。特定 select-item 解析路径（含 Oracle ROWNUM 三层包裹——WH005 必须识别的形态）在无 commons-lang3 时会抛 `NoClassDefFoundError`，故 whaleaudit-core 显式声明。看到 core 的依赖树里多出 commons-lang3 属预期，请勿在依赖收敛时剔除。
- Java 版本：编译 target 1.8，任意 ≥8 运行时可用（本地以 JDK 21 验证）。
  **构建**用的 JDK 需 ≥9（推荐 21）：编译走 `maven.compiler.release=8`，
  而 `--release` 参数自 JDK 9 起才提供——用 JDK 8 的 `javac` 构建会报
  `无效的标记: --release`（该报错只提标记不提 JDK，与「代码用了新语法」无关）。
  `JAVA_HOME` 指向 JDK 8 时，pre-commit 门禁同样会在这一步失败。
  > **构建期编码**：`.mvn/jvm.config` 固定 `-Dfile.encoding` / `-Dstdout.encoding` /
  > `-Dstderr.encoding` / `-Dsun.stdout.encoding` / `-Dsun.stderr.encoding` 五个属性为 UTF-8。
  > 实测（JDK 8 与 JDK 21 各跑一遍）：JDK 8 认 `sun.*`（忽略 `stdout.encoding`，
  > 但 `file.encoding` 同时决定其 `System.out/err`），JDK 19+ 认 `stdout/stderr.encoding`；
  > 五个并列，哪个代际都至少有一条生效。该清单**只作用于构建 JVM**——
  > 接入方应用自己的控制台编码仍由其运行环境决定。
- 质量保障：**本地 XP-Gate 门禁**驱动（静态分析 / 重复代码 / 复杂度 / 覆盖率 / 架构分层），
  不依赖托管 CI。详见 [§7 测试与构建](#7-测试与构建)。

## 1. Quick Start

### 方式 A：`filters=` 短名（非 Spring / 通用）

core 的 `META-INF/druid-filter.properties` 已注册短名 `whaleAudit`，任何能配 Druid `filters=` 的接入点直接用：

```properties
# Druid 数据源配置（推荐链序：whaleAudit 在 wall 之前，wall 阻断的 SQL 也先被审计观测）
druid.filters=stat,whaleAudit,wall
druid.validation-query=SELECT 1
```

> 若项目只依赖 `com.alibaba:druid` 核心包（没有 starter/全量包），`stat` 会加载失败并打印
> `load filter error, filter not found : stat`。此时改用 `druid.filters=whaleAudit` 即可，
> whaleAudit 功能不受影响。`validation-query` 用于消除 Druid 默认
> `testWhileIdle=true` 却无校验语句产生的 ERROR。详见使用手册 §3.1。

JDBC 参数（ConnectProperties）注入配置（三级覆盖中优先级最高，见 §4）：

```properties
whale.audit.env=dev
whale.audit.dataSourceId=app1        # 可选：JMX ObjectName 区分多数据源
whale.audit.rule.WH001.level=warn    # 可选：规则级别覆盖
```

### 方式 B：Spring `@Bean` 双接入

```java
@Bean(destroyMethod = "close")
public DruidDataSource dataSource() throws SQLException {
    DruidDataSource ds = new DruidDataSource();
    ds.setUrl(...); ds.setUsername(...); ds.setPassword(...);
    ds.setFilters("whaleAudit");                // 只挂 whaleAudit，无短名缺失风险
    ds.setValidationQuery("SELECT 1");          // 消除 testWhileIdle 无 validationQuery 的 ERROR
    Properties p = new Properties();
    p.setProperty("whale.audit.env", "dev");
    p.setProperty(WhaleAuditFilter.KEY_DATA_SOURCE_ID, "app1");
    ds.setConnectProperties(p);
    ds.init();
    return ds;
}
```

也可 `new WhaleAuditFilter()` 后 `druidDataSource.addFilter(...)` 手工挂链（等价）。

### 应用侧捕获审计阻断（vendorCode=93001 / SQLState=WA001）

```java
try {
    stmt.executeUpdate("DELETE FROM t");        // 无 WHERE，WH001=error 时被阻断
} catch (SQLException e) {
    if (e.getErrorCode() == 93001 || "WA001".equals(e.getSQLState())) {
        // whaleAudit 审计阻断：开发期规范问题（改 SQL），勿走 DB 故障重试/告警链路
        // e.getMessage() 含 ruleId + 参数化指纹
    } else {
        // 真实数据库故障：按既有故障处理链路
    }
}
```

完整可运行示例见 `whaleaudit-demo`（`AuditBlockClassifier` + 7 场景 harness）。

## 2. 覆盖范围矩阵（G2 措辞修正）

覆盖口径：**V9 / Java / Druid 程序侧 SQL**。其余通道不在本组件拦截范围内，责任通道与补偿控制如下：

| 范围 | 是否覆盖 | 责任通道 / 补偿控制 |
|---|---|---|
| V9 / Java / Druid 连接池程序侧 SQL | ✅ | whaleAudit（本组件） |
| 存量老应用 | ❌ | 不在本通道；走库级旁路补偿控制（线下审查） |
| 非 Java 应用 | ❌ | 不在本通道；走线下审查补偿控制 |
| 绕过连接池直连（原生 JDBC/CLI/驱动直连） | ❌ | 不在本通道；走线下审查补偿控制 |
| 定时任务 / ETL | ❌ | 不在本通道；走线下审查补偿控制 |
| 库内对象（存储过程/触发器/函数内部 SQL） | ❌ | 不在本通道；走线下审查补偿控制 |

> 补偿控制说明：上述 ❌ 项以**线下审查**作为库级旁路补偿控制，whaleAudit 不宣称覆盖。

### 2.1 语法覆盖边界（2026-10-20 全量扫描 + 0.3.4 修复后的现状）

规则的遍历骨架只对**它认识的容器节点**下钻。当前状态：

| 语法 | 状态 | 观测信号 |
|---|---|---|
| `WITH ... AS (...)` 公共表表达式（CTE，查询型） | ✅ **已检查**（0.3.4 修复：`RuleSupport.walkWithSubQuery`） | — |
| `WITH ... AS (DELETE/UPDATE ...)` 数据修改型 CTE（PG） | ✅ **已检查**（0.3.4 修复：Walker 新增 `onDmlStatement` 回调） | — |
| `RETURNING *`（PG）的 UPDATE / INSERT 投影 | ✅ **已检查**（0.3.4 修复：WH002 直接读 DML 的 returning 列表） | — |
| `RETURNING *`（PG）的 **DELETE** 投影 | ✅ **已检查**（0.7 M1 修复：以 `PGDeleteStatement.isReturning()` 为判定依据构造裸 `*` 占位投影） | — |
| `MERGE INTO ... USING ...` | ✅ **已检查**（0.3.4 修复：纳入遍历，USING 子查询与 ON 条件均判定；INTO 目标表与 WH001 刻意不判，见下） | — |
| PG 的 `LATERAL` 子查询（`JOIN LATERAL (...) x ON true`） | ✅ **已检查**（0.7 M1 修复：LATERAL 表源作为容器下钻，其子查询进入规则；`ON true` 视为惯用占位而非缺连接条件） | — |
| 表值函数 / `VALUES` 表源（如 `FROM generate_series(...)`） | ❌ 不下降 | ✅ 计入 `UnknownNodeCounts` |

0.3.4 之前的 CTE 是**静默跳过**（`WITH x AS (SELECT * FROM t) SELECT id FROM x` 不报 WH002，
日志上也无信号）；现已能正确判定且方言无关（PG/MySQL/Oracle/SQLServer 一致），
回归见 `CteTraversalTest` / `ReturningStarTest` / `DeepPaginationLiteralFormsTest`。

**MERGE 的判定口径**（0.3.4 起）：MERGE 此前整条落在"未识别语句根"分支，
只留一个 `UnknownNodeCounts` 计数——于是 `USING (SELECT * FROM t)` 里的裸 `SELECT *`
八条规则全零命中。现纳入遍历，但**刻意只走三处**：

- ✅ `USING` 表源——`USING (SELECT * FROM t)` 的裸 `SELECT *` 现在能被 WH002 判出；
- ✅ `ON` 条件——其中的 OR、LIKE 前导通配符等形态可被判出；
- ✅ `WHEN ... THEN UPDATE SET` 的赋值表达式——函数包裹列等形态可被判出；
- ❌ **`INTO` 目标表不走**——`MERGE INTO u` 的 `u` 不构成投影或过滤条件，
  当普通表源走一遍不会产生额外判定，反会让按"目标表"语义的规则误判；
- ❌ **不送 `WH001` 判定**——MERGE 的更新范围由 `ON` 连接条件界定，语义上
  **不存在 WHERE 子句**。把 `WHEN MATCHED THEN UPDATE SET a = s.a` 喂给
  "无 WHERE 全表操作"的 WH001 会命中标准合法写法，造成系统性误报。
  若将来需要 MERGE 专门规则，应新增独立回调而非复用 DML 回调。

回归见 `MergeTraversalTest`（5 例，含"WH001 不得误报 MERGE"）。

**剩余缺口（声明已知，不宣称覆盖）**：
- **表值函数 / `VALUES` 表源**（如 `FROM generate_series(...)`）不下降，计入 `UnknownNodeCounts`；
- **PG 的 `WITH x AS (DELETE ... RETURNING id) SELECT ...`**：Druid 1.2.28 的 PG 解析器
  只接受裸 `RETURNING *`，带列清单的形态直接解析失败 → 走剥离恢复，RETURNING
  **不参与规则判定**（观测信号：`ParseRecoveredCount` +1，不是 `ParseFailCount`）；
- **PG 的执行计划侧**（WH006 佐证 / WH009 全表扫描）自 **0.7 M2** 起已接入，
  **真机验证已覆盖 PG 13.23 / 14.24 / 15.19 / 16.15**（2026-11-02 的跨大版本矩阵，
  见 [验证清单-真实PG](docs/验证清单-真实PG-2026-10-31.md) §2.2）；其中
  PG 13 的计划 JSON 比其余版本少 1,856 B 的成因**已于 2026-11-02 查实**
  （每个节点少一个 `Async Capable` 字段，该字段不参与解析；补测后 PG 13 与
  PG 14 去掉该字段即逐字节相同）。

**在这些缺口收敛前，请勿把 whaleAudit 的"零告警"等同于"SQL 完全合规"。**

### 阶段 0 拦截面核验 Checklist

上线前（阶段 0）逐项核验，任何一项不满足即存在审计盲区：

- [ ] 扫描 V9 全部应用的数据源配置，确认 Druid `filters=` 链中含 `whaleAudit`（覆盖率 = 已接入数据源数 / V9 数据源总数，目标 100%）；
- [ ] 盘点并登记**非 Druid 连接池直连**的通道（原生 DriverManager、其他连接池、CLI 工具、脚本），纳入线下审查台账；
- [ ] 盘点定时任务 / ETL 作业的连接方式，逐一标注通道归属（whaleAudit / 异步审查）；
- [ ] 抽样验证 dbtool / iDMS 的 SQL 拦截率（抽查平台侧审计记录与实际执行 SQL 的比例），未覆盖部分登记补偿控制；
- [ ] 确认存量应用清单已移交线下审查，且无新增 V8 接入。

## 3. 安全边界（G5）

**whaleAudit 是形态门禁，不是值级注入防护**：AST 检查 SQL 形态，绑定变量值不参与检查；
注入防护由 wall 的文本注入检测按 §4.1 归属矩阵负责（同样不覆盖值级攻击）。

## 4. 配置参考

三级覆盖（低 → 高）：classpath `whale-audit.properties` → 外部文件（系统属性 `whale.audit.config.path` 指定）→ JDBC 参数同名键。
非法值 fail-fast 拒绝启动；热加载失败保留旧配置。

> **例外：`whale.audit.explain.*` 只从 JDBC 连接参数（`ConnectProperties`）读取**，
> 放进 `whale-audit.properties` 或外部配置文件**不会生效**。
> 且这一类键**不支持热加载**，修改后需重建数据源。原因：计划采集在 `init()` 时整体装配，
> 之后不再读取配置。另外 TTL 约束（`negative-memory-ttl-seconds` 必须严格大于
> `cache-ttl-seconds`）违规时，装配会捕获异常并降级为「不采集」+ WARN 日志，
> 而**不是**启动失败——请留意日志中的 `装配失败`。

| 键 | 默认 | 说明 |
|---|---|---|
| `whale.audit.enabled` | `true` | 全局 kill switch；`false` 热生效直接放行（观测期误伤止血） |
| `whale.audit.env` | `prod`（保守） | dev / test / prod（大小写不敏感）；无法识别的值按 prod 处理并 WARN |
| `whale.audit.shadow` | `true` | 影子模式：error 级规则只计数不阻断；**出厂默认 true**；env=prod 强制 true，显式 prod+shadow=false fail-fast 拒绝启动（G1 fail-closed） |
| `whale.audit.dbtype` | `mysql` | 方言：oracle / mysql / postgresql；与真实库不符由首连探测告警（ERROR 日志 + probeMismatch 指标，不拒绝启动） |
| `whale.audit.cacheMaxEntries` | `10000` | 模板缓存容量（LRU 有界） |
| `whale.audit.negativeCacheMaxEntries` | `1000` | 负缓存容量（解析失败结论） |
| `whale.audit.negativeCacheTtlSeconds` | `300` | 负缓存 TTL（秒） |
| `whale.audit.parseFailAction` | `ALLOW` | 解析失败处置：ALLOW（fail-open 放行 + WARN）/ BLOCK（按 93001/WA001 语义阻断） |
| `whale.audit.maxSqlBytes` | `262144` | 单条 SQL 的 UTF-8 字节上限（D-07 / #50）：超限不解析、fail-open 放行 + 计 `OversizeSkipCount` |
| `whale.audit.maxBooleanTerms` | `10000` | 单条 SQL 的 OR/AND 连接词与 IN 列表项数上限（D-07 / #50）：Druid 对布尔项逐项递归，超限会 `StackOverflowError` |
| `whale.audit.maxParenDepth` | `200` | 单条 SQL 的括号嵌套深度上限（D-07 / #50）；未闭合引号/注释/dollar-quote 一律判超限 |
| `whale.audit.summaryLogEnabled` | `true` | 周期指标汇总日志开关；`false` 时不调度汇总线程（5 分钟一次的 metrics 汇总） |
| `whale.audit.governance.mode` | `off` | 全局治理模式（REQ-G1）：`off` 行为与 v0.1 完全一致（且屏蔽运行期 override）/ `baseline` 观测期——未提升规则的有效级别封顶 WARN（ERROR→WARN，OFF/WARN 不变） |
| `whale.audit.rule.<ID>.governance` | 按 mode 推导 | 规则治理阶段（REQ-G2）：`baseline` / `enforced`；缺省由全局 mode 推导（baseline→BASELINE，否则 ENFORCED）；governance 键不进规则 params |
| `whale.audit.governance.state.path`（系统属性） | — | 治理状态文件路径模板，支持 `{ds}` 占位符按数据源展开；未设置则纯内存。内容 = 运行期 override + 基线值；损坏/写失败降级仅内存 + WARN |
| `whale.audit.rule.<ID>.level` | 见下 | 规则级别：warn / error / off |
| `whale.audit.rule.<ID>.enabled` | `true` | 规则开关 |
| `whale.audit.rule.<ID>.shadow` | `false` | 规则级 shadow（prod 强制 true） |
| `whale.audit.rule.<ID>.tableWhitelist` | 空 | 表名白名单（逗号分隔，大小写不敏感），如 WH001 逃生门 |
| `whale.audit.rule.<ID>.<param>` | — | 规则参数，如 `whale.audit.rule.WH005.maxOffset=10000` |
| `whale.audit.dataSourceId` | `default` | 数据源标识（进 JMX ObjectName；仅 JDBC 参数可配） |
| `whale.audit.config.path`（系统属性） | — | 外部配置文件路径（热加载来源） |
| `whale.audit.explain.enabled` | `false` | **执行计划采集总开关**（0.4 新增）；`false` 时零线程/零连接/零 I/O |
| `whale.audit.explain.corroborate` | `false` | **WH006 计划佐证降级开关**（0.4 新增）；`true` 才把确认误报的 WH006 降为 INFO |
| ~~`whale.audit.explain.dialect`~~ | — | **已删除**（issue #31）。方言唯一来源是 `whale.audit.dbtype`；本键即使存在也被忽略 |
| `whale.audit.explain.query-timeout-seconds` | `0` | `EXPLAIN` 查询超时秒数（`0`=驱动默认，不调用 `setQueryTimeout`）；有效范围 1..86400，非法值回落 0 并计 `QueryTimeoutInvalid` |
| `whale.audit.explain.sample-threshold` | `10` | 同 SQL 模板观测多少次后开始采样计划 |
| `whale.audit.explain.rate-limit` | `10` | 限流：每秒最多 `EXPLAIN` 次数 |
| `whale.audit.explain.queue-size` | `1024` | 采样队列容量（满即丢弃并计数） |
| `whale.audit.explain.cache-ttl-seconds` | `300` | 计划缓存 TTL |
| `whale.audit.explain.cache-max-entries` | `2000` | 计划缓存容量 |
| `whale.audit.explain.negative-memory-ttl-seconds` | `1800` | 悲观记忆 TTL；**必须 > cache-ttl-seconds**（否则装配 fail-fast） |
| `whale.audit.explain.max-tracked-fingerprints` | `10000` | 指纹表容量上限 |

MVP 规则默认级别：WH001=error（归属矩阵下 demo 降 warn 观测）、WH002=warn、WH003=error、WH004=warn、WH005=warn、WH006=warn、WH007=warn、WH008=off、WH009=off。
热加载：外部文件 30s 定时检测 + 手动触发（`WhaleAuditFilter.reload()`，可挂 JMX）；变更即时生效并整体失效缓存。
规则与 wall 的重叠归属（唯一 owner 原则）见设计文档 §4.1 及 `whaleaudit-demo/src/main/resources/application.yml` 注释。

## 5. 运维

### JMX

ObjectName：`whale.audit:type=Metrics,ds=<dataSourceId>`（多数据源不冲突）；注册失败降级为仅周期日志，不阻断。
MXBean：`io.github.boyingliu01.whaleaudit.metrics.AuditMetricsMXBean`（三段只读属性视图 +
唯一操作 `logSummary()`，立即输出一次周期汇总日志）。

> **JMX 上只有只读属性与 `logSummary()`，不提供热加载操作。**
> 热加载请调用 Java API `WhaleAuditFilter.reload()`（外部配置文件 30s 定时检测也会自动触发）。
> 计划采集（`explain.*`）的配置**不支持热加载**，修改后需重建数据源。

**执行计划指标（0.4 新增，仅 `explain.enabled=true` 时注册）**：
ObjectName：`whale.audit:type=PlanMetrics,ds=<dataSourceId>`，MXBean
`io.github.boyingliu01.whaleaudit.explain.PlanMetricsMXBean`（25 个只读属性）。
重点关注 `Enabled`（是否真的启用）、`Failed`（应恒为 0）、`Downgraded`（降级护栏）、
`P95CollectLatencyMillis`（采集耗时）。完整清单与排查见使用手册 §8.5 / §8.8。

### 指标清单

| 指标 | 含义 |
|---|---|
| `TotalEvaluations` | 评估总量（kill switch / 内部标记跳过的不计） |
| `ViolationCounts` | 违规量，键 `ruleId|level`（如 `WH002|WARN`） |
| `ShadowCount` | error 级未真实阻断的 shadow 观测计数 |
| `BlockedCount` | 真实抛 SQLException 阻断次数 |
| `ParseFailCount` / `ParseFailRate` | 解析失败次数 / 占比（>5% WARN：覆盖率塌缩信号） |
| `ParseRecoveredCount` | **解析恢复次数**（直接解析失败 → 剥离顶层 `RETURNING` 后重试成功，issue #12）。与 `ParseFailCount` 是**互斥的两个结局**：同一语句先尝试恢复，成功记 `ParseRecoveredCount`，失败才记 `ParseFailCount`。稳定非 0 表示业务里确实在用 `DELETE ... RETURNING` 列清单形态（Druid 1.2.28 PG 方言仍只接受裸 `RETURNING *`），**不是错误**，但说明审计在依赖恢复路径 |
| `CallbackCoverageGapCount` | 取不到 SQL 的回调调用（盲区信号，非 0 需排查） |
| `NegativeCacheHits` | 负缓存命中数 |
| `OversizeSkipCount` | **病态 SQL 超限跳过数**（D-07 / #50）。单条 SQL 超出 `maxSqlBytes` / `maxBooleanTerms` / `maxParenDepth` 任一阈值时，解析前即拦截（fail-open 放行 + 负缓存）并计一次；WARN 每类原因每实例只打一条，持续观测看本指标。与 `ParseFailCount` **分开计**：这里代表「我们主动决定不解析」，不是「解析器出错」。持续非 0 而业务正常 = 确实存在超长动态 SQL（阈值可能是对的）；同时开始出现业务侧解析差异才说明阈值偏紧 |
| `CacheHits` / `CacheMisses` / `CacheEvictions` | 模板缓存命中/未命中/淘汰 |
| `InternalErrorCount` | 审计器内部异常（fail-open 同步计数，应恒为 0） |
| `ProbeMismatchCount` | 首连 dbType 探测不匹配（配置方言与真实库不符；mysql 裸版本串如 `5.6.51` 自 0.3.1 正常匹配）。处置 playbook 见使用手册 §6.2「`ProbeMismatchCount` 告警处置 playbook」 |
| `UnknownNodeCounts` | 遍历未下钻的 AST 节点类型计数（G4）。0.3.1 起普通 `FROM t` 表源与 `SQLIntervalExpr` 不再计入——**语义变更，非 0 即告警类看板请重拍基线（升级后该指标预期趋近 0，请将其告警基线重置为新稳态）**；语义与分类表见使用手册 §6.2.1（与代码白名单双向锁定） |
| `ExemptionHits`（键 `ruleId`） | 例外（豁免）命中放行数（0.7 新增）。与 `ViolationCounts` **互斥**：命中例外的违规不计违规量，单独计这里。语义与治理见使用手册 §11 |
| `ExemptionExpired`（键 `ruleId`） | 例外到期「失效回阻断」的**逐次命中**数（0.7 新增）。非 0 = 有台账条目已过 `reviewBy`，需复核更新或删除。详见使用手册 §11 |

周期汇总日志：5 分钟一次（`whaleAudit metrics[ds=...]` 单行全量）。

### 日志限流语义

- `whale.audit.violation`（WARN）：违规上报。首见详报（结构化单行：ruleId/level/fingerprint/dbType/tables/desc/suppressedBefore）；同模板（参数化指纹 × ruleId × dbType）**5 分钟窗口限流 1 条**，窗口过期后下一命中重新输出并携带上一窗口抑制数；
- `whale.audit.parse`（WARN）：解析失败上报。按原始 SQL 哈希限流，同样 5 分钟窗口 1 条。用 WARN 而非 ERROR，避免触发应用侧错误告警联动；
- `whale.audit.waived`（INFO，0.7 新增）：豁免命中留痕。经审批的预期正常路径，用 **INFO 不限流**（不触发应用侧 WARN 告警联动），独立于 `violation` 流以免污染阻断类取证断言；
- `whale.audit.exemption`（WARN，0.7 新增）：例外到期「失效回阻断」告警，按台账 **entry 级去重**（同一条目多批命中只报一次噪音，但 `ExemptionExpired` 指标逐次累加）；
- 首连 dbType 探测：MISMATCHED → ERROR 日志 + `ProbeMismatchCount`（不拒绝启动）；UNKNOWN → 单次 WARN（降级链全部失败时）。

### 上线三阶段节奏与退出判据

| 阶段 | 动作 | 退出判据 |
|---|---|---|
| 阶段 0 shadow | `shadow=true`（出厂默认），error 规则只计数不阻断；完成 §2 拦截面核验 Checklist | 核验清单全过 + 指标观测正常 |
| 阶段 1 全量 warn 观测 | 保持观测 ≥ **2 周** | 量化退出判据：parse-fail 率 < **5%** 且高危规则（error 级）误报数连续 **7 天 = 0** |
| 阶段 2 逐规则切 error | 每条规则独立灰度切 `level=error`（配合 `shadow=false`，仅 dev/test 可真实阻断；见 G1） | 每规则误报 0 后进入下一规则 |

应急止血：kill switch `whale.audit.enabled=false` 热生效；或单规则 `level=warn`/`shadow=true` 热加载降级。

### 分阶段治理（governance rollout，0.2 新增）

存量不合规 SQL 量大，一次性全量阻断不可行。治理能力四步推进（设计文档 §1/§5）：

1. **先告警**：`whale.audit.governance.mode=baseline`——所有未提升规则的有效级别封顶 WARN（配置 ERROR 也只告警不阻断）；mode=off 时行为与 v0.1 完全一致。
2. **按类型归并告警总数**：JMX `Governance`（ObjectName `whale.audit:type=Governance,ds=<dsId>`）查 rollup——每规则当前 WARN 计数 / 基线增量 / 治理阶段 / cleared 判定，`getGovernanceRollupReport()` 输出汇总报告。
3. **按类型逐个清除告警**：`captureBaseline()` 拍基线快照（可 `resetBaseline()` 重拍）；规则「已清除」= 基线以来该规则新增 WARN 增量为 0（`increment = max(0, current − baseline)`）；再产生新告警自动回到未清除。enforced 规则 cleared=N/A 不参与统计。
4. **按类型打开阻断**：对已清除的类型 `setRuleGovernance(ruleId, "enforced")` 热提升——解除封顶达到配置真实级别（配合 `shadow=false`、非 prod 环境真实阻断）。

优先级：**运行期 override > 文件 `rule.<ID>.governance` > mode 默认推导**。回退通道：`setRuleGovernance(ruleId, "baseline")` 热退回告警态；`"auto"` 清除 override 恢复跟随文件配置。

安全边界（与 G1 正交，fail-closed 不变）：治理封顶只降级别（ERROR→WARN），**永不绕过 G1**——env=prod 下 shadow 恒强制 true，提升 enforced 在 prod 只改变观测级别（WARN→ERROR 观测），不产生真实阻断。`mode=off` 时屏蔽一切治理行为（含运行期 override）。

持久化：系统属性 `whale.audit.governance.state.path` 显式开启（支持 `{ds}` 占位符，多数据源互不串味），内容为 override + 基线值，临时文件 + 原子写；**重启加载后自动以当前计数重拍基线**（旧基线值仅审计留痕），杜绝「旧基线 × 零计数」的假 cleared 诱导误开阻断。

## 6. 规则回归用例集（G4）

`whaleaudit-core/src/test/resources/regression/wh001-008-cases.properties`：每条规则的正/反例 SQL 数据文件，
由 `RegressionCasesTest` 数据驱动执行。

**Druid 升级必跑**：`mvn -pl whaleaudit-core test`（回归用例集 + 全量单测）。配套防静默漏判双门禁：`UnknownNodeCounts`
指标非 0 即告警（语句遍历遇到规则未下钻的 AST 节点类型，语义见使用手册 §6.2.1）；`RuleSupportParityTest`
parity 快照（语料判定的 digest 基线比对，任何骨架改动引入的判定变化必须显式评审后更新基线）。

parity 基线更新动线：判定变化经评审确认后，本地执行
`mvn -pl whaleaudit-core test -Dtest=RuleSupportParityTest -Dparity.regenerate=true`
重生成基线并随 diff 提交（CI 环境硬拒该开关，防门禁静默失效）。

## 7. 测试与构建

> 本节的用例数量与覆盖率**不在文档中写死**（历史上测试数/场景数/覆盖率/版本号均曾腐化，
> 见 [技术债收敛评估 · D-02](docs/技术债收敛评估-2026-10-21.md)）。权威数字以每次构建产物为准：
> `mvn -pl whaleaudit-core test` 的控制台汇总（`Tests run: ...`）、
> `whaleaudit-core/target/site/jacoco/jacoco.csv`；jar 文件名以 `VERSION` 文件为准。

```bash
# core 全量测试（含治理 + 回归用例集）
mvn -pl whaleaudit-core test

# demo 测试（Spring Boot 上下文装配 + 场景断言重放）
mvn -pl whaleaudit-demo test

# 全模块安装
mvn install -DskipTests

# 覆盖率门禁（core：行 ≥91% / 分支 ≥81%；demo：行 ≥80% / 分支 ≥60%）
# 阈值在 pom.xml 的 jacoco check 规则中强制，不达标则构建失败
mvn -pl whaleaudit-core verify
# 报告：whaleaudit-core/target/site/jacoco/index.html（jacoco.csv 供流水线采集）
```

> **覆盖率数据目录（工程路径含非 ASCII 字符时必读）**
>
> JaCoCo agent（0.8.12）在执行数据文件路径含非 ASCII 字符时**静默不写任何数据**：
> 进程退出码仍是 0，stderr 一行都不打，文件也不存在。于是 `mvn verify` 会打印
> `Skipping JaCoCo execution due to missing execution data file` 后**跳过覆盖率检查并保持绿色**——
> 「绿」是「没测」而不是「达标」，`jacoco-check` 的棘轮形同虚设。
>
> 因此本仓把执行数据统一落到 ASCII 目录
> （`${java.io.tmpdir}/whaleaudit-jacoco/<模块名>.exec`，每模块一个文件），
> 报告输出仍在 `target/site/jacoco/`（报告由 Maven 插件写，非 ASCII 输出路径没有问题）。
> 若你的系统临时目录本身含非 ASCII 字符（如中文用户名），用
> `-Djacoco.data.dir=C:/some/ascii/dir` 指向一个纯 ASCII 目录。
> 根因与可复现证据见 [xp-gate#703](https://github.com/boyingliu01/xp-gate/issues/703)。

demo 可独立运行（场景断言失败 → 退出码非 0；场景 5 为分阶段治理端到端，场景 6 为 dialog-survey 真实 SQL 端到端）：

```bash
# jar 名用的是 pom 的三段式版本（0.8.9），而 VERSION 是四段式（0.8.9.0）——
# 直接 $(cat VERSION) 会拼出不存在的 0.8.9.0.jar，故先裁掉末段
V=$(cut -d. -f1-3 VERSION)
java -jar whaleaudit-demo/target/whaleaudit-demo-$V.jar           # 全部场景
java -jar whaleaudit-demo/target/whaleaudit-demo-$V.jar scenario5 # 单场景重放（治理 rollout）
```

退出码语义：`0`=全部断言通过；非 `0`=失败（拼错场景名会明确报错并列出合法值，**不会**静默跳过全部场景）。

当前 core 覆盖率基线：见 `whaleaudit-core/target/site/jacoco/jacoco.csv`（不在此写死数字，避免版本间腐化）。

### 门禁护栏（`io.github.boyingliu01.whaleaudit.gate` 包）说明

`gate` 包下的 ResidualNamespaceTest / DruidFilterRegistrationTest / ExemptionReviewTest /
ArchitectureConstraintTest / MetricsDocConsistencyTest / DocNumericConsistencyTest 是**本地质量护栏**：

- 权威静态门禁在 XP-Gate 工具链；这些测试可被 `-DskipTests` 整批跳过，CI 不得对 core 模块加 `-DskipTests` 跑 verify。
- 依赖 `.git` 存在（`git ls-files` / `git status` 取扫描集）。从 ZIP/tarball 源码分发形态构建时这两类测试会失败，属预期边界，不代表代码损坏。
- `ExemptionReviewTest` 要求提交前 `.java` 工作树与索引一致（未暂存/未跟踪的 `.java` 会判失败），请在 `git add` 之后运行 verify。
- `DocNumericConsistencyTest` 把活文档里两类「写错也不报错」的数字锁到权威来源上：README 声明的
  jacoco 阈值 ⇄ `pom.xml` 的 `coverage.*.minimum`、活文档中的项目版本号 ⇄ `VERSION`。
  改阈值或升版本时忘记同步文档会在此失败（错误信息会指出「文档写 X，pom 是 Y」）。
  **新增历史版本引用或第三方依赖版本号前，先登记到测试内的 `ALLOWED_NOT_PROJECT_VERSION`**，
  否则会被判为过期版本。
- `exemptions.yaml` 的 `reviewBy`（当前存在 `2027-10-20` 与 `2027-10-22` 两批，以文件内实际值为准）到期未复核时构建会红：这是年度复核提醒而非构建损坏。续期方式 = 逐条复核豁免是否仍必要，保留者更新 `reviewBy`，失效者删除条目与对应源码标记。维护责任归属：whaleaudit-core 模块 owner。

## License

[Apache-2.0](LICENSE)
