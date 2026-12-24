# xp-gate 已知问题（Known Issues）

> 环境：xp-gate **0.32.0**（修复落于 0.31.4.0）｜ Windows 11 + Git Bash ｜ JDK 21（target Java 8）｜ Maven 3.9
> 被检项目：whaleAudit v0.5.0.0（200 个 `.java`）
> 上游仓库：https://github.com/boyingliu01/xp-gate
> 最近更新：2026-10-29

本文件是**当前仍然有效**的上游缺陷索引。与 `docs/xp-gate-defect-report-2026-10-22.md`
（那一轮 #586–#593 的完整调查报告）互补：那份是历史归档，本份是**活的状态表**，
issue 关闭后在此登记并注明「已修复于哪个版本」。

处置原则与历史归档一致：
**不静默关闭检查**——要么在项目侧有据可查地绕过，要么明确接受并记录理由。

---

## 一、状态总览

| # | 缺陷 | issue | 影响 | 当前处置 |
|---|---|---|---|---|
| 1 | `solid.dip` 行号指向类声明行 | [#626](https://github.com/boyingliu01/xp-gate/issues/626) | Gate 4 告警无法定位 | 接受（报告可用性受损，不阻断） |
| 2 | `solid.dip` 对组合根与测试代码误报 | [#627](https://github.com/boyingliu01/xp-gate/issues/627) | Gate 4 信噪比低 | 接受 + 数量看门（见 §2.2） |
| 3 | Gate 4 提示引用的文档不在 npm 包内 | [#628](https://github.com/boyingliu01/xp-gate/issues/628) | 用户找不到规则说明 | 接受（文档可在上游仓库读） |
| 4 | Gate 5 看不见多模块 JaCoCo 报告 | [#623](https://github.com/boyingliu01/xp-gate/issues/623) | **阻断每次 Java 提交** | ✅ 代码已修复（0.31.4.0），issue 待上游关闭 |
| 5 | Gate 6 Java 分支必然 PASS | [#622](https://github.com/boyingliu01/xp-gate/issues/622) | **架构测试失败被报成成功** | ✅ 代码已修复（0.31.4.0），issue 待上游关闭 |
| 6 | Gate 6 成功执行却记 SKIP | [#619](https://github.com/boyingliu01/xp-gate/issues/619) | 已测量的维度显示为未测量 | ✅ 已修复并关闭 |
| 7 | 跑不起来的 advisory 门禁计入「通过」 | [#618](https://github.com/boyingliu01/xp-gate/issues/618) | `--all` 汇总虚高 | ✅ 已修复并关闭 |
| 8 | Gate 3 `--all` 命令被截断 | [#589](https://github.com/boyingliu01/xp-gate/issues/589) 相关 | 全仓复杂度扫描不可用 | 项目侧 `scripts/ccn-report.cjs` 兜底 |
| 9 | Gate 4 `--all` 命令超长 | [#586](https://github.com/boyingliu01/xp-gate/issues/586) | 全仓原则扫描不可用 | 项目侧本地 tsx 分批调 |
| 10 | Gate 3 撞上 vendored JS | [#617](https://github.com/boyingliu01/xp-gate/issues/617) | `--all` 可能假 BLOCK | 提交时按 diff 运行，不受影响 |
| 11 | pre-commit 慢：约 83% 时间在工具冷启动与全量重跑 | [#640](https://github.com/boyingliu01/xp-gate/issues/640) | 每次提交 7.3 分钟 | 接受（不阻断，仅耗时）。详细实测见 [性能分析](xp-gate-perf-issue-2026-10-27.md) |
| 12 | CLI `check` 不设 `GATE_DIR`，Gate 3 `--all` 在无 `githooks/lib/` 的项目上假 BLOCK | [#660](https://github.com/boyingliu01/xp-gate/issues/660) | **`xp-gate check --all` 误报 Gate 3 失败** | 项目侧单行绕过（见 §2.4）；`git commit` 不受影响 |

**当前净影响**：Gate 0–12 全部可正常判定，**无一阻断提交**。
第 1–3 条只影响 Gate 4 报告的可读性（判定仍是 0 error / PASS）。
第 11 条只影响提交耗时，不影响判定正确性。
第 12 条只影响 **CLI 的 `--all` 模式**（手动跑的质量体检），`git commit` 前置门禁完全正常。

---

## 二、待修复条目详解

### 2.1 `solid.dip` 行号指向类声明行（#626）

**症状**：报告的 `line N` 是类的声明行，不是 `new` 表达式所在行。

```java
// NegativeCache.java
L14: public final class NegativeCache {          // ← 报告说是这里
...
L58:     return new NegativeCache(MAX, TTL);     // ← 实际在这里（差 44 行）
```

**取证**：产物代码 29 条 `solid.dip` warning 逐条核对，**29/29 全部指向类声明行**。
最极端的 `PlanCollectorFactory.java`：报告的 L36 是类声明，该文件 8 个 `new`
全在 L98–L112——**8 条 warning 挤在同一行**。

| 文件 | 报告行 | `new` 实际行 | 偏差 |
|---|---|---|---|
| `NegativeCache.java` | 14 | 58 | 44 |
| `PlanMetrics.java` | 48 | 70 | 22 |
| `ExplainSidecar.java` | 68 | 131 | 63 |
| `GovernanceController.java` | 41 | 79 | 38 |

**根因（有文档佐证）**：上游 `docs/java-principles-coverage.md` 写明该规则消费
`extractClasses().code`——它扫的是**类体整块代码**，所以只有类节点的行号。
同一份报告里 `clean-code.magic-numbers` 的行号是准的（它用 `extract()` 拿表达式级行号）。

**当前处置：接受。** 判定不受影响（0 error），只是定位困难。若要临时定位某条 DIP，
用 grep 找 `new X(` 即可，比报告的行号可靠。

---

### 2.2 `solid.dip` 对组合根与测试代码误报（#627）

**症状**：`new ConcreteClass()` 无论出现在什么上下文都报「建议依赖注入」。

**取证**：产物代码 39 条全部落在装配点，没有一个是真的设计问题：

| 文件 | 装配点类型 | 证据 |
|---|---|---|
| `DemoDataSourceConfig.java` | Spring 配置类 | `@Configuration` L20 / `@Bean` L23 |
| `PlanCollectorFactory.java` | 静态工厂 | `public static Assembly assemble(...)` L60 |
| `WhaleAuditFilter.java` | 框架入口 | `extends FilterAdapter`，装配在 `init()` L137 |
| `NegativeCache.java` | 静态工厂方法 | `return new NegativeCache(...)` L58 |
| `PlanCollector` / `ExplainSidecar` / `PlanMetrics` / `GovernanceController` | 领域对象构造协作对象 | 构造函数内 `new` |
| `Attribution.java` / `SafeMetrics.java` | 值对象 / 静态工具 | 静态工厂方法内 `new` |
| `DialogSurveyE2EHarness.java` | 装配型 harness | 构造被测对象 |

测试代码更夸张：全仓 388 条 DIP warning 里 **349 条（90%）在 `src/test/`**——
测试里 `new` 被测对象和桩对象是唯一写法。

**当前处置：接受 + 数量看门。**

`.principlesrc` 的 `_dip-composition-root` 字段已记录判断：
> 主源码剩余的 solid.dip 全部落在组合根内部，是 DIP 的正确终点而非违反……
> **数量固定（每个装配点一次），一旦增长就说明新增了装配点，值得人工看一眼。**

因此这些条目**不排除、不豁免**，作为可审计基线保留。

**基线随代码演进**（每次增长都已复核为「新增装配点」而非真问题）：

| 日期 | 版本 | 产物 DIP | 增量来源 |
|---|---|---|---|
| 2026-10-26 | 0.4.3.0 | 29 | 初始基线（178 个 Java 文件） |
| 2026-10-29 | 0.5.0.0 | 39 | +10：SQL 归因/染色新增 4 个装配点（`WhaleAuditFilter` 内 `SqlMarking`/`AttributionResolver`/`AttributionCache`/`AttributionMetrics`）+ `Attribution`/`SafeMetrics`/`AttributionConfig`（200 个 Java 文件） |

**维护约定**：这个数字只应随「新增装配点」而变化。如果它涨到一个装配点解释不了的量，
说明混进了真实的 DIP 问题，应逐条复核。测试侧的排除策略见同文件 `_dip-test-note`。

> 为什么不加 `-@cs` 豁免标记：这些条目里没有一条是真问题，用标记掩盖会让下次**真的**
> 出现 DIP 问题时一起被忽略。保留噪音作为看门狗，比清零更有价值。

---

### 2.3 Gate 4 提示的文档路径失效（#628）

**症状**：

```
ℹ️  Java rule coverage: 12/15 rules effective (inert on Java: lsp, many-exports,
    code-duplication -- see docs/java-principles-coverage.md)
```

这个路径只在 **xp-gate 仓库**里存在，不随 npm 包发布。用户项目（包括本项目）没有这个文件。

**当前处置：接受。** 该文档内容确实有价值（12 条生效规则矩阵、3 条 N/A 的一手原因、
已知缺口清单），需要时直接去上游仓库读：

<https://github.com/boyingliu01/xp-gate/blob/main/docs/java-principles-coverage.md>

**尤其值得记的一条**（来自该文档）：
> `solid.dip` ✅ 消费字段 `extractClasses().code` — 注意：`new Foo<>()` 泛型形式
> 不匹配规则的 `new (\w+)\s*\(`，裸 `new Foo()` 可触发

这解释了为什么 DIP 报告的行为看起来奇怪——它连检测范围都是不完整的。

---

### 2.4 CLI `check` 不设 `GATE_DIR`，Gate 3 `--all` 假 BLOCK（#660）

**症状**：跑全量体检时 Gate 3 报阻断，但库文件明明装着：

```bash
$ xp-gate check . --all
❌ BLOCKED - complexity ratchet library unavailable (ccn-ratchet.sh).
Expected at $GATE_DIR/lib/ccn-ratchet.sh or <repo>/githooks/lib/ccn-ratchet.sh.
[xp-gate check --all] 6 passed / 1 failed / 8 skipped / 15 total
```

**根因**：`gate-3.sh:414-415` 按两条路径找库：

```sh
RATCHET_LIB="$GATE_DIR/lib/ccn-ratchet.sh"
[ -f "$RATCHET_LIB" ] || RATCHET_LIB="$(git rev-parse --show-toplevel)/githooks/lib/ccn-ratchet.sh"
```

`GATE_DIR` **只在 `hooks/pre-commit:210` 被解析**；CLI 的 `buildPreamble()`
（`lib/gate-runner.js`）组装 `bash -c` 脚本时设了 `GATE_SCOPE`、`CHANGED_FILES`、
`now_ms` 等，**唯独没有 `GATE_DIR`**（`grep -c GATE_DIR lib/gate-runner.js` → `0`）。
于是第一条路径展开成 `/lib/ccn-ratchet.sh`，只能靠仓库自带 `githooks/lib/` 兜底。

本项目按 `.gitignore` 规范**不 vendor `githooks/`**（install 产物不入库），兜底路径
不存在，于是一个装好的健康库被报成缺失。

**A/B 取证**（同一二进制、同一仓库、同一批文件，只差 `GATE_DIR`）：

```bash
$ xp-gate check . --gates 3 --all
[xp-gate check --all] 6 passed / 1 failed / 8 skipped / 15 total     # ❌
$ GATE_DIR=~/.config/xp-gate/hooks xp-gate check . --gates 3 --all
[xp-gate check --all] 7 passed / 8 skipped / 15 total                # ✅
```

**当前处置：项目侧绕过。** 跑全量体检时显式传 `GATE_DIR`：

```bash
GATE_DIR=~/.config/xp-gate/hooks xp-gate check . --all
```

实测 **7 passed / 0 failed**。`git commit` 的前置门禁走 `hooks/pre-commit`，
`GATE_DIR` 由 `_hook_resolve_dir` 正常解析，**完全不受影响**——所以这只是
「手动体检」的使用姿势问题，不影响提交与发版。

> 与 [#615](https://github.com/boyingliu01/xp-gate/issues/615) 不是同一缺陷：#615 的
> 安装侧（`copyAdapters` 复制 `hooks/lib`）与 fail-closed 守卫都已修好并实测生效
> （`adapters/lib/`、`hooks/lib/` 均有 `ccn-ratchet.sh`）。#660 是「装好了但 CLI 找不到」，
> 恰好是 #615 的镜像：后者把坏了报成好的，前者把好的报成坏的。

---

## 三、已修复条目（保留记录，供回溯）

以下缺陷的**代码修复已进入 xp-gate 0.31.4.0 并已部署**（本机 `~/.config/xp-gate/hooks`
已含修复，实测生效）。其中 #622 / #623 的 issue 仍显示 OPEN，是上游还在等发版流程，
不代表问题仍存在。留档以免日后重复踩坑或误判。

### 3.1 Gate 5 看不见多模块 JaCoCo（#623）

**症状**：多模块 Maven 项目上 **每次 Java 提交都被阻断**：
`❌ BLOCKED - No JaCoCo report found`，而报告明明在 `whaleaudit-core/target/site/jacoco/`。

**根因**：Gate 5 只探测仓库根的 `target/site/jacoco/jacoco.csv`，不找子模块。

**修复**：`find` 聚合所有模块报告，逐模块读 CSV（表头每模块重复，改用 `FNR==1`）。
修复后实测输出 `ℹ️ Multi-module JaCoCo: aggregating 2 module report(s).` → `Java coverage: 91% ✅`。

### 3.2 Gate 6 Java 分支必然 PASS（#622）

**症状**：架构测试失败也被报成通过。两个独立缺陷叠加：

1. 只在 `<root>/src/test/java/architecture` 探测测试目录，找不到就 SKIP；
2. `mvn ... | head -20 || ... || echo "✅"` —— **管道退出码是 `head` 的 0**，
   `||` 永远不触发，`✅` 无条件打印。

**验证**：

```bash
$ false | head -20 ; echo $?                              # → 0   （失败被吞）
$ set -o pipefail; false | head -20 ; echo $?             # → 1
```

**修复**：`find` 发现任意模块的 `src/test/java`，按 `PIPESTATUS[0]` 判真伪退出码，失败即 BLOCK。
修复后本项目 Gate 6 真的跑起了 `ArchitectureConstraintTest`（6 例）。

### 3.3 Gate 6 成功执行却记 SKIP（#619）

`GATE_6_STATUS` 默认 `SKIP`，没有任何分支把它升回 `PASS`——全量测量完成仍显示「未检查」。
已在 0.31.4.0 修复并关闭。

### 3.4 跑不起来的 advisory 门禁计入「通过」（#618）

`runTsGate()` 找不到 TS 模块时打印一句提示后 `return 0`，
而 `0` 的含义是「跑了、没发现问题」。三个门禁（`python-health` / `test-layers` / `pbt`）
什么都没分析，却计入 `8 passed`。

**修复**：引入 `GATE_NOT_RUN` 哨兵值（不是任何退出码），`check --all` 计为 `skipped`。
实测 `8 passed / 2 failed / 5 skipped` → **`10 passed / 5 skipped`**。

---

## 四、项目侧的长期兜底

即便上游某些门禁不可用，本项目的质量下限由**测试**保证，而非依赖外部工具：

| 约束 | 承担者 |
|---|---|
| 架构分层（`architecture.yaml` 10 层全覆盖） | `ArchitectureConstraintTest` |
| 规则注册表与实现一一对应 | `RuleSupportParityTest` / `DispatchRegistryInvariantTest` |
| 规则分派结构不回退 | `RuleSupportDispatchStructureTest` |
| 告警豁免双向一致 | `ExemptionReviewTest` |
| 无残留命名空间 | `ResidualNamespaceTest` |
| 文档与实现数字一致 | `MetricsDocConsistencyTest` / `DocNumericConsistencyTest` |
| 版本号三处一致 | VERSION / pom / CHANGELOG 一致性测试 |
| Druid Filter 注册 | `DruidFilterRegistrationTest` |

**全量门禁实测（HEAD `19767ce` / v0.5.0.0，200 个 Java 文件）**：

```
真实 git commit 触发（前置门禁全跑）：
  Gate 1  静态分析      PASS
  Gate 2  重复代码      PASS
  Gate 3  复杂度        PASS (warnings: 0)
  Gate 4  原则          PASS (warnings: 0)
  Gate 5  测试+覆盖率   PASS  92.40%  (Multi-module JaCoCo: aggregating 2 modules)
  Gate 6  架构          PASS  (Running Java architecture tests: whaleaudit-core)
  Gate 7  IaC           SKIP  (项目无 IaC)
  Gate 8  密钥          PASS
  Gate 9  构建完整性    PASS
  Gate 10 SAST          PASS
  Gate 11 Sprint Flow   PASS
  Gate 12 文件卫生      PASS
  Gate 13 编译器严格    (0.32.0 新增，已注册)
  → Overall 10.0/10 effective | 9.2/10 of all gates (11/12 ran, 1 skipped)

JaCoCo（分模块实测）：
  core: 行 91.67% / 分支 82.94%（门槛 91% / 81%）
  demo: 行 91.13% / 分支 61.40%（门槛 80% / 60%）
```

---

## 五、入门坑位清单

在 Windows 下使用 xp-gate 时实际踩过的坑，与缺陷无关但会浪费时间的：

1. **`surefire-reports` 残留会骗人**——删掉的测试若留下旧 XML，统计会把已不存在的
   failure 算进来。判定全量测试结果前先清 `target/`。
2. **`ExemptionReviewTest` 要求工作树与索引一致**——它会在工作树不干净时失败，
   提示「扫描结果不可信」。跑 `mvn verify` 前需 `git add -A`，**但在多人并行开发时
   这会把他人的未跟踪文件一起暂存**，务必事后 `git reset` 还原。
3. **Gate 4 全量扫描很慢**——178 个 Java 文件约 20 分钟（分 5 批）。日常提交走 diff 模式即可。
4. **`npx tsx .../principles/index.ts` 的路径是 `<包根>/principles/index.ts`**，
   不是 `src/principles/index.ts`。

---

## 六、维护约定

- 新的上游缺陷：在本文件 §1 加一行 + §2 补详解，并贴上 issue 链接。
- issue 被修复：从 §2 移到 §3，注明修复版本与验证方式。
- **不直接修改 xp-gate 源码**——上游在快速迭代重构中，直接改会引发合并冲突。
  一律走 issue + PR。

---

## 七、2026-11-12 盘点（issue #60）的 6 处缺口——现状（2026-12-24，xp-gate v0.41.154 复验）

> 对应 [issue #60](https://github.com/boyingliu01/whale-sql-audit/issues/60)。本节只记录
> **在本仓库复验的现状与处置**，不改变上游判定。对象是「门禁结果可信度」，不是产品缺陷。

| # | 缺口 | 现状（v0.41.154 实测） | 处置 |
|---|---|---|---|
| 1 | `gate-coverage` 崩溃被吞、退出码 0 | **仍存在**：`npx xp-gate gate-coverage` 打印 `ERR_MODULE_NOT_FOUND ... /src/principles/index.ts` 后仍输出覆盖表并 `rc=0` | 已在上游跟踪；本仓库引用门禁全貌时**必须同时给 commit 号**（`<结论> @ <commit>`），不单信 exit 0 |
| 2 | 覆盖表 STALE | **仍存在**（`.xp-gate/quality-status/main.json` 总是「上一次提交」的产物） | 固定写法：`<结论> @ <commit>`；STALE 警告出现时按「描述的是旧 commit」读 |
| 3 | Gate 4（Principles）对 Java 空跑 | **已部分改善**：单文件 / 目录经 `xp-gate check 4 <path>` 时 `Files checked > 0`（如 `Violation.java` 显示 `Files checked: 1`）；全树扫描耗时较长（约 20 分钟，README §5 已说明） | Gate 4 的「空集 PASS」不再作为证据；本仓库以 `mvn verify` 里的 `DocNumericConsistencyTest` / `ArchitectureConstraintTest` 等本地守卫为准 |
| 4 | `crap` 对 Java 仓库永远不可测 | **仍存在**：只认 JS 覆盖率产物（`coverage-final.json` / `--experimental-test-coverage`），无 JaCoCo 支持 | 本仓库**固定标注为 NOT MEASURABLE**，禁止在任何汇报里写成 PASS |
| 5 | 直推 main 时多模型走查门禁（MW / MP）未执行 | **仍存在**：`.xp-gate/audit.jsonl` 无 MW/MP 记录；直接 push 到 main 不会触发 | 后续变更走 PR 路径取得走查证据；已推送历史的「MW/MP 未执行」如实披露，不补写 |
| 6 | 4 个门禁根本没跑（Gate 0/7/10/11 SKIP） | **仍存在**（「no result recorded — runs via…」） | Gate 7/10/11 属 not-applicable（无 IaC / 非 JS 构建 / 非 sprint-flow）；Gate 0 在每次有版本相关改动时实跑 |

**净结论**：这 6 处是上游 xp-gate 的可信度缺口，**不阻断 L0 试用**（产品代码与门禁脚本无改动），
但**阻断把「门禁全绿」当作质量承诺对外引用**。本仓库的对外质量证据以
`mvn verify`（2045 例 / 覆盖率棘轮）与归档 NFR 证据为准。
