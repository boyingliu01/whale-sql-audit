# Changelog

All notable changes to whaleAudit will be documented in this file.

<!-- 本行以下至 legacy-refs:end 之间的旧命名空间字面量是迁移说明的必要引用；
     该哨兵对由 whaleaudit-core 的 ResidualNamespaceTest 门禁校验（成对/不嵌套/未闭合即失败），请勿删除或移作他用 -->

## [Unreleased]

### 部署形态测试（issue #58 / R13·R01·R05）

- 新增 `DeploymentLifecycleTest`（核心模块接触点测试：只读根 FS 降级、共享状态文件互覆、dsId 冲突业务可用、重复 init/destroy 无残值、N 数据源结构线性）。
- 新增 `SpringContextDestroyOrderTest`（demo 模块：Spring 上下文关闭后 0 线程 / 0 MBean / 0 连接）。
- 证据与限制说明：`docs/nfr/data/deployment-2026-12-24/README.md`。

### 压测台架：`--marking` 选项（issue #59）

- `whaleaudit-bench` 的 `NfrDb` 支持 `--marking=true`（及 `--marking-dialects` / `--marking-anchor-dialects`），用于染色开启形态验证。
- 新增染色验证探针 `docs/nfr/data/dye-verification-2026-12-24/`（`MarkingProbe` / `MarkingWorkloadProbe`）。

### 文档收口：open issues 清零（2026-12-24）

- 新增 [人工验收清单-0.8.5.0.md](docs/人工验收清单-0.8.5.0.md)：例外/豁免机制的 5 项人工验收行为（issue #77）。
- 文档同步：D-07 关闭（风险册 R14 / 缺陷台账 / 决策卡-签署清单）、#23 #54 证据入账、#19 指标保真度说明（手册 §8.5）。

### 发布后维护（`v0.8.9.0` 之后的 5 个提交）

- `ci`：PG bytes job 显式安装 pytest（runner 镜像不再预装）。
- `ci`：workflow 权限更新后重触发。
- `security`：`.semgrepignore` 登记已复核的 defusedxml 发现。
- `docs`：Hikari 适配器指南与公开 API 对齐。
- `build(deps)`：assertj-core 3.25.3 → 3.27.7、postgresql 42.7.11 → 42.7.12（均为测试/开发依赖）。


## [0.8.9.0] - 2026-12-17

### 新增：HikariCP 显式 JDBC 适配器

- 新增 `HikariAuditDataSource.wrap(DataSource, Properties)`，无需 HikariCP 生产编译依赖。
- 覆盖标准 JDBC 的连接、Statement、PreparedStatement、CallableStatement、批处理、SQL 染色与方言探测入口。
- 新增真实 Hikari + H2 集成测试、MySQL/PostgreSQL smoke e2e、demo、L0 制品隔离检查与使用文档。
- Hikari 的 `Statement.addBatch(String)` 在 addBatch 时审计并阻断；这与 Druid 在 executeBatch 阻断的时机不同。

### 门禁：#75 PMD 噪声治理 + 违规棘轮（本仓库侧）

xp-gate 的 legacy Java 臂跑 `pmd check -d .`，而 **PMD 7 用退出码 4 表示「发现违规」**，
适配器把「任一非零」并进阻塞 → **仓库里只要有一条存量违规，每次提交都被卡**，
与改动无关。正常应对变成 `--no-verify`，那等于抽掉整条门禁链。

实测本仓 **1195 条**发现，其中近三分之一根本不是代码问题：

| 类别 | 条数 | 处置 |
|---|---|---|
| `target/` 下 JMH 注解处理器生成代码 | **339** | A1：排除（构建产物，改不了也不该改） |
| 4 条规则在本仓的误报 | **776** | A2：登记理由后不计入未登记总数 |
| 其余真违规 | **80** | A3：冻结为基线，**不增长** |

**A1 `scripts/gen-pmd-exclude-list.sh` + `.pmd-exclude-list`**
PMD 7 的 `--exclude-file-list` 只认**精确路径**（`**/target/**` 这类 glob 不生效，实测确认）。
所以清单从**实际扫描输出**生成，而不是猜文件名——构建产物名带哈希，猜不准。

**A2 `config/pmd-exclusions.yaml`**
登记 5 条规则的误报理由与「何时重新审视」，关键一条：
`AvoidFieldNameMatchingMethodName`（213 条）命中的是 `private final X dataSource;` +
`X dataSource()` —— **包内访问器 + private final 字段**的惯用写法，字段对外不可见，
不存在该规则针对的「`obj.x` 与 `obj.x()` 混淆」。另列 5 条**主源码为 0、明确不排除**的规则。

**A3 `scripts/pmd-ratchet.cjs` + `.pmd-baseline.json`**（20 条测试）
两条判据，任一成立即红：① 未登记违规数上升；② **任一规则**命中上升
（覆盖「总数持平但删误报加真违规」的结构变差）。刷新基线须写原因，旧基线进 `history`。

**实测验证**：注入 1 条未登记违规 → 退出 1；删 1 条误报加 1 条真违规（总数不变）→ 仍退出 1。

**一处自查**：CSV 解析器第一版把字段内 `"` 当结束符，含逗号的消息会让 `rule` 读成
`c appears 3 times`——**不崩、照常绿，但每条违规的规则名都是错的**。测试发现后改为
RFC4180，并把表头识别从「第 0 行」改为**按内容判定**（按位置会吃掉一条真实违规）。

### 门禁：#79/#80 第三方 import 禁止门禁（子问题 1）

拆出 `AuditEngine` 之后，这条规则**第一次有了真实对象**：engine 必须保持池中性。

**新增（`gate` 包，4 文件）**：

| 文件 | 作用 |
|---|---|
| `ForbiddenImportRules` | `forbidden-imports.yaml` 的严格解析器，超 schema 一律抛错 |
| `ForbiddenImportScanner` | 前缀扫描（点分段边界匹配） |
| `JavaLexical` | Unicode 转义解码 + 注释/字面量剥离（**顺序不可换**） |
| `ForbiddenImportGateTest` | 23 例，覆盖 #80 验收清单 7 类 |

**关键设计判断：禁止面是「子包」而不是整个 groupId。**
Druid 在本项目有两个角色——SQL AST 解析器（`DbType` / `SQLUtils`，属引擎，接 Hikari 时照用）
与连接池拦截（`.filter` / `.proxy`，只属适配器）。禁整个 `com.alibaba.druid` 会把解析器
一起禁掉，**等于要求重写引擎**。规则颗粒由真实边界决定，不由 groupId 决定——
这正是 #80 问的「重做时请先确认实际边界」的答案。

**为什么 Unicode 转义必须先于剥注释**：Java 规范规定转义在<b>任何词法元素之前</b>处理。
先剥注释再解转义，会漏掉 `// <转义换行> import ...` 这类形态；只在纯文本上搜包名，
则 `...jdbc.<转义>C onnectionProxy` 能绕过。

**实现过程中踩到并修掉的两个真实缺陷**：

1. **路径坐标系错误**：测试用相对 `CORE_MAIN` 的路径去匹配 `scope: ["src/main/java"]`，
   导致每条规则都在静默跳过——门禁「扫了全部文件、一条没命中」。
   **变异测试发现的**（内联 FQCN 注入 engine 时门禁仍然绿）。已修正并加
   「至少命中一个文件」空跑守卫。
2. **源码里的字面转义序列会被 javac 先解码**，让门禁自己的文件编译失败。
   已改用运行期拼接——这正好是「转义先于词法」的旁证。

**变异验证**：engine 内联 `com.alibaba.druid.proxy`（不 import）→ 门禁报出精确行号。

**配套**：`GATE_FILES` 常量 17 → 21 并同步设计文档（该清单是 gate 目录的唯一权威源，
新增门禁文件必须显式登记）。

### 重构：#79/#80 拆出池中性 AuditEngine（多连接池支持的前置）

用户已明确范围：**只支持 Druid 与 HikariCP 两个，无明确需求不再扩充**。这让 #79 里
「等在知道 engine 边界前不敢设计 import 约束」的前提消失——边界其实早已定好（归档 TODO §9）。

**拆分**（纯搬迁，行为零变更）：

| 文件 | 行数 | 职责 |
|---|---|---|
| `AuditEngine`（新，包内） | 907 | 全部审计状态：配置加载、缓存、判定、治理、指标、旁路、热加载、生命周期 |
| `WhaleAuditFilter` | 1097 → 392 | 只剩 20 个 Druid 回调 + 委派门面 |

**接缝的判据是可执行的，不是口号**：`AuditEngine` 的 import 里
**没有任何 `com.alibaba.druid.filter` / `.proxy` / `.pool` / `.stat`**。
它仍保留 `DbType` / `VERSION`——那是 **SQL AST 解析器**与版本号，属引擎本身，
接入 Hikari 时照用。

> **这就是为什么 import 禁止规则不能粗到 `com.alibaba.druid` 前缀**：Druid 在本项目
> 有两个角色，禁整个前缀等于要求重写引擎。规则必须颗粒到 `.filter` / `.proxy` 这类
> 「连接池接入面」子包。（这正是 #80 说「重做时请先确认实际边界」的答案。）

**新增 `PoolSeamBoundaryTest`**（5 例，含变异验证）：
引擎不依赖池接入面 / 引擎**仍可**用 Druid AST 核心（反面守卫）/ 适配器确实引用池类型 /
适配器不持有审计状态 / 面向运维的 logger 名不变。

### 三个必须点出来的取舍

1. **logger 名固定为契约名，不用类名。** 日志原先由 `WhaleAuditFilter` 的类 logger 输出，
   运维与测试都按那个名字过滤/挂 appender。改用 `AuditEngine.class` 会让
   **日志还在、但不再落进运维收集的那条流**——静默失效。已固定为
   `io.github...filter.WhaleAuditFilter`（与本仓 `whale.audit.violation` 等稳定名同理）。
2. **反射测试改用语义化接缝。** `setDruidVersion` 等原先反射私有字段，拆类后反射
   `WhaleAuditFilter.druidVersion` 会抛 `NoSuchFieldException`——那是「测试依赖内部结构」
   的信号，不是行为变化。改为 `setDruidVersionForTest` / `getMetrics()` 等明确入口。
3. **支持 init 前注入版本。** `druidVersionWarningIsEmittedOnceAtInit` 要在装配前设版本
   才能验证「init 阶段也告警」；只给 engine 加 setter 会让该用例失去时序，
   故适配器暂存并在 init 时转交。

**exemptions.yaml 随之重排**（1384 行台账的双向核对守卫发现）：随代码迁入 engine 的
`NOPMD` / `@SuppressFBWarnings` 标记必须一并迁移登记，否则「源码有、清单无」立即红。

**测试**：core 1912 → **1917**，demo 17 / e2e 63 全绿。

### 门禁：#79/#80 重复率棘轮（子问题 2）

issue #79 子问题 2 与 #80 第 2 块：jscpd 原来只有 `threshold: 5` 的**固定阈值**，
重复率低于 5% 就通过——从 1.6% 涨到 4.9% 也**没人会拦**，而 4.9% 是当前水平的 3 倍。

**新增 `scripts/jscpd-ratchet.cjs`**（+ 27 条测试 `jscpd-ratchet.test.cjs`）：

- 按**比率**而非绝对行数比较：`curDup/curLines > baseDup/baseLines × (1+tolerance)` 判红。
  绝对数会随项目变大而自然上涨，按绝对数要么必然误红、要么放过真实改善；
- 容差 0.5%（相对）。取值不是「噪声余量」而是**按小于最小克隆块**选的：
  `minLines: 10`，0.5% 相对上浮对应本仓约 8 行 < 10 行，故**任何真实重复块新增都必然超限**；
- fail-closed：报告/基线缺字段、零行、重复行 > 总行、schema 不符一律退出 2；
- **零行当失败**：jscpd「扫了 0 个文件」仍退出 0 并打印 `Found 0 clones`，
  与「无重复」长得一模一样（AGENTS.md 登记过的陷阱）；
- 刷新基线须给原因（≥10 字符），旧基线进 `history`，不丢审计链。

**基线用当场实测值**：1,384 / 85,170 行 = **1.625%**（96 个克隆）。
issue #80 明确要求不得沿用历史数字——而两个历史数字**都不对**：issue #79 说 0.17%，
#80 引用旧基线说 1.35%，实测 1.625%。这正是它要求重测的理由。

**端到端验证**：注入一个 14 行的真实重复块（1.625% → 1.641%），棘轮**退出 1**；
删除后回到 0。旧的 5% 阈值对这种变化完全无感。

**与 xp-gate Gate 2 的分工**：Gate 2 源码明写 "duplicates stay a warning"，从不阻断。
本棘轮补的正是它明确不做的那部分，两者不重复。

**接入**：`npm run gates:jscpd`（jscpd + 棘轮）、新增 CI job `jscpd-ratchet`
（先跑棘轮自身的测试，再测重复率、再判）。`CONTEXT.md` 补一节说明三条反直觉约定。

### 重构：#72 last-good 三件套收成不可变快照

`lastGoodExemptionSet` / `lastGoodExemptionPath` 原是两个独立 volatile 字段，靠
「只在 `synchronized load()/reload()` 里成对写、且没有外部读者」这个**约定**保持成对。
issue 判断正确：当前不构成 torn read，但约定一旦被下一次重构破坏，症状是并发下
「路径不匹配却复用了旧台账」——**只在并发下出现，测试很难稳定复现**。

**改动**：收成 `private volatile LastGood lastGood`，`LastGood` 是携带
`{set, path, successEpochMillis}` 的不可变快照。

- 成对性从**约定**变成**类型保证**：读者要么看到旧的完整快照，要么看到新的，没有中间态；
- 顺带把 #69 的 `lastExemptionSuccessEpochMillis` 也纳入快照——它本来就是「这次成功」
  的一部分，分开存会重演同一类问题；
- `clearLastGood()` 从三行赋值变成一次 `= null`，「只清了其中两个」这种缺陷写不出来了；
- 写侧仍由 `synchronized` 串行化（写整份快照，不依赖 CAS 重试），volatile 只负责发布。

**新增 2 个结构守卫**（含变异验证）：`lastGoodIsSingleImmutableSnapshot`、
`lastGoodSnapshotCoversAllThreeFacts`。

> **守卫生效前我差点交付一个假绿**：第一版守卫用
> `doesNotContain("private volatile " + name)` 做断言，变异测试（把独立字段加回去）
> **没红**。原因有二：①断言依赖修饰符的**字面顺序**，换个写法就失效；
> ②测试用相对路径读源码，工作目录换了就会读到另一个文件——且**读错文件不报错**。
> 改为正则匹配字段声明 + 绝对路径 + 先断言文件存在后，变异测试才真的红。
> 这正是 AGENTS.md 里「探针假阳性」的形态：检查执行了，但检查的不是它声称的东西。

### 可观测性：#71 例外台账健康度接入 JMX + 陈旧告警阈值

例外台账是**放行开关**：它坏掉不会让业务报错，只会让审计悄悄多放行。此前三个观测点
（加载失败数 / 最后成功时间 / 生效条目数）只在 API 与日志层，按 JMX 采集的监控看不见。

**新增 `AuditExemptionHealthMXBean`**（作为 `AuditMetricsMXBean` 的第 4 段父接口接入）：
`ExemptionLoadFailureCount` / `LastExemptionSuccessEpochMillis` /
`LastExemptionSuccessAgeMillis` / `ExemptionEntryCount` / `LastExpiredExemptionCount` /
`ExemptionHealth` / `StaleThresholdMillis`。

**`ExemptionHealth` 粗判**：`OK` / `STALE` / `NEVER_LOADED` / `ALL_FAILING`，
判定顺序写死（先「从未成功」再「陈旧」——0 同时意味着「无记录」与「年龄为负」，
顺序反了会把「刚换路径」误报成「台账极旧」）。

**陈旧阈值**：`whale.audit.exemptions.staleAlertHours`，默认 7 天。
它管的是 `reviewBy` 过期扫描**覆盖不到**的情况——文件被删/挂载丢失/权限变更导致
台账长时间没能重载，此时生效的是同路径 last-good 旧内容。

**两个实现约束（都是实测撞出来的）**：

1. **JMX 的 MXBean 约定一棵类只能实现一个 MXBean 接口**。第一版写成
   `implements AuditMetricsMXBean, AuditExemptionHealthMXBean`，注册直接抛
   `NotCompliantMBeanException`（原文：「implements more than one MXBean interface」）。
   改为作为父接口接入，与 verdict/parseCache/coverage 同一模式。
2. **`@SuppressWarnings` 是本仓登记的「疑似豁免形态」**，`ExemptionReviewTest` fail-closed 拒绝。
   去掉注解后，`REC_CATCH_EXCEPTION` 出现次数 1→2，需在 `exemptions.yaml` 登记第 2 处
   （两处是同一段 ObjectName 构造兜底代码）。

**依赖方向**：metrics 层不持有 `RuleConfigLoader`（架构上 metrics 只依赖 api/cache），
改以 `LongSupplier` 注入。测试因此不必造真的 loader。

**测试**：新增 `AuditExemptionHealthMetricsTest`（5 例）：未接线中性值、供给函数抛异常的
fail-soft、四种健康度状态、阈值可配、**JMX 属性真能读到**（不只 getter 存在）。

> 这 5 例起初并进 `AuditMetricsTest`，使该类方法数 16 → 20，越过 clean-code `god-class` /
> `solid.srp` 阈值（max=15），Gate 4 从 32 条涨到 48 条。那两条警告在那个位置是**真的**：
> 该类当时已同时覆盖「计数器累积 / JMX 注册 / 周期汇总日志」三件事。故拆成独立类，
> 而不是调高阈值。拆分后 Gate 4 新增告警仅来自新类的 `solid.dip`
> （测试里 `new AuditMetrics()` 属既有模式，全仓同写法）。

### 修复：#70 台账路径规范化，同一文件不同写法视为同路径

`parseExemptionsPath` 只做 trim，路径字符串却被**同时**用于两件事：打开文件，
以及 `samePath` 判定（「失败路径是不是上次成功的那一个」）。于是 `./a.yaml` 与
`a.yaml`、相对路径与绝对路径指向同一文件时被判成两个路径，**不复用 last-good、
回落空台账**——把「同路径坏台账仍保留上一份」这条可用性保证悄悄作废了。

方向上是 fail-closed（多失效而非多放行），属可用性问题，非安全缺陷。

**改动**：生效路径统一 `Paths.get(p).toAbsolutePath().normalize()`。

- 用 `toAbsolutePath` 统一相对/绝对（日志可对读），用 `normalize` 消解 `./`、`..`、重复分隔符；
- **刻意不用 `toRealPath()`**：它要求文件存在，而路径解析必须能在「文件不存在」时正常返回
  （首次加载不存在的路径正是要报 `firstLoad` 的情形）；
- **不解析符号链接**：软链换指向确实可能是指向另一份台账，判成同路径反而是错的；
- 路径非法（如含 NUL）时退回原文本，让后续打开文件时报出真实的文件错误。

**新增 2 例**（变异验证：去掉规范化后两条都红）：
`sameFileWrittenDifferentlyStillReusesLastGood`、`relativeAndAbsolutePathToSameFileCountAsSamePath`。

### 修复：#69 台账「最后成功时间」与 lastGood 同生命周期

`RuleConfigLoader.lastExemptionSuccessEpochMillis` 在路径切换 / 取消配置时**不重置**，
而 `lastGoodExemptionSet` / `lastGoodExemptionPath` 会清空。结果是两个 gauge 语义不同源：
`entryCount=0`（当前无生效条目）却 `lastSuccess` 停在上一路径的时间，
运维会把它读成「台账正在腐化」，实际只是换过路径。

**已确认非安全影响**（issue 原文）：`ageMillis` 已被守卫为 -1，且路径切换后回落为空台账。
本次修的是**可观测性口径**。

**改动**：
- 新增 `clearLastGood()`，把「台账 + 路径 + 成功时间」三件套一起清，
  替换原来两处各写两行赋值的写法（成功时间正是那两处都漏掉的第三个）；
- 取消配置路径、失败且路径已变的路径都改调它；
- 字段与 getter 的 javadoc 写明语义是「**当前生效台账路径**的最后一次成功时间」，
  并说明清零后失败日志的 `lastSuccessAgeMillis` 回落 -1 而不是算出假的陈旧度。

**新增 2 例**（含变异验证，两者都只在旧行为下变红）：
- `lastSuccessResetsWhenLedgerPathCancelled`——取消配置后 entryCount 与 lastSuccess 同时归零；
- `lastSuccessResetsOnPathSwitchThenReflectsNewPath`——切到从未成功过的新路径后清零，
  新路径修好后才重新记录。

### 重构：#68 ViolationDisposer 构造器收口为单一 DisposalContext

`ViolationDisposer` 的构造器参数历史上 6 → 8 → 9 → 10 递增，触达 PMD
`ParameterNumberCheck` 的 `max=10` 上界——再加一个处置参数就破门。

**改动**：

- 新增 `filter/DisposalContext`：承载 10 个**装配期**协作者（reporter / metrics /
  governance / corroborator / planMetrics / planRuleEvaluator / planEvidenceQuery /
  attributionResolver / clock / appNameGuard）；
- `ViolationDisposer` 的 4 个构造器（6/8/9/10 参）合并为**唯一一个** `(DisposalContext)`；
- 调用方改用 `DisposalContext.builder(reporter)...build()`。

**为什么用构建器而不是 8 参工厂**：参数对象的目的就是「不再数参数位置」。
本次第一版写成 `of(...)` / `full(...)` 两个 8/10 参工厂，lint 立刻在新位置
原样报出 `too-many-params`——那是把问题挪了一层，不是解决。构建器同时消掉了一种
真实的静默空转组合（传了 `planEvidenceQuery` 却没传 `planRuleEvaluator`）。

**与既有 `SqlContext` 的分工**：`SqlContext` 是**调用期**数据（每条 SQL 的指纹/摘要），
`DisposalContext` 是**装配期**数据（一次构造、多次处置复用）。两者刻意分开，
混在一起会让「哪个字段该随 SQL 变化」在类型上无法区分。

**新增 3 个守卫用例**（含变异验证）：
- `constructorSurfaceStaysSingleArgument`——构造器只允许一个、参数只允许 `DisposalContext`；
  变异（加回多参构造器）立即红；
- `builderFillsProductionDefaults`——未设置项取生产默认（clock/guard/evidenceQuery 非空）；
- `builderKeepsExplicitInjection`——显式注入的 clock/guard 不被默认值覆盖。

设计口径不变：规则层零改动、dispose 单点收口顺序不变。

### 文档：#62 缺陷台账补齐 issue 出口与报告回填

issue #62 记的是「D 台账的『关联 issue』列仍写『待开』」。核对后发现台账本身早已存在
（v3，2026-11-19），真正缺的是**出口**：

| 缺口 | 实测 |
|---|---|
| D-01 / D-06 / D-08 / D-09 写「待开」 | **对应 issue 从未创建** —— 四条已修复记录没有任何关闭入口 |
| G-01～G-12 | 均有 issue（本次核对，无缺口） |
| Phase B §6「关联 issue」列 | 4 条仍是「待开」，与台账不一致 |
| Phase C §6 缺陷表 | **根本没有 issue 列** |

处置（**只改治理链接，不改任何判定、状态或证据**）：

- 四条「待开」统一指向 #62 并注明「无独立工作项」；
- Phase B §6 回填 `#62 / #52 / #51 / #53`；
- Phase C §6 新增「关联 issue」列（D-06→#62、D-07→#50、D-08→#62、D-09→#62）；
- 台账新增规则 6～8，把这次漏检变成可复查的规则：
  6. 「待开」是待办不是状态——已修复项也必须指向可关闭的 issue；
  7. 报告 D 表的 issue 列属**治理状态**、须回填（现象/证据/判定仍是历史快照）；
  8. 报告快照**不得**被读成当前运行证据（D-07 的 `summary.json` 是修复前那次运行的证据，未改写）。
- 按规则 8 对两条「已修复」做了代码复核：`NfrStats.record()` 确为 `synchronized`；
  `commons-lang3.version=3.18.0` 确已生效。

**判定不变**：D-07 仍开放（修复已实现、待两库复测），`summary.json.openDefects` 仍为 `[D-07]`。

### 文档：交接文档 `docs/交接-2026-12-14.md`

（见下）

### 文档：CONTEXT.md 记录「门禁绿 ≠ 验过」

2026-12-14 发现：JDK/Maven 只在交互 shell 的 PATH 上，git 钩子与 DSH 的 `bash -c`
都是非登录 shell，门禁因此报 `mvn: command not found`，并把 Gate 1/5/9/13
**静默降级为 WARN/SKIP**——每行都在说「没验」，整份报告读起来却只是「有点警告」。

已在 `CONTEXT.md`「复核命令」一节写明：判据是看门禁有没有报
`command not found` / `NOT verified` / `no usable toolchain`，
而不是看最终有没有红；并补上 `WHALEAUDIT_GATE_ENV` 是复核命令的必需项。
与 AGENTS.md 的「jscpd 扫了 0 个文件仍打印 Found 0 clones」同属一类缺陷。

### 测试：#37 测试辅助的引号转义判定显式化 `NO_BACKSLASH_ESCAPES`

issue #37 指出 `MySqlMarkingGoldenTest.skipQuoted` 无条件把 `\` 当转义符，
而 MySQL 在 `NO_BACKSLASH_ESCAPES` 下 `\` 只是普通字符，两种语义对 `'a\'` 的分词相反。
issue 判断「做成模式感知会让纯函数辅助变成有状态」，并建议**把口径显式化**。

按建议落地，没有引入状态：

- `skipQuoted` / `scanForLineComment` 增加 `BackslashMode` 入参
  （`ESCAPES` / `NO_BACKSLASH_ESCAPES`），**不读连接属性**——辅助仍是纯函数、无 IO；
- 类内新增 `oracleMode()`，把「本类假定哪种 sql_mode」收敛成**唯一一处**可切换的假设；
- 新增 4 例：默认模式 `\'` 转义、`NO_BACKSLASH_ESCAPES` 不转义、
  **同一段 SQL 在两种模式下行注释判定相反**（本 issue 的核心），
  以及「现有全部语料在两种模式下结论相同」的守卫——这是「当前无假红」的**依据**，
  不是一句断言。将来有人往矩阵加含反斜杠的形态，该守卫会先红。

变异验证：把 `mode` 判定退回旧行为，`lineCommentVerdictFlipsBetweenModes` 立即红。

### 自动化：#36 PG 跨大版本字节数口径从「文档命令」升级为 CI 机器强制

issue #36 指出：跨 PG 大版本（13/14/15/16）的字节数一致性核对**只有文档写明的命令**，
靠人照做；一旦「采集流程改了但归一化没同步」，要等到下一次人工复核才暴露。
本次把它做成会自己红的检查，并**用实测推翻了一处旧口径**。

**新增**：

- `scripts/pg-plan-collect.sh` —— 起四版本 PG 容器 → 建表灌数 → `ANALYZE` + `VACUUM` →
  固定参数采集 → 归一化比对 → 清理。采集命令的五个参数（`-X -q -t -A -F ''`）缺一不可，
  每个缺口都实测过失效形态（例如宿主 `psqlrc` 会让 `-A` 完全失效）。
- `scripts/pg-plan-bytes.py` —— 归一化（去 BOM / 统一 LF / 去末尾换行）与**族感知**判定：
  同族逐字节相同，跨族只允许已实测登记的差异，未登记版本与同族内漂移一律判红。
- `scripts/pg-plan-bytes.expected.json` —— 已实测差异登记表，每条都带重建法。
- `.github/workflows/ci.yml` 新增 `pg-bytes` job（先跑检查器自身的测试，再跑采集比对）。

**实测更正（清单 §8 C-12）**：此前登记的「归一化后源库 ≡ PG 14 ≡ PG 15 ≡ PG 16 逐字节相同」
**不成立**。实测是**三族**：

| 族 | 版本 | 归一化字节数 |
|---|---|---|
| `pg13` | 13.23 | 2,036 |
| `pg14_15` | 14.25 / 15.19 | 2,218（两版逐字节相同） |
| `pg16` | 16.15 | 2,189 |

两条跨族差异均已用**重建法**证明（补回/删去字段后逐字节相同）：
① PG 13 无 `Async Capable`（+182 B / 5 节点，与 C-06 的 1,856 B / 34 节点同一成因）；
② PG 16 起 `Aggregate` 不再输出 `Group Key`（-29 B，含 `Total Cost` 26.62→26.61）。
两者**都不参与解析**，故「四版本行为一致」的结论不受影响，受影响的是字节数口径那句话。

旧说法的问题是把 C-07 的「**源库 vs PG 14 容器**相同」（真）外推成了「四个容器彼此相同」
（未测过），而 P0-9 的 SQL 不含 `GROUP BY`，即便真比四版本也**不可能**暴露 PG 16 的变化。

**测试**：`docs/nfr/data/pg_plan_bytes_test.py` 26 例，含 5 类红例
（新字段注入 / 同族漂移 / 未登记版本 / 登记字段掩盖新差异 / psql 脚注）。
变异测试：删掉任一归一化步骤会红 3 条。两次独立容器运行逐字节相同（确定性已验证）。

### 文档：交接文档 `docs/交接-2026-12-14.md`

前 65 轮会话上下文过长，另开任务继续。交接文档只保留「下一轮必须知道、且无法从代码/命令直接查到」的信息：

- 当前交付状态与验证命令
- **四件必须先知道的事**：xp-gate 频繁升级会冲掉补丁、Gate 6 当前处于「已登记误报」的正确状态、
  常见门禁阻塞与应对、两条测量纪律
- 可作为起点的工作（按「能否独立完成」分组）
- 对上游 xp-gate 的 6 个 issue
- 环境事实与本次产出的 7 个证据目录
- 给下一轮的 6 条建议


### 证据：#56 判据 3 DB 版本矩阵补回（首次采集产物丢失）

首次采集于 2026-12-14 完成，但那批文件**从未进入版本库**——当时提交一直被
Gate 6 的 229 条误报拦住，最终随工作区清理而丢失。本次重跑确认同一结论：

| 版本 | 库 | 功能 | µs/op |
|---|---|---|---|
| 8.0.46 / 8.4.13 | MySQL | ✅ / ✅ | 252 / 300 |
| 13.23 / 14.24 / 15.19 / 16.15 | PostgreSQL | ✅ 全 | 104 / 146 / 82 / 85 |

6/6 全部 0 失败、L2 0 阻断、0 内部异常、全部被审计、池借出归零、退出码 0。

README 保留了测量限制说明：各组 `elapsedMs` 不一致，吞吐 = completed/elapsed，
**跨版本 ops/s 不可直接比**，正确读法是 µs/op。


### 测试：#27 基线锚点的失败消息可区分两种成因 + 补齐红例

原失败消息只说「规则集合变了」，**不区分**：

1. **报告少了规则**——demo 里某条规则悄悄失效（该去查规则）；
2. **报告多了规则**——规则集合合法扩张（该去同步锚点）。

两者在断言眼里长得一样，排障者要再读一遍 diff 才知道是哪种。

- 新增 `diagnoseRuleSetDrift`：消息里直接给出「锚点期望 / 报告实际 / 少了哪几条 / 多了哪几条」，
  并分别指向对应的排查方向。
- 补齐 issue 指出的缺失红例：**「报告少了」与「报告多了」两侧各一例**，
  另加一例断言消息同时给出两侧取值（排障者不该为了知道锚点是什么再打开一次文件）。


### 测试：#23 执行计划夹具的确定性守卫

`plan-cte-scan.json` 的谓词已换成固定时间戳（第 56 轮），但**没有任何机制阻止它改回去**。
新增 `PlanFixtureDeterminismTest` 两例：

- 所有 pg 夹具都不得含读取**当前时刻**的函数（`now()` / `CURRENT_TIMESTAMP` /
  `clock_timestamp()` 等）。**不**禁 `date_trunc('day', '2026-10-20'::timestamp)` 这类
  对字面量做运算的确定性写法。
- CTE 夹具必须**同时保留** `Index Scan` 与 `CTE Scan`——issue #23 里的陷阱是
  「换成覆盖全表的固定值可复现了，但计划变成 Seq Scan，夹具不再覆盖它原本的形态」。

**反向验证**：把谓词改回 `now() - interval '1 day'`，两例立刻变红（2 failures）；还原后全绿。


### 文档：#19 第 2 组（L-04 / L-09 / L-10）——接入方口径

按 issue 建议的「接入方先看到什么」顺序，先做文档口径这一组：

- **L-04**：手册 §8.7 补第 7 条——日志里**有且只有一个例外**：
  驱动自述的异常消息可能含 SQL 片段。`sanitizeForLog` 防的是日志注入（CR/LF），
  **不是脱敏**。并说明合规要求下的应对（自建脱敏或过滤 `whaleAudit` 记录器）。
- **L-09**：手册规则表后补 WH007 覆盖边界——判定面是**子查询**，
  **不覆盖** PG 的 `= ANY(数组表达式)` 形态（`WHERE id = ANY($1)` 参数是数组不是子查询）。
- **L-10**：demo 报告在 JMX 计数前声明「以下计数为 JVM 启动以来的累计值，不是本场景增量」。

  **一处自我更正**：初稿写的是「请查看各场景开头的『差值』行」，
  实测**不存在这样的行**——那会让读者去找不存在的东西。改为
  「用独立 JVM 分别运行，或自行记录两次快照的差值」。


### 验证：#56 判据 5（部分）——依赖扫描扩展到全部模块 + SBOM

原来只扫 3 个 runtime 依赖。按**模块分别扫**之后，结论更精确：

| 模块 | 性质 | runtime 依赖 | 有漏洞 |
|---|---|---|---|
| **`whaleaudit-core`** | **产品核心** | 3 | **0** ✅ |
| `whaleaudit-demo` | 演示应用 | 22 | **9** |
| `e2e-verify` | 测试 | 5 | 1 |
| `whaleaudit-bench` | 压测工具 | 9 | 1 |

demo 模块含 **2 条 HIGH**：`snakeyaml 1.30`（GHSA-3mc7-4q67-w48m）与
`spring-expression 5.3.31`（GHSA-r5w3-xv2f-j59q）。

**关键区分**：`whaleaudit-core` 不传递这些依赖——**接入方引入 core 不会带入 Spring**，
所以「产品核心零漏洞」这个结论成立。

**未直接改版本**：升级 Spring Boot 是产品行为变更（Spring Boot 3 需 JDK 17+，
与 `release=8` 冲突），按 issue #56 口径需单独评审。

另生成 CycloneDX SBOM（38 组件）。仍未覆盖：镜像层（本仓不构建镜像）、
接入方传递依赖（需对方提供 POM）。


### 验证：#56 判据 4（Druid 低版本量化）——**测量作废，如实记录**

搭建了可用的对比方法（同一份 bench jar，classpath 只换 druid jar，3 轮 × 2 版本），
但**本次数据不能用于决策**：

- 采集时 `load average: 17.65`（8 核），负载来自**另一个项目的 pytest 进程**（`fault-review`）；
- 两版本 µs/op 区间完全重叠，甚至出现倒挂（1.2.28 的 r2 = 422µs 比 1.2.25 的 r2 = 338µs 还慢）；
- 3 轮去掉首轮只剩 2 个样本，不足以算极差。

结论：**1.2.25 vs 1.2.28 的差距在本环境下不可测量**，`DruidVersionGuard` 维持仅告警。
按 AGENTS.md「宁可得出『不可测量』，也不要给出自信的错误方向」。

脚本与无效数据归档在 `docs/nfr/data/druid-version-2026-12-14/`，
README 写明了重测的前置条件（空闲机器 + ABBA + ≥5 轮）。


### 测试：#76 连带——三计数合并行的数值纳入可漂移判定

- `Failed+Dropped+RateLimited=N` 这行在 #76 之后**恒定输出**（原先按 N>0 条件输出，
  会让整行出现或消失）。既然恒在，它的**数值**就必须视为可漂移——它派生自按秒计的限流。
- 新增 `FAILED_SUM_LINE` 归一化，**只放过数值**：
  实测「0 vs 2 等价、标签改变仍判差异、其他行完全不同仍判差异」。


### 门禁：建立 `.layer-baseline.json`（229 条 Gate 6 误报）+ #61 末尾换行

**Gate 6 baseline**：xp-gate v0.41.139 的 Java import 支持在本仓产生 229 条误报，
构成已实测分类：

| 来源 | 条数 |
|---|---|
| `whaleaudit-core/src/test/java/**`（测试代码不受业务分层约束） | 196 |
| 未归层模块（bench / demo / e2e / docs） | 32 |
| 同层自引用 `cache -> cache`（一层多 paths 索引不同） | 1 |
| **`whaleaudit-core/src/main/java` 真实跨层违规** | **0** |

已反馈上游 #943。baseline **不掩盖新问题**——实测注入 `sql -> rules` 立刻 BLOCKED（229→230）。
上游修复后删除该文件并复跑。

**#61**：33 个 `.java` 文件补末尾换行（纯换行，无语义变化）。其中 gate 目录下
1 个单独提交——GuardInvariantsTest 要求该目录相对 HEAD 零改动，提交后自愈。


### 验证：#55 并发扫描复测脚本（多轮 + A/A 噪声带）

Phase C 的并发结论是 `PARTIAL`，但原因不是数据不好——是**单轮**数据无法回答
「分层增量是否大于噪声」。本批补齐方法论：

- `run-sweep.sh`：3 轮 × 2 库 × 2 模式 × 5 档（1/8/32/64/128），每轮独立 JVM。
- `analyze-concurrency.py`：轮次**从磁盘发现**（半途失败的批次不被当成完整批次）；
  每个 L2/baseline 比值必带 `aaNoisePct` 与 `withinNoise`——
  只报比值不报噪声，读者无法判断「0.95 是审计拖慢 5% 还是本来就波动 5%」。
- `analyze-concurrency_test.py`：5 例守住可复算性与口径。

**如实说明**：WSL2 不是 issue 要求的「非 WSL2 共享核」目标环境。
本批结论写作 `PARTIAL (Linux confirmed, target-cluster pending)`，不声称关闭 R03。


### 验证：#54 止血四项演练（NFR-09·R11）实测通过

新增 `KillSwitchDrillTest`，把四项预算从「文档承诺」变成「实测数据」：

| ID | 预算 | 实测 |
|---|---|---|
| KS-FILE 文件通道生效 | 30 s | **7 ms** |
| KS-API 程序化 reload | 1 s | **8 ms** |
| KS-DESTROY destroy 回收 | 1 s | **1 ms** |
| KS-CONFIG-CORRUPT | keep_last_known_good | `reload()=false` + 旧配置保留 |

- **R12 一并取证**：非法配置（`enabled` / `dbtype`）一律 **fail-fast**，与开启/关闭态无关。
  关闭态不会让非法配置变成静默忽略。
- 判定「审计是否在工作」用 JMX `ViolationCounts` 的**每个 key 的计数值**：
  只看总和会被只增不减的旧计数骗过，只看 key 集合会被同规则重复命中骗过。
- 证据与 R12 探针归档在 `docs/nfr/data/killswitch-drill-2026-12-13/`。

### 三个实测踩出来的坑（已写进注释）

1. JMX 的 `ViolationCounts` 是 `TabularData`，`instanceof java.util.Map` 恒为假；
2. 配置路径读的是 **System property**，用构造参数的 `Properties` 设置等于没设；
3. `doLoad()` 的 **JDBC 参数覆盖外部文件**——测试若在 `connectProperties` 里写了同名键，
   「改文件止血」永远不会生效，演练测的就成了覆盖顺序而不是止血延迟。


### 测试稳定性：`ExplainH2PgIntegrationTest` 假红根因修复

- `awaitFailure` 等的是 `getFailed() > 0`，但用例断言的是 `getFailedByKind()`。
  两者**不是同一个时刻**：`PlanFunnelCounters.addFailed` 先
  `failed.addAndGet(delta)` 再 `failedByKind...addAndGet(delta)`，中间有极短窗口。
- 改为等**自己真正要断言的那个计数器**（`getFailedByKind()` 非空）。
- 这是该用例第三次偶发假红；前两次都当成「环境慢」重跑，没有追到根因。
  通用规则：**等一个代理指标再去读另一个，本质是在赌两者同步**。


### 夹具：#23 `plan-cte-scan.json` 用固定选择性谓词重采样

- 原夹具的 `Index Cond` 含 `now()`，`Plan Rows` 随服务端时区与真实时间漂移
  （Phase C 记录过 1600 → 1400 → 285）。
- 重采样用 `created_at > TIMESTAMP '2026-10-23 09:00:00'`（约 2.8% 选择性）：
  **可复现**（连采三次均 140）、**形态保留**（`Index Scan` + `CTE Scan` 都还在）、
  **`Index Cond` 不再含 `now()`**。
- **一个 issue 未提到的陷阱**：若把 `now()` 直接换成「覆盖全表」的固定值，
  计划会从 `Index Scan` 变成 `Seq Scan`——可复现了，但夹具不再覆盖它原本的形态。
  实测确认了这个风险，故选「选择性」而非「覆盖性」的固定谓词。
- 用 `scripts/pg-plan-compare.py` 复核：**契约字段一致、估算量变化**，正是预期结果。


### 验证：#50 / D-07 两库复测——degraded 变 clean pass

- 用仓库自带 `scripts/nfr/bench-kit/docker-compose.yml` 启动 **MySQL 8.4.13** 与
  **PostgreSQL 16.15**（未使用机器上其他项目的容器），实测超长 OR 链（20,000 项、228,926 B）。
- 结果：两库 `InternalErrorCount=0`、`OversizeSkipCount=1`、业务 SQL 正常返回。
  对照 Phase C 原始记录（每库 6 次执行 5 次告警），**degraded → clean pass**。
- `OversizeSkipCount=1` 是**必要条件**：它证明这条 SQL 是被解析前预检拦下的，
  而不是根本没走到审计路径——否则「0 错误」没有意义。
- 证据与探针源码归档在 `docs/nfr/data/d07-reverify-2026-12-12/`。
- **本条只满足判据 3**。判据 5（重跑 Phase C 六项并更新 `summary.json`）未执行。


### 文档：#42 `joinQuietly` 返回值语义边界

- `MySqlReportBaseline.joinQuietly(Thread, long)` 的 javadoc 明确：返回值**只用于生成诊断文案，
  不得作为断言依据**——`join(millis)` 返回与 `isAlive()` 读取之间没有原子性，
  线程可能恰好在这两步之间结束。
- 竞态方向保守（只漏报结束、不误报），不引入 flaky；但它「差一点就对」，
  后来者容易当同步原语用，故写明可用/不可用两种情形及替代做法。


### 测试：#43 漏斗口径两处副本的一致性守卫

- 新增 `FunnelSemanticsConsistencyTest`：断言 `JmxReport`（报告读者）与
  `PlanFunnelMetricsSink`（代码读者）**都保留**「Submitted 与 Eligible 不可相减」这条约定。
- 不断言文本逐字相同——两处读者不同，措辞本就该不同；强行一致会把其中一处逼成另一处的复制品。
  断言的是那条最容易被误读的约定：717 与 6 相差两个数量级，没有这句话读者会以为丢了 711 个请求。
- 另断言两侧都解释了「中间的差是什么」（阈值过滤 / 在途请求），
  否则「不可相减」只是禁止而没给替代。


### 修复：WH002 裸 SELECT * 按开发规范原文精确对齐（含两处行为变更）

以一起生产游标耗尽事故的 SQL 为案例复核 WH002，发现规则与规范原文**双向偏差**：既漏报也误报。
现按 Oracle 4061 §4.4/§4.19、PostgreSQL 121316、MySQL 4064 三份原文重写判定口径。
三份规范的豁免理由同源——**列名由内层显式决定 ⇒ 外层 `*` 可控**——因此判定不按"内层/外层"
分层（规范中无该维度），而按 **FROM 数据源形态** 划分。

**修复的缺陷**

- **漏报（critical）**：投影列表中的子查询从未被遍历。
  `SELECT (SELECT * FROM E) FROM T` 此前 0 命中，现 1 条。
  根因在 `AstWalker.handleSelectQueryBlock` 只走 `from`/`where`/`having`，
  投影列表、GROUP BY、ORDER BY 中的子查询一概不可见。事故 SQL 的 20+ 个标量相关子查询
  全在投影列表里，正是这条盲区让规则漏检。
- **误报（critical）**：子查询包装层的裸 `*` 被误判。
  Oracle 4061 §4.19 的分页正例
  （`SELECT * FROM (SELECT A.*, ROWNUM RN FROM (...) A WHERE ROWNUM <= 20) WHERE RN > 10`）
  此前报 1 条，现 0 条——该形态的 Note 明确「子查询有列名的可以使用 select *」。
- **带引号标识符**：`SELECT "t".* FROM "Template" "t"` 的 owner 与别名在 Druid 中都保留双引号，
  不归一化会落到 UNKNOWN 而误放行。已复用 `RuleConfig.stripIdentifierQuotes`（与表白名单同一口径），
  对 Prisma / Hibernate 生成的 PG SQL 生效。

**行为变更（请评估存量影响）**

1. **收紧**：`t.*` 指向**真实表**时由豁免改为**违规**（`SELECT e.* FROM of_request e` 等价于 `SELECT *`，
   规范要求"即使需要查询表中的所有列时，也需列出所有的字段名"）。
   指向**子查询别名**的 `t.*`（如 §4.19 正例中的 `A.*`）**保持豁免**，否则会打规范自己的正例。
2. **放宽**：外层子查询包装层的裸 `*` 由违规改为豁免（规范正例纠正，见上）。

规则 ID 与默认级别（warn）均未变；无新增配置项。豁免台账按 `ruleId` 绑定，故不受影响。

**回归护栏**：新增 `Whale002SpecAlignmentTest`（16 个用例 × oracle/mysql/postgresql 三方言），
含事故 SQL 端到端夹具 `regression/wh002-incident-cursor-exhaustion.sql`（12 个星号投影点、4 条违规）。
`RuleSupportParityTest` 与 `rule-behavior-golden.txt` 基线已按本类 HISTORY 评审规程更新并逐条记录理由。

### 文档一致性：#30 #32 #39 修复 + 走查材料口径守卫

- **#30 验收清单 §3.2.1 重写**：`explain.dialect` 已在 0.8.8.0 删除（#31），原「两层推导」
  随之失效。改为「有效方言的推导（单一来源）」，四种构造 A/B/C 按 `dbtype` 单键给出期望值。
  §3.2.3 同步改写：原验证 `DialectMismatch` 的整节改为验证 `ProbeMismatchCount`——
  后者现在是**唯一**能发现 dbType 配错的指标（两层共用来源，配错时一致地错，无冲突告警）。
- **#32** §3.4「三条边界」已与 §1 的编号（①②③④）对齐；本轮顺带更新边界 ④ 与 §2 E-01：
  染色锚点语义已由 #15 修复（可配置，默认不启用）。
- **#39 走查材料口径**：第 5 轮材料不在仓库（`.code-walkthrough-result.json` 被 gitignore），
  无法直接更正。改为落地 issue 候选处置 1 的最小形态——新增
  `WalkthroughEvidenceConsistencyTest` 把 issue 点名的三处「仓库现状」钉进断言，
  使后续材料作者可**跑测试拿到权威现状**，而不是复述上一轮结论。
- 使用手册同步：`explain.dialect` 标注已删除，`DialectMismatch` 从指标表移除，
  排查表改用 `ProbeMismatchCount`。


### 工具：#23 PG 计划夹具全节点比对脚本纳入仓库

- 新增 `scripts/pg-plan-compare.py`：按 §5.2 的「先序深度优先逐节点配对」口径比对，
  替代此前**只比根节点**且**在仓库外**的一次性脚本。
- 核心是**字段性质分派**：契约字段（`Node Type` / `Index Name` / `CTE Name` 等）精确相等，
  估算字段（`Plan Rows` / Cost / Width）超容差只告警。这条区分正是 issue #23 的成因——
  时间相关谓词让 `Plan Rows` 从 1600 漂到 285，被误读成契约漂移。
- 内置 `--selftest`：用构造数据锁住上述分派（把 `Plan Rows` 误分为契约字段会立即 FAIL）。


### 文档：#50 / D-07 阈值决策记录

- 新增 `docs/plans/2026-12-04-D07-规模上限阈值决策.md`：记录三档规模上限
  （256 KiB / 10,000 项 / 200 层）的**取值理由**，满足 issue #50 关闭判据 2
  「阈值必须单独评审并留下决策记录」。
- 记录中明确写清**本决策没有解决的问题**：阈值之下仍可能溢出的形态、
  两库实测未重跑、以及本记录尚未经独立评审。


### 功能修复：#15 MySQL 可选用锚点染色语义（标记不再被尾注释吞掉）

- 新增配置 `whale.audit.attribution.marking.anchor-dialects`（默认 `postgresql`）。
  加入 `mysql` 后，标记插在**尾分号之前 / 尾部注释之前**，数据库侧可见。
- **默认行为逐字不变**：不配置时 MySQL 仍走末尾追加（0.7.0.0 起的既有输出）。
  锚点语义会改变下发的 SQL 文本，因此按方言灰度，需显式选择。
- `SqlMarking` 的方言门由编译期 `dbType == postgresql` 改为读配置；
  `usesAnchoredSemantics` 由静态方法改为实例方法，幂等判定同源（issue #15 第 4 点）。
- 新增 6 例：默认不改变、锚点改动位置、标记不被行注释吞、分号+注释兼有、
  幂等成立、单引号内分号不参与判定。


### 文档治理：消除会误导开发的易变信息（优先级 1）

按「文档只保存原则与反直觉事实，不保存可一条命令查得的信息」这一标准重写。

- **`CONTEXT.md` 重写**（251 → 143 行）：删除版本号、用例数、覆盖率数字、文件行数、
  类数、远端同步状态、逐版本演进表、NFR 结论摘抄。保留架构分层意图、已知边界、
  开发约定与三个反复踩到的坑，并**新增收录标准**写在文件头部。
- **`TODO-迁移WSL.md` 归档**至 `docs/archive/TODO-迁移WSL-2026-11-23.md`：
  迁移已完成，其四条核心结论（版本 / 用例数 / Gate 6 假阻塞 / G-11 G-12 缺陷）**全部过时**，
  已用表格逐条标注现状；因其中 32 项待办仍有未完成部分（多数未进 issue），
  选择归档而非删除。
- **`README.md` 质量快照**标注为「0.8.4.0 历史快照，非当前状态」，并说明为何保留。


### 契约覆盖：#41 反引号分支转义判定补齐 + 规则表成文

- `MySqlMarkingGoldenTest.skipQuoted` 的 javadoc 新增**引号类型 × 反斜杠行为**规则表
  （issue #41 要求的「一处权威描述」）。
- 新增 4 例覆盖反引号侧：反斜杠**不是**转义、双写 ` `` ` 才是转义、单引号侧对照、未闭合不越界。
- 此前 `quote != '\u0060'` 这个条件表达了「反引号不认反斜杠转义」，但**零用例**验证；
  读者只看到单引号侧被契约化，会误以为整个转义语义都已覆盖。
- 与 #37 的关系：本单管**引号类型**维度，#37 管 **sql_mode** 维度
  （`NO_BACKSLASH_ESCAPES`），两者共同构成 `skipQuoted` 的完整契约。


### 测试稳定性：#76 e2e 确定性用例不再被真实波动量假红

- `RateLimited` 是**真实的运行时量**（限流按秒计，负载相关），此前被
  `reportIsDeterministicAcrossRuns` 当作「报告混入了随机值」，导致约 1/5 概率假红。
- 新增 `ENVIRONMENT_VOLATILE_PATTERNS` 白名单：显式列出允许波动的字段及理由，
  比对前替换为占位符。**其余字段仍逐字比对**——屏蔽是窄化的，不是放宽整份报告。
- 白名单只用于「运行对运行」的确定性检查；`differences()` 还被「基线 vs 当前」
  使用（AC-018），那处保持严格。
- 新增 1 例单测锁住屏蔽的**窄化性**：`Submitted` 等非波动字段的差异必须仍被发现。


### 契约覆盖：#40 金样矩阵补齐三类形态，并统一口径

- 新增 4 行：纯尾随空白、纯尾随换行、多语句、未闭合块注释。
- 其中「多语句」与「未闭合块注释」此前**已有专门用例覆盖**
  （`SqlMarkingTest` / `SqlMarkingAnchorTest` / `unparsableSqlIsReturnedVerbatim`），
  但未以矩阵行形式登记——本单补上是为让矩阵成为形态覆盖的**唯一清单**。
- `Row` 新增 `marked` 字段：显式表达「该形态是否应当被染色」。
  不染色的行（多语句、不可解析）不再被要求「染色后仍是单条语句」「染色后指纹不变」。
- `expected` 均为**人工确认**的字面量，不是「跑出来是什么就写什么」。


### 测试鲁棒性：#38 首行等待超时可配置 + 失败可归因

- `CloseReadConcurrencyTest` 的 30s 硬等待改为系统属性可覆盖
  （`whaleaudit.e2e.close-read.first-line.seconds`，**默认值不变**），
  与 `MySqlReportBaseline` 的超时覆盖同一套路。
- 超时断言消息现在会输出子进程 `alive` / `exitCode`，并给出**「先怀疑环境慢」**的判据
  与调高办法——低配/高负载 CI 容器里冷启动超时是环境噪声，不是被测行为不成立。
- 新增 3 例单测：默认值与覆盖、非法值指名属性、消息能否区分两种失败。


### 构建体验：#35 构建 JDK 下限前置说明 + 机器守卫

- `CONTRIBUTING.md` 新增 §1.1：给出可复制的版本自检命令，并解释
  `Fatal error compiling: 无效的标记: --release` 的真实含义
  （只提标记不提 JDK，极易被误判成代码问题）。
- 新增 `BuildJdkRequirementTest`：守卫 `maven.compiler.release ≥ 8`
  与「CONTRIBUTING 必须写明前置检查」，防止有人把 release 调低后无人察觉。
- **不引入 `maven-enforcer-plugin`**：本仓日常 `mvn -o` 离线构建，
  引入新插件会让所有离线构建在首次联网前失败——小摩擦换大摩擦。

## [0.8.8.0] - 2026-12-03

### 破坏性变更：#31 删除 `whale.audit.explain.dialect`，方言唯一来源是 `whale.audit.dbtype`

- **删除** `whale.audit.explain.dialect`（连同 `ExplainConfig.KEY_DIALECT` /
  `getDialect()` / `isDialectExplicit()` / `Builder.dialect()`）。
  它与 `whale.audit.dbtype` 表达同一件事，两个键不一致时会造出
  **规则层按 MySQL 解析、计划层按 PG 采集**的混合状态——这正是 issue #31。
  消除重复配置即消除该状态。
- **删除** JMX 属性 `DialectMismatch`（及 sink 方法 `planDialectMismatch`）：
  冲突状态不再可达。**检测能力未丢失**——`ProbeMismatchCount` 已在运行时比对
  「配置的 `dbType` 与真实库产品」，统一到这一机制上比两个键互相冲突更准确。
- **残留键被忽略**：既有接入方若还留着 `explain.dialect`，它不再影响有效方言，
  也不会告警。升级后应用照常启动，但该键的语义**变为无效**。
- 迁移：PG 接入方确认配置里有 `whale.audit.dbtype=postgresql` 即可，无需其它改动。


## [0.8.7.0] - 2026-12-03

### 修复：#64 参数化 SQL 真正可采集（方向 2）+ 文档同步

- 检测到语句含 `?` 时，改用 `PreparedStatement` 执行 `EXPLAIN <sql>`，
  把每个占位符**绑定为固定占位值**（整数 `1`）。此前直接拼接，MySQL/PG 必然 1064。
- **不违反脱敏契约**：绑的是固定常量而非业务参数；业务参数从不进入 EXPLAIN，
  证据仍只存 `sqlDigest`。计划形态由语句结构/索引/统计决定，绑常量不失真。
- 不含占位符的语句仍走原 `createStatement()` 路径，行为逐字节不变。
- 绑定后**仍然**失败的归 `PARAMETERIZED_UNSUPPORTED`，不计入熔断连续失败。
- 新增 `LexCursor`：`isParameterized` 与 `countPlaceholders` 共用同一词法口径。
- **修复词法缺陷**：块注释进入时多跳一个字符，导致 `*/` 永远配不上、
  其后文本被当注释吞掉（本轮实测发现并修正）。

### 文档

- 使用手册新增 §8.7.1「参数化 SQL 如何采集」，说明占位绑定与脱敏边界。
- 使用手册指标表新增 `SkippedUnparsableCount`（#28），排查表同步。
- README「诚实的边界」更新反斜杠口径（#29 已按方言精确化，残留边界改为
  `standard_conforming_strings=off` / `NO_BACKSLASH_ESCAPES` 的显式配置场景）。


### 修复：#28 解析失败不再冒充 NON_SELECT，新增独立 JMX 指标

按 issue 的**方案 B**（新增独立计数器）：

- `SqlMarking.statementSkipReason` 改为**先判可解析性**再判语句类型：
  解析失败归 `UNPARSABLE`，不再冒充「这是 DML/DDL，本来就不该染」。
- `MarkingMetricsSink` 新增 `onUnparsable()`（**default 方法**，既有实现类不受影响）。
- `AttributionMXBean` 新增只读属性 `SkippedUnparsableCount`；
  `AttributionMetrics` 实现计数与 `toString` 输出。
- **`SafeMetrics` 必须显式转发**：它是所有指标调用的唯一出入口，漏一个方法就意味着一类
  事件被静默丢弃（本次实现时正是踩到这个坑——测试显示计数为 0）。
- JMX 属性集是**对外契约**：`AttributionMetricsTest.mxBeanCoversAllCounters` 同步更新。
- 染色行为不变：解析不了仍然不染、SQL 原样执行（fail-open 的**行为**本就正确，
  本次修的是**可观测性**）。


### 修复：#29 PG 普通字面量的反斜杠不再被当作转义（消除 fail-open 漏检）

- `SqlLexicalSkipper` 新增 `EscapeMode`（`PG` / `MYSQL` / `ANY`）与带 mode 的重载。
  PG 语义下**仅 `E'...'` 开启反斜杠转义**，普通字面量与双引号标识符里的 `\` 是普通字符
  （与 `standard_conforming_strings=on` 默认一致）。
- `ReturningStripper` 改用 `EscapeMode.PG`：该类只服务 PG 恢复路径
  （`SqlParser` 仅在 `dbType==postgresql` 时调用），方言因此是确定的，不需要把会话参数
  传进来——这正是 issue 关闭条件 (a) 要求的精确化。
- **行为变更**（预期内）：`UPDATE t SET note = 'a\' WHERE id = 1 RETURNING id`
  此前漏剥（整句进不了重试解析），现在能正确剥离顶层 RETURNING。
  金样同步更新，差异仅 1 行且方向正确。
- MySQL 路径不受影响：未传 mode 的调用仍走 `ANY`（旧行为）。


### 修复：#65 熔断阈值与退避可配置（此前为编译期常量）

- `ExplainConfig` 新增三项配置：`circuit-failure-threshold`（默认 5）、
  `circuit-initial-backoff-millis`（默认 30000）、`circuit-max-backoff-millis`（默认 300000）。
- `PlanCollectionCircuitBreaker` 新增可注入阈值的构造器；非正阈值**回落默认**，
  避免「0 次失败即熔断」的配置笔误把采集全关掉。
- `PlanCollectorFactory` 改为从配置读取，并删除两个无引用的硬编码常量。
- 默认值与设计 §3.3.1 完全一致，**升级不改变既有行为**。
- #65 的另一半（熔断被参数化 EXPLAIN 污染）已由 #64 的改动解决。


### 修复：#64 参数化 SQL 的采集失败不再污染熔断器

- 新增 `FailureKind.PARAMETERIZED_UNSUPPORTED`：EXPLAIN 失败且原 SQL 含 `?` 占位符时，
  归为「本形态不可测」而非「采集故障」，**不计入熔断连续失败**。
- 判定放在**失败之后**而非之前：部分数据库（H2）能执行带 `?` 的 EXPLAIN，
  提前拦截会把本来能采到的计划挡掉（e2e 实测回归，已修正）。
- `isParameterized` 只认代码区的 `?`：字符串字面量、行注释、块注释、反引号标识符里的问号不算。
- 影响：DAO 里占多数的参数化 SELECT 不再把熔断器推 open，字面量 SQL 的 WH009 不再被连带压制。
  WH009 对参数化 SQL 的**真正可测**（绑定代表性参数）仍是后续评审项，涉及脱敏契约。


### 技术债：测试样板抽取（RuleSupportUnknownNodeTest 重复率 32.5% → 0）

- 抽出 `unknownNodesInWhere` / `installUnknownCounter` / `queryBlockOf`，
  消解「解析 → 取 WHERE → 遍历 → 计数」四步在多个用例里的逐字重复。
- `WhaleAuditFilterLifecycleTest` 的 `new WhaleAuditFilter()` 提升为字段初始化。
- 其余 5 个集成测试的重复经实测为算法口径所致（3 行滑动窗口命中
  `Connection conn = ds.getConnection();` 等每用例必写行），抽取会损害测试可读性，
  **按决策接受现状**，不再追求形式清零。


### 技术债：Gate 4 全仓告警 39 → 7（仅余已接受的测试重复率）

- **分析器层统一支持 `excludePaths`**：此前只有 magic-numbers / dip / ocp 三条规则各自实现，
  同一份 `.principlesrc` 配置对 long-function 等规则静默无效；现由 analyzer 统一按规则应用，
  所有规则一致生效。
- `scripts/ccn-report.cjs`（从 xp-gate 复制的门禁工具，`.archlint.yaml` 已有同等排除）
  不再计入 long-function / deep-nesting / magic-numbers。
- `VerifyMain` JMX 计数辅助方法迁入 `JmxReport`，文件 1155 → 1130 行。


### 技术债：建立项目级 PMD 规则集，四个模块主源码告警全部清零

- `whaleaudit-core` 277 → 0，`whaleaudit-demo` / `e2e-verify` / `whaleaudit-bench` → 0。
- bestpractices 规则集**不整体引用**：一次性引入会给 Java 8 目标带来 45+ 条与本次
  治理无关的告警（varargs、StandardCharsets 等），属另一批技术债；按需单条引用
  `AvoidUsingJavaUtilDate`（压测台架必须用 JDBC 规定的 java.sql.Timestamp）。

- 新增 `config/pmd/whaleaudit-ruleset.xml`：以 errorprone 为基线，排除 7 条与 Java 惯用法
  冲突的规则（字段+getter、fail-open 宽捕获、destroy 置空、字符级字面量判定等），
  **每条排除都写明理由与替代保障**（指向具体测试）。
- 门禁适配器在 `config/pmd/*ruleset*.xml` 存在时自动采用项目规则集，其他仓库行为不变。
- 8 处语义性 `return null`（null 与空集合语义不同）以 `NOPMD` + `exemptions.yaml` 逐条登记。
- `ConfigValueParser` 的环境名字面量改为具名常量。
- **反向验证**：金丝雀文件确认规则集仍能报出 `return null`，豁免未造成假绿。


## [0.8.6.0] - 2026-12-03

### 质量治理：xp-gate 门禁可信度修复与静态发现清零（无行为变更）

- **门禁修复（可复现）**：新增 `docs/xp-gate-fixes/` 与 `scripts/apply-xp-gate-fixes.sh`，
  把 11 个上游门禁缺陷固化为补丁集（G-11/#74 Gate 6 不认 Java、G-12/#75 Gate 1 引擎缺失、
  Gate 13 不认 Maven 布局、Gate 4 结论行自相矛盾与 Python 未覆盖等），
  支持 `--check` / 应用 / `--revert`，覆盖安装后可一键恢复。
- **静态发现清零**（Gate 4）：`whaleaudit-core` 主源码 0 违规；`whaleaudit-bench`、`e2e-verify`、
  `scripts/` 结构性问题全部消除。剩余 7 条为测试文件级重复率（全仓 1.64%，门禁阈值 5%）。
- **行为变更（SPI，向后兼容）**：`PlanDiagnosticsMetricsSink` 的 12 个回调拆为
  `PlanSkipReasonSink` / `PlanConfigDiagnosticsSink` / `PlanOutcomeSink` 三个分片，
  聚合接口保持不变——实现方与调用点无需改动，方法签名与 JMX 属性名不变。
- **重构（无行为变更）**：`VerifyMain` 1352→1145 行，拆出 `JmxReport` / `VerifyConfig` /
  `VerifyDataSource`；`MySqlReportBaseline` 拆出 `ReportText` / `ReportFiles`；
  多个 bench 命令引入参数对象；`JavaLexer` 等门禁辅助代码拆分长函数与深层嵌套。
- **证据脚本去重**：`analyze-phase-c.py` 与 `analyze-concurrency.py` 的 I/O 工具抽到
  `docs/nfr/data/nfr_io.py`，Python 重复率 7.07% → 5.00%，20 例可复现性测试同绿。


### 内部：D-07 预检器的常量提取（无行为变更）

- `SqlComplexityScanner` 把 if 条件里的字符/长度字面量改为具名常量，终止子句判定
  拆为 `isGroupOrderLimit` / `isUnionOffset`，消解 8 条 PMD `AvoidLiteralsInIfCondition`。
  判定结果与阈值口径不变，`SqlComplexityScannerTest` 17 例 + `SqlParseStageOversizeTest` 5 例同绿。

### 安全：病态 SQL 的解析前规模预检（D-07 / issue #50）

- **修复**：字节数 / 布尔项数 / 括号深度在解析前预检（默认 256 KiB / 10,000 / 200 层，
  比较取 `>`，可经 `whale.audit.maxSqlBytes` / `maxBooleanTerms` / `maxParenDepth` 覆盖）。
  超限语句不再进入 Druid 解析，因此不再在业务线程上抛 `StackOverflowError`；
  放行沿用 `parseFailAction`（默认 fail-open），WARN 每数据源每原因一次。
- **新增指标** `OversizeSkipCount`：把「因超限跳过审计」与「解析失败」分开计数，
  两者都是审计覆盖损失，混计会掩盖其一。
- **未关闭**：修复后尚未在 MySQL 8.4 + PostgreSQL 16 复测，D-07 仍按开放读；
  复测前不得引用为通过。

### 非功能证据：并发扫描（R03 / NFR-02，仅台架与证据）

- **台架（`whaleaudit-bench`，不进入发布产物）**：`bench` 新增 `--pool-max` /
  `--pool-initial` / `--pool-wait-ms`，输出连接池快照（active/pooling/waiting/connect/recycle），
  并把「测量结束后池借出归零」纳入进程退出码。默认行为不变（仍为 `2×threads`），
  旧结论不受影响。同一提交内另有一处 Gate 3 驱动的重构：`run` 的退出码判据抽成
  `exitCode(...)`（圈复杂度 11 → 7），不改变计时与测量语义；归档补丁仍对应采集时的构建输入。
- **扫描**：MySQL 8.4.13 与 PostgreSQL 16.15，各 1/8/32/64/128 线程，baseline 与 L2 shadow
  各一轮，闭环饱和 30s；共 20 组。验收 **20/20 通过**：0 SQL 失败、L2 0 阻断、
  0 审计内部异常、每条 SQL 均被审计、池 `active=0` / `waiting=0`。
- **扩展性**：64/128 线程 L2/baseline 吞吐比 MySQL `1.080 / 0.915`、PostgreSQL
  `0.918 / 0.906`，未见随并发放大的审计特有拐点；R03 记 **PARTIAL**，目标 Linux 多轮
  复测完成前不关闭。
- 证据：`docs/nfr/data/phase-c/2026-11-03/concurrency/`（20 份 JSON 同源，
  `summary.json` 可复算）；报告：`docs/nfr/reports/并发扫描报告-2026-11-04.md`。
  PostgreSQL `max_connections` 在本批从 100 上调到 300，已在 `db-settings.json` 披露。

## [0.8.5.0] - 2026-11-13

> **本版本核心**：违规例外/豁免机制 —— 经人工分析审批确认安全的 SQL，可按四元组精确放行，
> 不再一刀切阻断（如夜间 job 的合法全表扫描）。**规则层零改动**；台账 fail-closed 解析；
> 默认不启用（未配 `appName` 或无台账即维持原阻断行为），可直接替换 jar、零回归。

### 新增：违规例外/豁免机制（适用 WH001–WH009 全部规则）
- **四元组精确匹配**：应用名 `appName` × SQL 参数化指纹 × 规则编号 × 数据库类型
  （mysql/postgresql/oracle）。四元组全必填，v1 不做通配——一条例外只放行
  「某个程序的某条 SQL 触犯的某条规则在某种库上」，爆炸半径最小。
- **独立 YAML 台账**（`whale.audit.exemptions.path`）：条目含 `id/appName/dbType/rule/
  fingerprint/reason/owner/reviewBy`。`reason`、`owner` 必填（人工审批留痕）；
  `reviewBy` 可选到期日（UTC，当日含），不填长期有效，填了到期即**失效回阻断**。
- **fail-closed 解析**：语法错 / 未知 ruleId / 非法字段 / 非法日期 / id 重复 → 整份拒绝，
  **保留上一份有效台账** + ERROR（结构化字段区分 I/O 瞬时不可达 vs 配置错误、首次失败 vs 曾成功后退化），
  **绝不解析失败即放行**。坏台账爆炸半径仅限例外，rules 热加载不受影响。
- **应用身份 fail-closed**：身份取外部配置 `whale.audit.appName`（各程序注册有含义的应用名，
  不用无意义 ID / jar 哈希）。未配置或不匹配 → 所有例外一律不生效、维持阻断 + 进程内一次性 WARN。
- **单点收口**：例外匹配插在 `ViolationDisposer.dispose`（REQ-G8 唯一处置点），
  顺序＝治理封顶 → 计划佐证 → 例外匹配 → 计数/上报/阻断。命中例外**不阻断、不计正常违规指标**，
  改记 `ExemptionHits`（按规则）并输出独立 `whale.audit.waived`（INFO，不限流）留痕
  （带例外 id/reason/owner/指纹/归因）；到期失效回阻断记 `ExemptionExpired` + `whale.audit.exemption`
  （WARN，entry 级去重）。指纹不可得（parameterize 失败）→ 不匹配、维持阻断。
- **指纹小工具** `SqlFingerprintTool`：输入 SQL + dbType，输出可直接粘贴进台账的双引号标量
  （复用 `SqlFingerprints.parameterize`，与运行时指纹字节级一致，往返闭环有测试锁定）；
  违规日志已带 ruleId + 指纹 + dbType，可直接复制生成条目。
- **热加载**随现有 `RuleConfigLoader` 30s/JMX 周期，`LoadedConfig` 透传不可变 `ExemptionSet`；
  增删例外无需清模板缓存、无需重启或重新部署。回滚＝移除台账条目或清空 `appName`，热生效。
- **值敏感规则 WH005 的模板级语义**：指纹归一绑定值，故对 WH005（深分页）登记例外
  ＝豁免该模板的**所有** OFFSET 绑定值（手册与审批模板显式声明，避免误以为只放行某个 offset）。
- 文档：使用手册新增 §11（四元组契约 / YAML 子集 / 指纹工具 / 处置顺序 / 到期语义 /
  留痕格式 / fail-closed 全分支 / 回滚 / 完整性边界与补偿控制 / 指标 / 已知局限）
  + 独立[例外豁免审批模板](docs/例外豁免审批模板.md)；README 能力一览/指标清单/日志限流语义同步登记。
- 测试：新增 core 单元测试锁定四元组归一（IN 列表/注释/大小写/空白）、到期失效语义
  （含跨 UTC 零点固定 Clock）、fail-closed 各分支、appName 缺失/不匹配、指纹字节级往返闭环、
  豁免与违规指标互斥；e2e-verify 增第五阶段（豁免端到端）。

## [0.8.4.0] - 2026-11-03

> **本版本包含两处安全修复（D-06 / D-08）与 Phase C 本地六项证据**。产品行为只在
> 日志输出与依赖版本上变化，不改变 SQL 判定与阻断语义。

### 安全：日志不再输出原始 SQL 字面量，统一压平控制字符（D-06，P1）

- **解析失败日志**不再原样打印 SQL：`sample` 保留结构、把字符串/数字字面量掩码为 `?`、
  压平 `\r`/`\n` 并截断到 200 字符。此前 `reportParseFailure` 直接输出整条 SQL，
  会把手机号、证件号等字面量写进日志。
- **违规日志**的指纹、表名、描述、计划证据与 `attribution` 统一压平控制字符，封堵通过
  引号标识符注入伪造日志行（`\r\nwhaleAudit violation | ...`）的路径；解析失败日志的
  `reason` 同样压平。控制字符口径补齐 C1（含 NEL）与 Unicode 行/段分隔符 U+2028/U+2029。
- **样本扫描有界**：解析失败样本只扫描前 4096 字符（输出仍截断到 200），避免超长残缺
  SQL 在持锁路径上被全量扫描；数字掩码补上指数与十六进制形态，并掩码 PostgreSQL
  dollar-quoted 字面量（`$tag$…$tag$` / `$$…$$`，含未闭合时吞到样本末尾）。
- **方言未知时 fail-closed**：引号内出现反斜杠即截断样本（MySQL 视其为转义、PostgreSQL
  标准字符串不是，两种解释都可能让文本逃出引号），dollar-quote 标签不设长度上限——
  超长标签同样是可构造的「字面量外壳」。
- 新增 17 个回归单测（字面量掩码、CRLF/Unicode 分隔符压平、长 SQL 截断与扫描上界、
  dollar-quote 掩码与位置参数不误判、反斜杠歧义 fail-closed、超长 dollar 标签，
  指纹/描述/计划证据/归因/解析原因压平），e2e 基线因指纹压平同步刷新。
- e2e 报告横幅分隔线前移一格：基线要入版本库，而行首连续等号会被仓库文件卫生检查
  误判为未解决的合并冲突标记；报告内容与判定不变。

### 安全：升级 commons-lang3 3.12.0 → 3.18.0（D-08，P2）

- OSV 扫描（`GHSA-j288-q9x7-2f5v` / `CVE-2025-48924`，MODERATE）在 3.12.0 命中，
  `ClassUtils.getClass` 可被超长输入触发 `StackOverflowError`；升级后复扫 0 条。
- 兼容性：3.18.0 的 OSGi `Require-Capability` 仍为 `JavaSE 1.8`，运行期 Java 下限与
  Java 8 字节码目标都不变；本仓库只使用 `Pair` 等稳定 API，无 API 迁移。
- 运行时依赖仍只有 Druid 1.2.28、commons-lang3 3.18.0、slf4j-api 1.7.36。

### 新增：Phase C 本地六项证据与报告

- 在真实 MySQL 8.4.13 / PostgreSQL 16.15 上完成安全日志、病态 SQL、多数据源、
  EXPLAIN 池、高基数缓存、依赖 CVE 六项：**32/32 断言通过**，10 个证据文件同一制品
  SHA-256（`a8229b0c…`）。总体状态为 **`PASS_WITH_DEFECT`**——30 例 clean、2 例 degraded
  （两库的 `SEC-DOS/long-or`），`summary.json` 的 `cases.cleanPassed=30`、
  `cases.allClean=false`、`openDefects=[D-07]` 是机器可读口径。
- 证据在代码提交 `de2c736` 的干净工作区上采集（`gitDirty=false`），制品 SHA-256 直接
  对应该提交，无需源码补丁（`sourceBound=false`）；`de2c736` 包含在 `v0.8.4.0` 标签内。
  `de2c736` 收紧了基准探针：EXPLAIN 采样基线移到预热之后（否则正控制可被预热满足），
  DoS 用例级与顶层输出 `degraded` 标记；源码变更后 10 个探针与汇总整批重采。
- 补 D-06 修复前/后同探针 A/B 日志（`d06-probe/`）与全量回归日志
  （`verification-tests.log`：core 1,595 / demo 17 / e2e 53，共 1,665 例，0 失败）。
- 报告：`docs/nfr/reports/Phase-C-本地六项安全与容量-2026-11-03.md`（v0.8，Delphi 复审证据见报告 §10；Round 1 的 5 类阻断项已逐项回应）；原始数据与 `summary.json` / `summary.md`
  归档在 `docs/nfr/data/phase-c/2026-11-03/`；复现步骤写临时目录并与归档比对，不覆盖归档。
- 新增 `analyze-phase-c.py` 与 `analyze-phase-c_test.py`：汇总可由原始数据重算，
  pytest 逐字比对归档版本（`pytest docs` 现为 13 项）。
- 基准工具修正：EXPLAIN 池占比分母改为池容量、避免计划缓存压成一次 EXPLAIN、
  归零改为轮询；DoS 探针挂 logback appender 记录审计器内部异常；多数据源计数改为增量。

### 已知缺口（未做即不宣称）

- **D-07（P1，未关闭）**：20,000 个 `OR` 项（268,931 字节）使审计解析每次执行都抛
  `StackOverflowError`；fail-open 保住业务，但该 SQL 进入审计盲区并按次写 WARN，
  代码中无显式长度/深度上限。
- 72h 浸泡、并发扫描、K8s/CFS、止血演练、目标环境 p99 复测（D-04）仍未执行；
  生产灰度条件不变。

## [0.8.3.0] - 2026-11-03

> **本版本无产品行为变更**：`whaleaudit-core` 的主代码与 0.8.2.0 逐字相同（只随版本号文件改
> pom 版本）。本次交付的是**非功能证据**与一份面向接入方的性能报告。

### 新增：Phase B 真库非功能证据入库（可机器复算）

- 真库 A/B 跑批原始数据（MySQL 8.4.13 / PostgreSQL 16.15，48 轮有效）、fail-open 故障矩阵
  16 例、JDBC 语义契约 16 项、资源生命周期 10×30s 循环、L0 发布门禁真实构建与反向自测，
  全部归档在 `docs/nfr/data/phase-b/2026-11-02/`。
- 报告：`docs/nfr/reports/Phase-B-真库L2与fail-open-2026-11-02.md`（经 Delphi 三专家 external
  评审 5 轮收敛，Round 5 3/3 APPROVED）。结论边界：**支撑研发内部试用，不支撑生产灰度**。
- 新增面向开发同学的 `docs/nfr/reports/性能测试报告-研发视角-2026-11-03.md`：
  L2 兜底实测 TPS −0.7%、CPU +1.3 个百分点以内；未达标项（p99 未结案 D-04、同机部署无结论）
  写在报告里而不是藏在脚注。

### 新增：汇总数字的可复现性测试

- `analyze-phase-b.py` 增 `out_dir` 参数（只影响写文件位置，读取仍锁证据目录），
  配套 `analyze-phase-b_test.py` 用同批原始数据重算 `summary.json` / `summary.md` 并逐字比对归档版本。
  此后任何"手改汇总"或"改坏生成器却没重跑"都会让测试红。
- 新增根 `pyproject.toml`：把 Python 覆盖率分母限定在 `docs`（xp-gate Gate 5 读取该配置），
  替代默认的全仓 `--cov=.`。
- L0 门禁的三份控制台原文（`gate-*.log`）不入库：门禁横幅的连续等号会被文件卫生检查误判为
  合并冲突标记，而重跑 `run-real-gate.sh` 会 `rm -rf` 整个证据目录并换掉 fat jar 哈希。
  改为在 `l0/ARTIFACT-MANIFEST.md` 登记 SHA-256，机器可读的判定结果 JSON 照常入库。

### 修复：静态扫描拦到的一处真问题（仅测试台架）

- Semgrep 在 `whaleaudit-bench` 的 `NfrDb.count(String table)` 报
  `formatted-sql-string`（表名拼进 SQL）。全仓确认该方法无任何调用者，**直接删除**，
  并撤掉对应豁免条目（本批豁免登记由 18 条降为 17 条）。

### 已知缺口（Phase C，未做即不宣称）

72 小时浸泡、并发扫描、安全预算（字面量泄漏 / CRLF / JMX / CVE / 病态 SQL）、
K8s 与 CFS CPU 限流、EXPLAIN 池占用比、止血演练、生产 shadow 试点。

## [0.8.2.0] - 2026-11-02

> **本版本仍无产品行为变更**：补修第二处发布流水线偶发失败。
> 0.8.1.0 的 Release 在 `ExplainSidecarTest.submitNeverBlocksWhenQueueFull` 失败，
> 因此 **v0.8.0.0 与 v0.8.1.0 都没有产出 GitHub Release**；对外交付以 v0.8.2.0 为准。

### 修复：队列满用例不再依赖消费者速度

- **现象**：`submitNeverBlocksWhenQueueFull` 断言 `Dropped > 0`，CI 上偶发为 0。
- **根因**：容量 2 且 `start()` 拉起了采样线程；flood 提交 50 条期间消费者可能把队列
  抽空，`offer` 永远不会遇到满队列。
- **修复**：改用 `startWithoutSamplingLoopForTest()`，无消费者时容量才是确定上界，
  `Dropped` 恒为 48；「若 `offer` 被换成 `put` 就会卡死」的断言强度不变。
- 版本号升至 0.8.2.0（`VERSION` 四段 / 五个 pom 三段 `0.8.2`），活文档同步。

## [0.8.1.0] - 2026-11-02

> **本版本无产品行为变更**：只修 0.8.0.0 发布流水线里的测试断言。审计判定、
> 指纹口径、配置键、JMX 属性名、Druid 下限（1.2.28）全部不变。
> 0.8.0.0 的 tag 已推送但 Release 工作流在 `Build and verify` 失败，因此**没有
> 产出 v0.8.0.0 的 GitHub Release**。
> 本版本自身的 Release 又在另一个时序敏感用例
> （`ExplainSidecarTest.submitNeverBlocksWhenQueueFull`）失败，同样**没有产出
> GitHub Release**；对外交付版本以 v0.8.2.0 为准。

### 修复：e2e 基线对采样漏斗计数的断言不再依赖执行时序

- **现象**：GitHub Actions 上 `MySqlReportBaselineTest` 失败——基线记
  `Eligible=6, Sampled=6, CacheHits=5`，CI 实测 `8, 8, 7`。
- **根因**：`ExplainSidecar.process()` 在**处理时**读取该指纹的累计执行次数来决定
  是否越过采样阈值（10 次）；主线程先跑完 15 次、队列后消费时，队首几条也会被判为
  Eligible。因此 `Eligible/Sampled/CacheHits/CacheMisses` 四个计数天然随机器/discard 时序
  浮动，不属于「逐字可复现」的基线内容。
- **修复**：这四行改为「计数等价比较」（两者都是漏斗计数即可，数值不比），其余
  行与其余计数仍逐字比较；新增 `assertPlanFunnelConsistent` 守住真正的不变量
  （`Submitted ≥ Eligible ≥ Sampled ≥ Succeeded`、缓存拆分、零计数项、行内摘要与
  分块计数一致），并新增 2 个用例证明等价比较不会放宽到其他计数。
- **未改产品代码**：采集口径本身（处理时判定）是既有语义，本次只收口测试断言；
  是否改成「提交时判定」另开 issue 评估。

## [0.8.0.0] - 2026-11-02

> **依赖升级 + 指纹契约保持**：Druid 1.2.25 → 1.2.28。
> 审计判定语义、配置键、JMX 属性名与 Filter 短名不变；升级说明见下。

### 变更：Druid 最低版本 1.2.28

- **`druid.version` 升至 1.2.28**：`SQLDialect.of` 改为静态缓存，指纹阶段的方言
  解析从约 130µs/句降到约 2µs/句（Windows 参考环境）。L2 兜底场景「性能损耗 ≤5%」
  所需的临界 DB RTT 从 2.46ms 降到 0.04ms；WSL2 Linux 参考值见 `docs/nfr/`。
- **运行时下限写进代码**：新增 `config.DruidVersionGuard`，启用态启动时检查实际
  Druid 版本，低于 1.2.28 打印 WARN（不阻断连接池）；README / CONTRIBUTING 同步
  声明「运行时要求 ≥1.2.28」。告警是**每 Filter 实例一次**，多 DataSource 各自
  打印一条，条数约等于启用审计的 DataSource 数。
- **保持「染色不改变指纹」契约**：1.2.28 起 PG/Oracle 的参数化输出会保留注释。
  新增 `sql.OwnMarkerStripper`，在解析与指纹入口剥离本工具自己的染色标记；
  业务 SQL 字面量、行注释与其他注释不受影响。
- **PG 解析矩阵重基线**：数组切片 `arr[1:2]` 由盲区变为可解析（直接解析 30→31，
  失败 6→5，盲区 7→6）；嵌套块注释形态也可直接解析。其余盲区（`UPDATE ONLY`、
  `AT TIME ZONE`、`BETWEEN SYMMETRIC`、CROSS JOIN LATERAL 函数、CTE 内 DELETE
  RETURNING、DELETE RETURNING 列清单）结论不变。
- **测试**：新增 `OwnMarkerStripperTest`（17 例）与 `DruidVersionGuardTest`（4 例，
  含「实际解析到的 Druid 版本必须 ≥1.2.28」）；`PgDollarQuoteRewriterTest` 增加
  5 例归一化链路用例（改写后再剥离标记）；更新 `PostgresParseMatrixTest` 与
  `WhaleAuditFilterIntegrationTest` 的期望值。
- **走查加固（Delphi 第 2 轮）**：标记剥离改为按方言判定词法——MySQL 的
  `#` 行注释与反斜杠转义、PG 的嵌套块注释与 `E''` 字符串；`--` 在 MySQL 中须跟空白
  才算注释；新增「染色前后指纹一致」契约测试（MySQL/PG/Oracle）、嵌套 dollar tag
  用例、Druid 参数化保注释的三方言断言、规则命中对照断言，以及版本告警在
  init、热重载、「启动关闭→热加载开启」三条路径上的幂等测试。
  全量 1643 例全绿，core 覆盖率 93.56% / 84.86%。
- **非功能测试证据链**：Phase A 的 JMH 基准、WSL2 参考值、L0 发布门禁与可移植压测包
  一并归档到 `docs/nfr/`；L0 门禁 `scripts/release-gate/check-l0.sh` 附 30 项反向自测。

## [0.7.1.0] - 2026-11-02

> **本版本无产品行为变更**：0.7.0.0 合入后，三席 Delphi 代码走查连续 5 轮收敛
> （3/3 席 APPROVED、consensus 100%），本版本是走查暴露问题的加固与口径修正。
> 审计判定结果、JMX 属性名、配置键与 `ObjectName` 全部不变。

### 修复：报告口径与可观测性

- **汇总行的规则条数**：「9 条规则全部命中」→「8 条规则全部命中」。正文只观测到 8 条
  ——WH009 要靠真实 MySQL 的执行计划判定，H2(MODE=MySQL) 上结构上命中不了；
  汇总行与正文自此各说各话的局面结束（[#24](https://github.com/boyingliu01/whale-sql-audit/issues/24)）。
- **采集漏斗口径**：报告 `[JMX 指标]` 段新增 4 行说明 `Submitted → Eligible → Sampled →
  Succeeded` 的逐级过滤关系；采集断言行由 `Sampled=6, Succeeded=1` 扩为
  `Submitted=717, Eligible=6, Sampled=6, Succeeded=1`
  （[#26](https://github.com/boyingliu01/whale-sql-audit/issues/26)）。
- **读取失败文本不再污染 stdout**：子进程读取失败时，失败文本走 stderr，不混入
  被测程序的输出通道。
- **`waitFor` 返回值不再丢失**：子进程超时路径显式判断等待结果，不再把「超时后的
  返回」当成「已结束」。

### 修复：构建与门禁

- **`.mvn/jvm.config` 的 `#` 注释行导致 `mvn` 全面不可用**：删除注释行，并新增
  `JvmConfigGuardTest` 守住「每一非空行必须以 `-` 开头」，防止复发
  （[#25](https://github.com/boyingliu01/whale-sql-audit/issues/25)）。
- **覆盖率棘轮在非 ASCII 工程路径下从未生效**：JaCoCo agent 在路径含中文时静默不写
  执行数据（退出码 0、无 stderr、无文件），`jacoco:check` 因此静默跳过。执行数据改落
  ASCII 目录（`${java.io.tmpdir}/whaleaudit-jacoco/<模块>.exec`），棘轮由
  「静默跳过」变为「真实判定」；报告输出仍在 `target/site/jacoco/`
  （[#33](https://github.com/boyingliu01/whale-sql-audit/issues/33)）。
- **构建期编码固定为 UTF-8**：避免平台默认编码影响源码与测试资源。
- **构建 JDK ≥ 9 的约束写进 README**：JDK 8 上的失败点是 `javac` 的
  「无效的标记: --release」，只提标记不提 JDK；文档现在显式写明前置版本要求
  （[#35](https://github.com/boyingliu01/whale-sql-audit/issues/35)，自动化前置检查待裁定）。

### 测试加固

- **MySQL 染色金样矩阵**：`MySqlMarkingGoldenTest` 以 15 行
  `(shape, sql, paramSql, expected, anchorMoves, swallowedByLineComment)` 金样
  固化归因锚点形态；未闭合块注释作为 fail-open 样例单独覆盖。
- **方言门的反向断言**：PG 侧新增「标记不落在尾注释内」的反向断言——PG 输出 ≠ MySQL
  输出**且**标记位置正确，避免「PG 退化回末尾追加」时测试仍绿。
- **归一化幂等**：新增「已归一化文本再归一化逐字不变」断言，期望值用独立字面量，
  不引用被测常量；版本占位符与时间戳占位符与被测类显式互校，漂移即红。
- **关流线程硬上限**：`closeAsync` 增加进程级上限 `CloserBudget`（累计 8 个），
  超限不再创建线程，并把「已创建数 / 被拒数」写进失败理由。
- **超时路径纯函数化**：抽出 `timeoutMessage(...)` / `cappedNote(...)`，失败文本逐字
  钉在测试里，使「失败理由」可被机器断言。
- **子进程编码契约**：显式钉住父进程传给子进程的编码属性，避免平台默认编码漂移。
- **并发约定与注释词法可执行断言**：把「关流救不了阻塞读」的实测结论、以及
  `-- + DEL(0x7F)` 不被 Druid 认作行注释的分歧显式写成断言
  （[#34](https://github.com/boyingliu01/whale-sql-audit/issues/34)）。

### 非功能性变更（下游知悉）

- **e2e MySQL 模式 stdout**：除首行版本标识（`被测版本 0.7.1`）外，仅有三处口径修正
  （见上文「报告口径」两条 + 「局限」段一行措辞）。基线已重新生成，diff 恰 5 增 1 改，
  并由 `MySqlReportBaselineTest` 机器断言守着。

### 已知约束（已登记，非阻断）

- [\#34](https://github.com/boyingliu01/whale-sql-audit/issues/34) Druid 不认 `-- + DEL` 为行注释 —— 已钉进断言。
- [\#35](https://github.com/boyingliu01/whale-sql-audit/issues/35) 构建 JDK ≥9 无自动化前置检查 —— 离线 `.m2` 缺 enforcer。
- [\#36](https://github.com/boyingliu01/whale-sql-audit/issues/36) PG 跨大版本字节数口径无 CI 机器强制。
- [\#37](https://github.com/boyingliu01/whale-sql-audit/issues/37) 测试辅助 `skipQuoted` 不感知 `NO_BACKSLASH_ESCAPES`（只影响测试预言机）。
- [\#38](https://github.com/boyingliu01/whale-sql-audit/issues/38) `CloseReadConcurrencyTest` 用一次性 30s 硬等待，低配 CI 可能误报（走查第 5 轮唯一 major）。
- [\#39](https://github.com/boyingliu01/whale-sql-audit/issues/39) 走查材料三处措辞与仓库现状相反。
- [\#40](https://github.com/boyingliu01/whale-sql-audit/issues/40) 金样矩阵未覆盖「尾随空白」「多语句」。
- [\#41](https://github.com/boyingliu01/whale-sql-audit/issues/41) `skipQuoted` 反引号分支零覆盖。
- [\#42](https://github.com/boyingliu01/whale-sql-audit/issues/42) `joinQuietly` 的线程存活判据有竞态（方向保守）。
- [\#43](https://github.com/boyingliu01/whale-sql-audit/issues/43) 漏斗口径说明两处独立维护。

## [0.7.0.0] - 2026-11-01

> **本版本核心**：PostgreSQL 成为**一等公民方言**——静态规则、指纹、染色、
> 执行计划采集（WH006 佐证 / WH009 全表扫描）、demo / e2e / 文档端到端可用。
> MySQL/MariaDB 行为**逐字不变**（无参数 e2e 报告除首行版本标识外与 0.6.1 基线逐字一致）。
>
> 真实机验证只覆盖 **PostgreSQL 14.24**；PG 13 / 15 / 16 的逐版真机验证尚未执行。
> 手工程序与逐项记录见 `docs/验证清单-真实PG-2026-10-31.md`。

### 新增：PostgreSQL 静态审计支持（M1）

> M1（静态能力）与 M2（执行计划侧）在本版本合并发布，`VERSION` 统一为 `0.7.0.0`。
> 若只需要静态能力、暂不启用计划采集，PG 数据源保持
> `whale.audit.explain.enabled=false` 即可，行为与 M1 试用阶段一致。

- **WH001–WH008 在 PG 语法下按 PG 语义判定**：方言配置与探测（`whale.audit.dbtype=postgresql`）、
  指纹缓存键的方言隔离、CTE 与数据修改型 CTE、PG 的 `RETURNING` 投影、
  `LATERAL` 子查询下钻、`$$...$$` dollar-quote 指纹归一化。
- **PG 的 `DELETE ... RETURNING *` 纳入检查**：此前因 Druid 的 `PGDeleteStatement`
  没有结构化 RETURNING 访问器而被列为盲区；现以 `isReturning()` 布尔位为判定依据
  构造裸 `*` 占位投影，走与 SELECT/RETURNING 列表同一判定路径。
- **SQL 染色锚点（PG 生效，MySQL 维持原样）**：标记不再无脑拼在 SQL 末尾——尾注释收尾的 SQL
  （`SELECT 1 -- c`）此前会把标记整段吞掉、慢日志看不到归因；尾分号收尾的 SQL（`SELECT 1;`）
  会让标记落到分号之外。现按「尾分号之前 → 尾部注释之前 → 末尾」的锚点规则插入，分号与注释
  按词法判断（字符串字面量与注释里的 `;` 都不是语句分隔符）。
  **该锚点规则按方言为门**：只有 PostgreSQL 走新锚点，MySQL/MariaDB 继续沿用 0.6.x 的
  「标记追加在 SQL 末尾」，其标记文本、幂等判定与参数化指纹逐字节不变
  （护栏：`MySqlBehaviourBaselineTest` + `SqlMarkingAnchorTest` 的 MySQL 金样用例）。
- **解析矩阵固化**：逐形态固化 PG 解析结论（成功 / 剥离恢复 / 失败），
  Druid 升级导致形状变化时会**显式变红**，而不是静默误报。
- **边界（明确不宣称覆盖）**：表值函数（`FROM generate_series(...)`）不下降；
  `WITH x AS (DELETE ... RETURNING id) SELECT ...` 的 RETURNING 不参与判定
  （观测信号是 `ParseRecoveredCount` +1，而非 `ParseFailCount`）；
  **PG 13 / 15 / 16 的真机验证尚未执行**（本版本真机只覆盖 PG 14.24）。

### 新增：PostgreSQL 执行计划支持（M2）

- **PG 的 `EXPLAIN (FORMAT JSON)` 采集**：复用既有的旁路异步采集链路
  （`explain.enabled=true` 才注册，不开则零 I/O / 零线程 / 零连接）。
  计划文本以 **JSON 节点树**形态解析（内置解析器，**不新增 JSON 依赖**），
  与 MySQL 的多列表格形态解析为两套并列适配器，同一套语义口径：
  `Node Type` / `Index Name` / `Index Cond` / `Plan Rows`。
- **WH006 佐证与 WH009 全表扫描在 PG 上可用**：
  WH009 以 PG 的 `Seq Scan` 判定全表扫描（对应 MySQL 的 `type=ALL`），
  `Index Scan` / `Index Only Scan` / `Bitmap Index Scan` 判定走索引；
  行数阈值 `whale.audit.rule.full-scan-rows-threshold` 与 MySQL 侧共用。
- **有效方言自动推导**：`whale.audit.explain.dialect` **未显式配置**时按
  `whale.audit.dbtype` 推导（`postgresql` → PG 采集），无需额外配置。
  显式配置且与 `dbtype` 冲突时计 `DialectMismatch`（**与 `UnsupportedDialect`
  是两回事**：前者是配置冲突，后者是「该方言本来就不支持采集」）。
- **多语句保护**：PG 的 `EXPLAIN (FORMAT JSON)` 只接受单语句，多语句 SQL 在
  **提交前**跳过（计 `MultiStatementSkipped`），不发起采集、不产生虚假失败。
- **查询超时**：`whale.audit.explain.query-timeout-seconds`（默认 `0` = 驱动默认，
  有效范围 1..86400）。非法值回落 `0` 并计 `QueryTimeoutInvalid` + 一条 WARN。
  该键**不支持热加载**，改后需重建数据源。
- **失败分类按 SQLState 而非错误文案**：PG `42501`（insufficient_privilege）
  归为 `PERMISSION_DENIED`（一次性 WARN），`57014`（query_canceled）归为
  `COLLECT_ERROR`。
- **既有 JMX 属性不重命名、不删除**：本次只**新增**三个计数器
  （`DialectMismatch` / `MultiStatementSkipped` / `QueryTimeoutInvalid`），
  原有属性名与 `ObjectName` 保持不变（由 `MetricsDocConsistencyTest` 门禁锁定）。
- **真实 PG 验证**：`docs/验证清单-真实PG-2026-10-31.md` 记录了 P0 九项的
  **真机实测**结果（JSON 采集、权限、超时、Seq Scan 阈值、索引证据、连接归还、
  dollar-quote、RETURNING、大计划规模观测），每项含命令与预期。
  清单结构由 `PostgresChecklistConsistencyTest` 门禁锁定（P0 恰好九项、
  总条目 ≥ 18、每项含命令与预期、fixture 来源登记完整）。

### 新增：`e2e-verify` 端到端验证程序
- 新增模块 `e2e-verify`，把 whaleAudit 装进一个「像真实业务」的最小 Java 应用
  （真实 `DruidDataSource` + 手写 DAO + 真实 SQL）跑一遍，验证整个组件装进应用后
  还对不对。单元测试里被 mock 掉的 Druid filter 链、JMX 注册、异步旁路线程，
  在这里全部是真实对象。
- 四个阶段共 15 条用例 + 16 条断言：规则命中（WH001–WH008）、阻断能力
  （WH001 enforced）、合规对照（零误报）、执行计划采集（JMX `Sampled > 0`）。
- **断言的是「规则命中」，不只是「SQL 放行」**：挂 logback appender 捕获
  `whale.audit.violation`，从 `ruleId=WHxxx` 提取实际命中的规则集合逐条核对。
  这一条来自开发时的真实教训——把 WH004 样本从字面量 `LIKE '%...%'` 改成
  参数化 `LIKE ?` 后，规则按设计不判占位符，用例照旧显示「放行」、整体「通过」，
  但那条规则一次都没命中。只看放行会漏掉这种静默失效。
- **退出码即结论**：0 = 全部符合期望，1 = 至少一条不符。脚本 / CI 直接看退出码。
  已实测验证：注入错误期望、或要求一条在 H2 上不可能命中的规则，程序均返回 1
  并指明是哪一条不符。
- 不需要外部数据库，默认 H2（`MODE=MySQL`）内存库。
- **明确的验证边界**：H2 的 `EXPLAIN` 产不出 MySQL 的多列表格，因此本程序
  **验证不了真实 MySQL 上的执行计划判定**——WH009 在 H2 上结构上命中不了。
  它能证明的是「采集链路端到端连通」与「缺列时诚实降级为 UNKNOWN」，
  真机判定仍需按 `docs/验证清单-真实MySQL-2026-10-22.md` 人工执行。
- **`--mode mysql|pg`**：PG 模式用自建的 PG 方言数据源
  （`whale.audit.dbtype=postgresql`）跑同一套用例，逐条断言命中规则集合。
  未知参数以退出码 2 结束（不静默回落 MySQL 模式）。
- **非功能性变更（需下游知悉）**：报告首行的版本标识由 `被测版本 0.6.1`
  改为 `被测版本 0.7.0`（它标的是「被测版本」，随发布版本走）。
  MySQL 模式其余输出（汇总行、成功明细、局限说明、退出码）逐字不变；
  若有脚本按首行做版本断言，需同步更新该字符串。
- **非功能性变更（需下游知悉）**：计划采集的**周期汇总日志行**新增四个计数字段
  （`dialectMismatch` / `multiStatement` / `queryTimeoutInvalid` /
  `timeoutGuardrailDisabled`）。该行是诊断日志（`INFO` 级、logger 名不在
  `whale.audit.*` 下），0.6.x 本就以「按需追加跳过类计数器」的方式演进
  （`unsupportedDialect` / `nonSelect` / `sqlUnavailable` 即 0.6.1 已有字段）；
  审计判定结果、JMX 属性名与 `ObjectName` 均不变，仅日志文本变宽。
  若有日志采集规则按该行的字段数或顺序解析，需同步更新。

### 修复：真实工程接入时暴露的三处干扰信号
- `dbType 探测不匹配` 日志级别 `ERROR` → `WARN`。原实现用 ERROR 输出一条明写
  「不影响启动/连接」的消息，自相矛盾；合法场景（H2 先跑通、生产切 MySQL）
  就会触发。观测信号由 `ProbeMismatchCount` 指标承担，不依赖日志级别。
- 文档补充 `druid.filters` 短名可用性：`stat`/`wall` 属 Druid 扩展模块，
  需 `druid-spring-boot-starter` 或全量包；只依赖核心包时用
  `druid.filters=whaleAudit` 单挂即可，并给出判断办法。
- 文档补充 `druid.validation-query`：Druid 默认 `testWhileIdle=true` 却无校验
  语句会打 ERROR，属 Druid 自身行为，此前容易被误认为 whaleAudit 的问题。
  §3.4 接入验证清单新增两条自检项与「dbType 探测不匹配怎么办」处置说明。

## [0.6.1.0] - 2026-10-30

> **本版本核心**：纯质量收敛，**无功能变更、无行为变更、无 API 变更**。
> 运行时行为与 0.6.0.0 完全一致，可直接替换 jar。

### 复杂度
- **CCN>10 函数清零（3 → 0）**。超阈值的三个函数全部位于质量工具脚本
  `scripts/ccn-report.cjs`（非业务源码），分别拆出子函数降至阈值内：
  - `parseCsvLine`（CCN 12）→ 拆出 `stepCsvChar`（CSV 引号状态机单步推进）
  - `verifyRowCcn`（11）→ 拆出 `recomputeRowCcn`（span 重算逻辑独立）
  - `stripNonCode`（10）→ 拆出 `skipBlockComment`（块注释跳过）

  棘轮检查：1372 个生产函数全部在基线内，无回归。业务源码最高 CCN 为 9。

### 测试
- 新增 `scripts/ccn-report.test.cjs`：以上述重构**前的原始实现**为黄金参照，
  用 22 个 CSV 用例 + 14 个代码剥离用例逐字符比对，锁定「拆函数不改变语义」。
  这是重构风险的实际控制手段 —— 这三个函数是 Gate 3 棘轮的权威实现，
  改错会让复杂度度量本身失真，比复杂度超标更严重。
- core 测试 1113 → **1144**（+31），新增 4 个测试类：
  - `PlanFingerprintTableTest`：此前该类**零测试**。它是采样阈值的唯一状态载体，
    内含手写「原子换表 + CAS 单飞」并发协议。覆盖阈值语义、容量守卫、
    null 容错、并发无损计数、换表竞争下 observe 不阻塞。
  - `PlanMetricsLifecycleTest`：noop sink 全部 19 个入口零副作用、JMX 注册/注销幂等、
    同 ds 重复注册降级、MBean 属性可读。
  - `PlanFailureDiagnosticsTest`：日志 CR/LF 脱敏（防日志注入）、
    非 MySQL 方言一次性告警、fail-open 不抛异常。
  - `ExplainSidecarMetricsTest`：关闭态 getter 不 NPE、指纹表淘汰指标**按差值**上报
    （写成累计值会指数虚高）、downgrade 抑制查询。
- 补充既有测试：`SqlFingerprintsTest` 覆盖 Druid 解析异常返回 null 的分支；
  `RuleConfigLoaderTest` 新增 16 线程并发首次访问用例。

### 覆盖率
| 指标 | 0.6.0.0 | 0.6.1.0 |
|---|---|---|
| 行 | 91.63% | **92.69%** |
| 分支 | 82.36% | **83.11%** |
| 方法 | 92.94% | **95.04%** |
| `explain` 包 | 90.2% | **93.2%** |
| `fingerprint` 包 | 77.8% | **88.9%** |

### 审查
- 复核 `RuleConfigLoader.current()` 的 `DoubleCheckedLocking` 抑制：**确认为误报**。
  `current` 字段已 `volatile`，锁内二次读，`doLoad()` 仅被两个 `synchronized` 方法调用。
  已补并发用例把该语义固定下来，避免抑制标记沦为永久放弃检查。
- 修正 `PlanMetrics` 构造器注释：`enabled` 只作配置意图快照，**不**拦截 sink 计数
  （原注释称「关闭态 JMX 属性恒 0」，与实现不符）。仅改注释，不改行为。

### 门禁
- xp-gate pre-commit **13/13 门全通过**，10.0/10。
  详见 `docs/xp-gate符合度与技术债全貌-2026-10-30.md`。

---

## [0.6.0.0] - 2026-10-29

> **本版本核心**：把 0.4 引入的执行计划旁路从「文档里有、生产里空转」修成真正可用，
> 并在其上新增第 9 条规则 **WH009（全表扫描）**。默认配置与 0.5.1.0 完全一致（双闸门皆关，
> 零线程、零连接、零 I/O、零新增违规），可放心升级。

### Fixed（严重：采集供给从未接线）

- **生产从未调用 `sidecar.submit(...)`，计划采集恒空**。0.4 引入的 `ExplainSidecar`
  具备完整的线程/队列/缓存能力，但 `WhaleAuditFilter` 的主路径（`StatementEvaluator`）
  从未把 SQL 提交给它——`PlanCache` 永远是空的。于是 §8 描述的「旁路采集执行计划」在
  生产上从没真正跑起来，只有单测里手工 `submit` 才能观察到数据。

  现补齐主路径到旁路的**唯一一根线**：`StatementEvaluator` 在解析成功后、规则评估前，
  通过窄接口 `PlanFeed.submit(rawSql, contentDigest, dbType, configVersion)` 提交一次。
  该接口由 `filter` 层 `SidecarPlanFeed` 适配到 `ExplainSidecar.submit(PlanRequest)`，
  `O(1)` 非阻塞入队，队列满按既有 `Dropped` 计数丢弃。**关闭态（`enabled=false`）连
  内容摘要都不算、连 `submit` 都不调用**，与 0.5.1.0 行为逐字节一致。

- **WH006 佐证恒 miss：查询键与存储键不是同一个命名空间**。`PlanCache` 以
  `contentDigest = SHA-256(空白归一化全文)` 为键存计划，但 `ViolationDisposer` 却用
  **参数化指纹**（`WHERE id = ?` 形态）去查——两者永不相等，佐证恒不命中，降级形同虚设。

  现统一为**内容摘要**：`StatementEvaluator` 计算 `contentDigest` 并经新增的
  `SqlContext(parameterizedFingerprint, contentDigest)` 一路传到 `ViolationDisposer`；
  计划查询（WH006 佐证、WH009 取证据）一律用 `contentDigest`，而日志/归属仍用
  参数化指纹（保持可读性）。这直接修复了 WH006 的降级生效路径。

### Added（WH009：基于执行计划的深度分析，默认关闭）

- **新规则 WH009「全表扫描」**：依据 `EXPLAIN` 的 `type` 列判定，仅当
  `type=ALL`（全表扫描）**且**预估行数 ≥ 阈值（默认 10000，`whale.audit.explain.rule.full-scan-rows-threshold`）
  时产出 WARN。
  - **判据从严**：`type=ALL` 是唯一触发条件；`UNKNOWN`（方言不支持 / 解析不出 `type` 列，
    如 H2/Oracle/PostgreSQL）**一律不报**——避免在非 MySQL 库上系统性误报（fail-open）。
  - **实现形态**：与 `PlanCorroborator` 同构，作为 `filter` 层判定器 `PlanRuleEvaluator`
    （不走 `WhaleRule` SPI），只在 `RuleConfigLoader.DEFAULT_RULE_LEVELS` 登记 `WH009=off`。
  - **双闸门**：`whale.audit.explain.enabled`（采集供给）+ `whale.audit.rule.WH009.level`
    （规则产出）缺一不产出，可独立回滚。
- **新 JMX 指标 `RuleViolations`**：`PlanMetrics` MBean 新增 `getRuleViolations()` 与
  对应 `planRuleViolations(delta)` 写入口，累计 WH009 命中数。
- **新配置键** `whale.audit.explain.rule.full-scan-rows-threshold`（默认 `10000`，
  非正数收敛为默认）。

### Docs

- 使用手册新增 **§10「基于执行计划的深度分析（0.6 新功能，WH009 默认关闭）」**：
  双闸门、判定规则、fail-open 语义、指标、上线建议、已知局限。
- 手册 §4.5 规则清单补 WH009 行与说明；§8.3 配置表补 `rule.full-scan-rows-threshold`。
- README「能力一览」补 0.6 条目。

### 兼容性

- 默认配置（`explain.enabled=false` + `WH009=off`）下，行为与 0.5.1.0 **完全一致**：
  无新增线程/连接、无新增违规、无性能开销。
- `ViolationDisposer.dispose(...)` 由接收 `String fingerprint` 改为接收包内类型
  `SqlContext`（包内 API，非公共契约，无二进制兼容问题）。

## [0.5.1.0] - 2026-10-29

> **本版本核心**：修一个「文档说得到、代码做不到」的缺陷——归因指标声称可经 JMX 查看，
> 实际从未注册。零新增功能、零行为变更（除多出一个 MBean），默认配置下与 0.5.0.0 完全一致。

### Fixed

- **`AttributionMetrics` 实现了 13 个计数器却从未注册到 JMX**。
  生产代码里没有 `new ObjectName("whale.audit:type=Attribution,…")`，
  只在 `WhaleAuditFilter` 被 `new` 出来供 `AttributionResolver` 计数——
  **计数完全不可观测**。用 jconsole 搜文档写的 ObjectName 什么也搜不到。

  这个缺陷能长期存在，是因为三处「看起来对」掩盖了它：
  类的 Javadoc 写着「JMX 可读」、getter 注释写着「JMX 属性」、
  设计文档验收标准 #5 和 CHANGELOG 也都在讲怎么看这些指标。
  计数器逻辑有单测覆盖，**注册这一步没有测试**，于是没人发现。

  现补 `AttributionMXBean` 接口 + `register()` / `unregister()`，并在
  `WhaleAuditFilter` 的 init / destroy / 初始化失败回收三条路径上接入。
  **只当归因或染色任一启用时注册**——两者都关时计数器恒为 0，注册出来只会误导。
  注册失败按旁路降级（记一行 WARN），归因与染色不依赖 JMX，照常工作。

  回归测试 5 例（`AttributionMetricsTest`），其中
  `registerExposesMBeanWithExpectedObjectName` 已用变异验证：把 `register()` 改成不注册，
  该测试立即失败。

- **ObjectName 拼写错误**：使用手册写的是 `whale.audit:type=AttributionMetrics`，
  而实际注册为 `whale.audit:type=Attribution`（与 Metrics / Governance / PlanMetrics
  保持单数名词的命名一致性）。按错误的名字找不到 MBean。

### Docs

- **使用手册 §6.1 JMX 入口表补全**：原先只列 2 个 ObjectName，
  实际共有 4 个（含 `PlanMetrics` 与新增的 `Attribution`），并标注各自的注册条件。
  另补一句 `ds` 值带双引号（`ObjectName.quote()`）的说明——
  不带引号在 jconsole 里搜不到，这是实际排查中最容易踩的一步。

- **使用手册新增 §4.7「缓存与解析容错参数」**：补上此前完全未记录、
  但用户确实可配的 4 个键——`cacheMaxEntries` / `negativeCacheMaxEntries` /
  `negativeCacheTtlSeconds` / `parseFailAction`（含 `BLOCK` 的使用警告）。

### Tests

- **1100 例通过**（core 1084 + demo 16；0.5.0.0 为 1095 例，新增 5 例）。

## [0.5.0.0] - 2026-10-26

> **本版本核心**：新增 P0「SQL 归因与染色」——让违规日志直接说出**是哪个 DAO 方法**发的 SQL，
> 并可选地在真实下发的 SQL 上打一个低基数注释，供 DBA 在 `performance_schema` 里直接定位来源。
> **默认行为**：归因**开启**（只写日志，不改 SQL）、染色**关闭**（会改写业务 SQL）。
> 不配置任何新键时，审计结论、指纹、阻断行为与 0.4.3.0 完全一致，只是日志多一个字段。

### Added

- **归因（attribution）**：`Violation` 新增 `attribution` 字段，值为 `类名#方法名`。
  - `AttributionResolver` 抓取当前线程栈，跳过内置框架前缀（whaleaudit / druid / spring /
    mybatis / hibernate / jdk 等 10 余项），取第一个业务帧。
  - **抓栈按 SQL 指纹缓存**，同一模板只抓一次；缓存键含 `configVersion`，
    配置热加载后自动失效。
  - 实测抓栈开销 **2.861 µs**（`new Throwable().getStackTrace()`）/
    **4.437 µs**（`Thread.currentThread().getStackTrace()`）。
  - 归因在**处置阶段**统一附加，覆盖全部 10 条执行路径（prepare / execute / batch）。
  - 归因文本超长时保留**方法名 + 包名尾部**而非粗暴截断 —— 截断掉方法名的归因等于没有归因。

- **染色（marking）**：`SqlMarking` 在 SQL 末尾追加 `/* whaleAudit: 类名#方法名 */`。
  - **只作用于 `connection_prepareStatement` 的 6 个重载**，且只在 `audit()` **之后**执行 ——
    这是「染色不影响指纹」的结构保证：指纹基于原始 SQL 算完并写入缓存键后，
    染色结果才流向 `chain`。
  - **新增运行时高熵值拦截**：归因文本含 UUID / 10 位以上连续数字 / 16 位以上十六进制串时
    **拒绝染色**。原因：这类每请求变化的值会让 MySQL 的 prepared statement 缓存每次都 miss，
    极端情况下打满 `max_prepared_stmt_count`（默认 16384）。这条约束不靠文档约定，靠代码强制。
  - 默认只染 SELECT；`marking.dml=true` 才染 DML，且**仍要求 SQL 能被完整解析**
    （解析失败的 SQL 不染色 —— 在无法判断语句结构时追加注释风险最高）。

- **新增 8 个配置键**（全部在 `whale-audit.properties` 有注释示例）：
  `whale.audit.attribution.enabled`（默认 true）、`.cacheMaxEntries`（2000）、
  `.maxStackDepth`（64）、`.skipPackages`（仅追加）、`.marking.enabled`（默认 false）、
  `.marking.dialects`（默认 mysql）、`.marking.maxLength`（200）、`.marking.dml`（默认 false）。
  非法值一律 **fail-fast**：写错方言名（如 `mysq1`）、非正整数容量都会拒绝启动，
  而不是静默纠正 —— 静默纠正会让用户以为配置生效了。

- **`AttributionMetrics`**（JMX）：13 个计数器，含抓栈次数/总耗时/平均微秒、缓存命中、
  无法归因、染色成功、各类跳过原因、高熵拒绝、内部异常。为此类「看不见收益」的能力
  提供可观测性 —— 没有指标就无法回答「归因到底成功了没有」。

- **新增 2 个 api 层接口** `AttributionMetricsSink` / `MarkingMetricsSink`：
  接口下沉到叶子层，使依赖方向为 `attribution → api ← metrics`，
  避免 `metrics` 与 `attribution` 之间出现越层依赖。

- **新增 `LruCache<V>` 泛型骨架**：从 `TemplateCache` 提取（原为 `final` + 硬编码
  `List<Violation>`），归因缓存复用同一套 LRU 语义。

### Fixed

- **指标实现抛异常会中断主流程**：`AttributionResolver` / `SqlMarking` 原先把
  指标汇点的异常直接向外传播，与「指标是纯旁路」的设计承诺矛盾。
  新增 `SafeMetrics` 包装层统一吞掉 —— 用**结构**而非纪律保证 fail-open
  （15 个调用点各写 try/catch 必然会有遗漏）。
  该缺陷由 `AttributionFailOpenTest` 发现。

- **`marking.dml=true` 时会染色不可解析的 SQL**：原先该分支跳过了语句类型判定，
  导致连解析都失败的 SQL 也会被追加注释。现改为仍要求 `isParsable`。

### Changed

- `AuditConfig` 以**组合**方式新增 `getAttributionConfig()`（原有 11 参构造器保留，
  新增 12 参重载）。归因配置独立成 `AttributionConfig` 而非继续堆参数 ——
  11 个参数已经是可读性上限。

### Tests

- **1095 例通过**（core 1079 + demo 16；0.4.3.0 为 942 例，新增 153 例）。
- 新增测试类：`AttributionTest`(14)、`AttributionResolverTest`(24)、`AttributionCacheTest`(7)、
  `SqlMarkingTest`(32)、`AttributionConfigTest`(11)、`AttributionConfigLoadingTest`(12)、
  `AttributionMetricsTest`(8)、`AttributionFailOpenTest`(10)、`LruCacheTest`(13)、
  `ViolationAttributionTest`(8)、`SqlMarkingIntegrationTest`(6)。
- **`SqlMarkingIntegrationTest`** 走真实 `DruidDataSource + H2(MODE=MySQL)` 链，
  并在过滤器链**尾部**挂一个记录型 Filter 截获实际下发的 SQL —— 观测面即真实链路，
  零模拟。同时验证「默认不染色」「染色后 SQL 仍可执行」「指纹不含注释」
  「ERROR 级违规仍被阻断」。

## [0.4.3.0] - 2026-10-25

> **本版本核心**：还技术债 + 把覆盖率棘轮拧紧。
> **行为零变化**——生产代码只改了一处「为可测性而加的构造器重载」，判定逻辑一字未动。
> 主题是「让最该被保护的安全网第一次真正被测到」。

### Added

- **`SqlParseStageTest`（11 例）**：`SqlParseStage` 是 0.4.1.0 从 `WhaleAuditFilter`
  拆出的类，拆分后<b>一直只被 Filter 集成测试间接覆盖，没有自己的测试锚点</b>。
  它承载一条安全决策，走反任一条后果都不轻：
  - `parseFailAction=BLOCK` 且阻断生效 → 解析失败必须**阻断**（fail-closed）；
  - `parseFailAction=BLOCK` 但阻断未生效（prod / shadow）→ 必须**降级放行**并计入
    shadow，而不是照样阻断业务。
  另覆盖负缓存短路、多语句解析、日志样本截断（敏感值不进日志）。

- **`StatementEvaluator` fail-open 纪律首次被测到**（4 例）。类的 Javadoc 一直写着
  「单条规则抛异常只放行**该规则**，不影响其他规则」，但这条纪律<b>从未被验证过</b>：
  `WhaleRules.defaults()` 是 `unmodifiableList` 静态常量，测试无法塞进一条会抛异常的规则。
  为一个护不住的安全网留测试空窗，等于没有安全网。为此新增
  `StatementEvaluator(TemplateCache, AuditMetrics, String, DisposerFactory, List<WhaleRule>)`
  构造器重载（生产路径仍走原构造器，行为不变），用例验证：抛异常的规则被放行 → 后续规则
  **仍继续执行** → `internalError` 正确计数。同时覆盖规则抛 `Error`（非 `Exception`）
  与 `metrics == null` 两种边界。

- **`AuditMetricsTest` 扩充至 11 例**（原 5 例）：补 JMX 注册/注销的失败与幂等分支。
  新增验证 `SummaryLogSupport.failOpenPeriodicTask` 在任务抛异常后**不会杀死后续调度**——
  这类失效表现为「跑一阵子后汇总日志不再出现」，是最难排查的一类。

- **`GovernanceControllerTest` 扩充至 30 例**（原 22 例）：补 `getGovernanceStatus`
  （此前**完全未覆盖**的运维排障入口）、JMX 注销边界（未注册即注销 / 被外部抢先移除）、
  重复注册、以及 `setRuleGovernance` 的 fail-closed 入参校验
  （`ruleId` 空 / `phase` 空）与 mode=off 拒写、孤儿 override 容忍。

- **`RuleConfigTest` 扩充至 13 例**（原 8 例）：补标识符引号归一化。这是白名单逃生门的
  正确性地基——Prisma 等 ORM 生成的 PG SQL **恒带引号**，白名单条目与 SQL 提取的表名
  两侧必须统一归一化，否则「加了白名单却不生效」：功能看着正常，只是逃生门失效了。
  覆盖双引号/反引号互换、大小写、首尾空白、null/空条目混入。

- **`ExplainSidecarTest` 补「零线程」断言**（+2 例）：README 与使用手册都把
  「`enabled=false` 时零线程零连接零 I/O」当作对外承诺，但此前只有 `disabledConfigDoesNoIo`
  验证了**零连接**，没人真的数过线程——**承诺比测试强，等于这条承诺没人守**。
  新增用例直接统计以 `whale-explain-sidecar` 开头的存活线程：
  `enabled=false` 走真实 `start()` 后应为 0；并配一个 `enabled=true` 的**对照组**
  证明线程统计本身有效（否则线程名拼错或统计恒为 0 时，前一个用例会永远假绿）。

### Changed

- **覆盖率棘轮上调**：`coverage.line.minimum` 0.85 → **0.91**，
  `coverage.branch.minimum` 0.70 → **0.81**。
  实测 core 为行 91.6% / 分支 82.79%，新水位在实测下方留 0.6~1.8 个百分点余量。
  语义仍是 pom 注释写的「不许明显倒退」——掉这么多通常意味着成片的失败路径/降级路径
  失去覆盖，而不是正常的增删代码。

- `CONTEXT.md`：项目上下文与开发约定（新增）。

### 覆盖率变化

| 指标 | 0.4.2.0 | 0.4.3.0 |
|---|---|---|
| core 测试数 | 884 | **926** |
| core 行覆盖 | 90.51% | **91.6%** |
| core 分支覆盖 | 80.98% | **82.79%** |
| 未覆盖分支 | 337 | **305** |
| `SqlParseStage` 分支 | 63.9% | **72.2%** |
| `StatementEvaluator` 分支 | 78.0% | **90.0%** |
| `RuleConfig` 分支 | 75.0% | **87.5%** |
| `AuditMetrics` 分支 | 52.9% | **67.6%** |
| `GovernanceController` 分支 | 70.2% | **75.0%** |

> **关于剩余 305 个未覆盖分支**：抽样统计约 19% 是纯防御性空检查
> （`loader == null` / `metrics == null` / `ObjectName` 构造兜底 / `LOG.isXxxEnabled()`），
> 正常装配下不可达。为它们写测试只能靠反射改 final 字段，测的是反射而不是行为，
> 因此**有意不追**。覆盖率数字低一点，好过用假测试把不可达代码画成绿色——
> 这条取舍写进了 `AuditMetricsTest` 的类注释。

### Docs（文档与代码对齐）

逐条核对面向用户的文档（`README.md`、使用手册、真实 MySQL 验证清单）与代码实际行为。
核对方式：把文档里的每个配置键、JMX 属性名、测试类名、依赖版本、枚举值都回溯到源码。

- **`ParseRecoveredCount` 指标此前在 README 与使用手册里都没有记录**。它是
  「直接解析失败 → 剥离顶层 `RETURNING` 后重试成功」的次数（issue #12），
  与 `ParseFailCount` 是**互斥的两个结局**。漏记的后果：运维看到 `ParseFailCount=0`
  会以为没有解析问题，实际有一部分是走了恢复路径——**在依赖恢复路径这件事本身不可见**。
  已补入两份文档，并说明「稳定非 0 不是故障，但要知道审计在依赖恢复路径」。

- **验证清单里的指标名写错了**：`CollectLatencyMillis` 不存在，真实属性是
  `P95CollectLatencyMillis`。按错名去 JMX 里找会找不到，而清单本身又写着「P95」，
  属于笔误但会直接卡住验收操作。

- **`TotalEvaluations` 补入使用手册**：它是判断其它计数是否有意义的分母——
  为 0 说明审计根本没生效，这个前置判断比任何一个具体计数都重要。

- **「零线程」承诺此前没有测试支撑**（本次同时补测试，见 Added）。
  `enabled=false` 时零线程在实现上成立（`executor` 保持 null、`start()` 直接返回），
  但此前只有注释这么写，没有任何用例数过线程。

核对通过、**无需改动**的项目（记录在此以免下轮重复核对）：

- 22 个配置键：代码中定义的全部 `whale.audit.*` 键在 README 中均已记录，无幽灵键；
  文档里出现的 `whale.audit.parse` / `whale.audit.violation` 是 logger 名而非配置键。
- JMX 属性名：Metrics 全 15 个属性、Explain 全 22 个属性，文档引用与代码逐字一致。
- 治理 MBean：`captureBaseline` / `resetBaseline` / `setRuleGovernance` /
  `getRuleGovernance` / `isBaselineCaptured` 均真实存在，§5 四步操作可照做。
- 熔断参数 5 次 / 30s / 300s、`NegativePlanMemory.clear()` 双签名、
  失败枚举 `PERMISSION_DENIED` / `CONNECT_ERROR` / `MISMATCHED` / `UNKNOWN`。
- 依赖版本 Druid 1.2.25 / SLF4J 1.7.36 / commons-lang3 3.12.0。
- 文档引用的 13 个测试类、82 个代码标识符全部可追溯到源码
  （`AuditBlockClassifier` 在 `whaleaudit-demo` 而非 core，引用无误）。
- TTL 约束的 fail-open 行为、G1（prod 强制 shadow）fail-fast、
  `PlanCollectorFactory` 装配异常降级为不采集——均已对照源码确认。

### Fixed（文档中「照着做会失败」的三处）

这三处的共同点是：**照着文档操作会失败，而文档本身不报错**。

- **README 与使用手册的运行命令拼不出真实 jar 名**。命令写的是
  `whaleaudit-demo-$(cat VERSION).jar`，但 `VERSION` 是四段式（`0.4.3.0`）、
  jar 是三段式（`0.4.3.jar`），照抄会得到 `No such file`。改为
  `V=$(cut -d. -f1-3 VERSION)` 后取用，并已实跑 `scenario1` 验证退出码 0。
  使用手册两处写死的 `0.4.3.jar` 同步改为同一写法，避免下次升版本再腐化。

- **README 的覆盖率阈值是旧的**：仍写「core 行 ≥85% / 分支 ≥70%」，而 pom 已是
  0.91/0.81。这正是接入方判断「我的改动会不会挂」的依据——阈值写小会让人以为
  86% 就够，本地过、CI 红，然后去查环境差异。

- **README 说豁免 `reviewBy` 是 `2027-10-09`，文件里根本没有这个值**：
  实际是 `2027-10-20`（184 处）与 `2027-10-22`（49 处）两批。

- **CONTRIBUTING 说 parity 基线是「90 条语料」，实际 114 条**。已改为不写死条数、
  指向 `rule-parity-baseline.properties`——同一份文档第 23 行本来就在说
  「测试数量不在文档中写死」，自相矛盾。

### Changed（`CONTEXT.md` 结构描述）

- `StatementEvaluator` 行数 210 → **226**（0.4.3.0 新增构造器重载与 Javadoc 所致）。
  已实测其余类行数、`explain` 层 41 类、覆盖率 91.6%/82.79%、测试数 939 均准确。

### Added（`DocNumericConsistencyTest`，新门禁）

把「文档里写死、代码里有权威值」的数字锁住——这类数字写错时**没有任何运行时报错**，
只有使用者照着抄之后才在别处失败，本次一次就查出三处，所以不该再靠人工定期核对：

- README 声明的 jacoco 阈值 ⇄ `pom.xml` 的 `coverage.line/branch.minimum`
  （core 与 demo 四个数字逐一比对）；
- 活文档（README / 使用手册 / CONTRIBUTING）中的项目版本号 ⇄ `VERSION`；
  历史版本引用与第三方依赖版本需登记到 `ALLOWED_NOT_PROJECT_VERSION`。

两例均实测验证会拦：把 README 阈值改回 85%/70% 时精确报出
「core 行覆盖：README 写 85%，pom.xml 是 0.91（即 91%）」；把依赖坐标改成 `0.4.9`
时报出与 `VERSION` 不一致。

### 核对通过、无需改动

`CONTRIBUTING.md` 的 JDK/Maven/依赖声明、`Whale001~008` 规则类前缀、
`DispatchRegistryInvariantTest` / `RuleSupportParityTest` 存在性、三处 pom 与
VERSION/CHANGELOG 版本一致；`docs/调研-大厂慢SQL治理方案-2026-10-25.md` 中
关于本项目的技术断言（41 类、仅降级 WH006、fingerprint 模块、四步收敛已实现）。
带日期的历史文档（设计、spike、分项评估）按「当时快照」保留，不按今日代码改写。

### Added（产品线试用指引）

新增 `docs/试用指引-产品线-2026-10-25.md`，面向"要把工具推给别的团队试用"的场景。
与使用手册的分工：手册回答「怎么配」，指引回答「该不该用、试用期能得出什么结论」。

写作时把三条容易说错的事钉住了：

- **默认配置不阻断，这一点要说清而不是让人自己推断**：`env=prod` + `shadow=true` +
  `governance.mode=off` 三者叠加，且 `isBlockingEffective()` 要求
  `!shadow && env != PROD` 才阻断。指引里明确指出**唯一的误伤风险**是
  「`env=dev` + `shadow=false` + 某规则级别为 error」三者同时成立，试用第一步不要动 shadow。

- **明确区分「能试用」与「能验收」**：把 35 项取证按四类理由解释为什么本地做不了
  （优化器行为、权限边界、运行时行为、验收定义），避免"未完成"被理解成"补几个测试就行"。

- **只读连接池前提前置**：本组件是 Druid Filter，用 HikariCP 的项目不改造接不进来，
  这条放在第一步之前，免得对方投入时间后才发现。

同时修正使用手册中 **5 处 JMX ObjectName 写法**：文档写 `ds=<dataSourceId>`，
而代码用 `ObjectName.quote()` 生成的是 `ds="<dataSourceId>"`（实测确认）。
两者是不同的 ObjectName，照文档在 jconsole 里搜不到。

### 门禁状态

`mvn verify` 942 例（core 926 + demo 16）全绿 ｜ 静态分析 0 problem ｜ 架构分层 19 例 ｜ CCN ratchet ✅


## [0.4.2.0] - 2026-10-25

> **本版本核心**：把两条此前「只有声明、没有执行者」的东西变成真正的门禁——
> `architecture.yaml` 的分层约束，以及一批只被集成测试间接覆盖或完全没测的关键路径。
> **行为零变化**（除一处文档承诺的实现修正），不新增特性。

### Added

- **`ArchitectureConstraintTest`（6 例）**：把 `architecture.yaml` 的分层声明变成真正的门禁。
  此前该文件只是一份"写在文件里的期望"——全仓搜索只有一处注释提及它，而本该负责架构合规的
  Gate 6（archlint）对 Java 空转（171 个 `.java` 只分析 1 个却给 10.0 满分，
  [xp-gate#590](https://github.com/boyingliu01/xp-gate/issues/590)）。
  检查项：无越层依赖 / 无未归层的包 / 无空转的层 / 层依赖图无环 / `api` 层是叶子 / 声明自洽。
- **`ArchitectureDeclarationParser`**：`architecture.yaml` 的 fail-closed 解析器。
  拼错层名、缺 `allowed_imports`、重复层名、未知顶层键、序列空元素、tab 缩进一律抛异常并带行号。
  解析一旦宽松，门禁就会拿错误的声明去比对代码，得出"全部合规"的假结论——比没有门禁更危险。
- **`ArchitectureDeclarationParserTest`（13 例）**：覆盖上述 fail-closed 契约。

### Added（自动化测试补强）

补齐此前只被集成测试间接覆盖、或完全没有测试的关键路径。全部使用真实装配，不 mock 内部协作方。

- **`StatementEvaluatorTest`（12 例）**：覆盖「参数化 → 缓存 → 规则 → 处置」链路。
  重点钉住两条最容易写错、出错后最难发现的不变量：
  缓存命中路径的正确性，以及 `nodeTypes` 预过滤 / 规则禁用 / 级别 OFF 的跳过判定。
- **`ViolationDisposerTest`（9 例）**：覆盖处置收口点的三条核心判定——
  **PROD 恒不阻断**（G1 fail-closed 安全约束）、shadow 模式只观测、BASELINE 模式下
  处于 `baseline` 阶段规则的 ERROR 封顶为 WARN，以及「首个阻断形成后仍继续遍历」。
- **`PlanCacheTest` 新增 10 例**：`peek()` / `peekByDigest()` 此前**完全没有测试**。
  这两个方法是降级佐证（REQ-E7）专用的只读通道，语义与 `get` 不同。

### Fixed

- **`PlanCache.peek()` 违反自身的 LRU 承诺**（由上述新增测试发现）：
  方法 Javadoc 明确写「不刷新 LRU 顺序」，但底层 `LinkedHashMap` 是
  `accessOrder=true` 的，**`get` 本身就会把条目移到队尾**——实现在读取的同时
  刷新了 LRU 顺序。后果是窥视者会把条目顶到队尾，挤掉真正在用的缓存条目。
  改为遍历 `entrySet()` 取值（不改变访问顺序），并补测试钉住该语义。

- **`explain` 层两处越层依赖**（由新门禁首次运行时发现，此前存在了一整个版本无人察觉）：

  | 越界 | 实际用途 | 处置 |
  |---|---|---|
  | `explain -> probe` | `PlanCollector` 用 `InternalSqlMarker` 判定 SQL 是否审计工具自身发出 | 确认 `probe` 是叶子层（不 import 任何内部层）且不成环后，显式加入 `allowed_imports` |
  | `explain -> metrics` | `PlanMetrics` 用 `SummaryLogSupport` 构造 daemon 线程与 fail-open 周期任务 | 确认 `metrics` 不反向依赖 `explain` 后，显式加入 |

  放宽后仍禁止 `explain -> rules / filter / governance`（保留原有设计意图）。

### Docs

- `docs/项目状态评估-2026-10-24.md` 更新：分层约束从「⚠️ 未强制」改为「✅ 已强制」，
  并记录门禁首次运行时抓到的两个真实越界。

## [0.4.1.0] - 2026-10-22

> **本版本核心**：纯重构与质量治理，**不新增任何特性**。行为零变化（850 个测试全绿），
> 目标是让 xp-gate 全部 13 道门禁"按明确意图"达标，并把 xp-gate 自身的 8 个缺陷
> 提为上游 issue 后在项目侧绕过。

### Changed

- **拆 12 个 god class**（行为不变，只移动职责）：

  | 原类 | 拆出的类 |
  |---|---|
  | `PlanCollector`（607 行） | `PlanAdmission`、`PlanFailureDiagnostics` |
  | `GovernanceController`（561 行） | `GovernanceStateStore` |
  | `ExplainConfig`（375 行） | `ExplainConfigValues` |
  | `WhaleAuditFilter`（825 行） | `SqlParseStage`、`StatementEvaluator`、`ViolationDisposer`、`SummaryLogTask` |
  | `PlanMetrics` | `PlanMetricsSinkAdapter`、`PlanFunnelCounters`、`PlanCacheCounters`、`PlanDiagnosticsCounters`、`PlanLatencyHistogram` |
  | `AuditMetrics` | `AuditVerdictCounters`、`AuditParseCacheCounters`、`AuditCoverageCounters` |
  | `RuleConfigLoader` | `ConfigValueParser` |
  | `PlanCache` | `PlanCacheStats`、`NegativePlanEntry` |
  | `ExplainSidecar` | `SidecarCounters` |

- **JMX 接口按维度拆分**（避免单个巨型 MBean）：`PlanMetricsMXBean` 拆为
  `PlanThroughputMXBean` / `PlanCacheMXBean` / `PlanDiagnosticsMXBean`
  （后者再拆 `PlanSkipMXBean` / `PlanLatencyMXBean`）；`AuditMetricsMXBean` 同理。
  **对外暴露的属性名与集合键完全不变**，`MetricsDocConsistencyTest` 仍然校验。

- **周期汇总日志的装配收敛为共享实现** `SummaryLogSupport`：`AuditMetrics` 与
  `PlanMetrics` 原先各自内联匿名 `ThreadFactory` + 匿名 `Runnable`，现在共用
  daemon 线程工厂与 fail-open 任务（`FailOpenTask`）。这消除了两处 5–6 层嵌套，
  也让"daemon 标志 / 异常兜底 / 周期单位"三件事不可能再在两个实现间漂移。

- **规则类骨架上提** `AbstractDmlRule`：`WH004/006/007/008` 的 `id()` 与
  `nodeTypes()` 移入基类，各规则只保留 `ruleId()` 与自己的判定逻辑。

- **测试夹具重整**：`PlanCollectorFactoryTest` 里 350 行的 JDBC 假件拆为
  `FakeConnection` / `FakeDataSource` 两个独立文件；`WhaleAuditFilterIntegrationTest`
  的匿名 `Callable` 提为命名类 `LatencyProbe`。

### Added

- `jscpd.conf.json`：显式 ignore 集合（日志 / 快照 / YAML / properties / target），
  使 Gate 2 的重复率统计只针对真实源码。
- `.semgrepignore`：记录两类已复核的 semgrep `auto` 命中（门禁脚本的路径拼接、
  GitHub Actions 的 major 版本标签），应用代码仍在完整规则集覆盖下。
- `scripts/measure-java-principles-adapter.cjs`：对照脚本，同时输出 xp-gate Java
  适配器口径与真实方法声明数，供 xp-gate#587 的证据复现。
- `package.json` / `package-lock.json`：`tsx@4.20.6` 与 `jscpd` 作为
  devDependency，并提供 `gates:principles` / `gates:jscpd` 两个 script
  （绕过 xp-gate#586 的 cmd.exe 8191 字符上限、#593 的 Windows 工具探测）。
- `.ccn-baseline.json`：新增 1160 条 CCN 基线（含 `scripts/` 首次纳入），
  本轮 0 回归。
- `docs/告警例外说明-Gate2与Gate4-2026-10-22.md`：逐条记录 Gate 2/Gate 4
  剩余告警的性质与不复核理由。
- `docs/xp-gate-defect-report-2026-10-22.md`：8 个 xp-gate 缺陷的根因分析、
  可复现证据、项目侧绕过方式与上游 issue 编号。

### Fixed

- **静态分析告警清零**（`wc-java-lint`）：71 项 → **0 项**。其中真实缺陷包括：
  `PlanCacheCounters.java` 因早前的文本替换事故丢失全部换行、整文件塌成一行
  （checkstyle 报 20 项）；`StatementEvaluator` 的 `reporter` 字段与构造参数在
  重构后成为死代码；`RuleConfigLoader.parseGovernanceMode` 成为未使用的私有方法；
  `RuleSupport` 的 4 个空钩子方法缺少说明；2 处 `Logger.warn` 缺日志级别守卫。
- **CCN 回归修复**：`AuditMetrics::register` 5 → 6，抽出 `warnAlreadyRegistered()` /
  `warnRegisterFailed()` 后回落。
- **重复代码**：全仓 11.86% → **1.26%**，生产代码 **0.37%**。
- **值敏感魔数提为具名常量**：LRU 缓存的 `INITIAL_CAPACITY` / `LOAD_FACTOR`、
  `MAX_LOG_SQL_CHARS`、`FINGERPRINT_HEX_LEN`、`SUMMARY_RATE_EPSILON`、
  各 `StringBuilder` 初始容量，以及 demo 中本应使用却硬编码的
  `WhaleAuditFilter.BLOCK_VENDOR_CODE`（93001）。

### Docs

- `.principlesrc` 阈值标定：`god-class.threshold` / `solid.srp.methodThreshold`
  30 → **85**，附实测依据（xp-gate#587 的 `countMembers()` 把调用点计为成员，
  本工程最大偏差 1.81×）与"上游修复后回调到 15"的明确约定。
- `.principlesrc` 为 `solid.dip` 的排除清单补充注释：只排除值对象/异常/JDK 集合/
  测试替身，真实协作者刻意保留可见；组合根内的 29 条保留为可审计的已知项。

## [0.4.0.0] - 2026-10-22

> **本版本核心**：结合数据库真实执行计划进行慢 SQL 审计。**默认关闭，零侵入**。

### Added

- **执行计划旁路采集（`explain` 层，全新）**：异步 `EXPLAIN` 采集真实执行计划，
  解析 `type` / `key` / `possible_keys` / `rows` / `Extra` 列，得出三值索引有效性判定
  `EFFECTIVE` / `FULL_INDEX_SCAN` / `NONE`。
  - **绝不阻塞业务**：独立旁路线程 `whale-explain-sidecar`，业务路径零等待。
  - **默认关闭**：`whale.audit.explain.enabled=false`，零线程、零连接、零 I/O。
  - **四重保护**：采样阈值、令牌桶限流、指数退避熔断（连续失败 5 次开、
    30s→300s 退避）、队列满即丢弃。
  - **连接安全**：每次采集借连接后用 `try-with-resources` 归还并标记 read-only，
    已验证 `activeCount` 归零。
  - **只支持 MySQL/MariaDB**：PG/Oracle/SQLServer 不做"假装支持"，
    配置后只计 `UnsupportedDialect`。
  - **只对 SELECT 采集**：只读账号对 DML 发 `EXPLAIN` 必然失败，代码层面直接跳过。

- **WH006 计划佐证降级（`whale.audit.explain.corroborate`，默认关闭）**：
  计划确认索引有效时，把 WH006 从 **WARN 降为 INFO**，消除其静态判据的已知误报
  （实测 `DATE(created_at) = '常量'` 会被 MySQL 下推为 `type=range, key=idx_created`，
  索引实际有效）。
  - **只降不删**：降级后仍然上报、仍然计数，只是日志级别变 INFO，**绝不删除违规**。
  - **只有 `EFFECTIVE` 才降级**：`FULL_INDEX_SCAN` / `NONE` / 无证据一律保持 WARN。
  - **悲观记忆（SF-3）**：某 SQL 曾观测到不走索引，则 30 分钟内即使后来采样到
    走索引也不再降级 —— 一次成功不推翻曾经的坏计划。
  - **证据脱敏**：`Violation.planEvidence` 只含 type / indexUsage / 索引名 /
    估算行数 / 采样次数，**不含 SQL 文本与任何字面量**。

- **`ViolationLevel.INFO`**：新增 INFO 级别（`INFO, WARN, ERROR, OFF`）。
  降级后的违规需要它才能"退出告警规则但不消失"。

- **`Violation.planEvidence`**：降级依据字段，未降级时为 `null`（不污染既有输出）。

- **JMX 指标 `whale.audit:type=PlanMetrics,ds=<id>`**：20 个只读属性，
  其中 `Downgraded` 是降级护栏（异常升高说明降级面失控）。
  另有每 5 分钟周期的汇总日志。

### Fixed

- **降级会静默失效（BUILD 期发现的真 bug）**：`withFingerprint` 原实现对
  "规则已自带 fingerprint"的违规直接返回原对象，导致有效级别根本没写进去 ——
  结果是计数按 INFO 记、真正上报的对象却仍是 WARN。判据改为
  "指纹无需补齐 且 级别无需改写 且 无证据要附"才复用原对象。

- **INFO 日志被门禁误关（BUILD 期发现的真 bug）**：`ViolationReporter` 若沿用
  `isWarnEnabled()` 做门禁再调 `info()`，当应用把 `whale.audit.violation` 配成
  WARN 时门禁为真、日志却被丢弃 —— 违规真的消失，正是"只降不删"要防的。
  改为 INFO 分支用 `isInfoEnabled()`，被关闭时退回 WARN 输出。

- **悲观记忆 TTL 与计划缓存 TTL 不一致（设计缺陷，BUILD 期暴露）**：
  设计承诺"记忆 TTL(30min) > 缓存 TTL(5min) ⇒ 缓存期内判断一致"，
  但只在记忆 TTL 从**写入缓存时刻**起算时成立。反例：t=0 观测到无索引、
  t=1700s 才写缓存，则记忆 1800s 到期而缓存活到 2000s，
  中间 200s 同一份缓存计划会时而抑制、时而允许降级。
  修法：`PlanCache.put()` 成功后对已存在的悲观记忆调用 `touch()` 对齐时间戳
  （不创建条目、不改变"坏过"的事实）。

### Changed

- **`architecture.yaml` 新增 `explain` 层**：`allowed_imports: [api, config, cache, sql]`。
  刻意禁止依赖 `rules`（规则层必须保持纯 AST、零 DB 依赖）与
  `filter`/`metrics`/`governance`（避免反向依赖成环）。

### Documentation

- 使用手册新增 **§8 执行计划辅助审计**：配置项、降级判定规则、JMX 指标、
  手动干预、安全注意事项、失败排查表、已知局限。
- 新增 `docs/验证清单-真实MySQL-2026-10-22.md`：真实 MySQL 环境的分阶段验证
  步骤（只读账号准备 → 第一阶段只采集 → 第二阶段开降级 → 误报核对 →
  失败路径 → 已知局限）。
- 新增 `docs/EXPLAIN-spike-2026-10-22.md`：技术验证报告（含实测数据：
  `EXPLAIN` 热路径 0.33–0.85 ms/次、裸 `DriverManager` 连接 11.25 ms 等）。

### Notes

- **真实 MySQL 验证待补**：自动化测试已覆盖管线与判定逻辑，但涉及真实库的
  取证项（`AC-1`..`AC-12` 中依赖真实执行计划的部分）尚未在真实 MySQL 上执行。
  这部分**不影响默认行为**——本功能出厂即关闭（`enabled=false`、`corroborate=false`），
  不开启时与 0.3.4 完全一致。真实库验证清单见
  `docs/验证清单-真实MySQL-2026-10-22.md`。
- **PG / Oracle / SQLServer 计划采集**、**DML 计划**、**基于计划的新规则**
  （全表扫告警等）均为明确的 non-goal，不在本版本范围内。

## [0.3.4.0] - 2026-10-21

### Fixed
- **CTE（`WITH` 子句）整体漏判（P0）**：`RuleSupport.walkQuery` 原先只走 `select.getQuery()`，
  而 Druid 把 WITH 子句挂在 `SQLSelect.getWithSubQuery()` 上，导致 CTE 体既不被规则判定、
  也不产生 unknownNodes 计数——**静默漏判**。`WITH x AS (SELECT * FROM t) SELECT id FROM x`
  此前零告警，现正确报 WH002，且 PG/MySQL/Oracle/SQLServer 四方言一致。
  同时下钻 PG 数据修改型 CTE 的 `Entry.getReturningStatement()` 分支
  （其 `getSubQuery()` 为 null，仅走前者会漏）。回归：`CteTraversalTest`（13 例）
- **`RETURNING *` 投影漏判（P1）**：`RETURNING *` 的投影在 DML 语句根上，不产生
  `SQLSelectQueryBlock`，WH002 的 `onQueryBlock` 回调看不到它。实测 Druid 能正常解析并保留该列表
  （`recovered=false`、`PGUpdateStatement.getReturning()` 返回 `[*]`），故属可检而非不可避免。
  WH002 现直接读 UPDATE/INSERT 的 returning 列表。回归：`ReturningStarTest`（6 例）
- **WH005 深分页漏判 cast 包裹的 OFFSET（P1）**：`RuleSupport.literalValue` 只认裸
  `SQLIntegerExpr`，`OFFSET 20000::bigint`（`PGTypeCastExpr`）/ `CAST(20000 AS BIGINT)` 取不到值
  而静默放过。现剥掉 cast 包裹（含多重 cast）后再取字面量。回归：`DeepPaginationLiteralFormsTest`（8 例）
- **WH001 看不到嵌在其他语句内的 DML（P1）**：WH001 原在 `check()` 里用 `root instanceof`
  自行判定，只有语句根本身是 UPDATE/DELETE 时才工作。PG 数据修改型 CTE
  （`WITH x AS (DELETE FROM t) SELECT ...`）的语句根是 SELECT，DML 体挂在
  `Entry.getReturningStatement()` 上，因此完全漏判。这代表"任何 DML 嵌在别的语句里"的整类形态。
  修复：`RuleSupport.Walker` 新增 `onDmlStatement` 回调（默认 no-op，既有规则零影响），
  由骨架在分发到 DML 时统一触发，WH001 改由该回调驱动。回归：`CteTraversalTest` 新增 1 例
- **WH003 把 `ON true` 当作有效连接条件（P2）**：`JOIN LATERAL (...) s ON true` 是 PG 最常见的
  LATERAL 写法（子查询已在 WHERE 引用外层列，ON 仅占位），Druid 将其解析为非 null condition，
  原实现据此按"有显式 ON"豁免。但 `ON true` 在优化器视角与无连接条件等价，会退化成笛卡尔积，
  正是 WH003 要抓的形态。现把恒真布尔字面量视为缺 ON。回归：`Whale003MissingJoinConditionTest` 新增 6 例
- **demo 未知场景参数静默通过（假绿）**：`java -jar whaleaudit-demo.jar scenario99` 此前不报错、不跑任何场景，
  却打印「全部场景断言通过」并以退出码 0 结束（`shouldRun()` 对未知场景名直接返回 false，且无参数校验）。
  现增加 `WhaleAuditDemoHarness.KNOWN_SCENARIOS` 白名单校验，非法参数打印合法值后以非 0 退出码终止
  （消息带 `[用法错误]` 前缀，便于与断言失败区分）。退出码语义：`0`=全部通过，非 0=失败。
  新增 `DemoScenarioArgsTest`（7 例）锁定该行为
- **R-04 补充 filter 生命周期与 fail-open 测试**：fail-open（初始化失败后业务 SQL 照常执行）
  是 whaleAudit 最核心的安全承诺，此前没有任何针对性测试。现新增
  `WhaleAuditFilterLifecycleTest`（5 例：未 init 即 destroy、destroy 幂等、未初始化 getter 返回 null 等）
  与 `WhaleAuditFailOpenIntegrationTest`（3 例：非法配置 / 配置文件缺失两种场景下
  H2 连接池仍能建表、插入、查询、无 WHERE UPDATE；正常配置下连接池可干净关闭）
- **`MERGE` 语句整体不被遍历（P1）**：`MERGE` 不在 `STATEMENT_DISPATCH` 里，整条语句落到
  "未识别语句根"分支，只留一个 `UnknownNodeCounts` 计数——于是
  `MERGE INTO u USING (SELECT * FROM t) s ON (...)` 的 `USING` 一侧裸 `SELECT *`
  **八条规则全部零命中**。现纳入遍历，覆盖 `USING` 表源、`ON` 条件、
  `WHEN ... THEN UPDATE SET` 赋值表达式三处。`INTO` 目标表与 WH001 判定**刻意不纳入**
  （理由见下方 Known limitations，保持原决策不变）。回归：`MergeTraversalTest`（5 例，
  含"WH001 不得误报 MERGE"）

### Known limitations
- PG `DELETE ... RETURNING *` 仍不判定：`PGDeleteStatement` 无 `getReturning()` 结构化访问器
  （RETURNING 仅保留在 `toString()` 中），拿不到列表即跳过，不臆造违规
- `MERGE` 的 `INTO` 目标表与 WH001 判定**不纳入**，这是**有意的显式非覆盖**而非遗漏：
  MERGE 的更新范围由 `ON` 连接条件界定，语义上不存在 WHERE 子句；把
  `WHEN MATCHED THEN UPDATE SET a = s.a` 喂给"无 WHERE 全表操作"的 WH001 会命中
  标准合法写法造成系统性误报。（0.3.4 起 MERGE 的 `USING` / `ON` / `WHEN UPDATE` 已正常遍历，
  见上方 Fixed）
- 表值函数 / `VALUES` / `LATERAL` 表源仍不下降（计入 `UnknownNodeCounts` 信号）

### Changed
- 文档与代码对齐（2026-10-20 全量质量扫描发现，详见 `docs/quality-scan-2026-10-20.md`）：
  使用手册版本头 0.3.1.0→0.3.3.0、jar 坐标与路径 0.3.0→0.3.3；README/CONTRIBUTING/demo pom 的
  测试计数 340/404→core 557、场景数 5→6、覆盖率基线更新为实测值（行 87.7%/分支 76.1%/指令 88.9%）
- README「语法覆盖边界」重写为修复后的现状表，并显式列出剩余缺口
- README 与使用手册补充 **commons-lang3 运行时依赖说明**（Druid 1.2.25 `Pair` optional 缺陷导致的有据偏离，
  依赖收敛时不可剔除）
- **README 新增「语法覆盖边界」小节**：显式声明 CTE、MERGE、`RETURNING *`、表值函数/LATERAL 当前不被规则检查
  （其中 CTE 无 unknownNodes 信号，属静默跳过），并提示"零告警 ≠ 完全合规"
  （0.3.4 起 CTE 与 MERGE 的 `USING`/`ON`/`WHEN UPDATE` 已纳入检查，该小节已同步改写）

## [0.3.3.0] - 2026-10-14

### Fixed
- **WH001 表名白名单引号归一化**：Druid PostgreSQL 方言从 `FROM "Table"` 提取的表名带双引号，此前 `isTableWhitelisted` 不剥引号导致白名单逃生门对所有 ORM 生成的带引号标识符失效（漏报）。修复收敛到 `RuleConfig` 构造器单点归一化（`stripIdentifierQuotes` 剥 `"`/反引号 + `Locale.ROOT` 大小写归一），`RuleConfigLoader` 还原为 trim-only
- **DELETE...RETURNING 解析盲区（issue #12）**：Druid 1.2.25 PG 方言不支持 `DELETE ... RETURNING`（INSERT/UPDATE RETURNING 正常），Prisma/Hibernate 的 delete 全形态因此解析失败、走 fail-open 漏报。改为两段式解析——直接解析失败时剥顶层 `RETURNING` 重试一次，恢复成功走正常评估路径；新增 `sql/ReturningStripper`（括号深度/引号/行块注释/PG dollar-quote 感知，多语句与子查询/字符串内 RETURNING 保守不命中）+ `sql/SqlParser`（带 `recovered` 标记，filter 与三个回归驱动共用同一入口）；`AuditMetrics` 新增 `parseRecovered` 指标；无 WHERE 的 PG `DELETE...RETURNING` 现被 WH001 以 93001/WA001 真实阻断

### Added
- **dialog-survey 端到端验证体系（MVP 验证收口）**：以用户自有 dialog-survey（TS/Prisma/PostgreSQL）动态验证规则引擎
  - 引擎级·构造 套件1（35 例规则覆盖）+ 套件2（25 例真实语料误报扫描，25/25 全 MATCH 零误报）
  - 引擎级·真实 套件3（136 条运行时收割 SQL，issue #12 修复后 136/136 零盲区零误报）
  - 链路级·构造 场景6（dialog-survey e2e 双 JDBC 路径 + 指标差量法 + 三附加断言）
  - 新增 `DialogSurveyCasesTest` / `DialogSurveyRealisticScanTest` / `DialogSurveyRuntimeScanTest` / `AbstractDialogSurveyScanTest` 基类 + demo `DialogSurveyE2EHarness` / `DemoHarnessSupport`
- 新增 `ReturningStripperTest` / `SqlParserRecoveryTest` / 集成场景 7b（PG DELETE 无 WHERE 被 WH001 阻断的端到端验证）

### Changed
- 验证结论：dialog-survey 136 条运行时 SQL 经 WH001–WH008 全部零命中（无 `SELECT *`、全 `$n` 参数化、分页全参数化、`LIKE/ILIKE` 真实零条），本身无需修改；执行计划级"低效"分析留待 issue #11

## [0.3.2.0] - 2026-10-10

### Refactor
- **unknownNodes 遍历骨架注册表化（issue #8，行为等价重构）**：`RuleSupport` 的 instanceof 分发链（语句根 / 查询节点 / 表源 / 表达式三段，共 25 个逐类型分支）收敛为 4 个 `DispatchRegistry` 注册表 + 统一分发循环（`STATEMENT_DISPATCH` / `QUERY_DISPATCH` / `TABLE_SOURCE_DISPATCH` / `EXPR_DISPATCH`，first-match isInstance）。新增 AST 节点类型 = 在对应声明块加一行 `entry(...)`（复杂处置提具名 `handleXxx` 方法引用），不再需要找对 dispatch 段插对位置
- 行为等价由三重守卫锁定：parity 快照（90 语料 digest 逐条不变）、新结构守卫 `RuleSupportDispatchStructureTest`（注册表锚点 / 一条目一行 / dispatch 方法体零 instanceof）、不变量守卫 `DispatchRegistryInvariantTest`（条目锚点两两无祖先-后代关系、条目↔已知叶子白名单交叉无关、反 catch-all——兜底保持为分发循环 else 默认动作）
- 方言安全显式锁定：`OracleSelectQueryBlock` / `OracleSelectTableReference` 等方言子类经 isInstance 命中父类型处置（新增显式用例）；不引入 SQLASTVisitor（方言 accept0 ClassCastException 风险不变理由见 `RuleSupport` javadoc）
- 使用手册 §6.2.1 核对：分类表与指标语义无涉本次结构重构（known-leaf 哨兵区间不变，`MetricsDocConsistencyTest` 提取逻辑零修改即通过），标注不适用

## [0.3.1.0] - 2026-10-10

### Fixed
- 规则 visitor 覆盖收敛（issue #4）：`SQLIntervalExpr`（`INTERVAL n UNIT`）作为合法容器下钻其值子表达式（ExprContext 原样透传），其内部结构可被 WH001~WH008 规则检查——闭合「违规结构藏在 INTERVAL 内被放行」的漏判盲区
- dbType 首连探测裸版本串误判（issue #5）：mysql 方言的产品串匹配放宽——`trim` 后以两段版本号开头（`5.6.51`、`5.7.42-log`、`8.0.33`、`10.5.18-MariaDB`）即判 MATCHED，不再每 5 分钟刷 `probeMismatch`；放宽仅作用于 mysql 分支，其他方言判定不变（含反例测试锁定）

### Changed
- **`UnknownNodeCounts` 指标语义变更（基线重置）**：普通表源（`FROM t` / `FROM db.t`）与 `SQLIntervalExpr` 不再计入 unknownNodes——本版本起该指标只反映「真正未下钻的容器节点」，非 0 更值得看。这是一次性基线重置，基于「非 0 即告警」的看板请重拍基线；欢迎反馈真实 unknownNodes 分布。语义与处置口径详见使用手册 §6.2.1（分类表与代码白名单由 `MetricsDocConsistencyTest` 双向锁定）
- `ProbeMismatchCount` 告警处置 playbook（MISMATCHED=配置正确性信号 vs UNKNOWN=探测链缺口信号）见使用手册 §6.2.1

### Added
- parity 快照门禁 `RuleSupportParityTest`：以 (sql, dbType) 为键对全量回归语料 + issue 触发形态做规则判定 digest 比对，任何遍历骨架改动引入的判定变化必须显式评审后更新基线（不静默变更）
- 文档同源守卫 `MetricsDocConsistencyTest`：使用手册 unknownNodes 分类表 ↔ `RuleSupport.KNOWN_LEAF_TYPES` 双向校验，文档腐化在 `mvn verify` 直接失败

<!-- legacy-refs:start -->
## [0.3.0.0] - 2026-10-09

### BREAKING
- 包名与 Maven 坐标中性化（issue #1）：
  - Java 包：`com.hj.whaleaudit` → `io.github.boyingliu01.whaleaudit`（所有 import 需相应更新）
  - Maven groupId：`com.hj.whaleaudit` → `io.github.boyingliu01`（artifactId 不变：whaleaudit-core / whaleaudit-demo）
  - 本地仓库路径随之变为 `~/.m2/repository/io/github/boyingliu01/...`
- **不提供 relocation POM / 过渡 shim**（项目刚开源、无外部使用方，请按上述映射直接替换）
- 保持不变：Druid filter 短名 `whaleAudit`、全部 `whale.audit.*` 配置键、JMX ObjectName（`whale.audit:type=...`）、logger 名（`whale.audit.*`）

### Added
- parse-fail 结转 parity 测试（issue #2）：report 与 reportParseFailure 共享同一参数化断言套件，覆盖窗口内连续命中 / ==WINDOW_MILLIS 边界 / 跨窗口结转三场景
- 豁免复核机制（issue #3）：`exemptions.yaml` 登记全部源码级静态检查豁免（file/rule/reason/reviewBy），`ExemptionReviewTest` 双向校验（源码豁免 ⊆ 清单 且 清单 ⊆ 源码豁免）、fail-closed（清单缺失/解析失败/目录定位失败即失败）、防漏报 sanity 测试、reviewBy 年度复核（过期即失败）
- 命名空间残留门禁 `ResidualNamespaceTest`：受控文件中旧命名空间字面量计数必须为 0（迁移说明哨兵段除外）
- SPI 注册面回归测试：断言 `META-INF/druid-filter.properties` 注册值与新全限定类名一致
- 版本一致性测试：VERSION 文件 ↔ pom 版本同源校验；release 工作流增加 tag ↔ VERSION 校验步骤


<!-- legacy-refs:end -->

## [0.2.1.0] - 2026-10-08

### Changed
- 质量治理专项（bb98e6e + c6c7490）：接入企业级静态检查工具链（checkstyle/pmd/spotbugs/simian/lizard 五件套 + 签名规则集），修复全部 227 项静态检查发现至 0 error / 0 warning（63 项 info 为工具默认隐藏的建议级，含 SQL 审计组件固有的日志 CRLF/SQL 拼接提示）。12 个圈复杂度超 10 的方法按「提取私有辅助方法」重构，行为不变（340 core 测试 + 1 demo harness 全绿 + 83 回归用例通过）。有意设计模式的豁免均以 NOPMD/@SuppressFBWarnings 注明理由（fail-open 安全网、测试固定 SQL 串、cleared=N/A 语义等）。
- **恢复 `suppressedBefore` 结转语义**：ViolationReporter 窗口过期后下一命中现按文档承诺携带上一窗口抑制数（此前实现恒为 0，与 javadoc/README 脱节的存量缺陷，测试断言同步收紧为精确匹配）
- **fail-open 路径可观测性提升**：定时热加载检查与指标汇总的失败日志从 DEBUG（默认不可见）提升为 WARN + 堆栈
- demo harness 的控制台输出从 System.out/err 迁移到 SLF4J（日志门面统一，属**有意变更**，控制台可见性不变）

## [0.2.0.0] - 2026-09-30

### Added
- 分阶段治理能力（sprint-20260930-79，设计经 R1 需求 + R2 设计两轮 delphi 三模型评审）：
  - 全局治理模式 `whale.audit.governance.mode=off|baseline`：baseline 下未提升规则有效级别封顶 WARN（ERROR→WARN，OFF/WARN 不变）；off 与 v0.1 行为完全一致且屏蔽运行期 override（REQ-G1）
  - 规则治理阶段 `whale.audit.rule.<ID>.governance=baseline|enforced`，缺省按 mode 推导；governance 键剥离不进 params；未知 ruleId 仅配 governance 静默跳过（REQ-G2/S10）
  - GovernanceController：有效级别解析（dispose 单点收口，指标/指纹/上报统一用有效级别）、按规则归并 WARN 告警 rollup、基线快照 + 统一增量公式 `max(0, current−baseline)`、enforced 规则 cleared=N/A（REQ-G3/G4）
  - 运行期热操作 `setRuleGovernance(ruleId, baseline|enforced|auto)`：逐类型提升阻断 / 回退告警态 / 清除 override；JMX `whale.audit:type=Governance,ds=<dsId>`（注册失败降级仅内存）（REQ-G6/G7）
  - 可选状态文件持久化：`whale.audit.governance.state.path`（`{ds}` 占位符按数据源展开、临时文件 + 原子 move、损坏/写失败降级仅内存 + WARN）；重启加载后自动以当前计数重拍基线，杜绝假 cleared 安全失真（REQ-G5，R2 评审 Critical 修复）
  - 治理封顶与 G1 fail-closed 正交：永不绕过 prod 强制 shadow；封顶只降级别不解除 shadow
  - 测试：治理配置解析 13 例 + Controller 15 例 + 集成场景 11/12（baseline 不阻断 / 提升 enforced 真实阻断与回退）；core 340 例全绿
  - demo 场景 5：分阶段治理端到端重放（先告警 → 归并基线 → 热提升阻断 93001/WA001 → 热回退）

### Changed
- architecture.yaml：新增 governance 层（allowed_imports: api/config/metrics），filter 层依赖声明补 governance
- README：新增「分阶段治理」运维小节、配置参考补治理键、测试计数更新

## [0.1.0.0] - 2026-09-30

### Added
- whaleaudit-core: Druid 连接池自定义审计 Filter（17 类回调全覆盖，多语句逐条处理）
- WH001-008 八条 AST 规则（无WHERE DML / 裸SELECT* / JOIN缺ON / LIKE前置通配符 / 深分页含Oracle变体 / 函数包裹列 / IN子查询 / OR条件默认off），80+ 回归用例集（Druid 升级必跑）
- 配置体系：三级覆盖（classpath ← 外部文件 ← JDBC 参数）、热加载、非法值 fail-fast
- G1 环境感知 fail-closed：env=prod 强制 shadow、显式 prod+shadow=false 拒绝启动、parseFail BLOCK 路径同受 isBlockingEffective 守卫
- 缓存：正缓存 LRU 有界（键=dbType|druid版本|configVersion|参数化指纹，版本仅内容变化时递增）、负缓存 SHA-256+TTL、限流窗口表有界（LRU 淘汰计数）
- 可观测性：JMX 指标（ObjectName 带 ds 标识）、5min 汇总日志（可关）、parse-fail 率 5% 阈值告警、未知 AST 节点计数（G4）
- 违规上报：专用 logger 隔离、首见详报 + 5min 窗口限流、error 阻断 vendorCode=93001/SQLState=WA001
- dbType 探测降级链（版本查询 → DatabaseMetaData → 仅日志），首连触发、探测 SQL 跳过自审计
- whaleaudit-demo: Spring Boot 2.7 + H2 四场景断言 harness（warn 字段 / error 阻断 / 解析失败放行 / 配置覆盖），CI 可跑
- README：接入 Quick Start、覆盖范围矩阵（G2）、规则归属矩阵（G3）、安全边界声明（G5）、配置参考与上线三阶段节奏
- 测试：core 308 + demo 1 全绿；jacoco 行覆盖 83.6%

### Notes
- 设计经 delphi 三专家 3 轮评审（内部）+ 外部共识评审注入（G1-G5）全对齐
- WH001 归属 wall 拦截为主、WH001=warn 观测（G3 归属矩阵）；whaleAudit 是形态门禁，非值级注入防护（G5）
