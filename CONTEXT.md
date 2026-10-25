# 项目上下文（供后续开发参考）

> 最后核实：2026-10-25 ｜ 基线 `main`（0.4.3.0）
> 本文件的每条结论都经过实际执行验证，不是转述文档。

## 一、当前状态

| 维度 | 状态 | 实测依据 |
|---|---|---|
| 版本 | `0.4.3.0` | `VERSION` ↔ pom `0.4.3` |
| 构建 | ✅ | `mvn -B -ntp verify` → BUILD SUCCESS |
| 测试 | ✅ **937 例全绿** | core 921 + demo 16 |
| 覆盖率 | ✅ **行 91.6% / 分支 82.79%** | 棘轮水位 0.91 / 0.81 |
| 静态分析 | ✅ **0 problem** | `wc-java-lint check`（34 info 为忽略项） |
| 架构分层 | ✅ **已强制** | `ArchitectureConstraintTest` 6 项 + 解析器 13 例 |
| 工作区 | ✅ 干净 | `git status` 空 |
| 远端 | origin ✅ / rdc ✅ **已同步** | 三方均为同一提交 |

## 二、版本演进（0.4.x）

| 版本 | 主题 | 要点 |
|---|---|---|
| 0.4.0.0 | EXPLAIN 执行计划辅助慢 SQL 审计 | 旁路异步采集；WH006 WARN→INFO 降级（默认关闭） |
| 0.4.1.0 | 纯重构，零行为变化 | 拆 12 个 god class；JMX MBean 按维度拆分 |
| 0.4.2.0 | 把「声明」变成「门禁」 | 架构分层约束测试 + 关键路径测试补强 |
| 0.4.3.0 | 还技术债 + 拧紧棘轮 | fail-open 安全网首次被测；覆盖率水位 0.85/0.70 → 0.91/0.81 |

## 三、架构约束（新特性必须遵守）

`architecture.yaml` 声明 10 个层，由 `ArchitectureConstraintTest` 强制执行。
**这是 fail-closed 门禁，不是文档**——已实测：向 `SqlParser.java` 注入一句
`import ...rules.WhaleRules`（`sql` 层只允许 `[api]`），测试立刻报
`sql -> rules (…SqlParser.java:2)`。

| 层 | allowed_imports |
|---|---|
| `api` | `[]`（叶子） |
| `config` / `cache` / `sql` / `rules` / `probe` | `[api]` |
| `metrics` | `[api, cache]` |
| `governance` | `[api, config, metrics]` |
| `explain` | `[api, config, cache, sql, probe, metrics]` |
| `filter` | 其余全部（唯一允许依赖所有层的编排层） |

6 项检查：无越层依赖 / 无未归层的包 / 无空转的层 / 层图无环 / `api` 是叶子 / 声明自洽。

**新增包必须先在 `architecture.yaml` 归层**，否则 `无未归层的包` 检查失败。

## 四、代码结构（重构后）

`WhaleAuditFilter` 1130 → 779 行，拆出：

| 类 | 行数 | 职责 |
|---|---|---|
| `WhaleAuditFilter` | 779 | Druid 接口适配 + 生命周期编排 |
| `SqlParseStage` | 212 | 解析阶段 |
| `StatementEvaluator` | 210 | 「参数化→缓存→规则→处置」链路 |
| `ViolationDisposer` | 281 | 处置收口（阻断/降级/上报） |
| `ViolationReporter` | 223 | 日志限流与分级输出 |

`explain` 层已从 22 类扩到 **41 类**，主要拆分：`PlanMetrics` → 5 个职责类 +
3 个 MXBean；`PlanCollector` → `PlanAdmission` + `PlanFailureDiagnostics`；
`PlanCache` → `PlanCacheStats` + `NegativePlanEntry`。

## 五、远端同步状态

`origin`（GitHub）与 `rdc`（研发云 gitea）**均已同步**，本地/双远端指向同一提交。

> 历史教训：rdc 曾落后 19 个提交（0.4.0.0~0.4.2.0 三个版本未推），原因是推送时
> 内网凭据过期。**推送 rdc 后要核对，别只看命令返回值**：曾有推送实际成功、
> 但 `git push` 因传输结束后读响应报 `SSL unexpected eof` 而返回非 0 的情况。
> 判断真实状态用 `git ls-remote rdc main refs/tags/<tag>`，而不是退出码。

## 六、已知边界与限制

1. **真实 MySQL 验证未完成**。`docs/验证清单-真实MySQL-2026-10-22.md` 中
   `AC-1..AC-12` 依赖真实库的取证项尚未执行。不影响默认关闭态行为。
2. **CI 不可用**（GitHub 账户计费问题，非代码问题）。质量门禁靠本地 XP-Gate。
3. **Gate 6 (archlint) 对 Java 空转**（上游缺陷 xp-gate#590）：
   171 个 `.java` 只分析 1 个却给 10.0 满分。**架构合规要看 `ArchitectureConstraintTest`，
   不要信 Gate 6 的绿。**
4. **覆盖率剩 305 个未覆盖分支**，抽样约 19% 是纯防御性空检查
   （`loader == null` / `metrics == null` / `ObjectName` 构造兜底 / `LOG.isXxxEnabled()`），
   正常装配下不可达。**已决定不追**——为它们写测试只能靠反射改 final 字段，
   测的是反射而不是行为。改哪块就在哪块随改随补，不要为凑数字写假测试。

## 七、开发时必须遵守的既有约定

- **版本号**：pom 三段式 `X.Y.Z`，`VERSION` 为四段式且**第四段固定 `.0`**
  （`DruidFilterRegistrationTest` fail-closed 校验）。
- **豁免登记**：新增测试类若要豁免 PMD 规则，必须在
  `whaleaudit-core/src/test/resources/exemptions.yaml` 登记，按 `file+rule` 精确计数；
  只认 `NOPMD` / `@SuppressFBWarnings` / `-@cs`，**`@SuppressWarnings` 无效**。
- **静态门槛是 0 problem**，SpotBugs 的 info 项除外。
- **CCN ratchet**：`.ccn-baseline.json` 存在即 ratchet 模式，recorded 函数不得变差。
  超标要靠拆方法解决，**不要改基线**。
- **`.java` 改动必须先 `git add`** 才能跑 `mvn verify`（`ExemptionReviewTest` 检查工作树与索引一致）。
- PowerShell 陷阱：`grep` 不可用（用 grep 工具）；`$c.Replace(a,b)` 不匹配时**静默无操作**，
  必须用后续检查验证。

## 八、复核命令

```bash
mvn -B -ntp verify                                          # 937 例 + 覆盖率棘轮
wc-java-lint check                                          # 预期 0 problem
mvn -B -ntp -pl whaleaudit-core test -Dtest='Architecture*'  # 19 例 = 分层合规
npx xp-gate gate-3                                          # CCN ratchet
```

覆盖率水位在 `pom.xml` 的 `coverage.line.minimum` / `coverage.branch.minimum`
（当前 0.91 / 0.81）。**上调水位时先在下方留余量**，语义是「不许明显倒退」。`java` 改动必须先 `git add`。
