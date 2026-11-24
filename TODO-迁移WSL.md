# TODO — WSL + DSH 迁移交接

> 建档：2026-11-23 ｜ 版本 `0.8.5.0` ｜ 基线提交 `ef7bc4a`（main 已与 `origin/main` 同步）
> 用途：Windows + Qoder 开发环境效率偏低，全面迁移到 WSL + DSH。本文件是迁移前的待办清单，
> 迁移后**第一件事**是核对下面 §1 的交接状态，再按 §2 起的待办继续。
> **权威源提醒**：缺陷编号以 `docs/nfr/缺陷台账.md` 为单一权威源，本文件不复述细节，只做索引与排序。

---

## 1. 迁移时的仓库状态（必须先核对）

| 项 | 状态 |
|---|---|
| 分支 | `main`，工作树应干净、与 `origin/main` 一致（当前 `bb79bc2`） |
| 版本 | `VERSION` = `0.8.5.0`，`pom.xml` = `0.8.5`（四段式末位固定 `.0`） |
| 分支遗留 | 本地有 `sprint-20261112-52-premerge-backup`（例外机制 sprint 的 premerge 备份），确认无用后可删 |
| 远端 | `origin` = GitHub `boyingliu01/whale-sql-audit`；`rdc` = 内网 gitea（推送需内网凭据） |
| 过程档案 | `.sprint-state/`、`specification.yaml`、`.worktrees/` 等为 gitignored，**不随仓库迁移**，WSL 侧重建即可 |

### 1.1 G-10 已在本机修复并实测通过（2026-11-24）

`~/.config/xp-gate/adapters/java.sh` 三处改动（备份 `java.sh.bak.20261124T215532`）：

1. **`java` 不在 PATH 是真因**：`JAVA_HOME` 是 Windows 反斜杠路径（`C:\Program Files\Java\jdk-21.0.11`），
   在 Git Bash 里不能直接拼成可执行路径 ⇒ `checkstyle`/`pmd` 包装器 `exec java` 失败 rc=127，
   Gate 1 把它当作「发现违规」。现经 `cygpath -u` 转换后注入 PATH（仅函数内，不改用户 shell）。
2. **checkstyle 配置**：`-c /google_checks.xml` 指向文件系统根下不存在的路径；该文件就在
   `checkstyle-all.jar` 内，改为解压一次后加载。
3. **扫描范围**：`pmd check -d .` 改为 `java_staged_files`（暂存 Java 文件）。
   注意 `GATE_CHANGED_FILES` 只在 Gate 5 设置、Gate 1 拿不到，不能用它作判据。

**实测**：真实提交下 `Gate 1: FAIL → PASS`；全仓存量 1005 条、改动文件 0 条。
台账 G-10 已记本机修复，**上游 `boyingliu01/xp-gate` 仍待同步**（issue #75）。

> 残留：Gate 5 覆盖率若报 `Coverage check FAILED`，先确认 `WHALEAUDIT_GATE_ENV` 已导出（见下方警示）；
> Gate 6 仍报 G-11 假绿，不阻塞提交。


> ⚠️ **跑门禁前必须导出 `WHALEAUDIT_GATE_ENV`**（如 `local-dev`）：`GateEvidenceTest.judgingEnvironmentIsPresent`
> 在该变量缺失时 fail-closed 判红，会让全量套件 1838 例里红 1 例、进而 Gate 5 误报「Coverage check FAILED」
> （实际覆盖率 94%，是假口径）。命令：`WHALEAUDIT_GATE_ENV=local-dev mvn -o verify`。
>
> ⚠️ **Gate 6 目前在 Windows 侧假阻塞**（issue #74）：`gate-6-layers.sh` 对合法的 `architecture.yaml`
> 返回 rc=2 `layer_config_unparsable`，会拦下任何 `git commit`；真正的分层门是 `ArchitectureConstraintTest`（9/9 真绿）。
> WSL 侧重装 xp-gate 后需重测此点是否复现（见 §3 G-11）。

> WSL 侧克隆后先跑：`mvn -B -ntp verify` 与 `wc-java-lint check`，确认 1,838 例全绿、0 problem，
> 再开始任何改动。建 JDK 21 运行、`--release 8` 编译的基线不要动。

---

## 2. 立即项：D-07 修复的收尾（P1，开放中）

**现状**：修复已实现（解析前规模预检 `SqlComplexityScanner`，三阈值 256 KiB / 10,000 项 / 200 层），
单测 17 + 5 + 36 例已补，CHANGELOG `[Unreleased]` 已写，台账 §2 已登记。
**缺陷编号**：D-07，归属 [issue #50](https://github.com/boyingliu01/whale-sql-audit/issues/50)。

- [ ] **两库复测**（关闭 D-07 的必要条件，未执行前不得读作通过）：
      MySQL 8.4 + PostgreSQL 16 上跑 `SEC-DOS/long-or`，确认 `auditInternalErrors` 归 0
      且 `OversizeSkipCount` 各 +1；新证据目录**只追加不覆盖**。
- [ ] 具名 **责任人** 与 **目标环境**（台账关闭的必要条件，任一为空即视为未关闭）。
- [ ] 关闭动作四件套：更新台账 §2 状态 → 回填风险册 §5 的 R14 → 更新
      `data/phase-c/2026-11-03/summary.json` 的 `openDefects` → issue #50 留关闭证据。

> 注意：M0-a 的 `GuardInvariantsTest` 自证守卫已在 D-07 提交时按台账 §5 退役；
> 不要为过门禁把 `BASE_SHA` 前移到父提交（那是恒真的自证清白，明确禁止）。

---

## 3. 门禁可信度（先修，否则后续所有提交的绿都不可信）

这块是「质量优先」的前置：门禁本身在假绿，先堵洞再扩功能。

| 编号 | 问题 | 级别 | issue |
|---|---|---|---|
| G-11 | `gate-6-layers.sh` **从未成功读取** `architecture.yaml`，Gate 6 的 PASS 是假绿；层方向实际由 `ArchitectureConstraintTest` + gateext 强制 | P1 | [#74](https://github.com/boyingliu01/whale-sql-audit/issues/74) |
| G-10 | Gate 1 的 legacy Java 臂在本机恒红：`pmd check -d .` 扫全检出且违规即非零，`checkstyle` 配置路径不存在（迫使真实仓库用 `--no-verify`）；**已于 2026-11-24 本机修复，见 §1.1** | P2 | [#75](https://github.com/boyingliu01/whale-sql-audit/issues/75) |
| G-12 | pmd 把「找到违规」当「工具坏了」；docs-only 提交仍进 jscpd/archlint 分支 | P2 | [#75](https://github.com/boyingliu01/whale-sql-audit/issues/75) |
| G-08 | xp-gate v0.37.3 在本仓库 6 处缺口（崩溃吞退出码、覆盖表 STALE、Gate 4 空跑、crap 不可测、直推 main 跳过 MW/MP） | P2 | [#60](https://github.com/boyingliu01/whale-sql-audit/issues/60) |

- [x] **G-10 已修（2026-11-24，见 §1.1）**：`java.sh` 的 PATH 注入 + checkstyle 配置路径 + pmd 扫描范围
      三处已改并实测 `Gate 1 FAIL → PASS`。
- [ ] **上游同步**：该修复只在本机 `~/.config/xp-gate`，需提给 `boyingliu01/xp-gate`（issue #75）；
      WSL 侧重装 xp-gate 后要么等上游修复，要么把同样三处改动搬过去。
- [ ] 迁移到 WSL 后**重测** G-11/G-12：Linux 侧工具可用性与 Windows 不同，
      G-12 的部分现象（`java` 不在钩子 PATH、`WindowsApps\bash.exe` 别名）可能不复现。
- [ ] 「多连接池支持」的零重复门禁依赖本项：扩展 `ArchitectureConstraintTest` 支持第三方 import 约束，
      并把 jscpd 从 5% 宽松阈值改成棘轮（当前实测重复率 0.17%）。

---

## 4. M0-b：把 sprint 自证判据改成「相对基线」

**背景**：M0-a 的 `BASE_SHA = f5fdf19` 写死在 main 上，任何碰主源码的提交都会触发它。
D-07 时已按台账 §5 把 `mainSourcesAreUnchangedSinceBase` / `sprintChangeSurfaceIsPureAdditive` /
`specRowsMatchConstants` / gateext「只许新增」尾段退役。M0-b 要做的是**正式替代**：

- [ ] 把「主源码零改动」改成「相对本 sprint 基线」，保留对历史的真实判别力，其余复述性判据删掉。
- [ ] `OldPath.blame` 已改看 `git diff HEAD`，核对无残留引用 sprint 起点。
- [ ] 确认 `gateDirectoryIsUnchanged` 仍守 gate 目录 17 文件集与常量全等。

---

## 5. 架构优先的规则扩张（M0 主线，勿跳过前置）

**用户裁定**：大规模扩规则前先强化架构约束，避免架构腐化致将来无法维护。
**范围**：对照浩鲸科技 SQL 开发规范 MySQL 分册（82 条）/ PG 分册（76 条），
规划新增约 25 条规则（WH001–WH033）+ 事务上下文层 + 元数据目录层。
**优先级**：曾引发严重故障的规则最高——故障族集中在**分页排序、长事务、全表扫描、锁表、序列取值**。

- [ ] 先确认 §3 门禁与 §4 M0-b 就位，再动规则扩张。
- [ ] 规则覆盖率当前约 2.4%（MySQL）/ 2.6%（PG），且已实现的 9 条**没有一条对准实际故障形态**；
      扩张的第一目标应是补故障族，而不是补规范条款数量。
- [ ] 新规则须在 `WhaleRules` 显式注册（启动查重，编号永不复用），且遵守 `architecture.yaml` 分层
      （`rules` 层只许依赖 `api`，规则间禁止互相 import）。

---

## 6. 已知产品缺陷（非验证缺口，需修）

| 编号 | 问题 | 级别 | issue |
|---|---|---|---|
| — | WH009 对参数化 SQL 不可测：侧车 EXPLAIN 拼接原始 `?` 占位符必失败，真实项目约 43.5% SELECT 盲区 | bug | [#64](https://github.com/boyingliu01/whale-sql-audit/issues/64) |
| — | 计划采集熔断器被参数化 EXPLAIN 失败污染，连带抑制字面 SQL 的 WH009；阈值/退避硬编码不可配 | bug | [#65](https://github.com/boyingliu01/whale-sql-audit/issues/65) |
| — | 计划采集仅支持 MySQL/MariaDB，PG 显式拒绝回落（AST 规则已就位，采集无 PG 分支） | — | 建议随 #64/#65 一并评估 |

**例外机制后续**（sprint 已合并，遗留可维护性债）：
- [ ] **UAT 未完成（sprint CLOSE 唯一未过的强制手动闸）**：例外/豁免机制（PR #67，0.8.5.0）已合并，但人工验收尚未执行。需验证：appName fail-closed（未配置→例外全部失效+一次性 WARN）、YAML 台账解析失败保留上一份有效台账且绝不放行、reviewBy 到期次日 UTC 回阻断、WH005 模板级豁免覆盖所有绑定值、WAIVED 留痕与 e2e-verify 取证正则兼容。迁移后应优先补做。
- [ ] [#68](https://github.com/boyingliu01/whale-sql-audit/issues/68) `ViolationDisposer` 构造器参数达上限，引入 `DisposalContext`
- [ ] [#72](https://github.com/boyingliu01/whale-sql-audit/issues/72) `lastGoodExemptionSet/Path` 封装为 `AtomicReference`
- [ ] [#70](https://github.com/boyingliu01/whale-sql-audit/issues/70) `parseExemptionsPath` 路径规范化
- [ ] [#69](https://github.com/boyingliu01/whale-sql-audit/issues/69) 路径切换/取消时重置 `lastExemptionSuccessEpochMillis`
- [ ] [#71](https://github.com/boyingliu01/whale-sql-audit/issues/71) 台账健康度 gauge 接 JMX + 陈旧台账告警阈值

---

## 7. 验证缺口（结论不成立，不得读作通过）

详见 `docs/nfr/缺陷台账.md` §3。按级别排序：

- **P0（生产灰度前置）**：
  - [ ] G-01 止血演练（KS-FILE/API/DESTROY/CONFIG-CORRUPT、≤30s 开关生效）— [#54](https://github.com/boyingliu01/whale-sql-audit/issues/54)
  - [ ] G-02 并发扫描目标 Linux 多轮（本地单轮 PARTIAL）— [#55](https://github.com/boyingliu01/whale-sql-audit/issues/55)
  - [ ] G-04 生产日志管道端到端 — [#57](https://github.com/boyingliu01/whale-sql-audit/issues/57)
  - [ ] G-05 24h / 72h 浸泡（须先补 24h 独立预算 ID，见 [#53](https://github.com/boyingliu01/whale-sql-audit/issues/53)）
- **P1**：
  - [ ] G-03 兼容性矩阵与依赖扫描覆盖面 — [#56](https://github.com/boyingliu01/whale-sql-audit/issues/56)
  - [ ] G-06 多数据源多副本与 Spring 生命周期 — [#58](https://github.com/boyingliu01/whale-sql-audit/issues/58)
  - [ ] G-07 染色开启形态（从未测）— [#59](https://github.com/boyingliu01/whale-sql-audit/issues/59)
- **口径项**：
  - [ ] D-03 对外「≤5%」承诺统一改为「RTT ≥0.5ms」限定表述后关闭 — [#52](https://github.com/boyingliu01/whale-sql-audit/issues/52)
  - [ ] D-04 开环 p99 目标环境 ≥3 轮复测 — [#51](https://github.com/boyingliu01/whale-sql-audit/issues/51)

> 所有验证缺口都缺「责任人 / 目标环境」，这在 WSL 迁移后更应尽早指定。

---

## 8. 存量债与体验类（可穿插）

- [ ] G-09 存量债：Boy Scout 120 条警告 / 40 个非归档文件缺末尾换行 / `ccn-report.cjs` 自身 CCN 36 — [#61](https://github.com/boyingliu01/whale-sql-audit/issues/61)
- [ ] 面向程序员的快速反馈：缺源码定位（file/line）、规则影响/修复元数据、开发者报告通道 — [#66](https://github.com/boyingliu01/whale-sql-audit/issues/66)

---

## 9. 多连接池支持（HikariCP）—— 待启动，有前置

**结论（已评估）**：可在**同一程序**内支持，不需要复制一份。Druid 在本项目有两个角色——
SQL AST 解析器（147 处 import，遍布各层，**必须保留**）与连接池拦截（仅 5 处 import，全在
`WhaleAuditFilter`）。池中性接缝已存在（`audit(String) → SQLException`）。

**架构**：抽 `AuditEngine`（池中性：生命周期/JMX/调度/缓存/旁路/audit）+ 薄 Druid 适配器
+ 新 JDBC 装饰器适配器（Hikari，仅用 JDK 类型 ⇒ 零 Hikari 编译依赖，顺带支持 DBCP2/Tomcat JDBC）。

- [ ] **前置**：先完成 §3 门禁（第三方 import 约束 + 重复棘轮），否则「零重复」只是口头约定。
- [ ] Filter 包 9 个类中 7 个是 package-private，抽 engine 时需整体搬迁或放宽可见性。
- [ ] 归因跳过前缀需补 `com.zaxxer.hikari.`（`AttributionResolver.DEFAULT_SKIP_PREFIXES`，只增不减）。
- [ ] Hikari 无 filter SPI，接入体验必然降级（需显式包装 DataSource）；批处理需自行拦 `addBatch`。

> 与产出关系：`e2e-verify` 目前只覆盖 Druid 真实链路，Hikari 落地时需补一条真实链路验证。

---

## 10. WSL + DSH 环境重建要点

- [ ] **JDK**：需 JDK 9+ 编译（`--release 8`），建议 JDK 21 运行/构建，产物字节码仍为 8。
- [ ] **Maven**：3.9.x；离线仓库可复用 Windows 侧 `~/.m2/repository`（注意路径大小写与符号链接）。
- [ ] **质量工具链**：`package.json` 已锁版本（Node 侧 jscpd/archlint 等），WSL 内 `npm ci` 重建。
- [ ] **Git 钩子**：`core.hooksPath` 在 WSL 走 `~/.config/xp-gate/hooks`；**不要**继承 Windows 的反斜杠绝对路径。
      迁移后验证钩子真跑：提交输出里应出现 `QUALITY GATES - PRE-COMMIT CHECK` 头，别只看退出码。
- [ ] **xp-gate**：WSL 侧重新安装/同步，版本与 Windows 侧对齐后再跑一次 `xp-gate doctor`。
- [ ] **门禁重测**：Linux 下 G-10/G-12 的部分 Windows 特有现象（`java` 不在钩子 PATH、
      `WindowsApps\bash.exe` → WSL 别名）可能不复现，需重新判定。
- [ ] **DB**：真库复测（D-07 / G-02 / G-05）需要 MySQL 8.4 + PostgreSQL 16 在 WSL 可达。
- [ ] **合流顺序**：先 `git pull` 确认与 `origin/main` 一致 → 跑全量 `mvn verify` 与 `wc-java-lint check` → 再开工。

---

## 11. 交接纪律（沿用既有约定，勿违背）

- 版本号：`pom` 三段式、`VERSION` 四段式且末位固定 `.0`（`DruidFilterRegistrationTest` fail-closed 校验）。
- `.java` 改动必须先 `git add` 才能 `mvn verify`（`ExemptionReviewTest` 校验工作树与索引一致）。
- 覆盖率棘轮（0.91 / 0.81）与 CCN 基线（`.ccn-baseline.json`）不得为过门禁放宽，超标靠拆方法。
- 静态门槛 0 problem；豁免须在 `exemptions.yaml` 按 `file+rule` 精确登记，`@SuppressWarnings` 无效。
- 文档数字不要手写，已由 `DocNumericConsistencyTest` 等锁到 pom / VERSION。
- 缺陷编号的单一权威源是 `docs/nfr/缺陷台账.md`：新增/变更先改台账，再回填报告。
