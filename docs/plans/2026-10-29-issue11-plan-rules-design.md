# 设计文档：基于执行计划的新分析规则（issue #11 下一阶段，v0.6.0.0）

**Sprint**：`sprint-20261029-06` · 分支 `sprint/2026-10-29-01`
**基线**：`main @ a5d4bce`（版本 0.5.1.0）
**前置**：[requirements-reviewed.json](../requirements-reviewed.json)（R1 需求评审 APPROVED，3 专家 100% 共识）
**关联 issue**：#11【特性请求·下一阶段】基于数据库执行计划（EXPLAIN）的深度 SQL 分析能力

---

## 一、需求摘要

v0.4.0 交付了 explain 采集层，但**生产从未喂数据**（`audit()` 未调用 `sidecar.submit`），且 WH006 佐证用参数化指纹查而 PlanCache 用 `contentDigest`，命名空间不一致。本设计在现有 explain 层之上：

1. **R1** 闭合采集供给（主路径 O(1) 非阻塞提交）；
2. **R3** 统一计划证据命名空间（统一用 `contentDigest` 查询）；
3. **R2** 新增计划级规则 **WH009 全表扫描告警**（`filter` 层后处理，非 `WhaleRule`）；
4. **R4** 阈值配置、**R5** 指标、**R6** 文档。

**默认关闭**：`explain.enabled=false` 时与 0.5.1.0 完全一致（零 I/O、零线程、零连接）。WH009 默认 `level=off`，构成双闸门。

---

## 二、候选方案与取舍

### 2.1 WH009 的规则身份（DD-1）

| 方案 | 优点 | 缺点 | 结论 |
|---|---|---|---|
| A. 新增 `WhaleRule` 实现，SPI 增加 `PlanEvidence` 参数 | 与现有规则统一入口 | 改 SPI 波及 8 规则+全部测试；`rules` 依赖计划违反分层（纯 AST/零 DB） | ❌ 违反架构硬约束 |
| **B. `filter` 层 `PlanRuleEvaluator` 后处理（与 `PlanCorroborator` 同构）** | 不动 SPI；rules 层保持纯 AST；复用 plan 查询与 fail-open 纪律；ruleId 仅作配置/治理/计数身份 | 需在 Filter 编排中新增一处调用点 | ✅ **采纳** |
| C. 新建独立 `planrule` 层 | 职责清晰 | 新增层需改 architecture.yaml；对单一规则过度设计 | ❌ 过度 |

**`ruleId=WH009` 的用途**：登记进 `RuleConfigLoader.DEFAULT_RULE_LEVELS`（默认 `OFF`），使 `whale.audit.rule.WH009.level/enabled` 与治理 rollup 自动可用（与 WH008 的登记方式一致）。**不进入 `WhaleRules.defaults()`**，AST 规则循环永不执行它。WH009 的"执行"在 `filter` 层的 `PlanRuleEvaluator`。

### 2.2 命名空间统一（DD-2）

- 生产：在 `audit()` 解析成功后计算一次 `contentDigest = PlanCache.sqlDigest(rawSql)`；`PlanRequest.sqlDigest = contentDigest`；`PlanCache.planKey` = `dbType|contentDigest|schemaVersion|configVersion`。
- 查询：`ViolationDisposer` 与 `PlanRuleEvaluator` 都用 `contentDigest` 调 `PlanEvidenceQuery.find(contentDigest)`。
- **WH006 佐证的现状缺陷**：现在传入的是 `SqlFingerprints.parameterize(sql)`（参数化指纹），改为 `contentDigest`。参数化指纹继续只服务模板缓存与归因。
- **接口兼容性（回应 technical MC-01）**：`contentDigest` 改动**只在内部调用链**（`StatementEvaluator.evaluateOne` → `ViolationDisposer.dispose/corroborateDown`）。`Violation` 等公共 DTO **签名不变**；`ViolationDisposer.dispose(...)` 的参数 `fingerprint` 语义从"参数化指纹"改为"计划查询键(contentDigest)"，属包内 API（`ViolationDisposer` 是 package-private），无二进制兼容问题。为避免混淆，新增一个包内 `SqlContext` 值对象承载 `{parameterizedFingerprint, contentDigest, rawSql}` 透传（回应"优先内部上下文、避免污染公开 API"）。

### 2.3 采集供给（DD-3）

- 位置：`StatementEvaluator.evaluateOne`，在 `SqlFingerprints.parameterize` 成功、规则评估**之前**（或之后皆可，但必须在同一 rawSql 上）调用一次 `planFeed.submit(rawSql, dbType, configVersion)`。
- `planFeed` 为 `filter` 层新建的窄接口 `PlanFeed { void submit(String rawSql, DbType dbType, String configVersion); }`，由 `ExplainSidecar` 适配（内部构造 `PlanRequest` + `sidecar.submit`）。默认 no-op（未启用）。
- 零 I/O、O(1)：仅构造一个不可变 `PlanRequest`（含一次 SHA-256，约 1–2µs）+ 入队；队列满 `offer` 返回 false → `planDropped` 计数。**不阻塞、不抛异常**。
- `observedAtNanos` 用 sidecar 的 `NanoClock`。**schemaVersion**：无独立来源时用空串（`planKey` 把 null 当空串），与既有 `PlanRequest` 契约一致。
- **关闭态**：`planFeed` 为 noop，连 digest 都不算（`ExplainConfig.isEnabled()==false` 时短路）。

---

## 三、总体架构与分层

```
业务 SQL ──► WhaleAuditFilter.audit()
                │  SqlParseStage.parse → statements
                ▼
         StatementEvaluator.evaluateOne
                │  ① contentDigest = PlanCache.sqlDigest(rawSql)   (仅启用时)
                │  ② planFeed.submit(rawSql,...)  ← O(1) 非阻塞
                │  ③ runRules(AST, WH001-008)
                ▼
         ViolationDisposer.dispose(violations, SqlContext)
                │  effective level（治理封顶）
                │  corroborateDown(WH006, contentDigest) → plan 证据
                │  planRule.evaluate(contentDigest) → WH009（若 level != off）
                ▼
         计数 / 上报 / 阻断
```

**分层**（`architecture.yaml` 不改结构，无新层）：
- `explain` 层新增：`PlanRuleEvaluator`（纯判定，输入 `PlanEvidence` + 阈值，输出 `Decision`，**不 import filter/rules**）、`PlanEvidenceQuery`（已由 sidecar 提供，抽出接口）、`ExplainConfig` 增加 `fullScanRowsThreshold`、`PlanMetrics.planRuleViolations`。
- `filter` 层：`PlanFeed` 适配 + `SqlContext` 透传 + 在 `ViolationDisposer` 调用 `PlanRuleEvaluator`。
- `rules` 层：**零改动**（DD-1）。

依赖方向：`filter → explain`（既有）；`explain` 不新增对外层依赖。`PlanRuleEvaluator` 只依赖 `PlanResult/PlanEvidence`（explain 内部）+ config，无越层。

---

## 四、组件设计

### 4.1 `PlanRuleEvaluator`（explain 层，新增）
```java
public final class PlanRuleEvaluator {
    private final boolean ruleEnabled;     // WH009 level != off 且 explain.enabled
    private final long rowsThreshold;      // 来自 ExplainConfig.fullScanRowsThreshold
    public Decision evaluate(PlanEvidence evidence); // 永不为 null、永不抛异常
    // Decision{ boolean violated; String evidenceText(脱敏); }
}
```
判定：
- `evidence==null || plan==null` → 不违规（fail-open）。
- `plan.accessType()!=ALL`（即非 `IndexUsage.NONE`）→ 不违规。
  - 说明：`IndexUsage.NONE` 也可能来自解析失败 `UNKNOWN`；`PlanRuleEvaluator` 用 **`accessType()==ALL`** 作为"全表扫"的**必要**判据（比 `IndexUsage.NONE` 更精确，避免把 UNKNOWN 当全表扫误报——回应噪声）。
- `plan.estimatedRows() < rowsThreshold` → 不违规。
- 否则 → 违规，evidenceText = `全表扫描: type=ALL, rows={estimatedRows}, possibleKeys='{possibleKeys}', samples={sampleCount}`（脱敏，无 SQL/字面量）。
- **estimatedRows 来源（回应 architecture R2 major）**：MySQL 表格式 `rows` 列（优化器估算）；非 MySQL 不采集（既有约束），故无跨方言歧义。解析器 `ExplainPlanParser` 已按列名 `rows` 取值，缺失为 0（0 不会触发，天然保守）。

### 4.2 `PlanEvidenceQuery`（explain 层，窄接口）
```java
public interface PlanEvidenceQuery { PlanEvidence find(String contentDigest); }
```
由 `ExplainSidecar.findPlanByDigest` 适配。`ViolationDisposer` 与 `PlanRuleEvaluator` 的调用方都只依赖此窄接口（便于单测注入）。

### 4.3 `SqlContext`（filter 层，包内）
```java
final class SqlContext {
    final String contentDigest;          // PlanCache.sqlDigest(rawSql)，启用时非 null
    final String parameterizedFingerprint;// 模板缓存/归因用（既有）
    ...
}
```
`StatementEvaluator` 构造并透传给 `ViolationDisposer`。`ViolationDisposer.corroborateDown` 改用 `SqlContext.contentDigest` 查计划。

### 4.4 采集供给适配 `PlanFeed`（filter 层）
```java
interface PlanFeed { void submit(String rawSql, DbType dbType, String configVersion); }
```
`WhaleAuditFilter` 在 `initSidecars` 成功时注入实现（内部 `new PlanRequest(PlanCache.sqlDigest(rawSql), dbType.name(), "", configVersion, rawSql, clock.nanoTime())` + `sidecar.submit`）；未启用注入 noop。`StatementEvaluator` 持有 `PlanFeed`。

### 4.5 配置（ExplainConfig 扩展）
- `whale.audit.explain.rule.full-scan-rows-threshold`，默认 `10000L`，正 long，非法回落默认（复用 `ExplainConfigValues.readPositiveLong`，fail-safe）。
- `whale.audit.rule.WH009.level` 走既有规则配置（默认 `off`）。

### 4.6 指标
- `PlanMetrics.planRuleViolations(long delta)` + MBean 属性 `RuleViolations`，仅 explain 启用时注册（与现状一致）。

---

## 五、风险控制

| 风险 | 缓解 |
|---|---|
| R-a 误报（全表扫但业务可接受） | 默认 `WH009.level=off` + 默认阈值 10000 + 仅 `type=ALL`；证据随行可复核 |
| R-b 主路径性能 | O(1) 入队 + 队列满丢弃 + AC 压测（P99 入队不阻塞）；关闭态零开销 |
| R-c 规则体系膨胀 | WH009 非 WhaleRule，ruleId 仅身份；与 PlanCorroborator 同构，单点机制 |
| R-d WH006 佐证逻辑回归（改 digest） | 单测覆盖"参数化指纹变化不影响计划命中"；保留既有 WH006 降级测试 |
| R-e 采集线程/连接泄漏 | 沿用 v0.4.0 既有 sidecar 生命周期；destroy 顺序不变 |
| R-f H2 与 MySQL 语义差异 | H2 只验流程闭环，不断言计划语义（沿用 §8.0 边界） |
| R-g 混合命名空间遗漏（feasibility FC-02） | 集成测试覆盖：参数化指纹不同但 contentDigest 相同的两条 SQL 命中同一证据 |

---

## 六、测试策略（TDD）

| 层次 | 用例 |
|---|---|
| 单测 `PlanRuleEvaluator` | null 证据不违规；type=ALL+rows≥阈值→违规；type=ALL+rows<阈值→不违规；type=RANGE→不违规；UNKNOWN 不违规；证据脱敏不含字面量 |
| 单测 `ExplainConfig` 阈值 | 默认 10000；非法回落；正 long |
| 单测 命名空间 | `PlanCache.peekByDigest` 按 contentDigest 命中 |
| 单测 `ViolationDisposer` | WH006 corroborateDown 用 contentDigest；参数化指纹变化仍命中 |
| 集成（H2） | `enabled=true` 主路径提交后 `planSubmitted>0`、PlanCache 有证据；`WH009.level=warn` 时对构造的 ALL 计划产出 WARN |
| 集成 fail-open | 无证据/方言不支持/关闭态：WH009 零产出、零行为变化 |
| 回归 | 全量 core+demo 全绿；默认关闭行为 = 0.5.1.0 |
| 质量 | 静态 0、架构 10.0、覆盖率不降、CCN ratchet 不变差 |

---

## 七、切片计划（供 to-issues）

| # | 切片 | 价值 | 依赖 |
|---|---|---|---|
| S1 | `SqlContext` + `PlanEvidenceQuery` 接口 + `PlanFeed` 接口 + 关闭态 noop | 骨架，零行为变化 | — |
| S2 | `PlanRuleEvaluator`（纯判定）+ 单测 | 判定能力 | S1 |
| S3 | `ExplainConfig` 阈值 + `PlanMetrics.planRuleViolations` | 配置/可观测 | S1 |
| S4 | 采集供给闭合：`audit()` 计算 contentDigest + `planFeed.submit` + sidecar 适配（默认关闭验证） | **让采集真正生效** | S1 |
| S5 | 命名空间统一：`ViolationDisposer` 改用 contentDigest（WH006 佐证修复）+ 单测 | **让佐证真正生效** | S4 |
| S6 | WH009 接线：filter 层调用 `PlanRuleEvaluator`，`RuleConfigLoader` 登记 WH009(off) + 指标 + 单测 | **规则价值** | S2,S3,S5 |
| S7 | 集成测试（H2 流程闭环）+ fail-open 全分支 + 默认关闭零回归 | 可发布 | S6 |
| S8 | 文档：手册规则表 + README + CHANGELOG(0.6.0.0) + 版本号 | 可交付 | S7 |

---

## 八、验收标准映射

| AC | 文档位置 |
|---|---|
| AC-R1-a/b/c | §2.3、§4.4 |
| AC-R2（WH009 语义） | §4.1 |
| AC-R3（命名空间） | §2.2、§4.2 |
| AC-R4（阈值） | §4.5 |
| AC-G1..G5 | §五、§六 |

## 九、Round 1 需求评审遗留 major 的落点
- estimatedRows 来源 → §4.1 明确取 MySQL `rows` 列，缺失为 0（保守）。
- 接口兼容性 → §2.2 用包内 `SqlContext`，不改公共 DTO。
- 背压/不阻塞 → §4.4 O(1) + 队列满丢弃 + AC 压测。
- 混合命名空间覆盖 → §六 R-g 用例。
