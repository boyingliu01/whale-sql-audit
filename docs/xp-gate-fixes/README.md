# xp-gate 本机修复（可复现补丁集）

> 建立：2026-12-02 ｜ 基线：xp-gate **v0.41.52**，复核至 **v0.41.117**（2026-12-10）
> 对应缺陷：G-11/#74、G-12/#75、G-08/#60

> ⚠️ **补丁与上游版本强绑定。** xp-gate 升级后必须先 `--check`，
> 不能假定「上次能用」就代表这次也能用——实测 0.41.52 → 0.41.117 的跨越让
> **全部 12 个补丁失效**（源文件已被上游重写），其中多数缺陷上游已自行修复。

## 已提交上游（2026-12-11）

本补丁集的 5 项修复**已全部作为 issue 提交给 `boyingliu01/xp-gate`**。
上游修好后应删除对应补丁，本文件同步收缩。

| 上游 issue | 对应补丁 | 缺陷 |
|---|---|---|
| [#942](https://github.com/boyingliu01/xp-gate/issues/942) | `modules_principles_config.ts` / `modules_principles_analyzer.ts` | `excludePaths` 写进文档但从未生效：config 白名单不含该键，且无任何规则读取 |
| [#943](https://github.com/boyingliu01/xp-gate/issues/943) | `adapters_gate-6-layers.sh` | 接受 `.java` 却不解析 Java import（真实越层报 0 violations）；一层多 paths 时层内依赖全误报 |
| [#944](https://github.com/boyingliu01/xp-gate/issues/944) | `hooks_gate-entries_gate-5-entry.sh` | `has_project_lang` 只定义在 gate-0，单独运行时 127，覆盖率阶段静默短路 |
| [#945](https://github.com/boyingliu01/xp-gate/issues/945) | `lib_arch.js` | CLI `xp-gate arch` 不跑层检查器，预检比它预览的门禁更宽松 |
| [#946](https://github.com/boyingliu01/xp-gate/issues/946) | 无（未定位根因） | `solid.dip` 配了 113 项 exclude 仍报 133 条 |

### 补丁只是「等待上游」的临时手段

7 个补丁文件都在 `patches/`，都可 `--check` / 应用 / `--revert`。
但它们的**权威版本在上游 issue 里**——issue 正文包含可直接应用的完整 diff，
且不随本机文件被覆盖而失真。

上游修好后：删除对应补丁文件 → 更新本表 → 跑一次 `--check` 确认无残留。

### 一个必须记住的教训

本文档此前记录的「12 个补丁、逐条复核」在 3 天内被 xp-gate 的
**4 次升级**（0.41.52 → 0.41.79 → 0.41.117 → 0.41.124 → 0.41.125）全部冲掉。

结论不是「补丁要更小心地写」，而是：**能用上游 issue 解决的，不要用本机补丁解决**。
补丁只适合临时绕过，不适合当作长期防线。

## v0.41.117 复核结果（2026-12-10）

逐条实测，而不是看代码猜：

| 缺陷 | 状态 | 依据 |
|---|---|---|
| Gate 6 认 `.java` 文件 | ✅ 上游已修 | `FILE_LIST` 含 `*.java`，实测分类 128 个文件 |
| Gate 6 解析 `paths:` 语法 | ✅ 上游已修 | 第 197-200 行同时接受 `patterns:`/`paths:` |
| **Gate 6 解析 Java `import`** | ❌ **仍缺** | 扫描器只认 `from "x"` 与 `require("x")`；注入真实越层 import 后仍报 0 violations |
| **Gate 6 层内依赖误报** | ❌ **上游预存缺陷** | 层表按 `paths` **行**建索引，一个层声明两条 paths 即产生两个索引 ⇒ `dst == src` 恒假 ⇒ 层内 import 全被报成越层 |
| Gate 13 Maven 布局 | ❌ 仍未修 | `compiler_check_command` 仍是 `find src` |
| Gate 1 PMD 扫描范围 | ❌ 仍未修 | 仍是 `pmd check -d .` |
| Gate 13 入口脚本双副本 | ✅ 上游已修 | 优先解析 `adapters/` 副本 |

**结论：12 个补丁里有 11 个的上游缺陷已修复或被重写，本轮只保留 1 个必要补丁**
（`adapters_gate-6-layers.sh.patch`，补 Java import 解析 + 层名比较）。

### 已重建的 4 个补丁（2026-12-11，基于 v0.41.117）

| 补丁 | 缺陷 | 修复 | 验证 |
|---|---|---|---|
| `hooks_gate-entries_gate-5-entry.sh` | `has_project_lang` 未定义（定义在 `gate-0-entry.sh`，Gate 5 独立运行时缺失） | 加本地回退定义 | 独立 source 后 `type` 可用；含/不含 `typescript` 两向正确 |
| `adapters_java.sh` | PMD 仍 `check -d .` 全仓扫描 | 按 `GATE_CHANGED_FILES` 限定暂存文件 + 支持项目规则集 | 指定文件后 `Found no violations` |
| `lib_arch.js` | CLI `xp-gate arch` 不跑层检查器，只跑 archlint（无 Java 检测器） | 追加调用 `gate-6-layers.sh` | 正常 rc=0；越层 rc=1 并打印违规 |
| `modules_principles_adapters_python.ts` | Python 未声明 `declaresRuleCoverage`，实测 `violations=0` 但 `unanalysed=["python"]` | 加 `declaresRuleCoverage = true` | `unanalysed` 变为 `[]` |

**这 4 项的共同形态**：门禁输出「看起来是结论」，但那结论不是它声称检查的东西——
`has_project_lang` 缺失让覆盖率阶段静默跳过；`-d .` 让新违规淹没在存量里；
CLI 只跑不覆盖 Java 的 archlint；Python 报了 21 条规则却声明未分析。

## 这个补丁做了什么

`adapters_gate-6-layers.sh.patch` 三处改动，都是**可测的假绿**：

1. **Java import 提取**：新增 `import a.b.C;` / `import static a.b.C.m;` 的识别。
   否则 `.java` 在文件清单里（门禁看起来是活的）但没有任何 import 被判定。
2. **`resolve_qualified`**：Java 包名不是相对路径，上游 `resolve()` 遇到非 `./` 开头直接返回空串。
   新增包名 → 源文件路径的映射（试若干源根前缀，命中层声明的那个即为对）。
3. **层名比较**：`dst == src` 改为 `lname[dst] == lname[src]`，
   修掉「一个层声明多条 paths 就误报层内依赖」的缺陷。

**双向验证**：
- 正常代码 → `0 violations`
- 注入 `sql -> rules` 越层 → `BLOCKED - [sql -> rules]`，精确指出
- 还原 → `0 violations`

## 为什么需要这一套

这些缺陷都在 **xp-gate 上游**，本仓库无法直接修，但本机必须能复现同一套门禁判定，
否则「门禁通过」在本机没有意义。所以把修复固化为补丁：

- `npm i -g @boyingliu01/xp-gate` 或 `xp-gate update` **会覆盖** `~/.config/xp-gate` 与 npm 包内的文件；
- 覆盖后重跑 `bash scripts/apply-xp-gate-fixes.sh` 即可恢复；
- 上游采纳后，删除对应补丁并同步更新本文件。

## 用法

```bash
bash scripts/apply-xp-gate-fixes.sh --check    # 检查：哪些已应用 / 哪些待应用 / 哪些冲突
bash scripts/apply-xp-gate-fixes.sh            # 应用（幂等，已应用的跳过）
bash scripts/apply-xp-gate-fixes.sh --revert   # 回滚
xp-gate doctor                                 # 验证没有 drift
```
```

`principles/reporter.ts` 会同时打到两处（`~/.config/xp-gate/modules/principles/` 供钩子、
npm 包内 `principles/` 供 CLI），漏一处就会出现「钩子绿、CLI 红」。

## 补丁清单

| 补丁 | 目标 | 缺陷 | 修复前（实测） | 修复后（实测） |
|---|---|---|---|---|
| `adapters_gate-6-layers.sh.patch` | `adapters/gate-6-layers.sh` | G-11/#74 | 完全看不到 Java；`paths:` 不识别；层名带 `# 注释` 导致 11 层全失效；层表装进嵌套 `BEGIN`；Java 违规只计数不输出；目标映射到 `demo/b.java` 而非真实文件 | 金丝雀违规 rc=1；真实越层注入 rc=1；真实仓库 12 层 / 125 文件 / 0 违规 |
| `adapters_java.sh.patch` | `adapters/java.sh` | G-13 误红 + G-12 | `find src` 不认 Maven 布局 → Gate 13 恒 BLOCK；PMD 扫全仓且「违规」与「工具坏了」混为一谈 | Gate 13 rc=0；PMD 只看暂存文件，退出码按 0/4/其它 区分 |
| `hooks_gate-entries_gate-5-entry.sh.patch` | `hooks/gate-entries/gate-5-entry.sh` | G-08 同族 | `has_project_lang: command not found` | 未定义时本地回退定义，报错消失 |
| `hooks_gate-entries_gate-1-entry.sh.patch` | `hooks/gate-entries/gate-1-entry.sh` | G-12 | 用 pmd 兜底时仍打印「PASSED (wc-java-lint)」 | 如实标注实际引擎 |
| `lib_arch.js.patch` | `lib/arch.js`（npm 包内） | G-11 同源 | CLI 的 Gate 6 只跑 archlint，从不跑层检查器 | CLI 也跑同一检查器，注入越层 rc=1 |


| `modules_principles_config.ts.patch` | `principles/config.ts` | 配置静默失效 | `.principlesrc` 里声明默认配置不存在的规则键（如 `magic-numbers`）被**静默丢弃**；`excludePaths` 不在允许键白名单 | 用户声明的规则键并入合并范围；`excludePaths` 显式生效（608 → 490 条） |
| `modules_principles_rules_clean-code_magic-numbers.ts.patch` | `rules/clean-code/magic-numbers.ts` | 规则上下文缺失 | 不区分「场景参数」与「待命名常量」 | 支持项目按目录 `excludePaths` |
| `modules_principles_rules_solid_dip.ts.patch` | `rules/solid/dip.ts` | 测试代码 100% 误报 | 测试里 `new X()` 是构造被测对象；`.principlesrc` 注释早已认定为误报却无机制落实（125 条） | 规则对测试源码不报；主源码（含组合根）照常报（143 → 5） |
| `modules_principles_reporter.ts.patch` | `principles/reporter.ts`（两处） | — | 失败报告末尾仍打印 `✓ No violations found`，与上方的 `FAIL / 118` 自相矛盾 | 失败报告只保留 FAIL 与计数 |
| `modules_principles_adapters_python.ts.patch` | `principles/adapters/python.ts`（两处） | Gate 4 覆盖 | Python 适配器已实现 `extractFunctions` 且实测能产出违规，但基类默认 `declaresRuleCoverage=false`，报告同时出现「7 violations」与「NOT ANALYSED: python」 | 声明覆盖后矛盾消失；6 个 .py 文件 7 条误报 → 2 条真实超长函数 → 重构后 0 |
| `modules_principles_rules_clean-code_many-exports.ts.patch` | `rules/clean-code/many-exports.ts` | — | Python 把「模块级函数」当导出，分析脚本天然命中（最大 73） | 只对具备显式导出语法的语言生效，Python 误报 5 → 0 |
| `modules_principles_rules_solid_isp.ts.patch` | `rules/solid/isp.ts` | — | JMX 属性接口（`getX/isX/setX`）的方法数=属性数，被当成接口过宽 | 识别 JMX 属性面；`AttributionMXBean` 误报消除，真实过宽的 `PlanDiagnosticsMetricsSink` 仍被报出 |

## 由门禁检出、已在本仓库修复的问题（2026-12-02）

这些**不是** xp-gate 的缺陷，而是门禁真实检出的代码问题，已按最小改动修复并验证：

| 项 | 门禁检出 | 修复 | 验证 |
|---|---|---|---|
| Python `many-exports` 误报 | 5 条 | 规则只对具备显式导出语法的语言生效（补丁集内） | 5 → 0 |
| Python 超长函数 | 2 条（52 行 / 78 行） | 拆成具名纯函数 | 渲染输出**逐字节一致**；`pytest docs/nfr` 20 例全绿 |
| `solid.dip` 无状态单例 | 3 条 | `.principlesrc` 登记排除并写理由 | 3 → 0 |
| `solid.isp` JMX 属性接口 | 1 条 | 规则识别 `getX/isX/setX` 属性面（补丁集内） | 1 → 0 |
| `solid.isp` 真实过宽接口 | 1 条 | `PlanDiagnosticsMetricsSink` 12 回调拆成 3 个分片（同包新文件），聚合接口保留 M2 三入口 | **1838 例全绿**；`mvn verify` 全模块 SUCCESS |
| `magic-numbers` | 16 条 | 全部改为具名常量（UTF-8 宽度、关键字长度、容量/预留、hash 乘子、字段下标） | 16 → 0 |

`gateext/GuardInvariantsTest` 的「gate 目录零改动」守卫**未被绕过**：测试文件未改，改为在聚合接口中重声明 M2 的三个入口。

## 全仓 Gate 4 现状（2026-12-02 末）

| 范围 | 剩余 | 说明 |
|---|---|---|
| `whaleaudit-core` 主源码 | **0** | 全部清零 |
| 其余非测试模块 | 14 | `whaleaudit-bench`(15)/`e2e-verify`(4)/`scripts`(1)：均为「非产品代码的结构性偏好」，不属于缺陷 |
| 测试代码 | 509 | 490 条是 SQL/断言字面量（测试数据，非魔法数）；其余为测试写法偏好 |

规则引擎补丁已统一**以原始 npm 包为基线**重建（`npm pack` 取得 0.41.52 原版），14 个目标全部可 `--check` 识别、可 `--revert` 回滚。

## 与门禁判定同源

`lib_arch.js.patch` 把 CLI 的 Gate 6（`xp-gate check 6` / `xp-gate arch`）接到同一个
层检查器上。修复前 CLI 只跑 archlint，实测「analysed 3 of 340, 不含 java」却报 0 finding；
钩子却会跑层检查器。两条路径判定不一致，正是 G-11 的认证根源。

修复后实测：注入越层 → `xp-gate gate-6` rc=1；干净树 → 12 层 / 125 文件 / rc=0。

## 前置依赖

Gate 1 需要 Java 静态分析引擎。本机安装的是 PMD：

```bash
# 已安装在 /workspace/.local/opt/pmd/pmd-bin-*/bin/pmd，并软链到 ~/.local/bin/pmd
pmd --version   # PMD 7.30.0
```

`wc-java-lint` 是私有工具链（公开 npm 上没有），本机不可得；Gate 1 因此走
checkstyle/PMD 兜底，结论如实标注引擎名。
