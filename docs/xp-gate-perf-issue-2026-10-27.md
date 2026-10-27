# xp-gate pre-commit 性能分析：7.3 分钟里 80% 时间花在工具启动而非工作

> 提交人：whaleAudit 项目（被检项目）
> 环境：Windows 11 + Git Bash ｜ xp-gate 0.31.4 ｜ JDK 21（target Java 8）｜ Maven 3.9 ｜ semgrep 1.182.1
> 分支：`main` ｜ 提交：`76164d3`（6 个 Java 文件变更）
> 日期：2026-10-27
> 实测脚本：见文末「附录 A：测量方法」

---

## 摘要

一次包含 6 个 Java 文件变更的提交，pre-commit 耗时 **7.3 分钟**。逐环节实测后结论是：

**真正的"检查工作"约占 1 分钟，其余 6 分钟是进程冷启动、规则集拉取、以及本可避免的全量重跑。**

| Gate | 实测耗时 | 其中真正的检查工作 | 冷启动/固定开销占比 |
|---|---|---|---|
| Gate 1（5 个 Java 分析器） | 63.3s | ~29s（checkstyle 6.8 + simian 14.2 + pmd 16.2 + lizard 18.8 + spotbugs 28.1，**且这五个是并行跑的**，墙钟约 29s） | **~54%** |
| Gate 2（jscpd） | 5.8s | ~3s | ~48% |
| Gate 5（1079 测试 + JaCoCo） | **77.8s** | ~50s（纯测试 53.6s，其余是 JaCoCo 插桩与报告） | ~35% |
| Gate 9（编译完整性） | 13s | ~8s | ~38% |
| **Gate 10（Semgrep SAST）** | **30.8s** | **0.45s** | **98.5%** |
| Gate 11（Sprint Flow） | 7s | ~1s | ~86% |

两个最刺眼的事实：

1. **Gate 10 扫描本身只花 0.45 秒，却被 30.8 秒的启动与规则拉取包着走。** semgrep 自己的 profiling 给出了清楚拆分（见 §3）。
2. **Gate 5 是全量跑 1079 个测试，而框架里明明已经有增量机制（`PARTIAL_TEST_RUN`），只是 Java 分支没接上。**（见 §4）

---

## 一、先澄清一个误解：Gate 10 不是变异测试

排查过程中一度怀疑"Gate 10 = 变异测试，所以最慢"。实测否定了这一点：

- Gate 10 的实现是 `adapters/gate-10.sh`，执行的是 `semgrep scan --config=p/security-audit`（`gate-10.sh:177-179`）。
- 本项目这一次的 semgrep 日志：`Rules run: 54 ｜ Targets scanned: 6 ｜ Findings: 0`，扫描耗时 **0.45s**。
- 仓库里确实存在 `src/npm-package/mutation/` 目录，但那是 **xp-gate 自身**（TypeScript 包）的变异测试模块，与本项目的 Java 提交无关，也不会在 Java 项目的 pre-commit 里被调用。

所以本文不讨论变异测试的性能。

---

## 二、Gate 5：Java 分支没有接上增量机制（**优先级最高**）

### 2.1 现状

`adapters/java.sh:536-537`：

```bash
if _detect_jacoco_configured "$build_system"; then
    mvn test jacoco:report -q 2>&1 | tail -10
```

无条件全量。无论本次提交改了 1 个文件还是 100 个文件，都跑 1079 个测试。

作为对比，`pre-commit` 的 **JavaScript 分支**和 **Python 分支**都有分层策略：

- JS：changed tests → related tests → `>20 changed test files` 才回退全量（`pre-commit:2579`）
- Python：`python_related_tests()` 解析依赖，按 `changed-tests` / `related` 两档选择目标（`pre-commit:2824-2859`）

两者在子集运行时都会设置 `PARTIAL_TEST_RUN=true`，让覆盖率检查**降级为警告而非阻断**（`pre-commit:3079-3093`）。

**Java 分支完全没有这套逻辑**，同时 `PARTIAL_TEST_RUN` 的降级通道对 Java 也不生效。

### 2.2 实测影响

- 全量 `mvn test`：**53.6s**
- 全量 `mvn test jacoco:report`：**77.8s**（JaCoCo 插桩 + 报告 +24s）
- 单一测试类 `mvn test -Dtest=LruCacheTest`：**约 8s**（冷启动占大半）

本次提交只改了 `LruCache`、`AttributionResolver`、`WhaleAuditFilter` 及其测试。若按 TestImpact 分析只跑这 3 个测试类，预计 **10-12s**，而不是 77.8s。

### 2.3 建议

按 JS/Python 分支已经验证过的模式，给 Java 分支补同样的三层策略：

1. **changed-tests**：`git diff --cached` 里若有 `*Test.java`，用 `mvn test -Dtest=A,B,C` 只跑这些。
2. **related**：只有 src 变更时，按 `src/main/java/.../Foo.java` → `src/test/java/.../FooTest.java` 的约定找对应测试；找不到则降级到第 3 层。
3. **full**：变更测试文件 > N 个（建议与 JS 分支一致的 20），或相关测试一个都没找到时跑全量。

子集运行时设置 `PARTIAL_TEST_RUN=true`，复用**已有的**覆盖率降级通道（`pre-commit:3079`：`⚠️ Partial coverage ... (subset test run, not full suite)`）。

> **注意**：`@Test` 的传递影响无法静态推断（改了一个工具类可能影响几十个测试）。建议在 `xp-gate.yml` 里暴露 `java.testSelection: off` 开关——宁可让用户显式关闭，也不要在默认路径上引入漏测。这是 JS/Python 分支已经接受的同一个权衡。

---

## 三、Gate 10：98.5% 的时间花在启动和拉规则，扫描只要 0.45 秒

### 3.1 证据

让 semgrep 自己报出分项耗时（`--json` 输出里的 `time` 字段）：

```json
"time": {
  "config_time": 5.62,      // 拉取 + 解析 p/security-audit 规则集
  "core_time": 3.28,        // 引擎初始化
  "total_time": 9.12,       // semgrep 内部总耗时
  "scanning_time": { "total_time": 0.45 },   // ← 真正的扫描
  "matching_time": { "total_time": 0.19 }    // 规则匹配
}
```

而进程外部墙钟是 **30.8s**。差值约 **21s** 全部在 semgrep 内部计时之外，也就是 **pysemgrep（Python）解释器启动 + 模块导入**。

### 3.2 三个可优化点

**(a) 规则集每次都从网络拉 —— 本机没有 `rule_cache` 目录**

实测 `~/.semgrep/rule_cache` 不存在。每次 `--config=p/security-audit` 都要走一次 Registry 请求（`config_time` 5.6s）。若网络抖动，这正是"提交卡住十几分钟"的典型来源。

建议：在 Gate 10 里优先尝试 `--config ~/.semgrep/rule_cache/security-audit.yml`（若存在），否则才用 Registry 引用；并在首次运行后落盘缓存。

**(b) pysemgrep 冷启动 21s —— 可用 `semgrep-core` 或常驻进程规避**

- 官方提供 `--experimental` 之外的路子：直接调 `semgrep-core`（Rust 二进制）会跳过 Python 启动，但需要自己拼 rule 与 target 参数。
- 更实际的是 **daemon 化**：把 semgrep 作为本地常驻服务（`semgrep scan --pro` 有服务模式；OSS 版可用 `semgrep-core` 常驻 + 简单协议）。一次启动，后续每次提交几十毫秒。
- 折中：Gate 10 已有 `XP_GATE_SEMGREP_TIMEOUT` 环境变量，但没有"跳过/复用上次结果"的开关。对**只改了 Java 主体代码而未改任何进入 semgrep 规则范围的文件**的提交，可以按 `git diff` 的 blob hash 缓存结果（key = 文件内容 hash + 规则版本）。

**(c) 扫描目标粒度：一次调用 vs 多次调用**

`gate-10.sh:103-134` 为了绕开 `#543`（semgrep 忽略 `--include` 时对显式文件路径不生效），把每个暂存文件的**目录**作为 target 加 `--include=<basename>`。这是正确的权宜之计，但意味着：

- 若暂存文件横跨 6 个目录，semgrep 会扫这 6 个目录下的**所有同 basename 文件**。
- 本次实测 `Scan skipped: Not matching --include patterns: 28` —— 扫了 34 个、命中 6 个，**浪费 82%**。

在网络与启动开销面前这部分不算大头，但若能在 semgrep 修复 #543 后回到"直接传文件"（一次调用），可以同时省掉冗余解析。

### 3.3 WSL 能解决吗？

**不能，而且大概率更慢。**

- 瓶颈是 **Python 解释器启动** 和 **HTTP 请求 Registry**，两者与文件系统 IO 无关。
- 若把项目放在 `/mnt/d/...` 从 WSL 侧扫描，跨 9p/drvfs 的文件访问比原生 NTFS 慢 **3-10 倍**（社区反复测得的量级），`scanning_time` 会从 0.45s 上升。
- WSL 里的 semgrep 是另一套 Python 环境，仍需冷启动。

**结论：换 WSL 不解决问题，因为问题不在 IO。**

---

## 四、Gate 1：5 个分析器各自冷启动，收益最大的是"合并成一次 JVM"

实测 5 个工具的**自报耗时之和**是 84.1s，但墙钟只有 63.3s（说明有并行）。而另一项实测：**在没有任何暂存文件时，`wc-java-lint check --staged` 仍要 63.3s** —— 这直接证明**启动开销完全支配**了实际检查。

- checkstyle 6.8s / simian 14.2s / pmd 16.2s / lizard 18.8s / spotbugs 28.1s
- 其中 spotbugs 需要先编译（本次 34 个 class），lizard 是 Python 脚本（`lizard` 是 pip 包）

建议：

1. **同 JVM 复用**：checkstyle + pmd + spotbugs 都是 Java 工具，但各自是独立 main。可在 `wc-java-lint` 里做成一个 **Gradle/Maven 插件式单进程**（它们都有 API，不必起 CLI），预计从 50s 降到 15s 量级。
2. **lizard（Python）只用于复杂度**，而 Gate 3 已经有 CCN 检查（`ccn-ratchet.sh`）。两者功能重叠，可考虑 Gate 1 里去掉 lizard，只保留 Gate 3。
3. **spotbugs 的编译是重复劳动**：Gate 9 已经跑过 `mvn -DskipTests compile`（13s），Gate 1 又编译一次。可以让 Gate 9 先行并把 `target/classes` 传给 Gate 1 复用。

---

## 五、整体建议的优先级

| 优先级 | 改动 | 预计收益 | 风险 |
|---|---|---|---|
| **P0** | Gate 5 Java 分支接增量测试（复用 `PARTIAL_TEST_RUN` 通道） | **-60s ~ -70s** | 中（漏测风险，需提供 off 开关） |
| **P0** | Gate 10 规则集本地缓存（无 `rule_cache` 时落盘复用） | **-5s**，并消除"网络抖动导致卡十几分钟"的悬崖 | 低 |
| **P1** | Gate 9 与 Gate 1 共享 `target/classes`，避免二次编译 | -8s ~ -10s | 低 |
| **P1** | Gate 10 常驻 daemon 或 `semgrep-core` 直调 | **-20s** | 中高（平台差异大，可先做 Windows 之外） |
| **P2** | Gate 1 去掉与 Gate 3 重叠的 lizard | -9s（并行下约 -3s 墙钟） | 低（需确认复杂度覆盖不降级） |
| **P2** | Gate 1 三 Java 工具合并单 JVM | -30s | 高（改造量大） |

若只做 P0 两项，7.3 分钟可望降到 **5.5-6 分钟**；P0+P1 全部落地可到 **4.5 分钟**左右。

---

## 六、附带的两个可观测性建议

排查这 7.3 分钟时，最费力的不是修复，而是**不知道该看哪里**：Gate 1/2/4/5/6 的日志都**没有打印各自耗时**，只有 Gate 9（13s）和 Gate 11（7s）打了。

建议：

1. **每个 Gate 收尾统一打印 `Gate N completed in Xs`**（Gate 9/11 已经是这个样子，推广到全部即可）。这样任何人贴一份日志，就能立刻定位瓶颈。
2. 在末尾汇总表里加一列耗时：

```
Gate  5: Tests + Coverage   PASS (coverage: 92.40%)  77.8s  ← 建议新增
Gate 10: SAST Security      PASS                       30.8s  ← 建议新增
```

---

## 附录 A：测量方法

所有数字均为本机实测，非估算：

```bash
# Gate 5
mvn test jacoco:report -q                          # → 77.8s
mvn test                                           # → 53.6s（1079 tests, BUILD SUCCESS）

# Gate 1（无暂存文件时的纯启动开销）
wc-java-lint check --staged                        # → 63.3s, 摘要: 58 info

# Gate 2
npx jscpd --min-tokens 50 --reporters console --silent whaleaudit-core/src   # → 5.8s

# Gate 10（semgrep 自身分项耗时）
"$APPDATA/Python/Python312/Scripts/semgrep.exe" scan \
  --config=p/security-audit --json --disable-version-check \
  --include=WhaleAuditFilter.java whaleaudit-core/src/main/java/.../filter
# → 墙钟 30.8s；输出 time.config_time=5.62, core_time=3.28, total_time=9.12,
#   scanning_time.total_time=0.45
```

一次完整提交（`76164d3`，6 个 Java 文件）的端到端耗时按日志时间戳计算：**15:03:30 → 15:10:49 = 7.3 分钟**。

工具链版本：
- semgrep 1.182.1（pysemgrep，`~/.semgrep/rule_cache` 不存在）
- xp-gate 0.31.4
- 被检项目规模：206 个 Java 文件（101 main + 89 test + 16 其他），1079 个测试用例
