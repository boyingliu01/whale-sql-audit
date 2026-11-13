# 设计文档：whaleAudit PostgreSQL 一等方言支持（v0.7.0.0）

**Sprint**：`sprint-20261030-72` · 分支 `sprint/2026-10-31-01`
**基线**：`main @ 1b0dba9`（版本 0.6.1.0）
**前置**：[requirements-reviewed.json](../../.sprint-state/phase-outputs/requirements-reviewed.json)（R1 需求评审 7 轮，3 专家 APPROVED，100% 共识）
**需求原文**：[requirements-review-input.md](../../.sprint-state/phase-outputs/requirements-review-input.md)（rev7）

---

## 0. R2 第 1 轮评审处置

第 1 轮汇总：APPROVED 2 / REQUEST_CHANGES 1（0 Critical / 5 Major / 12 Minor）。技术席 5 项 Major 已按下表逐项内化；其余 Minor 中可测性项同步补入测试计划。

| 编号 | 意见 | 处置 |
|---|---|---|
| MC-01 | `getBytes(UTF_8).length` 分配整串副本 | 改为「字符数前置粗筛 + 扫描中按 code point 累计 UTF-8 字节」，零整串副本（§5.2） |
| MC-02 | Seq Scan 与有效索引并存时语义不明 | 明确为「任一 Seq Scan → NONE」的有意保守判定，补混合夹具与测试（§5.3） |
| MC-03 | 工厂 mismatch 计数依赖调用次数 | 补 Filter 生命周期约束、一次性语义与独立实例测试；明确重复调用不在支持范围（ADR-004） |
| MC-04 | 非法超时回落与 `readPositiveInt` 口径混淆 | WARN 文案区分「未配置/非法」，说明 explain 配置不参与热加载；文档给推荐生产范围（ADR-005） |
| MC-05 | 重复键取首次可能掩盖结构 | 按 rev7 固定取首次；补重复 `Plan`/`Node Type` 契约测试，并记录替换解析器时的适配要求（§5.2） |

Minor 处置：A-MINOR-01（解析器版本注释）、A-MINOR-02（`possibleKeys` 语义说明）、A-MINOR-03（M1 临时版本标识）、B-MINOR-06（Druid 形状回归）、B-MINOR-08（边界组合显式用例）、B-MINOR-09（块注释锚点）、B-MINOR-10（非 SQLException 归还）、B-MINOR-11（JMX 旧字段不变）、B-MINOR-12（M2 环境前置提前）、C-MINOR-03（推荐超时范围）、C-MINOR-04（完整索引名排查路径）均已写入对应章节。

---

## 一、目标与不变量

把 PostgreSQL 从「部分解析适配」提升为与 MySQL 同级的一等方言，覆盖静态审计与执行计划两条链路：

1. **M1 静态能力**：方言配置/探测/缓存键、WH001–WH008 在 PG 语法下的正确性、RETURNING 恢复、dollar-quote 指纹归一化、SQL 染色锚点、文档与版本。
2. **M2 计划能力**：`EXPLAIN (FORMAT JSON)` 采集、内置 JSON 解析、PG 计划到 `PlanResult` 的映射、WH006 佐证、WH009 全表扫描、有效方言推导、demo/e2e、真实 PG 清单与可选 `pg-real` profile。

**不可违反的不变量**：

| 编号 | 不变量 |
|---|---|
| INV-1 | MySQL 行为零回归：既有 1144 例断言不改，所有新增行为以方言为门或默认关闭 |
| INV-2 | 采集是旁路增强：任何失败 fail-open，不向业务主路径抛异常、连接恰归还一次 |
| INV-3 | 默认关闭：`explain.enabled=false` 时与 0.6.1.0 完全一致（零 I/O、零线程、零连接） |
| INV-4 | 证据/日志/JMX 不含原始 SQL 与字面量（SF-5） |
| INV-5 | `rules` 层保持纯 AST、零 DB 依赖；`explain` 不依赖 `rules`/`filter` |
| INV-6 | JSON 解析器只解析 EXPLAIN 子集；任何结构异常返回 `PlanResult.unknown()`，不抛出 |

---

## 二、现状与改动面

### 2.1 静态链路（已有基础，本次补齐）

| 组件 | 现状 | 本次改动 |
|---|---|---|
| `probe/DbTypeProbe` | 已支持 `postgresql` 版本查询与产品名匹配 | 仅补测试（AC-001/AC-002），无行为改动 |
| `config/ConfigValueParser` | `SUPPORTED_DB_TYPES` 已含 `postgresql` | 无改动，补大小写/空白测试 |
| `sql/ReturningStripper` + `SqlParser` | 已实现 PG 顶层 RETURNING 剥离恢复 | 保持；补 RETURNING 矩阵（AC-006） |
| `rules/AstWalker` | 已覆盖部分 PG 容器 | 补 `UPDATE.getFrom()`、`DELETE.getUsing()`、`ON CONFLICT` WHERE、LATERAL 下钻、unknown 分类（AC-003/AC-004） |
| `fingerprint/SqlFingerprints` | 直接调用 Druid 参数化 | 解析前统一 dollar-quote 归一化（AC-008） |
| `attribution/SqlMarking` | 默认只允许 mysql；标记追加在 SQL 末尾 | PG 显式加入白名单；**锚点语义按方言为门**：PG 走「尾分号前 / 尾注释前」，MySQL 维持 0.6.x 的末尾追加（AC-009） |

### 2.2 采集链路（MySQL 专用，本次抽象）

| 组件 | 现状 | 本次改动 |
|---|---|---|
| `PlanCollector` | 字段类型 `ExplainPlanParser`；前缀固定 `EXPLAIN `；只认 vendor 1044/1142 | 字段改 `PlanParser` 接口；按有效方言选前缀；PG `setQueryTimeout`；按 SQLState 分类 |
| `PlanAdmission` | 只接受 mysql/mariadb；用 `DbType.mysql` 解析 | 接受 mysql/postgresql；PG 要求恰好一条 SELECT；新增 `planMultiStatementSkipped` |
| `PlanCollectorFactory` | 硬编码 `new ExplainPlanParser()`；不接收 dbType | 接收 `DbType`，解析有效方言，按方言选解析器；mismatch/timeout 一次性计数与 WARN |
| `PlanMetricsSink` | 无方言冲突/多语句/超时非法计数 | 新增 3 个计数器（M2） |
| `ExplainConfig` | `dialect` 默认 mysql，无法区分「未配置」 | 增加 `dialectExplicit` 标志与 `queryTimeoutSeconds` |

---

## 三、架构决策（ADR）

### ADR-001：`cache → sql` 窄化依赖（承接需求 rev7）

- **决策**：dollar-quote 重写器 `PgDollarQuoteRewriter` 放 `sql` 层（包私有），`fingerprint` 包（归 `cache` 层）只 import `SqlParser`，调用 `SqlParser.normalizeForDialect`。`architecture.yaml` 中 `cache.allowed_imports` 由 `[api]` 改为 `[api, sql]`。
- **单一调用链**：`SqlFingerprints.parameterize(String, DbType)` → `SqlParser.normalizeForDialect(String, DbType)` → `PgDollarQuoteRewriter.rewrite(String)`。`SqlFingerprints` 不直接引用重写器，也不重复实现词法扫描。
- **两层防线**：
  1. 编译期：`ArchitectureConstraintTest` 断言 `cache` 对 `sql` 的 import 白名单**恰好只有 `SqlParser`**；负向用例注入 `import ...PgDollarQuoteRewriter` 必须失败。重写器包私有，cache 在编译期本就无法引用。
  2. 文本级：AC-008 标识符扫描覆盖 static import / 全限定调用 / 换行；剥离注释后按词边界匹配 `PgDollarQuoteRewriter`，除定义文件自身外只允许 `SqlParser.java` 命中，`SqlFingerprints.java` 必须 0 次。
- **反向约束**：`sql` 层禁止 import `cache`/`fingerprint`/`explain`；`ArchitectureConstraintTest` 增加负向用例。
- **回退**：若评审否决，回退方案 (a)：重写器迁入独立 `text` 微层（`allowed_imports=[api]`），同步 `architecture.yaml`。只涉及一个类与其测试，无数据迁移。
- **清理成本**：移除 PG 支持时删除重写器与测试、撤回 `architecture.yaml` 一行声明；指纹回到「dollar-quote 不归一化」的已知盲区，无缓存迁移。

### ADR-002：`PlanParser` 接口与方言选择

- **决策**：`explain` 层新增包私有接口 `PlanParser { PlanResult parse(ResultSet rs); }`。`ExplainPlanParser`（MySQL）与新增 `PostgresExplainPlanParser` 实现它；`PlanCollector` 只依赖接口。
- **选择点**：`PlanCollectorFactory.build` 按有效方言选择实现。不把方言判断散落进 `PlanCollector`，避免「解析器与 SQL 前缀来自两处真相」。
- **接口不进 `api`**：`PlanParser` 依赖 JDBC `ResultSet`，属采集内部契约，不是 SPI。
- **MySQL 零改动**：`ExplainPlanParser` 仅增加 `implements PlanParser`，解析逻辑不改。

### ADR-003：PG 计划使用 `EXPLAIN (FORMAT JSON)` + 内置 JSON 解析

- **决策**：遵循 DR-002。PG 采集 SQL 固定 `EXPLAIN (FORMAT JSON) <原语句>`，绝不 `ANALYZE`；MySQL 仍为 `EXPLAIN <原语句>`。
- **内置解析器**：`PgPlanJsonParser`（包私有）把 EXPLAIN JSON 子集解析为 `PgJsonValue` 树；`PostgresExplainPlanParser` 取第一列文本并调用它；`PostgresPlanNormalizer` 负责计划树到 `PlanResult` 的映射。三层职责分离：**词法/结构 → JDBC 边界 → 语义映射**。
- **上限（固定常量，不加配置面）**：输入 ≤ 1 MiB（UTF-8 字节）、深度 ≤ 100、节点数 ≤ 10000。`<=` 接受、`>` 拒绝为 `unknown`。上限在解析入口统一执行，避免各层重复判断。
- **失败语义**：任何异常/超限/类型不符 → `PlanResult.unknown()`，不抛异常。重复键取首次出现（`LinkedHashMap.putIfAbsent` 语义），替换解析器时必须显式适配该语义。
- **备选**：引入 Jackson（新增运行时依赖，违背 DR-002）→ 否决；PG 文本计划（格式随版本漂移）→ 否决。

### ADR-004：有效方言在 Filter 装配期解析一次

- **决策**：新增包私有值对象 `EffectiveDialect`，在 `PlanCollectorFactory.build` 中由「显式 `explain.dialect` + `AuditConfig.dbType`」解析一次，注入 `PlanCollector` 与 `PlanAdmission`。
- **理由**：有效方言是实例级常量，不是每请求变量；在装配期固定后，采集路径只做字符串比较，且 mismatch WARN 天然「每 Filter 实例 × 每数据源一次」。
- **`ExplainConfig` 保留显式意图**：新增 `dialectExplicit` 布尔标志（`fromProperties` 用原始键是否存在判定），`getDialect()` 保持返回显式值或默认 `mysql`。这样「未配置」与「显式写 mysql」可区分，且不破坏既有构造器/Builder 调用点。
- **解析规则**（与 REQ-001 逐条对应）：
  - `dbtype = normalize(whale.audit.dbtype)`：缺省 mysql；mariadb→mysql；postgresql→postgresql；其他→other。
  - `explicit = normalize(explain.dialect)`；`effective = explicit`（若非空）否则 `dbtype`。
  - 若 `explicit` 非空、`dbtype` ∈ {mysql,mariadb,postgresql} 且规范化后不同 → mismatch=true（仍以 explicit 为准）；`dbtype=other` 不触发 mismatch。
  - `effective ∉ {mysql, postgresql}` → 不采集、不借连接、`planUnsupportedDialect` +1。
  - mismatch 与 unsupported 正交，同一请求可同时命中。
- **生命周期约束（回应 MC-03）**：Druid `Filter.init(DataSourceProxy)` 对每个 Filter 实例的每个数据源恰好调用一次；`WhaleAuditFilter.initSidecars` 只在该方法内调用一次，配置热加载只刷新规则级别、不重建 sidecar。因此 mismatch 计数在工厂内恰好「每 Filter 实例 × 每数据源一次」。本版不预留重复初始化路径；若未来引入重建，必须改为以 `(filterInstanceId, dataSourceId)` 为键的幂等计数。测试用两个独立 Filter 实例断言各 +1；同一实例重复调用工厂不在支持范围。

### ADR-005：查询超时配置语义

- **决策**：新增 `whale.audit.explain.query-timeout-seconds`，默认 `0`（不改 MySQL 行为）。trim 后只接受 `^[0-9]+$`，有效范围 1..86400；`0` 不调用 `setQueryTimeout`；负数、小数、科学计数法、空白、>86400、超出 int 范围 → 回落 0，`planQueryTimeoutInvalid` +1 且 WARN 一次。
- **实现落点**：`ExplainConfigValues.readQueryTimeoutSeconds` 返回「值 + 是否非法」的不可变小对象；`ExplainConfig` 保存 `queryTimeoutSeconds` 与 `queryTimeoutInvalid`。`PlanCollectorFactory` 在装配时发现 invalid 就计数并 WARN（每实例一次），`PlanCollector` 只负责在 `seconds > 0` 时调用 `Statement.setQueryTimeout`。
- **为什么不用 `readPositiveInt`**：它会接受 `+5`、拒绝 0、无上限，与需求口径不符；独立解析器让「合法/非法」可精确断言。
- **可观测性（回应 MC-04）**：WARN 文案固定为 `whale.audit.explain.query-timeout-seconds 非法（原值 <trim 后原文，截断 32 字符>），已按 0 处理（驱动默认）`；**未配置不计数、不告警**，因此日志可区分「未配置」与「配置非法」。`ExplainConfig` 只在 `Filter.init` 解析一次，explain 配置不参与热加载，`planQueryTimeoutInvalid` 不会因热加载重复触发。使用手册给出生产推荐范围 5–30 秒，并说明 86400 仅作上限保护。

---

## 四、静态链路详细设计（M1）

### 4.1 规则遍历补齐

`AstWalker` 的注册表按锚定类型分发。本次只增加/修正**下钻**，不新增规则：

| 锚点 | 新增下钻 |
|---|---|
| `SQLUpdateStatement` | `getTableSource()` 之外补 `getFrom()`（PG `UPDATE ... FROM`） |
| `SQLDeleteStatement` | 补 `getUsing()`（PG `DELETE ... USING`） |
| `SQLInsertStatement` | `getQuery()` 之外补 `ON CONFLICT ... DO UPDATE SET` 的值表达式与 `ON CONFLICT ... WHERE` |
| `SQLSelect` / 查询块 | 补 `getWithSubQuery()`（CTE 附着于 DML 时也要遍历） |
| `SQLExprTableSource` | 若 `getExpr()` 为 `LATERAL` 的 `SQLMethodInvokeExpr`，遍历 owner 与参数（`SQLQueryExpr` 内的子查询进入规则） |

**LATERAL 判定（精确形状）**：右源为 `SQLExprTableSource`，且其 `expr` 为 `SQLMethodInvokeExpr` 且 `methodName` 等于 `"LATERAL"`。只有该形态下的 `ON true` 才被 WH003 豁免；非 LATERAL 的 `JOIN b ON true` 仍命中。LATERAL 的参数 `SQLQueryExpr` 正常下钻，内部 `SELECT *`、函数包裹列照常判定，且不计 `unknownNodes`。

**unknown 分类**：`PGTypeCastExpr`、JSON 运算符、数组字面量、双引号标识符、RETURNING 进入已知分类白名单。容器节点**下钻**：数组字面量元素按表达式遍历；`PGTypeCastExpr` 遍历其内部表达式；JSON 运算符按二元表达式遍历两侧。分类表与使用手册同步。

**遍历清单（与 AC-004 一一对应）**：`SQLUpdateSetItem` 值表达式、`UPDATE.getFrom()`、`DELETE.getUsing()`、`SQLSelect.getWithSubQuery()`、`SQLInsert` 的 `ON CONFLICT SET/WHERE` 与 `RETURNING`、`SQLExprTableSource` 的 LATERAL 参数、`PGTypeCastExpr`、JSON 运算符、数组字面量、`FETCH/OFFSET`。每一项在 `PostgresTraversalTest` 中至少一个用例。

### 4.2 RETURNING 矩阵

保持 `ReturningStripper` 现有实现，仅在测试中固化 REQ-003 表格：

| 形态 | 预期 |
|---|---|
| `UPDATE/INSERT ... RETURNING *` / `id` | 直接解析成功；`getReturning()` 可见；`*` 触发 WH002 |
| `DELETE ... RETURNING *` | 直接解析成功；`*` 触发 WH002 |
| `DELETE ... RETURNING id` | 直接失败 → 剥离恢复；`parseRecovered` +1；RETURNING 不参与规则 |
| `WITH x AS (DELETE ... RETURNING id) SELECT ...` | 解析失败；`parseFail` +1；fail-open 放行；已知盲区 |
| 任意多语句 | 解析失败；fail-open；采集侧另行拒绝 |

`SqlParser` 的恢复路径仍只在 `DbType.postgresql` 下启用，外抛始终是首次异常。

### 4.3 dollar-quote 指纹归一化

- `PgDollarQuoteRewriter.rewrite(String)`（`sql` 包，包私有）：
  - 识别 `$$...$$` 与 `$tag$...$tag$`，`tag` 满足 `[A-Za-z_][A-Za-z0-9_]*`；
  - 跳过单/双/反引号字符串、行注释、块注释（复用 `SqlLexicalSkipper` 的区间语义）；
  - 重写为单引号字面量，内部 `'` 双写，**保留内容**（尤其前导 `%`）；
  - `$1`/`$2` 等位置参数不重写；未闭合 dollar-quote 原样保留，由解析失败兜底。
- `SqlParser.normalizeForDialect(String sql, DbType dbType)`：仅 `postgresql` 调用重写器，其他方言原样返回。该方法同时供 `parse` 前置使用（保证解析与指纹看到同一文本），但不改变 `parse` 的异常契约。
- `SqlFingerprints.parameterize(String, DbType)`：先 `SqlParser.normalizeForDialect`，再 `ParameterizedOutputVisitorUtils.parameterize`；失败返回 null。

**行为断言**：`LIKE $$%x$$` 与 `LIKE $$%y$$` 指纹一致；参数化输出不含字面量；`$1` 原样；`E'it\\'s'` 不受影响；MySQL 金样不变。

### 4.4 SQL 染色锚点

**方言为门（零回归，INV-1）**：锚点语义**只对 `postgresql` 生效**。MySQL/MariaDB 继续走
0.6.x 的 `sql + marker`（标记追加在 SQL 末尾），判定与文本逐字节不变。理由：既有方言的
下游（采集、报表、外部消费者）可能依赖「标记在末尾」这一形态，锚点变化会静默改变
MySQL 上标记的位置。方言为门由 `SqlMarking.usesAnchoredSemantics(DbType)` 收敛为
单一判定点，MySQL 侧的行为差异由 `MySqlBehaviourBaselineTest` 与
`SqlMarkingAnchorTest` 的 MySQL 金样用例共同守护。

PG 方言下 `SqlMarking.apply` 在通过全部跳过检查后，不再简单 `sql + marker`，而是调用
`appendMarker(sql, marker)`：

1. 从尾部向前跳过空白与尾部注释（行注释/块注释）；
2. 若有效末尾是 `;`，标记插在 `;` **之前**；
3. 否则若存在尾部注释，标记插在**注释之前**；
4. 否则追加到末尾。

扫描复用 `SqlLexicalSkipper`，保证注释/引号内的 `;` 不被误判。多语句、解析失败、语句类型不在策略内仍不染色；`WITH ... DELETE/UPDATE/INSERT` 不按 SELECT 处理。染色后必须是单条可执行语句（H2 PG 模式验证）。

**锚点测试补充（回应 B-MINOR-09）**：尾部块注释 `SELECT 1 /* c */`、块注释内含 `;`、行注释内含 `;`、未闭合块注释（解析失败 → 不染色）、`SELECT 1; /* c */`。断言标记位于注释之前、语句仍为单条。

**幂等判定同样按方言分流**：PG 侧「已染色」= 全文最后一个标记注释位于语句尾部
（`SqlTailAnchor.isTailOnly`）；MySQL 侧沿用 0.6.x 的正则口径。两侧都要求标记是
<b>最后一个</b>标记——被伪造在语句中部的标记不算已染色。

### 4.5 配置与文档（M1）

- `whale.audit.dbtype=postgresql` 已在 `ConfigValueParser.SUPPORTED_DB_TYPES` 中，无需改代码；补大小写/空白测试。
- 缓存键已含方言段；补断言。
- README/使用手册/CHANGELOG 描述 M1 能力与 M1 试用限制：`explain.dialect=postgresql` 在 M1 走「不支持方言」路径，PG 数据源应保持 `explain.enabled=false`（或显式 `postgresql` 跳过采集）。CHANGELOG 的 M1 条目使用 `0.7.0.0-M1` 临时标识（不写 `VERSION`），M2 完成后统一为 `0.7.0.0`（回应 A-MINOR-03）。
- M1 不新增 `explain` 包内的解析/映射/采集类（AC-024）。

---

## 五、计划链路详细设计（M2）

### 5.1 采集流程

```
ExplainSidecar 采样线程
  └─ PlanCollector.collect(request)                    // fail-open 总兜底
       ├─ PlanAdmission.admit(request, effectiveDialect)
       │    ├─ effective ∉ {mysql, postgresql} → planUnsupportedDialect
       │    ├─ SQL 摘要/原文缺失 → planSqlUnavailable
       │    ├─ 全 SELECT 判定失败 → planNonSelectSkipped
       │    └─ PG 且语句数 != 1 → planMultiStatementSkipped
       ├─ cache.get(planKey) / circuitBreaker.allowRequest()
       ├─ doCollect: provider.borrow()
       ├─ runExplain:
       │    ├─ InternalSqlMarker.mark()
       │    ├─ statement.setQueryTimeout(seconds)  // 仅 seconds > 0
       │    ├─ statement.executeQuery(prefix + sql)
       │    │    prefix = "EXPLAIN "            (mysql)
       │    │           = "EXPLAIN (FORMAT JSON) " (postgresql)
       │    └─ parser.parse(rs) → PlanResult
       └─ reportOutcome: 写缓存 + 写负向记忆 + 熔断 + 指标
```

**PG 单语句策略**：`EXPLAIN (FORMAT JSON)` 在数据库侧只接受单条语句；提前拒绝可避免一次注定失败的连接占用。MySQL 继续接受多条 SELECT（零回归）。

**失败分类**：

| 条件 | FailureKind |
|---|---|
| MySQL vendor 1044/1142 | `PERMISSION_DENIED` |
| PG `SQLState == "42501"` | `PERMISSION_DENIED`（一次性 WARN） |
| PG `SQLState == "57014"`（取消/超时） | `COLLECT_ERROR`（与 H2 42001 有意合并） |
| 其他 `SQLException` | `COLLECT_ERROR` |
| 非 SQLException | `UNEXPECTED` |

### 5.2 PG JSON 解析器契约

**层结构**：

- **维护边界（回应 A-MINOR-01）**：`PgPlanJsonParser` 类注释固定写明「仅针对 EXPLAIN (FORMAT JSON) 子集与 PG 13–16 实测形状；不承诺完整 JSON 规范」；`PostgresExplainPlanParser` 是替换边界——未来换成熟 JSON 库只替换 `PgPlanJsonParser`，输出契约（`PgJsonValue` + 上限 + 取首次键）不变。
- `PgJsonValue`（包私有）：`Type {OBJECT, ARRAY, STRING, NUMBER, BOOLEAN, NULL}` + 对象 `LinkedHashMap<String,PgJsonValue>` / 数组 `List<PgJsonValue>` / 标量值。只读。
- `PgPlanJsonParser`（包私有）：单遍递归下降解析器；入口 `static PgJsonValue parse(String text)`。
  - **字节上限**：先用 `text.length() > 1_048_576` 快速拒绝（UTF-8 字节数 ≥ 字符数，字符数已超上限则必然超限）；随后在字符扫描中按 code point 累计 UTF-8 字节数（1/2/3/4 字节），累计值 > 1 MiB 立即返回 null。**不调用 `getBytes(UTF_8)`，不分配整串副本**（回应 MC-01）。
  - 解析过程中维护深度（>100 返回 null）与节点数（>10000 返回 null）；
  - 重复键保留首次出现；**该语义按 rev7 固定**，契约测试必须覆盖重复 `Plan` 与重复 `Node Type` 两类；PG 官方 EXPLAIN 不产生重复键，若未来版本出现，取首次可能掩盖后值——替换解析器时必须显式适配「取首次」，并在 REQ-009 重评中复核（回应 MC-05）。
  - 任何非法字符、截断、非法转义返回 null；
  - **不抛异常**（内部可抛包私有 `ParseException`，入口 catch）。
- `PostgresExplainPlanParser implements PlanParser`：
  - **行定位由采集层负责**：本类**只读当前行**，不再调用 `rs.next()`。采集层（`PlanCollector#readPlan`）负责那一次 `next()` 与「无行 → `PlanResult.unknown()`」的判定；可观测行为与本节原描述一致（没有行时同样是 unknown）。
    - 为什么不能由本类再调一次：采集层已经先行做过一次 `next()`，本类再调就会**跳过第一行**——PG 的 `EXPLAIN (FORMAT JSON)` 结果集**只有一行**（整棵计划树放在第一列），跳过它意味着永远读到「无行」→ 恒定 unknown，PG 佐证能力整体失效。
    - 因此实现方只读**当前行**（`rs.getString(1)`），null/空 → unknown；
  - `PgPlanJsonParser.parse` 返回 null → unknown；
  - 根必须是数组且非空，取 `[0]` 对象，取 `Plan` 对象；缺任意一层 → unknown；
  - 交给 `PostgresPlanNormalizer.normalize(Plan)`；映射过程中类型不符 → unknown。
- `PostgresPlanNormalizer`（包私有）：见 5.3。

**读取字段**：`Node Type`（string）、`Plan Rows`（number，缺失允许=0）、`Index Name`（string，缺失=null）、`Index Cond`（string，仅判存在）、`Plans`（array）。其他字段忽略。类型不符（如 `Plan Rows` 为字符串、`Index Name` 为数字、`Plans` 非数组）→ 整个计划 unknown。

**夹具**：

| 文件 | 用途 | 断言 |
|---|---|---|
| `fixtures/pg/plan-60-nodes.json` | 主夹具 | 精确 60 节点、深度 6；含 `Nested Loop → Bitmap Heap Scan → Bitmap Index Scan` 与一个 `Seq Scan` |
| `plan-hash-join.json` | 容器下钻 | `Hash Join` 子节点被访问 |
| `plan-merge-join.json` | 容器下钻 | `Merge Join` 子节点被访问 |
| `plan-gather.json` | 容器下钻 | `Gather` 子节点被访问 |
| `plan-subquery-scan.json` | 容器下钻 | `Subquery Scan` 子节点被访问 |
| `plan-cte-scan.json` | 容器下钻 | `CTE Scan` 子节点被访问 |
| `plan-mixed-seq-index.json` | 混合计划 | 同时含 Seq Scan 与带 `Index Cond` 的 Index Scan；断言 `indexUsage=NONE`、`accessType=ALL` |

**模糊测试**：固定种子 1000 条随机截断/插错字节输入，断言不抛异常且返回 unknown。不做墙钟断言；单次 <5 ms 仅作为设计目标写入文档。

**边界用例（显式列出，不依赖随机，回应 B-MINOR-08）**：UTF-8 字节数恰为 1 MiB（接受）/ 1 MiB+1（拒绝）、多字节字符跨字节边界；深度 100（接受）/ 101（拒绝）；节点数 10000（接受）/ 10001（拒绝）；合法 JSON 前缀 + 任意截断；重复 `Plan` / 重复 `Node Type`（取首次）。

### 5.3 计划映射（`PostgresPlanNormalizer`）

前序遍历（先序深度优先），累计：

| 节点 | 贡献 |
|---|---|
| `Seq Scan` / `Parallel Seq Scan` | `hasSeqScan=true`；`estimatedRows=max(Plan Rows)`（仅这些节点） |
| `Index Scan` / `Index Only Scan` / `Bitmap Index Scan` 且有 `Index Name` | 索引节点；记录 `Index Name` |
| 索引节点且 `Index Cond` 存在 | `hasEffectiveIndex=true`；首个有效节点名 → `usedKey` |
| `Bitmap Heap Scan`、`Nested Loop`、`Hash Join`、`Merge Join`、`Gather`、`Subquery Scan`、`CTE Scan`、`Append`、`Sort`、`Aggregate` 等 | 容器，递归子节点 |
| 未知 `Node Type` | 中性容器：递归子节点，但不贡献判定 |

**输出规则**：

- `indexUsage`：有 Seq Scan → `NONE`；否则有有效索引节点 → `EFFECTIVE`；否则有索引节点但无 `Index Cond` → `FULL_INDEX_SCAN`；否则 `NONE`。
- `accessType`：有 Seq Scan → `ALL`；否则 `UNKNOWN`（不把 Index Scan 猜成 MySQL 的 range/ref）。
- **混合计划语义（回应 MC-02）**：当同一计划既有 Seq Scan 又有带 `Index Cond` 的 Index Scan（如 Nested Loop 一侧全扫、另一侧索引定位），按 REQ-007「任一 Seq Scan → NONE」**有意保守判定**。理由：WH006 的语境是「函数包裹列导致索引失效」，只要存在任意全表扫描路径就不能断言索引有效；WH009 的语义是「存在全表扫描且表大」，必须触发。新增 `plan-mixed-seq-index.json` 夹具与测试用例锁定该语义，并在文档中说明这是跨方言一致的保守口径。
- `usedKey`：首个有效索引节点的 `Index Name`。
- `possibleKeys`：遍历顺序收集索引名 → 单项截断至 64 字符（直接截断、不加省略符）→ 去重（保留首次出现）→ 取前 8 个。**截断只用于证据聚合与长度保护，不用于精确定位**；排查完整索引名时以数据库目录/真实计划为准（回应 A-MINOR-02 / B-MINOR-07 / C-MINOR-04）。
- `extra`：节点类型直方图（`NodeType xN; ...`，按首次出现顺序），不含 SQL/字面量。
- `Index Cond` 内容不落库、不入证据串。
- `estimatedRows` 只取 Seq Scan 最大值；无 Seq Scan 时为 0。

**WH009**：复用 `whale.audit.explain.rule.full-scan-rows-threshold`（默认 10000，跨方言共享）。`accessType==ALL` 且 `estimatedRows >= threshold` 才告警；缺失/0 不告警。WH006 只对 `indexUsage==EFFECTIVE` 降级，其余形态与无证据不降级。

### 5.4 配置与指标

**新增配置**：

| 键 | 默认 | 语义 |
|---|---|---|
| `whale.audit.explain.query-timeout-seconds` | `0` | 0=驱动默认；1..86400 秒；非法回落 0 并计数 |

**新增计数器**（`PlanDiagnosticsMetricsSink` + `PlanMetrics` + `PlanDiagnosticsMXBean`）：

| 计数器 | 触发点 | 语义 |
|---|---|---|
| `planDialectMismatch` | 装配期有效方言解析 | 显式方言与已知 dbtype 冲突；每 Filter 实例 × 数据源 +1 |
| `planMultiStatementSkipped` | PG 准入 | PG 多语句拒绝采集 |
| `planQueryTimeoutInvalid` | 装配期配置解析 | 超时配置非法；每实例 +1 且 WARN 一次 |

文档门禁：`MetricsDocConsistencyTest` 覆盖三个计数器；配置文档覆盖新键；README 区分 `planDialectMismatch`（配置冲突）与 `planUnsupportedDialect`（方言不可采集）。

### 5.5 装配改动

`WhaleAuditFilter.initSidecars` 调用改为：

```java
PlanCollectorFactory.assemble(dataSource, jdbcParams, dsId, ac.getDbType());
```

`PlanCollectorFactory.build`：

1. `ExplainConfig.fromProperties(jdbcParams)`；
2. `EffectiveDialect ed = EffectiveDialect.resolve(config, dbType)`；
3. mismatch → `metrics.planDialectMismatch(1)` + `WARN`（每实例一次）；
4. `config.isQueryTimeoutInvalid()` → `metrics.planQueryTimeoutInvalid(1)` + `WARN`（每实例一次）；
5. `PlanParser parser = "postgresql".equals(ed.effective()) ? new PostgresExplainPlanParser() : new ExplainPlanParser()`；
6. `new PlanCollector(config, provider, parser, cache, memory, breaker, clock, metrics, ed)`（9 参，低于 Checkstyle 上限 10）。

`PlanCollector` 保留 `config.getDialect()` 仅用于日志/诊断；准入与前缀选择一律使用 `EffectiveDialect`。

---

## 六、测试策略

### 6.1 M1

| AC | 测试类 | 要点 |
|---|---|---|
| AC-001 | `ConfigDbTypeTest` / `DbTypeProbeTest` / `CacheKeyTest` | PG 配置解析、大小写/空白、缓存键含方言、探测 MATCHED |
| AC-002 | `WhaleAuditFilterProbeTest` | MISMATCHED → WARN + per-datasource 计数；不拒绝启动 |
| AC-003 | `PostgresRuleRegressionTest` | 17 行用例表逐条断言精确规则集合；LATERAL 形状回归用例（Druid 升级时显式失败） |
| AC-004 | `PostgresUnknownNodesTest` + `PostgresTraversalTest` | unknown 精确计数；遍历清单逐项 |
| AC-005 | `PostgresParseMatrixTest` | 37 例成功/失败与实测一致；7 个失败 fail-open |
| AC-006/007 | `ReturningMatrixTest` / 既有 MySQL 金样 | 逐形态；MySQL 断言不改 |
| AC-008 | `PgDollarQuoteFingerprintTest` + `PgDollarQuoteCallSiteTest` | 指纹一致、`$1`、未闭合、MySQL 金样；标识符扫描仅 `SqlParser.java` 命中 |
| AC-009 | `SqlMarkingAnchorTest` | 9 类锚点 + 块注释/未闭合注释；H2 PG 模式执行成功；MySQL 不变 |
| AC-019 M1 / AC-020 M1 | 文档门禁 + `mvn verify` | 版本、README、使用手册、CHANGELOG |
| AC-024 | 流程检查 | M1 不新增 explain 解析/映射/采集类；`PlanCollector`/`PlanAdmission`/`PlanMetricsSink` 行为不变 |

### 6.2 M2

| AC | 测试类 | 要点 |
|---|---|---|
| AC-001b | `EffectiveDialectTest` | 7 组合矩阵；mismatch/unsupported 正交；一次性 WARN |
| AC-010 | `PgPlanJsonParserTest` / `PostgresExplainPlanParserTest` / `PgPlanNormalizerTest` | 字段契约、上限边界（1 MiB / 深度 100 / 节点 10000，`<=` 接受/`>` 拒绝）、9 类非法输入、重复键取首次、固定夹具、固定种子模糊 |
| AC-011 | `PlanAdmissionPgTest` | 单语句放行；多语句/非 SELECT/无 SQL/未知方言各自计数；MySQL 多 SELECT 保持 |
| AC-012 | `PlanCollectorPgTest` | 假 Connection/Statement：成功、SQL 异常、borrow 失败、超时、权限拒绝、**executeQuery 抛非 SQLException** 六条路径 close 恰一次、计数、熔断、无异常逃逸；超时 0/1..86400/非法值 |
| AC-013 | `ExplainH2PgIntegrationTest` | H2 42001 → `COLLECT_ERROR`，不抛出；装配/提交/借还 |
| AC-014 | `PostgresPlanMappingTest` | WH006 证据矩阵；**混合 Seq Scan + Index Scan → NONE**；usedKey/possibleKeys 截断去重 |
| AC-015 | `PostgresFullScanRuleTest` | WH009 矩阵（9999/10000/双 Seq Scan/0 行/非 ALL/无证据/关闭） |
| AC-016 | MySQL 既有 explain 测试 | 全部保持 |
| AC-023 | `ViolationDisposerPgPlanTest` | 注入 `PlanEvidence`：EFFECTIVE 降 INFO；NONE 保持；WH009 产出 WARN + `ruleViolations` |
| AC-017/018 | demo/e2e | `--mode pg`；stdout 标记；聚合器单测注入错误期望 → failed=1/退出码 1 |
| AC-019 M2 | `MetricsDocConsistencyTest` 等 | 三计数器、新配置键；**断言既有 JMX 字段未重命名/未删除**（回应 B-MINOR-11） |
| AC-021/022 | `PostgresChecklistConsistencyTest` | P0 九项齐全、命令+预期两列；来源表 |
| AC-025/026 | `pg-real` profile | 默认不激活；`WHALEAUDIT_PG_URL` 空白 → SKIPPED_NO_PG_URL；非空失败 → 测试失败 |
| AC-020 M2 | `mvn verify` | 覆盖率棘轮、架构、PMD/SpotBugs、CCN、文档 |

### 6.3 架构测试

`ArchitectureConstraintTest` 增补：

1. `cache` 对 `sql` 的 import 白名单**恰为** `SqlParser`；负向用例注入重写器 import 必须失败。
2. `sql` 层反向 import `cache`/`fingerprint`/`explain` 的负向用例必须失败。
3. 新增包若 `explain` 内新增子包，先在 `architecture.yaml` 归层（本次不新增子包，均在 `explain` 根下）。
4. **负向用例鲁棒性（回应 A-MAJOR-01）**：白名单校验由测试直接读取 `architecture.yaml` 与源码 import 行完成，不依赖构建工具或外部 archlint；测试内自带一个「注入非法 import 的合成样本」，断言校验器对其返回违规，防止门禁空转。该测试在 `mvn -pl whaleaudit-core test -Dtest='Architecture*'` 下可独立执行。

---

## 七、里程碑与切片

### M1 静态能力

| 切片 | 内容 | 验收 |
|---|---|---|
| M1-A | 方言配置/探测/缓存键/染色白名单 | AC-001、AC-002 |
| M1-B | PG AST 遍历补齐 + LATERAL + unknown 分类 | AC-003、AC-004 |
| M1-C | 解析/RETURNING 矩阵固化 | AC-005、AC-006、AC-007 |
| M1-D | dollar-quote 重写器 + 单一调用链 + 架构放宽 | AC-008、ADR-001 |
| M1-E | 染色锚点 | AC-009 |
| M1-F | 文档/版本 M1 + 完整 `mvn verify` | AC-019 M1、AC-020 M1、AC-024 |

M1 结束即可独立发版试用（计划能力仍默认关闭）。

### M2 计划能力（内部顺序固定）

| 切片 | 内容 | 验收 |
|---|---|---|
| M2-0 | **真实 PG 环境确认（硬前置）**：本地/Docker/共享实例 ≥13 可用，或启用「内部试用」口径 | AC-025(b) |
| M2-A | `PlanParser` 接口 + `PostgresExplainPlanParser` + 夹具 + 模糊 | AC-010 |
| M2-B | `pg-real` 冒烟（紧随 M2-A；M2-C/D 可与冒烟并行，但冒烟失败须先修正契约） | AC-026 |
| M2-C | `EffectiveDialect` + `PlanAdmission` + timeout + 失败分类 | AC-001b、AC-011、AC-012、AC-013 |
| M2-D | `PostgresPlanNormalizer` + WH006/WH009 闭环 | AC-014、AC-015、AC-016、AC-023 |
| M2-E | demo/e2e | AC-017、AC-018 |
| M2-F | 真实 PG 清单、文档、指标、版本升至 0.7.0.0 | AC-019 M2、AC-020 M2、AC-021、AC-022、AC-025 |

M2 不改变 M1 的规则结论。版本升级前二选一：提供真实 PG P0 执行记录，或在发布说明标注「内部试用，不可正式验收」。若 M2-0 不可用，不影响 M2-A/C/D 的代码与单测，但发布口径按 AC-025(b) 降级。

---

## 八、风险与回退

| 风险 | 缓解 |
|---|---|
| PG 计划形状随版本/插件变化 | 映射只依赖节点类型与字段存在性；未知节点中性容器；类型不符 → unknown |
| 自研 JSON 解析器维护成本 | 固定夹具 + 契约测试 + 上限保护 + 固定种子模糊；未来可替换成熟库，但须重评 DR-002 并保持「取首次键」语义 |
| H2 只能证明装配与 fail-open | AC-010 单测覆盖 JSON 解析；REQ-010 真实清单覆盖判定 |
| `cache → sql` 放宽被滥用 | 编译期白名单仅 `SqlParser` + 文本级标识符扫描 + 负向架构测试；新增依赖须重新评审 |
| 超时配置非法值静默 | 独立解析器 + `planQueryTimeoutInvalid` + 一次性 WARN；每个非法值独立实例断言 |
| 多语句在 PG 侧必然语法错误 | 提前拒绝并计 `planMultiStatementSkipped`，不占连接 |
| WH009 跨方言阈值差异 | 本版共享键；真实清单显示误报/漏报时再评估按方言覆盖，需新增配置键与文档门禁 |

**回退路径**：

- M1 任一切片失败：独立回退该切片，不阻塞其他 M1 切片；dollar-quote 回退到 `text` 微层（ADR-001 方案 a）。
- M2 采集能力失败：保持 `explain.enabled=false` 默认关闭即可完全回退到 M1；已实现的解析器/映射类不影响静态链路。
- 版本号在 M2 全部 AC 通过后才升 0.7.0.0；M1 结束不升版本。

---

## 九、AC → 设计映射（速查）

| AC | 设计章节 |
|---|---|
| AC-001 / AC-002 | 4.5 / 2.1 |
| AC-001b | ADR-004 / 5.5 |
| AC-003 / AC-004 | 4.1 |
| AC-005 / AC-006 / AC-007 | 4.2 |
| AC-008 | ADR-001 / 4.3 |
| AC-009 | 4.4 |
| AC-010 | ADR-002 / ADR-003 / 5.2 |
| AC-011 | 5.1 / 5.5 |
| AC-012 | ADR-005 / 5.1 / 5.4 |
| AC-013 | 6.2 |
| AC-014 / AC-015 / AC-016 | 5.3 |
| AC-017 / AC-018 | 5.5 / 6.2 |
| AC-019 / AC-020 | 5.4 / 4.5 / 7 |
| AC-021 / AC-022 / AC-026 | 7（M2-F） / 6.2 |
| AC-023 | 5.3 / 6.2 |
| AC-024 / AC-025 | 7 |

---

## 十、评审重点

请检查：

1. ADR-001 的 `cache → sql` 窄化与两层防线是否足以防止依赖侵蚀；
2. ADR-004 在装配期解析有效方言、把 mismatch 计数放在工厂，是否与「每 Filter 实例 × 每数据源一次」语义一致；
3. ADR-005 的独立超时解析器与「invalid 标志 + 工厂计数」是否可测、是否会与 `readPositiveInt` 的既有 fail-safe 口径冲突；
4. 5.2 的 JSON 解析层拆分（`PgJsonValue`/`PgPlanJsonParser`/`PostgresExplainPlanParser`/`PostgresPlanNormalizer`）是否过度或不足；
5. 5.3 的映射规则与 WH009「仅 Seq Scan 取 max」是否与需求一致；
6. M1/M2 切片边界是否可独立验收，是否存在隐式串行依赖。
