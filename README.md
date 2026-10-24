# whaleAudit

> **参赛说明**：本仓库（whale-sql-audit）为公司研发云「代码之美」竞赛参赛作品——SQL 质量实时扫描工具，用于解决「众智解难」中的问题：<https://dc.internal.invalid/qa/90>。

Druid Filter 形态的 SQL 审计组件：在连接池 filter 链中对**程序侧 SQL** 做 AST 级企业 SQL 编码规范检查（WH001–WH008）。
warn 记日志（观测）、shadow 计数（灰度）、error 抛 SQLException（阻断）。与 WallFilter 并存互补。

> **0.4 新增：结合执行计划的慢 SQL 审计（默认关闭）**
>
> 除静态 AST 判据外，0.4 起可**旁路异步采集真实执行计划**（`EXPLAIN`），
> 用于消除 WH006 的已知误报：WH006 只要看到 WHERE 里"列被函数包裹"就报 WARN，
> 但实测 `WHERE DATE(created_at) = '常量'` 会被 MySQL 优化器下推为
> `type=range, key=idx_created` —— 索引**实际有效**，属误报。
>
> 开启后，当计划确认索引有效时把该违规 **WARN → INFO**（**只降不删**：
> 仍然上报、仍然计数，只是级别降低）。**默认 `enabled=false` / `corroborate=false`，
> 零线程、零连接、零 I/O**，不开启时与 0.3.x 行为完全一致。
>
> - **仅支持 MySQL / MariaDB**；PG / Oracle / SQLServer 明确不支持（不做"假装支持"）。
> - 只在旁路线程执行，业务路径零等待；有阈值/限流/熔断/队列丢弃四重保护。
> - **建议先 `enabled=true` 只观察、确认无误后再 `corroborate=true` 开降级**。
> - 详见使用手册 **§8 执行计划辅助审计**（配置、指标、降级规则、失败排查、安全注意事项）。

**使用手册（安装/接入/开关/治理四步/排障）：`docs/whaleaudit-使用手册.md`**——在别的项目接入时从这里开始。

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
  <version>0.3.3</version>
</dependency>
```

Druid filter 短名 `whaleAudit` 与全部 `whale.audit.*` 配置键保持不变，无需改动。
<!-- legacy-refs:end -->

- 模块：`whaleaudit-core`（Filter/SPI/规则/缓存/配置/指标，运行时依赖 Druid 1.2.25 + SLF4J，外加一个**有据偏离**的 commons-lang3——原因见下）、`whaleaudit-demo`（Spring Boot 2.7.18 + H2，6 场景可重放 harness，CI 可跑）。
  - commons-lang3 说明：Druid 1.2.25 的 `SQLExprParser.parseSelectItemIdentifier` 在方法体内使用 `org.apache.commons.lang3.tuple.Pair`，但该依赖在其 pom 中被声明为 `optional`。特定 select-item 解析路径（含 Oracle ROWNUM 三层包裹——WH005 必须识别的形态）在无 commons-lang3 时会抛 `NoClassDefFoundError`，故 whaleaudit-core 显式声明。看到 core 的依赖树里多出 commons-lang3 属预期，请勿在依赖收敛时剔除。
- Java 版本：编译 target 1.8，任意 ≥8 运行时可用（CI 上以 JDK21 验证）。

## 1. Quick Start

### 方式 A：`filters=` 短名（非 Spring / 通用）

core 的 `META-INF/druid-filter.properties` 已注册短名 `whaleAudit`，任何能配 Druid `filters=` 的接入点直接用：

```properties
# Druid 数据源配置（推荐链序：whaleAudit 在 wall 之前，wall 阻断的 SQL 也先被审计观测）
druid.filters=stat,whaleAudit,wall
```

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
    ds.setFilters("stat,whaleAudit,wall");      // 短名注册，无需手工 addFilter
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

完整可运行示例见 `whaleaudit-demo`（`AuditBlockClassifier` + 6 场景 harness）。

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
| `RETURNING *`（PG）的 **DELETE** 投影 | ❌ 仍不检查（Druid `PGDeleteStatement` 无结构化访问器） | 无 |
| `MERGE INTO ... USING ...` | ✅ **已检查**（0.3.4 修复：纳入遍历，USING 子查询与 ON 条件均判定；INTO 目标表与 WH001 刻意不判，见下） | — |
| 表值函数 / `VALUES` 表源 / `LATERAL` 子查询 | ❌ 不下降 | ✅ 计入 `UnknownNodeCounts` |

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

**剩余缺口（声明已知，不宣称覆盖）**：DELETE 的 `RETURNING *`、表值函数/LATERAL。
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
| `whale.audit.explain.sample-threshold` | `10` | 同 SQL 模板观测多少次后开始采样计划 |
| `whale.audit.explain.rate-limit` | `10` | 限流：每秒最多 `EXPLAIN` 次数 |
| `whale.audit.explain.queue-size` | `1024` | 采样队列容量（满即丢弃并计数） |
| `whale.audit.explain.cache-ttl-seconds` | `300` | 计划缓存 TTL |
| `whale.audit.explain.cache-max-entries` | `2000` | 计划缓存容量 |
| `whale.audit.explain.negative-memory-ttl-seconds` | `1800` | 悲观记忆 TTL；**必须 > cache-ttl-seconds**（否则装配 fail-fast） |
| `whale.audit.explain.max-tracked-fingerprints` | `10000` | 指纹表容量上限 |

MVP 规则默认级别：WH001=error（归属矩阵下 demo 降 warn 观测）、WH002=warn、WH003=error、WH004=warn、WH005=warn、WH006=warn、WH007=warn、WH008=off。
热加载：外部文件 30s 定时检测 + 手动触发（`WhaleAuditFilter.reload()`，可挂 JMX）；变更即时生效并整体失效缓存。
规则与 wall 的重叠归属（唯一 owner 原则）见设计文档 §4.1 及 `whaleaudit-demo/src/main/resources/application.yml` 注释。

## 5. 运维

### JMX

ObjectName：`whale.audit:type=Metrics,ds=<dataSourceId>`（多数据源不冲突）；注册失败降级为仅周期日志，不阻断。
MXBean：`io.github.boyingliu01.whaleaudit.metrics.AuditMetricsMXBean`（`reload()` 可经 JMX 显露为手动热加载入口）。

**执行计划指标（0.4 新增，仅 `explain.enabled=true` 时注册）**：
ObjectName：`whale.audit:type=PlanMetrics,ds=<dataSourceId>`，MXBean
`io.github.boyingliu01.whaleaudit.explain.PlanMetricsMXBean`（20 个只读属性）。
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
| `CallbackCoverageGapCount` | 取不到 SQL 的回调调用（盲区信号，非 0 需排查） |
| `NegativeCacheHits` | 负缓存命中数 |
| `CacheHits` / `CacheMisses` / `CacheEvictions` | 模板缓存命中/未命中/淘汰 |
| `InternalErrorCount` | 审计器内部异常（fail-open 同步计数，应恒为 0） |
| `ProbeMismatchCount` | 首连 dbType 探测不匹配（配置方言与真实库不符；mysql 裸版本串如 `5.6.51` 自 0.3.1 正常匹配）。处置 playbook 见使用手册 §6.2.1 |
| `UnknownNodeCounts` | 遍历未下钻的 AST 节点类型计数（G4）。0.3.1 起普通 `FROM t` 表源与 `SQLIntervalExpr` 不再计入——**语义变更，非 0 即告警类看板请重拍基线（升级后该指标预期趋近 0，请将其告警基线重置为新稳态）**；语义与分类表见使用手册 §6.2.1（与代码白名单双向锁定） |

周期汇总日志：5 分钟一次（`whaleAudit metrics[ds=...]` 单行全量）。

### 日志限流语义

- `whale.audit.violation`（WARN）：违规上报。首见详报（结构化单行：ruleId/level/fingerprint/dbType/tables/desc/suppressedBefore）；同模板（参数化指纹 × ruleId × dbType）**5 分钟窗口限流 1 条**，窗口过期后下一命中重新输出并携带上一窗口抑制数；
- `whale.audit.parse`（WARN）：解析失败上报。按原始 SQL 哈希限流，同样 5 分钟窗口 1 条。用 WARN 而非 ERROR，避免触发应用侧错误告警联动；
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

# 覆盖率（core，jacoco 0.8.12）：行/分支覆盖率报告，不设硬阈值
mvn -pl whaleaudit-core verify
# 报告：whaleaudit-core/target/site/jacoco/index.html（jacoco.csv 供流水线采集）
```

demo 可独立运行（场景断言失败 → 退出码非 0；场景 5 为分阶段治理端到端，场景 6 为 dialog-survey 真实 SQL 端到端）：

```bash
# 版本号取自 VERSION 文件（勿在文档写死，见上文 D-02 说明）
java -jar whaleaudit-demo/target/whaleaudit-demo-$(cat VERSION).jar           # 全部场景
java -jar whaleaudit-demo/target/whaleaudit-demo-$(cat VERSION).jar scenario5 # 单场景重放（治理 rollout）
```

退出码语义：`0`=全部断言通过；非 `0`=失败（拼错场景名会明确报错并列出合法值，**不会**静默跳过全部场景）。

当前 core 覆盖率基线：见 `whaleaudit-core/target/site/jacoco/jacoco.csv`（不在此写死数字，避免版本间腐化）。

### 门禁护栏（`io.github.boyingliu01.whaleaudit.gate` 包）说明

`gate` 包下的 ResidualNamespaceTest / DruidFilterRegistrationTest / ExemptionReviewTest 是**本地质量护栏**：

- 权威静态门禁在 XP-Gate 工具链；这些测试可被 `-DskipTests` 整批跳过，CI 不得对 core 模块加 `-DskipTests` 跑 verify。
- 依赖 `.git` 存在（`git ls-files` / `git status` 取扫描集）。从 ZIP/tarball 源码分发形态构建时这两类测试会失败，属预期边界，不代表代码损坏。
- `ExemptionReviewTest` 要求提交前 `.java` 工作树与索引一致（未暂存/未跟踪的 `.java` 会判失败），请在 `git add` 之后运行 verify。
- `exemptions.yaml` 的 `reviewBy`（当前 2027-10-09）到期未复核时构建会红：这是年度复核提醒而非构建损坏。续期方式 = 逐条复核豁免是否仍必要，保留者更新 `reviewBy`，失效者删除条目与对应源码标记。维护责任归属：whaleaudit-core 模块 owner。

## License

[Apache-2.0](LICENSE)
