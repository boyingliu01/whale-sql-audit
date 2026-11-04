# 项目上下文（供后续开发参考）

> 最后核实：2026-11-03 ｜ 基线 `main`（0.8.4.0）
> 本文件的每条结论都经过实际执行验证，不是转述文档。

## 一、当前状态

| 维度 | 状态 | 实测依据 |
|---|---|---|
| 版本 | `0.8.4.0` | `VERSION` ↔ pom `0.8.4` |
| 构建 | ✅ | `mvn -B -ntp verify` → BUILD SUCCESS（JDK 21 / Maven 3.9.16） |
| 测试 | ✅ **1665 例全绿** | core 1595（3 跳过：PG 真库 profile 未激活）；demo 17 / e2e-verify 53 |
| 覆盖率 | ✅ **行 94.21% / 分支 84.83%** | 棘轮水位 0.91 / 0.81（demo 91.96% / 63.07%，水位 0.80 / 0.60） |
| 静态分析 | ✅ **0 error / 4 既有 warning** | `wc-java-lint check`（info 为忽略项） |
| 架构分层 | ✅ **已强制** | `ArchitectureConstraintTest` 9 项 + 解析器 14 例 |
| Druid | ✅ **1.2.28（运行时下限）** | `pom.xml` + `DruidVersionGuard` 启动告警 + 构建期测试 |
| 工作区 | ✅ 干净（发布提交后） | 以 `git status` 为准 |
| 远端 | origin ✅ / rdc ✅ **均已同步** | 以 `git ls-remote` 为准，不看推送退出码 |

## 二、版本演进（0.4.x → 0.6.x）

| 版本 | 主题 | 要点 |
|---|---|---|
| 0.4.0.0 | EXPLAIN 执行计划辅助慢 SQL 审计 | 旁路异步采集；WH006 WARN→INFO 降级（默认关闭） |
| 0.4.1.0 | 纯重构，零行为变化 | 拆 12 个 god class；JMX MBean 按维度拆分 |
| 0.4.2.0 | 把「声明」变成「门禁」 | 架构分层约束测试 + 关键路径测试补强 |
| 0.4.3.0 | 还技术债 + 拧紧棘轮 | fail-open 安全网首次被测；覆盖率水位 0.85/0.70 → 0.91/0.81 |
| 0.5.0.0 | SQL 归因与染色 | 违规日志直接说出 `类名#方法名`；染色默认关闭；抓栈缓存按指纹 + configVersion 失效 |
| 0.5.1.0 | 补上漏注册的 JMX | `AttributionMetrics` 有 13 个计数器却从未注册 MBean；补 `AttributionMXBean` + 三条生命周期路径 |
| 0.6.0.0 | 真实工程接入打磨 | dbType 探测不匹配日志 ERROR→WARN；文档补 `druid.filters` 短名与 `validation-query` 陷阱 |
| 0.6.1.0 | 质量收敛（无行为变更） | CCN>10 清零；补 4 个 explain 测试类；core 1113 → 1144；行 92.69% / 分支 83.11% |
| 0.7.0.0 | PostgreSQL 一等方言 | M1 静态（规则/解析/指纹/染色）+ M2 计划侧（EXPLAIN JSON 采集 / WH006 佐证 / WH009 Seq Scan）+ demo/e2e/文档；core 1491 例；真机只覆盖 PG 14.24 |
| 0.7.1.0 | 合入后走查加固（无产品行为变更） | Delphi 三席走查 5 轮收敛（3/3 APPROVED、consensus 100%）；AC-018 三处 stdout 口径修正；新增 `JvmConfigGuardTest` / MySQL 染色金样矩阵 / 方言门反向断言；JaCoCo 执行数据改落 ASCII 目录使覆盖率棘轮真正生效；新开单 #38–#43 |
| 0.8.0.0 | Druid 1.2.28 依赖升级 + NFR 证据链 | 运行时下限提至 Druid 1.2.28（低版本启动 WARN）；`OwnMarkerStripper` 剥离自有染色标记使指纹跨版本稳定；PG 矩阵重基线 31/1/5/6；新增 `DruidVersionGuardTest`/`OwnMarkerStripperTest`；Phase A 基准/门禁/决策卡归档。tag 已推送但 Release 工作流失败，无 GitHub Release |
| 0.8.1.0 | 发布流水线修复（未产出 Release） | e2e 基线对四个采样计数（`Eligible/Sampled/CacheHits/CacheMisses`）改为等价比较 + 漏斗不变量断言（含单块结构、汇总行一致）；其余行与计数仍逐字比较；e2e 48 → 53 例；v0.8.1.0 的 Release 因 ExplainSidecarTest 偶发失败，未产出 |
| 0.8.2.0 | 发布流水线修复续（无产品行为变更） | `submitNeverBlocksWhenQueueFull` 改用无消费者启动，`Dropped` 恒为 48，不再依赖采样线程速度；版本与活文档同步 |
| 0.8.3.0 | Phase B 非功能证据 + 研发视角性能报告（无产品行为变更） | core 主代码与 0.8.2.0 逐字相同；真库跑批数据/fail-open 16 例/JDBC 契约/生命周期/L0 实跑全量归档；`analyze-phase-b.py` 加 `out_dir` 并补复现测试（归档汇总必须能由原始数据重算，4 例、覆盖 95.84%）；新增根 `pyproject.toml` 把 Python 覆盖率分母限定在 `docs`；删除 bench 模块里无调用者的拼 SQL 方法（Semgrep 真报），豁免登记 18→17；L0 控制台原文 `gate-*.log` 改为哈希登记不入库 |
| 0.8.4.0（本次） | 安全修复 D-06/D-08 + Phase C 本地六项证据 | 解析失败日志对字面量掩码并压平控制字符，违规日志指纹/表名/归因压平 CRLF（D-06，+6 回归单测）；commons-lang3 3.12.0 → 3.18.0 消除 GHSA-j288-q9x7-2f5v（D-08）；Phase C 在真实 MySQL 8.4.13 / PostgreSQL 16.15 上 32/32 断言通过，`PASS_WITH_DEFECT`（30 clean / 2 degraded，D-07 开放）；证据在干净提交上重跑，`summary.json` 可复算 |

## 三、架构约束（新特性必须遵守）

`architecture.yaml` 声明 11 个层，由 `ArchitectureConstraintTest` 强制执行。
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
| `attribution` | `[api, config, cache, sql]` |
| `filter` | 其余全部（唯一允许依赖所有层的编排层） |

6 项检查：无越层依赖 / 无未归层的包 / 无空转的层 / 层图无环 / `api` 是叶子 / 声明自洽。

**新增包必须先在 `architecture.yaml` 归层**，否则 `无未归层的包` 检查失败。

## 四、代码结构（重构后）

`WhaleAuditFilter` 1130 → 779 行，拆出：

| 类 | 行数 | 职责 |
|---|---|---|
| `WhaleAuditFilter` | 779 | Druid 接口适配 + 生命周期编排 |
| `SqlParseStage` | 212 | 解析阶段 |
| `StatementEvaluator` | 226 | 「参数化→缓存→规则→处置」链路 |
| `ViolationDisposer` | 281 | 处置收口（阻断/降级/上报） |
| `ViolationReporter` | 223 | 日志限流与分级输出 |

`explain` 层已从 22 类扩到 **41 类**，主要拆分：`PlanMetrics` → 5 个职责类 +
3 个 MXBean；`PlanCollector` → `PlanAdmission` + `PlanFailureDiagnostics`；
`PlanCache` → `PlanCacheStats` + `NegativePlanEntry`。

## 五、远端同步状态

`origin`（GitHub）与 `rdc`（研发云 gitea，`https://git-nj.internal.invalid/codecompetition8md-psg/whale-sql-audit.git`）均已同步：
`main` = `17af2ee`，本地 21 个 tag 在远端全部存在。判断依据是 `git ls-remote` 返回的 commit，
不是推送退出码。

内部代码托管 的三条现场约束（都在 2026-11-03 实测过）：

- **凭据**：写在 Windows 凭据管理器（target `git:https://git-nj.internal.invalid`）。
  GCM 需要 `credential.https://git-nj.internal.invalid.provider=generic`，否则它探测服务商失败、
  每次认证都弹窗，即使凭据已存在。读操作（`ls-remote`）匿名即可，写操作才要凭据。
- **服务端 pre-receive 会按仓库生命周期拦截分支**：纯代码仓库的内部预研到期时，
  `main` 被拒并返回 `Validate Failed: …预研结束日期已到期`；同一时刻 `refs/tags/*` 被该 hook
  跳过、可正常推送。这不是权限问题，改客户端配置无效，只能找团队 CMO 延期或转仓库类型
  （2026-11-03 已延期至 2026-12-31）。
- **认证弹窗的排查顺序**：先看 `cmdkey //list | grep git:https`（Git Bash 里必须写 `//list`，
  `/list` 会被当成路径改写，命令报语法错、看起来像"没有任何条目"）。

> 历史教训：rdc 曾落后 19 个提交（0.4.0.0~0.4.2.0 三个版本未推），原因是推送时
> 内网凭据过期。**推送 rdc 后要核对，别只看命令返回值**：曾有推送实际成功、
> 但 `git push` 因传输结束后读响应报 `SSL unexpected eof` 而返回非 0 的情况。
> 判断真实状态用 `git ls-remote rdc main refs/tags/<tag>`，而不是退出码。
> rdc 推送报 `Failed to authenticate user` 时，**先确认凭据是否真的落盘**（见上），
> 不要先怀疑权限；凭据已在却仍失败，再原样重试一次。

> **tag 要打在文档修正之后**：`v0.4.3.0` 初次创建时指向 `1df1fa2`，而该提交里的
> README/手册仍含「`$(cat VERSION).jar` 拼不出真实 jar 名」的错误命令——
> **照 tag 检出的人会踩到已修掉的坑**。发布前用
> `git show v<tag>:README.md` 抽查关键内容，别只看 tag 是否指向 HEAD。
> 移动 tag 前先确认该版本**尚无 Release**（`gh release list`），否则会破坏已发布产物。

## 六、已知边界与限制

1. **真实 MySQL 验证未完成，35 项全部未执行**（不是"部分完成"）。
   `docs/验证清单-真实MySQL-2026-10-22.md` 的取证项分四类无法在本地覆盖：
   ① H2 与 MySQL 优化器不同（`type`/`key` 形状不可替代）；
   ② 本地无用户权限体系，验不了"只读账号 DML 必须 1142"这条安全边界；
   ③ P99 无劣化 / 连接池 10 分钟无泄漏 / 熔断真实恢复属运行时行为，mock 出来的"通过"证明不了生产；
   ④ 验收的定义就是在目标环境验证。
   **结论：可内部试用，不可正式验收。** 默认关闭态零影响，不影响现有行为。
   对外试用材料见 `docs/试用指引-产品线-2026-10-25.md`（回答"该不该用/能得出什么结论"，
   与使用手册的"怎么配"分工不同）。
2. **CI 不可用**（GitHub 账户计费问题，非代码问题）。质量门禁靠本地 XP-Gate。
3. **Gate 6 (archlint) 对 Java 空转**（上游缺陷 xp-gate#590）：
   171 个 `.java` 只分析 1 个却给 10.0 满分。**架构合规要看 `ArchitectureConstraintTest`，
   不要信 Gate 6 的绿。**
4. **覆盖率剩 346 个未覆盖分支**，抽样约 19% 是纯防御性空检查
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
- **异步组件测试用确定性钩子，不断言实时线程的即时计数**：`ExplainSidecar` 的采样线程
  会与测试线程抢队列，`Thread.sleep` 或「提交后立刻读计数」在 CI 上会漂移——2026-11-02
  两次发布就因此失败（e2e 漏斗计数 CI 8/8/7 vs 本机 6/6/5；`submitNeverBlocksWhenQueueFull`
  的 Dropped 偶发 0）。规则：能 `drainForTest()`（测试线程同步执行）或
  `startWithoutSamplingLoopForTest()`（不拉起消费者）就用它们；确需验证线程行为时用
  `PlanTestFixtures.awaitTrue` 等条件，不要固定 sleep。查同类用例要**按类型**搜
  （`ExplainSidecar` 的引用文件、`Executors.`/`CountDownLatch` 的出现点），只按变量名
  `sidecar` 过滤会漏检。
- PowerShell 陷阱：`grep` 不可用（用 grep 工具）；`$c.Replace(a,b)` 不匹配时**静默无操作**，
  必须用后续检查验证。
- **`git commit` 之后同一条 pwsh 命令里的 `git log` 可能返回陈旧结果**（本轮踩了两次，
  两次都误判成"提交失败"而重复提交）。钩子耗时较长时尤其明显。
  判断提交是否落地要**单独再跑一次** `git log --oneline -3` 与 `git status`。
- **JMX ObjectName 的 `ds` 值带双引号**：代码用 `ObjectName.quote()`，实际是
  `whale.audit:type=Metrics,ds="myapp"`。写文档或排查时**不带引号在 jconsole 里搜不到**
  （`ds=myapp` 与 `ds="myapp"` 是两个不同的 ObjectName）。已实测确认并修正手册 5 处。
- **仓库路径含非 ASCII 字符 ⇒ JaCoCo 写不出 `jacoco.exec` ⇒ 覆盖率棘轮静默跳过**
  （DR-009）。仓库在 `D:\projects\SQL审计工具`，JaCoCo agent 在该路径下无法落盘，
  `jacoco:check` 会「All coverage checks have been met」但**根本没跑覆盖率校验**。
  办法：先建 ASCII 目录联接 `mklink /J C:\tmp\wa-sql "D:\projects\SQL审计工具"`，
  再从 `C:/tmp/wa-sql/.worktrees/sprint/<id>` 下跑 `mvn verify`。
  **判断棘轮是否真的执行**：看日志里有没有 `Analyzed bundle 'whaleaudit-core' with N classes`
  且**没有** `Skipping JaCoCo execution because property jacoco.skip is set`。
- **xp-gate Gate 13 对 Maven reactor 行误报**（DR-006）：`gate13_count_lint_findings` 的
  正则 `\[[a-z][a-z0-9-]*\]` 会把 reactor 汇总里的 `[pom]`/`[jar]` 当成 4 条 javac 告警。
  本次提交用 `XP_GATE_DISABLE_13=1` 放行，**补偿控制**是手工跑
  `mvn clean compile -Dmaven.compiler.compilerArgument=-Xlint:all,-processing`
  并确认输出里只剩「源值/目标值 8 已过时」这类 options 类提示、无真实 lint 发现。
- **真实 PostgreSQL 在 WSL2 里**（本 sprint 的 PG 真机验证环境）：
  `networkingMode=mirrored`，故 WSL 内的 PG 在 Windows 侧 `127.0.0.1` 直接可达。
  两个 cluster：`5437`（trust 认证，库 `whaleaudit`，含 orders/order_items/customers
  与 `idx_orders_created_at`/`idx_orders_customer` 索引 —— **是 JSON 夹具的来源库，
  不要对它跑 VACUUM**，否则夹具的 Plan Rows 不可复现）与 `5434`（scram-sha-256，
  库 `whaleaudit_test`，账号 `whaleaudit`）。PG 版本 **14.24**。
  `psql` 连 5434 必须先 `export PGPASSWORD=...`，否则卡在交互式密码提示上。
- **tag 移动的边界**：`v0.4.3.0` 发布后又有了 `86c4d84`（仅改 `CONTEXT.md` 这份内部交接文档），
  tag 停在 `ecd723d` **不再移动**——面向用户的文档修正都已在 tag 内，
  而 Release 已发布，为一个内部文档再动 tag 得不偿失。**判断标准：tag 里有没有使用者会踩的错。**

## 八、复核命令

```bash
mvn -B -ntp verify                                          # 1665 例 + 覆盖率棘轮
wc-java-lint check                                          # 预期 0 problem
mvn -B -ntp -pl whaleaudit-core test -Dtest='Architecture*'  # 19 例 = 分层合规
mvn -B -ntp -pl whaleaudit-core test -Dtest='*DocConsistencyTest,DocNumericConsistencyTest'
                                                            # 文档⇄代码同源（分类表 / 指标 / 阈值 / 版本号）
mvn -B -ntp -pl whaleaudit-core test -Dtest='PostgresChecklistConsistencyTest'
                                                            # 真实 PG 验证清单的结构门禁（P0 恰好九项等）
npx xp-gate gate-3                                          # CCN ratchet（无源码改动时 SKIP 属正常）
```

> **覆盖率棘轮必须在 ASCII 路径下跑**（见上文 DR-009 条目）：否则 `jacoco:check`
> 会「通过」但根本没校验。本机请从 `C:/tmp/wa-sql/...` 进入。

**JDK 21 前置**：本机默认 Maven 绑定 JDK 8，`--release` 会失败。
执行前 `export JAVA_HOME='C:\Users\admin\tools\jdk21'` 并把其 `bin` 置于 `PATH` 最前。

**文档数字不要手写**：覆盖率阈值、版本号这类"写错也不报错"的数字已由
`DocNumericConsistencyTest` 锁到 pom / VERSION 上。新增历史版本引用或第三方依赖
版本号时，登记到该测试的 `ALLOWED_NOT_PROJECT_VERSION`，否则会被判为过期版本。

覆盖率水位在 `pom.xml` 的 `coverage.line.minimum` / `coverage.branch.minimum`
（当前 0.91 / 0.81）。**上调水位时先在下方留余量**，语义是「不许明显倒退」。`java` 改动必须先 `git add`。

## 九、NFR 证据链（Phase A，2026-11-02）

| 产物 | 位置 |
|---|---|
| 范围、预算、风险登记册 | `docs/nfr/00-总纲与风险登记册.md`、`docs/nfr/nfr-budgets.yaml` |
| L0 发布门禁（构建期排除组件） | `scripts/release-gate/check-l0.sh`；反向自测 30/30 |
| JMH 基准模块 | `whaleaudit-bench/`（H2，仅参考值，不进入发布产物） |
| Phase A 报告与原始数据 | `docs/nfr/reports/Phase-A-基准与预算冻结-2026-11-02.md`、`docs/nfr/data/phase-a/2026-11-02/`（含 `jmh-wsl2-*` 与 `env-wsl.txt`） |
| Druid 升级性能说明（面向研发） | `docs/nfr/reports/Druid-1.2.28-升级性能说明-2026-11-02.md` |
| 可移植压测包 | `scripts/nfr/bench-kit/`（MySQL 8.4 / PG 16 / Toxiproxy） |
| 接入决策卡 | `docs/nfr/生产接入决策卡-v0.9.md`（v0.1–v0.8 为历史） |
| Phase B 报告与原始数据 | `docs/nfr/reports/Phase-B-真库L2与fail-open-2026-11-02.md`、`docs/nfr/data/phase-b/2026-11-02/` |
| Phase C 报告与原始数据 | `docs/nfr/reports/Phase-C-本地六项安全与容量-2026-11-03.md`、`docs/nfr/data/phase-c/2026-11-03/`（`summary.json` 可复算；证据在代码提交 `de2c736`（含 D-06 修复、探针加固与两轮代码走查修复）上采集，`gitDirty=false`、无需源码补丁；`d06-probe/` 为 D-06 A/B，`verification-tests.log` 为全量回归） |
| 并发扫描报告与原始数据 | `docs/nfr/reports/并发扫描报告-2026-11-04.md`、`docs/nfr/data/phase-c/2026-11-03/concurrency/`（20 份 JSON 同源，`summary.json` 可复算；脏工作区用 `source-snapshot.patch` 绑定 `de67be2`；`db-settings.json` 记录 PG 100→300） |

**R16 已关闭（0.8.0.0）**：Druid 1.2.28 起 `SQLDialect.of` 改为静态缓存，L2 固定开销由
约 129.6µs（Windows）/ 106.8µs（WSL2 Linux）降到约 2.1–2.7µs/条；
**方言这一项**的 5% 盈亏平衡 DB RTT 由 2.46ms / 2.03ms 降到约 **0.040ms**。
1.2.28 的 5 例回归差异已全部处理：数组切片与嵌套块注释转绿（`UPDATE ONLY` 仍在盲区），
PG/Oracle 保留染色注释由 `OwnMarkerStripper` 在指纹归一化时剥离自有标记化解。

**Phase B 已完成（0.8.2.0 上测量，0.8.3.0 归档）并通过 Delphi 三专家 external 评审（5 轮收敛，Round 5 3/3 APPROVED，待签署）**：
L0 门禁真实构建正向 0 / 反向 1；2ms RTT 饱和吞吐 −0.66%（MySQL）/ −0.71%（PG），
0-RTT 两组因基线漂移作废（INCONCLUSIVE）；故障 16/16、JDBC 契约 16/16、生命周期 2/2
（30s 周期未运行时计时，判 N/A）。**整个 Filter 的真库固定成本实测 19–31µs/句**，
5% 盈亏平衡 RTT 约 **0.4–0.6ms**（不是方言项的 0.040ms）。p99 首轮判 FAIL
（PG 写路径 +22.4ms），复测不可复现、基线同现象，**高度疑似宿主 I/O、未关闭**；
关闭判据见报告 §7-14，待目标环境复测。

**Phase C 本地六项已完成并通过 Delphi Round 3（0.8.4.0，`PASS_WITH_DEFECT`，待签署）**：安全日志（D-06 修复后
字面量/CRLF/JMX 0 命中）、病态 SQL（业务 8/8 正常返回，但 `long-or` 触发
`StackOverflowError`，2 例 degraded，D-07 未关闭）、多数据源 8/8、EXPLAIN 池 6.25%、
高基数缓存 1.38MiB、依赖 CVE（Critical/High 0，MODERATE 1 条已修复）。32/32 断言通过，
30 例 clean / 2 例 degraded；汇总由 `analyze-phase-c.py` 生成，`pytest docs` 逐字比对。
**并发扫描（R03 / NFR-02）本地单轮已完成（2026-11-04，R03 PARTIAL）**：1/8/32/64/128 ×
MySQL/PG × baseline/L2 共 20 组，20/20 验收通过（0 失败、L2 0 阻断、0 内部异常、池借出归零）；
64/128 线程 L2/baseline 吞吐比 0.906–1.080，未见审计特有拐点。单轮 Windows 回环 30s，
目标 Linux 多轮复测前 R03 不关闭。

**R14 不能关闭，生产灰度条件不变**；浸泡/K8s/止血演练、R03 目标环境多轮与目标环境 p99 复测仍未执行。

**对外口径**：面向接入方的一句话结论与数据放在
`docs/nfr/reports/性能测试报告-研发视角-2026-11-03.md`。该报告只引用
`docs/nfr/data/phase-b/2026-11-02/summary.json`，而这份汇总由同目录 `analyze-phase-b.py`
生成、并由 `pytest docs` 逐字比对归档版本——手改任何一个数字都会让测试变红。

**仍开放（R17）**：接入方若停留在 Druid <1.2.28，启动只会 WARN；
该组合不得对外承诺 L2 ≤5%。
