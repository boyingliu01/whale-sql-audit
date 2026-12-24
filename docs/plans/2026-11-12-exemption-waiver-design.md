# 设计文档：whale-sql-audit 违规例外（豁免 / waiver）机制

- sprint_id: sprint-20261112-52 ｜ baseline HEAD: 1b0dba9（0.6.1）｜ 日期: 2026-11-12
- planned version_target: 0.7.0.0（新特性 minor bump，SHIP 确认）
- **R1 需求评审: APPROVED，共识 100%（3/3），channel=external，三席互异模型，rounds=3**
  （产物 `.sprint-state/phase-outputs/requirements-reviewed.json` + `r1-requirements-v2/`）
- 需求基线: `.sprint-state/phase-outputs/requirements-statement.md`（v2，DR-001…017 + REQ-EX-01…15）

## 1. 需求摘要

让经人工分析确认安全的违规 SQL 能**按四元组精确放行**：appName + 参数化指纹 + ruleId（WH001–WH009）+ dbType 全等才命中。独立 YAML 台账 fail-closed 解析；命中不阻断、不计正常违规指标、单独 exemptionHits 指标、独立 WAIVED 留痕；reviewBy 可选到期失效；随 RuleConfigLoader 热加载，增删例外不清模板缓存。rules 层零改动。动机：夜间 job 合法全表扫描不应被「必须用索引」一刀切阻断。

## 2. 候选方案与 trade-offs（关键设计分叉）

### Fork 1 — 分层放置
| 方案 | 说明 | trade-off |
|---|---|---|
| **A 内聚 config 层（推荐）** | ExemptionEntry/ExemptionSet/ExemptionsParser/匹配查询全置 config 层 | allowed_imports [api] 不变、architecture.yaml 零改动；ruleId 校验复用 `DEFAULT_RULE_LEVELS.keySet()`；遵循 DD-001「拒绝新层为过度设计」 |
| B 新建 exemption 层 | 独立层 + config→exemption 依赖 | 分离更纯，但增层 + 增依赖方向，需改 architecture.yaml；对「数百条台账 + 字符串匹配」属过度设计 |
| C 置 filter 层 | 匹配逻辑放编排层 | 配置数据混入编排层，职责错配；filter 已允许依赖所有层，无需新层 |

**选 A**。实测 config 层现仅 import api；匹配只比字符串 + 到期，指纹已由 filter 上游算好置 ctx，无需 import cache。

### Fork 2 — YAML 解析
| 方案 | trade-off |
|---|---|
| **A 手写严格解析器（推荐）** | 沿用 test `ExemptionsParser` 先例：双引号标量、固定键序、整行注释、禁 tab、剥 BOM、schema 外抛异常带行号。零新依赖、fail-closed by construction；代价是受限 YAML 子集（须文档声明） |
| B 引入 SnakeYAML | 全 YAML，但新增供应链依赖；anchors/多文档/类型 coercion 带来歧义，反而复杂化 fail-closed |

**选 A**。项目至今无 SnakeYAML 依赖；受限子集与「四元组全必填、无通配」的简单契约匹配。

### Fork 3 — 解析失败语义
| 方案 | trade-off |
|---|---|
| **A 隔离（推荐，DR-005）** | 保留上一份有效 ExemptionSet + ERROR，**rules 仍更新**。坏 YAML 爆炸半径仅限例外；机制：loader 持 lastGoodExemptionSet，build() 内 catch 不外抛 |
| B 整体 reload 失败 | 简单（让异常冒泡，reload 保留旧 LoadedConfig），但坏例外文件**冻结规则热加载**，运维改规则不生效，排障困难 |

**选 A**。fail-closed 体现在「保留旧台账绝不放行」，而非「冻结整个配置」。

### Fork 4 — WAIVED 日志归属
| 方案 | trade-off |
|---|---|
| **A 独立 `whale.audit.waived`（推荐，DR-007）** | violation 流语义纯净；现有 ViolationCapture 只挂 violation → **不见 WAIVED，违规取证断言不回归**；e2e-verify 增 WaivedCapture 复用 `ruleId=(WH\d{3})` |
| B 复用 `whale.audit.violation` | 被豁免违规仍计入 violation fired 集，污染「规则命中且阻断」类断言 |

**选 A**。级别定 **INFO**（豁免是经审批的预期正常路径，非异常；避免 WARN 告警噪音，收口 technical MC-07），WaivedCapture 启用 INFO，手册声明 WAIVED 不触发告警规则。

### Fork 5 — 匹配数据结构
| 方案 | trade-off |
|---|---|
| **A HashMap 四元组键 O(1)（推荐，收口 MC-08/FC-06）** | 键 = 归一化 `appName|dbType|rule|fingerprint`；dispose 热路径单次 O(1)，数百万次/日成本可忽略 |
| B O(n) 线性扫描 | 实现略简，但长 fingerprint 字符串逐条比较在高频 dispose 下成本可观 |

**选 A**。v1 锁定 HashMap；ExemptionSet 构建时一次性建索引（不可变）。

### Fork 6 — AuditConfig 增 appName
| 方案 | trade-off |
|---|---|
| **A 引入 Builder（强制，DR-012）** | AuditConfig:110 显式契约「next addition must use a builder」；appName 经 builder，既有 telescoping 构造器保留为 delegate |
| B 第 13 构造参数 | 违反 :110 契约，ParameterNumberCheck 超标 |
| C 组合子配置 | appName 是单标量，非内聚子领域，为它包一层 wrapper 别扭 |

**选 A**。迁移策略（收口 FC-02）：**仅新增 appName 走 Builder，存量调用方不动**（delegate 兼容），重构爆炸半径最小。

## 3. 推荐方案（ consolidated 设计）

### 3.1 组件与分层
- **config 层**（allowed_imports [api] 不变）：
  - `ExemptionEntry`：不可变值对象（id/appName/dbType/rule/fingerprint/reason/owner/reviewBy）。
  - `ExemptionsParser`：手写严格 fail-closed 解析器（Fork 2A），ruleId 校验复用 `DEFAULT_RULE_LEVELS.keySet()`，reviewBy 用 `LocalDate.parse` 校验。
  - `ExemptionSet`：不可变集合 + HashMap 四元组索引；纯查询 `match(appName, fingerprint, ruleId, dbType, LocalDate today) → Optional<ExemptionEntry>`（含到期判定）。
  - `RuleConfigLoader`：持 `lastGoodExemptionSet`；`LoadedConfig` 增 `ExemptionSet` 字段 + getter；`build()` 内解析台账（失败 catch+ERROR+复用旧值）。
  - `AuditConfig`：增 `appName` 字段，经新 `Builder` 设置。
- **filter 层**：`ViolationDisposer.dispose` 在 effective 计算后、incViolation 前插入例外匹配；持注入 `Clock`（默认 systemUTC）；命中走 WAIVED 分支。`ViolationReporter` 增 `whale.audit.waived` logger + WAIVED_PATTERN + `reportWaived(...)`。
- **metrics 层**：`AuditMetrics` 增 `ExemptionHits`（按 ruleId）+ `ExemptionExpired`（按 ruleId，收口 MC-02）；经既有 MBean 路径注册 + MetricsDocConsistency 登记。
- **fingerprint 包（cache 层）**：`SqlFingerprintTool` main 类，**直接复用** `SqlFingerprints.parameterize`（同层内 import，非跨层，architecture.yaml 零改动），输出转义后可粘贴台账标量（收口 MC-05/FC-03）。

### 3.2 数据流
```
30s/JMX → WhaleAuditFilter.reload() → loader.reload() → doLoad() → build()
  build(): 解析台账 YAML（每周期无条件重读）→ 成功更新 lastGoodExemptionSet / 失败复用旧值+ERROR
           → new LoadedConfig(auditConfig, rules, exemptionSet) → this.current（原子发布）
WhaleAuditFilter.reload(): configSignature() 比对（不含 ExemptionSet）→ 仅决定是否清模板缓存
dispose(): effective≠OFF → exemptionSet.match(appName, fp, ruleId, dbType, today)
  命中 → 不阻断 / 不计 incViolation / ExemptionHits++ / reportWaived(INFO)
  未命中 → 原处置（计数/上报/阻断）
```

### 3.3 热加载与缓存隔离（收口 technical MC-01，已代码取证）
**锁定契约**：① `build()` 每 reload 周期**无条件重读重解析**台账 YAML（不做 mtime/签名短路）；② `WhaleAuditFilter.configSignature()` **不得包含 ExemptionSet**。
**取证**：`RuleConfigLoader.reload():135` 恒 `this.current = doLoad()`；`doLoad():187` 恒 `build()`（mergedSignature 仅门控 versionCounter，不跳过 build）；`WhaleAuditFilter.reload():455-466` 的签名比对**只决定是否清缓存**，新 LoadedConfig 无条件发布。故台账变更每周期生效（≤30s），且因 configSignature 排除 ExemptionSet 而**不清模板缓存**。REQ-EX-09 增「改台账 → ≤30s 生效」用例。

### 3.4 四元组归一（DR-009，收口 MC-04）
- appName/dbType/rule 比较键 = **trim + 转小写**。
- 解析层 rule 先 **trim + 转大写** 再校验 ∈ DEFAULT_RULE_LEVELS.keySet()（接受 `wh001`→`WH001`，非拒绝）；比较时统一小写。
- fingerprint **不做额外归一**，严格等于 `parameterize` 输出（其自身处理 IN/注释/大小写/空白）。

### 3.5 fail-closed 全分支（DR-005/006）
解析失败 / 文件缺失 / 不可达 / 运行期删除 → 保留上一份有效台账 + ERROR（首次→空台账 + ERROR）；appName 缺失 → 所有例外不生效 + 一次性 WARN；指纹 null → 不匹配维持阻断；reviewBy 过期 → 失效回阻断 + WARN + ExemptionExpired。
**语义澄清（收口 MC-03）**：文件永久删除时保留旧值是**可用性取舍**（对冲瞬时不可达），**非 fail-closed 的撤销语义**；撤销例外靠 DR-013 显式路径（编辑台账删条目 / unset appName），手册须声明「删文件 ≠ 撤销」。

### 3.6 并发不可变（DR-014，收口 FC-01）
ExemptionSet 不可变（final 字段 + unmodifiable 集合 + 预建 HashMap）；reload 原子引用替换（沿 LoadedConfig.current volatile 模式）。REQ-EX-09 的「无 torn read」断言以**结构性验证为主**（不可变 final + volatile/AtomicReference + 代码审查/ArchitectureConstraintTest），行为性并发压测为辅（竞态难确定性复现）。

### 3.7 时钟与到期（DR-010，收口 MC-06）
`Clock` 注入 **ViolationDisposer**（filter 层，默认 `Clock.systemUTC()`，测试注入固定 Clock）；dispose 每批算一次 `LocalDate.now(clock)` 传入 `ExemptionSet.match`。ExemptionSet 保持纯不可变数据 + 纯函数。reviewBy **当日有效（inclusive），次日 UTC 失效**。Clock 不进 AuditConfig（避免再触 Builder 边界）。

### 3.8 一次性 WARN（收口 FC-04）
appName 缺失 WARN 去重键 = **per-JVM AtomicBoolean**，进程内至多一次；appName 后续配置则条件不再成立。

### 3.9 WAIVED 归因（收口 FC-05）
复用 dispose 整批已算的 `resolveAttribution`（ViolationDisposer:150），与 violation 日志同源，不新增归因逻辑。

### 3.10 回滚与完整性边界（DR-013/015，收口 FC-07）
- **回滚**：清空/删台账条目 或 unset appName → 恢复严格阻断，无需 redeploy，≤30s（或 JMX 即时）。
- **parameterize 漂移**：Druid 升级可能改指纹输出致存量例外静默失配（**回阻断 = fail-safe，不误放行**）；锁定归一回归测试 + 「条目存在但长期零命中」可观测（ExemptionHits=0 排查）。
- **完整性边界**：台账完整性仅靠流程控制（版本控制/审批），**无校验和/签名技术控制**；手册显式声明「文件被篡改不可被工具技术检测」。

## 4. 成功标准

### 4.1 功能验收（REQ-EX-01…15，详见需求基线 §10）
四元组匹配 / 指纹归一不变性 / 指纹不可得 / appName fail-closed / 台账 fail-closed（含文件缺失 + rules 不冻结）/ reviewBy 到期（固定 Clock）/ 命中行为（含 OFF 反向）/ WH005 模板级豁免所有绑定值 / 热加载（≤30s 生效 + 不清模板缓存 + 结构性无 torn read）/ 取证兼容（WAIVED 可提取 + violation 不回归）/ 分层合规（config [api] 不变 + ParameterNumberCheck 0 problem）/ 文档同源 / 小工具一致性 / 归一原则 / 台账重复 lint。

### 4.2 质量门（沿用项目既有棘轮）
- `mvn -B -ntp verify` BUILD SUCCESS，全测试绿（含新增例外测试）。
- 覆盖率棘轮 ≥ 0.91 行 / 0.81 分支（pom coverage.*.minimum）；新增代码随改随补，不写假测试。
- CCN ratchet：recorded 函数不得变差，超标拆方法不改基线。
- 静态 0 problem（SpotBugs info 除外）；新测试 PMD 豁免登记 exemptions.yaml（仅 NOPMD/@SuppressFBWarnings/-@cs）。
- ArchitectureConstraintTest 通过（config 层 [api] 不变，无新层，rules 零改动）。
- DocNumericConsistency / MetricsDocConsistency 通过（ExemptionHits/ExemptionExpired 登记 + 版本号 + UTC 口径 + 威胁模型 + 回滚 + 漂移风险）。
- `.java` 改动先 `git add` 再 verify（ExemptionReviewTest 工作树⇄索引一致）。

## 5. 实现切片预览（供 to-issues / ralph-loop）
1. **S1 config 数据模型 + 解析器**：ExemptionEntry/ExemptionsParser/ExemptionSet（TDD：fail-closed 各分支 + 归一 + 到期 + lint）。
2. **S2 热加载透传**：RuleConfigLoader.lastGoodExemptionSet + LoadedConfig.ExemptionSet + build() 无条件重读 + 隔离失败（TDD：reload 生效 + rules 不冻结 + 文件缺失）。
3. **S3 AuditConfig.Builder + appName**：Builder 引入 + appName + 一次性 WARN（TDD：builder + ParameterNumberCheck + appName 缺失）。
4. **S4 dispose 匹配 + WAIVED + 指标**：ViolationDisposer 插入匹配 + Clock + ViolationReporter.reportWaived + AuditMetrics.ExemptionHits/Expired（TDD：命中/OFF 反向/取证兼容/指标）。
5. **S5 指纹小工具**：SqlFingerprintTool 复用 parameterize（TDD：输出一致性 + 转义闭环）。
6. **S6 文档 + 版本**：手册/README/CHANGELOG/指标表/威胁模型/回滚/漂移声明 + 0.7.0.0（TDD：DocNumeric/MetricsDocConsistency）。

## 6. 风险
- 受限 YAML 子集与用户「YAML」预期的落差 → 文档显式声明子集 + 小工具降低录入歧义。
- parameterize 漂移 → fail-safe 方向 + 回归测试 + 零命中可观测。
- 手写解析器维护成本 → 沿用已验证的 test ExemptionsParser 模式，schema 简单（8 字段）。
