# whale-sql-audit 质量全貌（WSL2 · 2026-12-02）

> 仓库：`boyingliu01/whale-sql-audit`（私有）· 分支 `main` · HEAD `389508e` · VERSION 0.8.5.0
> 方法：所有数字来自本机实跑。**未实跑的门禁一律标「未实跑」，不读作通过。**
> 探针细节：`.gate-scope.sh`（删除，留档于 /tmp）——用「空 blob 写索引」模拟整树改动集，
> 使只认 `git diff --cached` 的 CLI 门禁能看到存量代码；跑完 `git reset` 复原，未改工作树。

## 一、环境（已就绪）

| 项 | 版本 / 位置 |
|---|---|
| JDK | Temurin **21.0.13.1**（`~/.local/opt/jdk21`，SHA-256 已校验） |
| Maven | **3.9.16**（`~/.local/opt/maven`，SHA-512 已校验） |
| Maven 镜像 | `~/.m2/settings.xml`：`mirrorOf=*` → 阿里云 public（~4 MB/s；直连中央仓 0.4 MB/s） |
| Node / npm | v24.22.3 / 11.19.1；`npm ci` 完成（tsx 4.20.6） |
| xp-gate | v0.41.52；`xp-gate doctor` 全 ✓ |
| 环境入口 | `. ~/.config/whale-sql-audit/env.sh`（`bash -c` 也生效，含 JAVA_HOME） |
| 跑门禁必须 | `export WHALEAUDIT_GATE_ENV=local-dev` |

## 二、构建（实跑）

`WHALEAUDIT_GATE_ENV=local-dev mvn -B -ntp clean verify` → **BUILD SUCCESS**

| 模块 | 测试 | 结果 |
|---|---|---|
| whaleaudit-core | 1838 | 0 失败 / 0 错误 / 3 跳过 |
| whaleaudit-demo | 17 | 全绿 |
| e2e-verify | 53 | 全绿 |
| whaleaudit-bench | — | 无测试 |
| **合计** | **1908** | **全绿** |

覆盖率（JaCoCo）：core 行 93.84% / 分支 84.54%（棘轮 0.91/0.81）；demo 行 91.38% / 分支 63.07%（棘轮 0.80/0.60）。

## 三、内部质量：xp-gate 各门禁符合度

### 3.1 仓库自带质量状态（钩子落盘，HEAD `389508e`，实跑）

`xp-gate gate-coverage` → **2 PASS / 1 DEBT / 18 SKIP / 0 FAIL**，判定 **PARTIAL**（1.5/10 全门禁口径）

| Gate | 状态 | 依据 |
|---|---|---|
| 0 Version | PASS | VERSION 0.8.5.0 ↔ pom 0.8.5 / package.json 0.8.5.0 |
| 6 Architecture | **DEBT** | Boy Scout 基线 120 条警告 / 12 文件（= issue #61） |
| 8 Secrets | PASS | gitleaks |
| 其余 11 个编号门禁 + MW/S 等 | SKIP | 零改动提交；钩子自身判定 |

### 3.2 整树作用域下的实跑结果（本机补测）

| Gate | 结论 | 实跑证据 |
|---|---|---|
| 0 版本 | PASS | VERSION/pom/package.json 三者一致 |
| 1 静态分析 | **WARN（未验证）** | 本机无 `wc-java-lint`/`checkstyle`/`pmd` → 按设计 WARN，**不得读作通过** |
| 2 重复 | PASS | 349 文件，92 克隆 1.73%（阈值 5%）；**实测远高于交接文档记的 0.17%** |
| 3 复杂度 | **PASS（棘轮）** | 生产函数 2161：4 处超基线、3 处新增>10 —— 全部落在 `scripts/ccn-report.cjs`（工具本身），业务代码 0 超标 |
| 4 原则 | **WARN** | 主源码 167 文件、118 条（0 error / 21 warn / 97 info）；其中 93 条 `magic-numbers`；`.principlesrc` 已关闭 `missing-error-handling`/`lsp` |
| 5 测试+覆盖率 | PASS | 94.05%（阈 80%），1908 例全绿 |
| 6 架构 | **无法测量** | archlint 只分析 3/340 文件，**不含 Java** → 评分被扣留；真实分层由 `ArchitectureConstraintTest`(9/9) 强制（= issue #60） |
| 7 IaC | PASS | 无 IaC 文件（空跑） |
| 8 密钥 | PASS | gitleaks 0 命中 |
| 10 SAST | PASS | 仅扫改动文件；全树扫会命中 `.semgrepignore` 已复核排除项 |
| 12 文件卫生 | PASS | 钩子路径 |
| 13 编译器严格性 | PASS | Maven `compile` + `-Xlint`（修复后） |
| MW / MP / M / UI | **未实跑** | 需 sprint 状态或人工走查 |

## 四、外部质量：open issues

**47 open / 16 closed**，全部创建于 2026-11；仅 6 个 bug、2 个 enhancement、2 个 documentation 标签（其余无标签）。总评论 7 条（多为单条交接长评）。

| 类别 | 数量 | 代表 |
|---|---|---|
| 门禁可信度（G-08/10/11/12） | 3 | #74 Gate 6 假绿、#75 pmd 误判、#60 xp-gate 6 处缺口 |
| 验证缺口（P0/P1） | 10 | #54 止血演练、#55 并发、#57 日志管道、#53 24h 浸泡、#59 染色 |
| 产品缺陷 | 4 | **#64 WH009 参数化 SQL 盲区 ~43.5%**、#65 熔断器污染、#15 染色锚点、#29 PG 反斜杠 |
| 架构/技术债 | ~12 | #19 L-01～L-13、#43 漏斗口径双份维护、#42 竞态、#68–#72 例外机制 |
| 文档/口径偏差 | ~8 | #30/#32/#39/#26/#24/#27/#36/#40 |
| 构建/环境 | 4 | #25 jvm.config 注释致 mvn 不可用、#33 非 ASCII 路径覆盖率失效、#35/#38 |

**交叉核对（逐条查证代码/机制，不是照抄标题）**
- #65 属实：`PlanCollectorFactory.java:42-45` 熔断阈值是 `static final` 硬编码，不可配。
- #60 Gate 6 属实：archlint 对 Java 不检测（本机复现「analysed 3 of 340, grade withheld」）。
- #64 未逐条复现（需真库），但与 #29 同族（方言词法盲区），方向一致。

## 五、本次实测发现的新问题（不在现有 issue 中，建议登记）

1. **Gate 0 保护分支判据会误伤全新克隆**：即使 VERSION/CHANGELOG 已更新，新克隆 `git commit` 仍报
   「production source without VERSION/CHANGELOG update」（判据依赖本地基线，新克隆无基线）。
   → 与交接文档「WSL 侧重建即可」的假设冲突，必须用 `SKIP_VERSION_CHECK=1` 或先建基线。
2. **Gate 3 棘轮出现「BLOCKED 但仍退出 0」**：ratchet 分支 `exit` 落在 `$( )` 子 shell 内，只退出子 shell；
   实测 CLI 在 4 处超基线时报 BLOCKED 却 rc=0 —— 提交路径由 pre-commit 另行判分，但**直接调用会读到假绿**。
3. **Gate 4 的 Python 从未被覆盖**：报告明示 `NOT ANALYSED: python`，同时仍可能打印
   `✓ No violations found … FAIL / 118 violations` 这种自相矛盾的结论行。
4. **`.semgrepignore` 在 CLI 路径不生效**：gate-10 以文件级 `--include` 调用并绕过了 `.semgrepignore`
   （钩子内因传目录而生效），导致 CLI 把已复核排除的 `ExplainSpikeProbeTest`
   按 ERROR 判 BLOCKED —— 同一代码在钩子与 CLI 下结论相反。
5. **`spike` 包无层声明**：只要有任何主源码落进 `whaleaudit/spike/`，
   `ArchitectureConstraintTest` + `LayerDependencySecondSourceTest` 即 fail-closed 判红
   （实测 3 例失败）。新增该类代码时须同步声明层。
6. **Gate 5 的 test-pairing 对测试文件本身也报缺测试**（把 `*Test.java` 当作需要配对的源码）。
7. **重复率口径漂移**：交接文档称「实测重复率 0.17%」，本次实测 java 1.59% / 总 1.73%（92 克隆）。

## 六、本机对 xp-gate 的两处修复（已同步 manifest，`doctor` 无漂移）

| 文件 | 问题 | 修法 | 备份 |
|---|---|---|---|
| `adapters/java.sh` `compiler_check_command` | `find src` 不认 Maven 多模块布局 → **Gate 13 在 main 上恒 BLOCK** | 有 pom/gradle 时 `mvn -o compile`，否则沿用原逻辑 | `java.sh.bak.20261202-gate13-maven` |
| `hooks/gate-entries/gate-5-entry.sh` | `has_project_lang: command not found`（依赖 gate-0 先 source） | 未定义时本地回退定义 | `gate-5-entry.sh.bak.20261202-has_project_lang` |

两者均属上游缺陷（本机修复前 Gate 13 会拦下任何含 Java 改动的提交），建议按 `boyingliu01/xp-gate` 提 issue 同步。
