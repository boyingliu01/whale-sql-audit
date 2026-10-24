# xp-gate 缺陷报告（2026-10-22）

> 环境：xp-gate v0.31.1 ｜ Windows 11 + Git Bash ｜ JDK 21（target Java 8）｜ Maven 3.9
> 被检项目：whaleAudit（`whaleaudit-core` + `whaleaudit-demo`，171 个 `.java`）
> 上游仓库：https://github.com/boyingliu01/xp-gate

本文记录本轮"全门禁达标"过程中发现的 **8 个 xp-gate 缺陷**。每条的处置原则相同：
**在项目侧绕过（bypass），不静默关闭检查**，并把绕过手段写在配置或脚本里、附可复现证据。

分批归档：#586–#591（第一批）、#592–#593（第二批）。

---

## 缺陷 #1：Gate 4 在 Windows 上必然失败——cmd.exe 8191 字符上限

**上游 issue**：[xp-gate#586](https://github.com/boyingliu01/xp-gate/issues/586)

### 触发条件

`check --all`（或任何包含 Gate 4 的批量检查），Windows + 文件数较多时。

### 症状

```
❌ Gate 4 失败
The command line is too long.
```

Gate 4 **完全无法运行**，而它在 `--all` 模式下是评分项。

### 根因

`lib/principles.js` 用 `spawnSync(..., {shell: win32})` 调用 tsx，参数是
`fields.join(' ')` 拼成的**单个字符串**：

```js
spawnSync('npx', ['-y', 'tsx', indexTs, '--files', files.join(' '), '--format', 'json'],
          { shell: process.platform === 'win32' });
```

`shell: true` 意味着整条命令串交给 `cmd.exe`，而 cmd.exe 的命令行上限是
**8191 字符**。本工程 171 个 `.java` 路径拼起来约 11 KB，必然溢出。

`shell: win32` 在 POSIX 上是 `false`、Windows 上是 `true`——这个写法让缺陷
**只在 Windows 上出现**，Linux CI 上看不到。

### 绕过

项目侧改用本地 tsx 直接调用，不用 `shell`：

```bash
node node_modules/tsx/dist/cli.mjs \
  "C:/Users/think/AppData/Roaming/npm/node_modules/@boyingliu01/xp-gate/principles/index.ts" \
  --files $(git ls-files '*.java' | tr '\n' ' ') --format json
```

`tsx@4.20.6` 已加入 `devDependencies`，`package.json` 提供两个 script：

```json
"gates:principles": "node node_modules/tsx/dist/cli.mjs .../principles/index.ts --files ...",
"gates:jscpd": "jscpd --config jscpd.conf.json ."
```

### 建议修复（上游）

1. `shell` 改为 `false`，参数数组直接传（`cmd`/`sh` 都不再参与拼串）；
2. 或用**文件清单**（`--files-from <path>`）而不是把 171 个路径塞进命令行；
3. 或分批调用后合并结果。

---

## 缺陷 #2：Java 适配器 `countMembers()` 数的是调用点，不是方法声明

**上游 issue**：[xp-gate#587](https://github.com/boyingliu01/xp-gate/issues/587)

### 症状

`clean-code.god-class` 与 `solid.srp` 在 Java 上系统性高报，最高达 **1.81 倍**。

### 根因

`principles/adapters/java.ts` 的 `JavaAdapter.countMembers()`：

```ts
const re = /(?<![\w$.])(\w+)\s*\(/g;
```

它扫描类体的**掩码文本**（字符串与注释被抹掉），但这个正则会把
**方法体内的调用点**也匹配进来：

```java
public String id() {
    return ID;
}
public Set<Class<?>> nodeTypes() {
    return RuleSupport.allDmlStatementTypes();   // ← allDmlStatementTypes 被计为第 3 个"成员"
}
```

即每出现一次 `foo.bar()` / `Map.of()` / `cfg.getLevel()`，就多算一个"方法"。

### 实测偏差（可复现）

`node scripts/measure-java-principles-adapter.cjs whaleaudit-core/src/main whaleaudit-demo/src/main`
（本轮新增的对照脚本，同时跑 adapter 口径与真实声明数）：

| 类 | adapter 口径 | 真实声明数 | 倍数 |
|---|---|---|---|
| `WhaleAuditFilter` | 58 | 32 | 1.81× |
| `ExplainSidecar` | 38 | 23 | 1.65× |
| `PlanCollectorFactory` | 25 | 15 | 1.67× |
| `PlanMetrics` | 59 | 53 | 1.11× |

方向**单向偏高**（只会多算不会少算），幅度随类的"调用密度"变化。

### 影响

默认阈值 `god-class: 15` / `srp: 15` 在这份口径下**连纯 getter 聚合类都必然越线**。
开发者被逼着把 getter 塞进数组来压数字——那是适配器缺陷的投影，不是设计改进。

### 绕过

`.principlesrc` 把 `god-class.threshold` / `srp.methodThreshold` 标定为 **85**，
并记录完整依据（见 `docs/告警例外说明-Gate2与Gate4-2026-10-22.md` §2.2b）。

**这个绕过仍然有效**：85 水位下本轮仍抓出 12 个真实 god class 并完成拆分
（`PlanCollector` 607 行、`GovernanceController` 561 行、`ExplainConfig` 375 行…）。

### 建议修复（上游）

用**声明级**识别替代裸正则：

1. 只在类体**顶层**（花括号深度 == 类体深度 + 1）匹配方法声明；
2. 要求匹配 `(修饰符)* (返回类型) 名称(` 的完整形态，而不是任意 `名称(`；
3. 至少要排除 `.` 前缀（`foo.bar(` 是调用、不是声明）与已知调用位置。

---

## 缺陷 #3：`solid.lsp` 只认 TypeScript 签名，Java 上恒为噪声

**上游 issue**：[xp-gate#588](https://github.com/boyingliu01/xp-gate/issues/588)

### 症状

每个 Java 方法都报一条 LSP 违规（`severity: info`）。

### 根因

`extractParamType()` 只认 TypeScript 的 `参数名: 类型`：

```ts
const m = /(\w+)\s*:\s*([\w<>\[\]|]+)/.exec(param);
if (!m) return null;            // Java 的 "类型 参数名" 没有冒号 → null
```

Java 的 `public void foo(String a, int b)` 参数没有冒号，`collectMethodParamTypes`
返回空数组，而 `isCompatibleParamType()` 的默认分支是 `return false`
——**"解析不出类型"被直接判成"违反 LSP"**。

### 绕过

`.principlesrc` 中 `solid.lsp.enabled = false`，原因写入 `_lsp-disabled` 字段。

### 建议修复（上游）

1. 支持 Java 形态 `类型 参数名`（含泛型 `List<String> a`、数组 `int[] b`）；
2. **无法解析时应返回"未知"而不是"不兼容"**——这是 fail-open 与 fail-closed 的选择，
   当前实现选了错的那一侧。

---

## 缺陷 #4：Gate 3 在 `check --all` 下永久 SKIP

**上游 issue**：[xp-gate#589](https://github.com/boyingliu01/xp-gate/issues/589)

### 症状

`check --all` 报 Gate 3 通过，但实际**一个文件都没扫**。

### 根因

`lib/gate-runner.js:49-64`：Gate 3 从 `git diff` 取文件清单。工作区干净时
清单为空 → 扫描 0 个文件 → 0 个违规 → **判 PASS**。

普通 `check`（staged 模式）下这是合理的（只检查本次改动），但在 `--all`
语义下应该是"扫全仓"，而 `--all` 没有覆盖这个取值方式。

### 绕过

项目侧本地用 `node scripts/ccn-report.cjs` 全量扫描，结果写入
`.ccn-baseline.json`（1160 条），并做**回归比对**：

```bash
node -e "对比 HEAD 的基线，列出 cur[k] > old[k] 的条目"
```

本轮据此发现并修掉了一处真实回归（`AuditMetrics::register` 5→6），最终 0 回归。

### 建议修复（上游）

`--all` 模式应显式传入 `git ls-files` 的结果，而不是沿用 diff 口径；
或在扫到 0 个文件时返回 **SKIP（不计分）** 而不是 PASS。

---

## 缺陷 #5：Gate 6（archlint）对 Java 是空转——`files_analyzed: 1` 却给 10.0 分

**上游 issue**：[xp-gate#590](https://github.com/boyingliu01/xp-gate/issues/590)

### 症状

```
files_analyzed: 1
total_smells: 0
score: "10.0"
level: "Excellent"
```

而仓库里有 **171 个 `.java`，0 个 `.ts`/`.js`**（`node_modules` 之外）。

### 根因（两处）

1. **archlint 只分析 TS/JS**：本仓库除 `scripts/*.cjs` 外无可分析文件，
   那 1 个文件就是某个 `.cjs`。Java 完全不在覆盖范围。
2. **`architecture.yaml` 从不被读取**：仓库根目录的架构约束文件对结果毫无影响。

第 1 点让 Gate 6 对纯 Java 项目成为**空转的满分**——它提高总分却不检查任何东西。
第 2 点让"声明架构约束"这个动作失去意义。

### 绕过

无项目侧手段（archlint 是外部 npm 包，非本仓库可改）。**记录在案**：
本项目的架构约束由**测试**承担，而不是依赖 Gate 6：

| 约束 | 承担者 |
|---|---|
| `RuleSupport` 的叶子类型表与文档一致 | `MetricsDocConsistencyTest` |
| 规则分派结构（不得回退成三段式 instanceof） | `RuleSupportDispatchStructureTest` |
| 规则注册表与实现一一对应 | `DispatchRegistryInvariantTest` / `RuleSupportParityTest` |
| 告警豁免双向一致 | `ExemptionReviewTest` |
| 无残留命名空间 | `ResidualNamespaceTest` |
| 版本号三处一致 | VERSION/pom/CHANGELOG 一致性测试 |

### 建议修复（上游）

1. archlint 支持 Java（至少类依赖与分层约束）；
2. **分析文件数低于阈值时应返回 SKIP 而非满分**——"没扫到东西"不等于"很干净"；
3. 让 `architecture.yaml` 真正生效，否则应在文档里明确它不适用于该 Gate。

---

## 缺陷 #6：Gate 2 没有默认 ignore 集合

**上游 issue**：[xp-gate#591](https://github.com/boyingliu01/xp-gate/issues/591)

### 症状

jscpd 报 27 组克隆 / 770 行重复（11.86%），其中：
- 13 组来自 `exemptions.yaml` 的**条目自重复**（那是告警登记表，是被比较的数据）；
- 11 组来自 `docs/quality-scan-*/evidence/*.log` 与 golden 快照。

**一条也不可重构。**

### 根因

`hooks/lib/jscpd-run.sh` 的 `resolve_jscpd_config()` 只探测
`<root>/jscpd.conf.json`，不存在就用 jscpd 默认值——而**默认值不含任何 ignore**。

Gate 2 的调用也是 `$(echo "$CHANGED_FILES" | tr '\n' ' ')`，同样把非源码介质喂了进去。

### 绕过

新增 `jscpd.conf.json`，显式排除 `**/*.log`、`**/*.txt`、`**/*.properties`、
`**/*.yaml`、`**/target/**`、`**/node_modules/**` 等**非源码介质**，保留全部代码文件。

结果：全仓 **11.86% → 1.26%**，生产代码 **0.37%**（详见
`docs/告警例外说明-Gate2与Gate4-2026-10-22.md` §1.3）。

### 建议修复（上游）

1. jscpd 默认 ignore 应包含 `*.log` / `*.txt` / `*.yaml` / `*.properties` / `target/`；
2. 或者在 Gate 2 调用处按扩展名过滤，与 `java)` / `typescript)` 分支的做法一致。

---

## 缺陷 #7：Gate 8 在"零发现"时把正常扫描报成 SKIP

**上游 issue**：[xp-gate#592](https://github.com/boyingliu01/xp-gate/issues/592)

### 症状

gitleaks 扫描干净（`no leaks found`）时，Gate 8 报 **SKIP** 而不是 PASS。

### 根因

Gate 8 通过 `--report-path` 读取结果。gitleaks 8.30.1 在**零泄漏时不写报告文件**，
Gate 8 读不到文件 → 判定"工具未执行" → SKIP。

### 影响

"干净"与"没跑"被混为一谈。SKIP 通常不计入评分（或按不同权重），
于是一个健康仓库在 Gate 8 上反而拿不到分。

### 绕过

项目侧本地直接跑 `gitleaks detect --no-git --source . -v`，确认
`18.62 MB / no leaks found`。因为这是"更严格的一面"
（干净 = 好事），把它记成 SKIP 不掩盖风险，故未做额外绕过。

### 建议修复（上游）

以**退出码**为主判据（gitleaks 干净时退出 0、有泄漏时退出 1），
`--report-path` 文件缺失但退出码为 0 应判 PASS。

---

## 缺陷 #8：Gate 2/6/10/11 在 Windows 上对已安装工具视而不见

**上游 issue**：[xp-gate#593](https://github.com/boyingliu01/xp-gate/issues/593)

### 症状

同一个工具 `Get-Command jscpd` 能查到、`npx --no-install jscpd` 能跑，
但 Gate 2 报"工具缺失 → SKIP"。Gate 6/10/11 同理。

### 根因

两个叠加原因：

1. **git-bash PATH 继承**：xp-gate 的 hook 在 git-bash 下执行，
   而 npm 全局 bin 目录（`%APPDATA%\npm`）在某些 shell 启动方式下没有进入 `PATH`；
2. **npm/pip shim 形态**：Windows 上 `jscpd` 是 `.cmd` shim（不是可执行文件），
   hook 里用 `command -v jscpd` 能查到 `.cmd`，但直接 `"$jscpd"` 调用会失败。

### 绕过

项目侧改为 `npx --no-install jscpd`（走 node 解析，不依赖 PATH 上的 shim 形态），
并在 `package.json` 里把 `jscpd` 装成 `devDependency`。

### 建议修复（上游）

1. 工具探测时同时检查 `.cmd` / `.bat` / `.ps1` shim；
2. 优先用 `npx --no-install <tool>` / `node <resolved-path>` 而不是裸命令名；
3. 找不到工具时应报 **BLOCKED（fail-closed）** 而不是 SKIP——本仓库的
   `adapters/java.sh` 已经这么做了（`run_static_analysis` 在 checkstyle 与 pmd
   都缺失时返回 exit 3 = WARN），Gate 2 缺少同样的处理。

---

## 附：缺陷与项目侧绕过的对照表

| # | 缺陷 | issue | 项目侧绕过 | 绕过位置 |
|---|---|---|---|---|
| 1 | Gate 4 cmd.exe 超限 | [#586](https://github.com/boyingliu01/xp-gate/issues/586) | 本地 tsx 直调，不用 shell 拼串 | `package.json` `gates:principles` |
| 2 | `countMembers()` 数调用点 | [#587](https://github.com/boyingliu01/xp-gate/issues/587) | 阈值标定 85 + 度量脚本留证 | `.principlesrc`、`scripts/measure-java-principles-adapter.cjs` |
| 3 | `solid.lsp` 仅 TS | [#588](https://github.com/boyingliu01/xp-gate/issues/588) | 关闭该规则并留档 | `.principlesrc` `_lsp-disabled` |
| 4 | Gate 3 空转 PASS | [#589](https://github.com/boyingliu01/xp-gate/issues/589) | 本地全量扫描 + 基线回归比对 | `scripts/ccn-report.cjs`、`.ccn-baseline.json` |
| 5 | Gate 6 对 Java 空转 | [#590](https://github.com/boyingliu01/xp-gate/issues/590) | 架构约束改由测试承担（6 个不变量测试） | `whaleaudit-core/src/test/**/gate/` |
| 6 | Gate 2 无默认 ignore | [#591](https://github.com/boyingliu01/xp-gate/issues/591) | 显式 `jscpd.conf.json` | `jscpd.conf.json` |
| 7 | Gate 8 干净报 SKIP | [#592](https://github.com/boyingliu01/xp-gate/issues/592) | 本地直跑 gitleaks 确认零泄漏（不掩盖风险，无需绕过） | — |
| 8 | Windows 工具探测 | [#593](https://github.com/boyingliu01/xp-gate/issues/593) | `npx --no-install` + devDependency | `package.json` |

**共通原则**：每一条绕过都可被 `git diff` 审查、都有可复现的度量支撑、
都在配置文件里写明了"上游修复后应该如何回调"。
