# PostgreSQL 支持 M1 验证记录（2026-10-31）

> 对应设计：[设计-PostgreSQL 支持](plans/2026-10-31-postgresql-support-design.md)，切片 M1-A … M1-F。
> 本记录只写**实测数字**与**实测结论**：没验的写「未验证」，不写「应该没问题」。

## 1. 验证环境

| 项 | 值 |
|---|---|
| 分支 | `sprint/2026-10-31-01` |
| 基线 | `1b0dba9`（0.6.1.0 收尾提交） |
| JDK | 21（`C:/Users/admin/tools/jdk21`） |
| Maven | 3.9.16（离线 `-o`） |
| 工作区 | `D:/projects/SQL审计工具/.worktrees/sprint/sprint-2026-10-31-01` |
| 覆盖率门禁执行路径 | `C:/Users/admin/AppData/Local/Temp/wa-pgverify`（ASCII 路径，原因见 §4） |

## 2. 构建与测试（`mvn -B -o clean verify`）

| 模块 | 结果 | 用例数 |
|---|---|---|
| whaleaudit-core | BUILD SUCCESS | 1332 |
| whaleaudit-demo | BUILD SUCCESS | 16 |
| whaleaudit-e2e-verify | BUILD SUCCESS | 打包，无单测 |

## 3. 门禁结果

| 门禁 | 判据 | 实测 | 结论 |
|---|---|---|---|
| jacoco:check（core） | 行 ≥91% / 分支 ≥81% | 行 93.17%（4423/4747）、分支 83.90%（1886/2248） | PASS |
| jacoco:check（demo） | 行 ≥80% / 分支 ≥60% | 行 91.13%（421/462）、分支 61.40%（70/114） | PASS |
| 静态检查（wc-java-lint，增量口径：本分支改动的 26 个 Java 文件） | 0 finding | PMD 0 / SpotBugs 0 / Checkstyle 0 / lizard 0 / simian 0 | PASS |
| 架构门禁 ArchitectureConstraintTest | 全绿 | 全绿 | PASS |
| 文档同源 DocNumericConsistencyTest / MetricsDocConsistencyTest | 全绿 | 全绿 | PASS |
| 命名空间残留 ResidualNamespaceTest | 0 命中 | 0 命中 | PASS |
| CCN 棘轮（`scripts/ccn-report.cjs`） | 生产函数不得新增 CCN>10 | 全仓 CCN>10 的生产函数 4 个，**全部在 `scripts/ccn-report.cjs` 自身**；Java 侧 0 个 | PASS |
| xp-gate `check --all` | — | 10 通过 / 5 跳过（0/1/5/10/11 仅在 pre-commit 阶段执行） | PASS |

> 全仓（非增量）扫描时 simian 会报 2 条 warning，位置在 `regression/` 下的历史测试文件，
> 本分支未触碰这两个文件，属既有基线噪声，不计入本切片结论。

## 4. 已知环境缺陷：中文路径下覆盖率棘轮会**跳过**而不是失败

- **现象**：在含中文的检出路径（`D:/projects/SQL审计工具/...`）执行 `mvn verify`，
  `jacoco:check` 输出 `Skipping JaCoCo execution due to missing execution data file: ...\target\jacoco.exec`，
  **不报错、不失败**，构建照样 SUCCESS。
- **原因**：`jacoco-maven-plugin` 的 `check` 目标只认 `${project.build.directory}/jacoco.exec`
  （插件描述符 `META-INF/maven/plugin.xml` 里该参数**没有** CLI 属性可覆盖），
  而 prepare-agent 的 `destfile` 经命令行参数传递时被 GBK 破坏，agent 把执行数据写到了乱码路径，
  check 因此找不到文件。
- **后果**：覆盖率棘轮在中文路径检出下形同虚设（fail-open）——门禁看起来是绿的，实际没跑。
- **本次处置**：不动工程配置（阈值与路径都不改），把同一提交检出到 ASCII 路径
  （`git worktree add --detach C:/Users/admin/AppData/Local/Temp/wa-pgverify`）执行完整 verify，
  覆盖率棘轮真实执行并通过（§3 第一、二行）。
- **后续建议**：这是构建工具链缺陷而非业务缺陷。要么向 JaCoCo / Maven 上游反馈，
  要么在 CI 固定使用 ASCII 检出路径；**不要**靠把阈值调低来「消除」它。

## 5. AC-024：M1 未触碰执行计划侧

- `whaleaudit-core/src/main/java/**/explain/**`（43 个类）在 `1b0dba9..HEAD` 之间**零改动**
  （`git diff --stat` 输出为空）。
- M1 的主代码改动共 10 个文件：`attribution/SqlMarking`、`fingerprint/SqlFingerprints`、
  `rules/AstWalker`、`rules/RuleSupport`、`rules/Whale002BareSelectStar`、
  `rules/Whale003MissingJoinCondition`、`sql/PgDollarQuoteRewriter`、`sql/SqlLexicalSkipper`、
  `sql/SqlParser`、`sql/SqlTailAnchor`。
- 既有采集行为不变：`PlanCollector` / `PlanAdmission` / `PlanMetricsSink` 均未改动；
  PG 数据源在 M1 不进入采集路径（保持 `whale.audit.explain.enabled=false`）。

## 6. M1 的边界（与 README / 使用手册口径一致）

| 项 | M1 状态 |
|---|---|
| WH001–WH008 静态规则（PG 语义） | 已支持 |
| PG 的 `DELETE ... RETURNING *` | 已纳入检查 |
| SQL 染色锚点（尾分号 / 尾注释） | 已支持，方言无关 |
| WH006 计划佐证 / WH009 全表扫描 | **仅 MySQL/MariaDB**，PG 未接入 |
| 表值函数（`FROM generate_series(...)`） | 不下降，计入 `UnknownNodeCounts` |
| PG 的 `WITH x AS (DELETE ... RETURNING id) SELECT ...` | 走剥离恢复，RETURNING 不参与判定 |
