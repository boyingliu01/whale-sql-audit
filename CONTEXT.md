# 项目上下文（供后续开发参考）

> **本文件的收录标准**：只写**大模型无法自行推导、也无法一条命令查得**的信息——
> 设计原则、反直觉事实、踩过的坑、已否决的方案。
>
> **不写**：版本号、测试用例数、覆盖率数字、文件行数、类数、远端同步状态、通过/失败结论。
> 这些**用一条命令即可获知**，写进来只会在环境变化后变成误导。
> 需要当前状态时，跑文末「复核命令」那一节。

---

## 一、架构约束（新特性必须遵守）

`architecture.yaml` 声明分层，由 `ArchitectureConstraintTest` 强制执行。
**这是 fail-closed 门禁，不是文档**——注入一个越层 `import` 会让测试立刻报出
`<层A> -> <层B> (<文件>:<行>)`。

分层的核心意图（**顺序即依赖方向，下层不得反向依赖上层**）：

| 层角色 | 约束含义 |
|---|---|
| `api` | 叶子层，不依赖任何其它层；对外契约放这里 |
| 基础层（`config` / `cache` / `sql` / `rules` / `probe`） | 只依赖 `api` |
| 横切层（`metrics` / `governance`） | 可依赖 `api` 与基础层 |
| 能力层（`explain` / `attribution`） | 可依赖 `api`、`config`、`cache`、`sql`（`explain` 另可依赖 `probe`、`metrics`） |
| `filter` | **唯一允许依赖所有层**的编排层 |

**新增包必须先在 `architecture.yaml` 归层**，否则 `无未归层的包` 检查失败。

> 具体的层清单与 `allowed_imports` 以 `architecture.yaml` 为准，本文不复制——
> 复制就会产生两份会互相矛盾的事实。**这是本项目的一条通则**：
> 能被机器校验的东西，不在文档里重复。

---

## 二、已知边界与限制

1. **真实 MySQL 验证未完成**。本地用 H2 与真库替身，但 H2 与 MySQL 优化器不同
   （`type`/`key` 形状不可替代）、本地无权限体系（验不了"只读账号 DML 必须 1142"）、
   P99 / 连接池泄漏 / 熔断真实恢复属运行时行为（mock 出来的"通过"证明不了生产）。
   **结论：可内部试用，不可正式验收。** 默认关闭态零影响。

2. **覆盖率剩余未覆盖分支不再追**。抽样后判断大部分是纯防御性空检查
   （`loader == null` / `metrics == null` / `ObjectName` 构造兜底 / `LOG.isXxxEnabled()`），
   正常装配下不可达。**为它们写测试只能靠反射改 final 字段，测的是反射而不是行为。**
   规则：改哪块就在哪块随改随补，**不要为凑数字写假测试**。

3. **测试辅助与产品实现的词法口径可能不同**。仓库里同时存在两套词法规则：
   `SqlLexicalSkipper`（产品侧）与测试侧的纯词法预言机。
   它们各自回答不同的问题，**不要因为改动其中一处就认为另一处也该同步**——
   先确认那个辅助方法在回答谁的问题。

---

## 三、开发时必须遵守的约定

### 3.1 版本与登记

- **版本号**：pom 三段式 `X.Y.Z`，`VERSION` 为四段式且**第四段固定 `.0`**
  （`DruidFilterRegistrationTest` fail-closed 校验）。改版本要同步
  pom / `VERSION` / `package.json` / `package-lock.json` / 活文档依赖坐标。
  `DocNumericConsistencyTest` 校验 README / 使用手册 / CONTRIBUTING 中的三段式坐标与
  `VERSION` 一致；`package.json` / `package-lock.json` 不在其扫描范围内，需人工同步。
- **豁免登记**：新增测试类若要豁免 PMD 规则，必须在
  `whaleaudit-core/src/test/resources/exemptions.yaml` 登记，按 `file+rule` **精确计数**
  （同一规则命中 N 次就要登记 N 条）。只认 `NOPMD` / `@SuppressFBWarnings` / `-@cs`，
  **`@SuppressWarnings` 无效**。`NOPMD` 后**只能跟一个规则名**，逗号后的不会被解析。
- **`.java` 改动必须先 `git add`** 才能跑 `mvn verify`——`ExemptionReviewTest` 要求
  工作树与索引一致，否则直接红。**排查失败时先看这条**，容易误判成代码问题。

### 3.2 静态门槛

- **0 problem**（SpotBugs 的 info 项除外）。
- **CCN ratchet**：`.ccn-baseline.json` 存在即 ratchet 模式，已记录的函数不得变差。
  超标要靠**拆方法**解决，**不要改基线**。
- **测试数据与 fixture 字面量不是魔法数**。把它们提成常量会让 `isEqualTo(EXPECTED)`
  变成恒真式，直接摧毁「钉死文档数值防漂移」的价值。已在 `.principlesrc`
  的 `magic-numbers.excludePaths` 里排除测试目录并写明理由。

### 3.3 异步与并发测试

**用确定性钩子，不要断言实时线程的即时计数。**
`ExplainSidecar` 的采样线程会与测试线程抢队列，`Thread.sleep` 或「提交后立刻读计数」
在 CI 上会漂移——历史上两次发布就因此失败。

规则：能 `drainForTest()`（测试线程同步执行）或 `startWithoutSamplingLoopForTest()`
（不拉起消费者）就用它们；确需验证线程行为时用 `PlanTestFixtures.awaitTrue` 等条件等待，
**不要固定 sleep**。

查同类用例要**按类型**搜（`ExplainSidecar` 的引用文件、`Executors.`/`CountDownLatch`
的出现点），只按变量名过滤会漏检。

### 3.4 三个反复踩到的坑

1. **`git commit` 之后，同一条复合命令里的 `git log` 可能返回陈旧结果**。
   钩子耗时较长时尤其明显，会误判成"提交失败"而**重复提交**。
   判断提交是否落地要**单独再跑一次** `git log --oneline -3` 与 `git status`。

2. **`git checkout <file>` 从索引恢复，不是从 HEAD**。若之前 `git add` 过被污染的版本，
   恢复出来仍是脏的。正确写法：`git checkout HEAD -- <file>`。

3. **JaCoCo agent 在非 ASCII 路径下静默不写执行数据**：退出码 0、stderr 空、文件不存在。
   Maven 侧只看到"文件不存在"→ 跳过 report → 跳过 check → **构建绿**。
   本项目已把执行数据文件指向 ASCII 目录（`jacoco.destFile`）规避。
   **判断棘轮是否真的在判定**：跳过和通过都会让构建绿，所以要看它**能红**——
   `-Dcoverage.line.minimum=0.99` 必须 BUILD FAILURE。

### 3.5 JMX

**`ObjectName` 的 `ds` 值带双引号**：代码用 `ObjectName.quote()`，实际是
`whale.audit:type=Metrics,ds="myapp"`。写文档或排查时**不带引号在 jconsole 里搜不到**
（`ds=myapp` 与 `ds="myapp"` 是两个不同的 ObjectName）。

---

## 四、复核命令

具体命令与期望输出会随构建配置变化，此处只给**入口**；
参数与当前阈值以 `pom.xml` / `xp-gate` 配置为准。

```bash
WHALEAUDIT_GATE_ENV=local mvn -B -ntp verify   # 构建 + 测试 + 覆盖率棘轮
mvn -B -ntp -pl whaleaudit-core test -Dtest='Architecture*'   # 分层合规
mvn -B -ntp -pl whaleaudit-core test -Dtest='*Consistency*'   # 文档⇄代码同源
```

> `WHALEAUDIT_GATE_ENV` **不是可选项**。`GateEvidenceTest` 在它缺失时
> fail-closed 判红（消息里会明说「本类的判定环境无法确定」）。
> 这是**设计如此**，不是环境坏了：门禁证据必须知道自己出自哪个环境。

### 门禁绿 ≠ 验过（2026-12-14 踩坑）

本机的 JDK/Maven 曾只存在于**交互 shell** 的 PATH 上，而 git 钩子与 DSH 的
`bash -c` 都是**非登录 shell**，看不见它们。后果：

```
/workspace/.config/xp-gate/adapters/java.sh: line 761: mvn: command not found
❌ BLOCKED - Coverage check FAILED
  Gate 1: Code Quality     WARN   ← "Java code quality NOT verified"
  Gate 9: Build Integrity  SKIP   ← "Java changes staged but no Maven build tool found"
  Gate 13: Compiler        WARN   ← "no usable Java toolchain"
```

**每一行都在说「没验」，但整份报告读起来只是「有一点点警告」。**

判据：**看门禁有没有报 `command not found` / `NOT verified` / `no usable toolchain`**，
而不是看最终有没有红。一条 WARN 的理由若是「工具不可用」，那不是工作没做完，
而是**检查从来没发生**——与 AGENTS.md 里「jscpd 扫了 0 个文件仍打印 Found 0 clones」
是同一个形态。

比「往 PATH 里加」之类的临时办法更该记住的是：**任何在交互 shell 里能用的工具，
都要在 agent 的实际调用方式（`bash -c`）下重新验证一次。**

> **当前状态（版本、用例数、覆盖率、远端同步）一律现场查**，
> 不要在文档里记：`cat VERSION`、`git log --oneline -1`、`git status`、
> 以及 `mvn verify` 的最终摘要。**文档里的数字一旦过时就会误导，而命令不会。**

---

## 四点五、重复率棘轮（jscpd）

`jscpd.conf.json` 的 `threshold: 5` 是 **jscpd 自身的固定阈值**，它只说「别太烂」，
**不是本项目的判据**。真正的判据是 `scripts/jscpd-ratchet.cjs`：

```bash
npm run gates:jscpd    # 跑 jscpd + 棘轮（CI 同一条命令）
npm run gates:jscpd:ratchet   # 只判（已生成报告时）
```

三条**反直觉**的约定，改之前先读：

1. **按比率判，不按绝对行数。** 项目变大时绝对重复行数会自然上涨；若按绝对数设上限，
   项目一大就必然误红，而按绝对数「没变差」又会放过一次真实的改善。
2. **容差 0.5% 不是噪声余量，是按「小于最小克隆块」选的。** `minLines: 10`，0.5% 相对上浮
   对应本仓约 8 行 < 10 行，所以**任何真实重复块新增都必然超出容差**，而遍历顺序差异不会。
3. **刷新基线必须写原因，旧基线进 `history`。** 基线被悄悄重置过一次，
   就再也说明不了「没有变差」。这与 `.ccn-baseline.json`「不要改基线」同一思路。

> **与 xp-gate Gate 2 的关系**：Gate 2 把重复块只当 **WARN**（其源码明写
> "duplicates stay a warning"），从不阻断。所以「重复率上升会被拦住」这件事
> **只由本棘轮提供**——它不是在重复 Gate 2 的工作，而是在补它明确不做的部分。

---

## 五、NFR 证据链在哪

NFR 的数据、报告、决策卡都在 `docs/nfr/` 下，**具体的 phase 目录、报告文件名、
指标结论不在这里重复**——它们由 `docs/nfr/data/**/summary.json` 与
`analyze-*.py` 生成，并由 `pytest docs` 逐字比对。

需要结论时：读 `docs/nfr/reports/` 下**最新**的报告与决策卡；
不要读本文档里曾经抄录的数字（如果有残留，以报告为准）。

**一条通则**：`docs/nfr/` 的数字**只允许由脚本从原始数据生成**，手改任何一个数字
都会让 `pytest docs` 变红。这里是全项目唯一允许存在大量数字的地方——
因为那些数字有**可复算的出处**。
