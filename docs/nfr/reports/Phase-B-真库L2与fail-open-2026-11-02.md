# NFR 战役报告：NFR-01B / 02 / 04 / 05 L2 误发布兜底与 fail-open（0.8.2）

> 状态：Delphi 评审通过（Round 5 3/3 APPROVED，待签署）｜ 版本：v0.3 ｜ 日期：2026-11-02
> 预算来源：[../nfr-budgets.yaml](../nfr-budgets.yaml)（引用预算 ID，不重复数字）
> 原始数据：[../data/phase-b/2026-11-02/](../data/phase-b/2026-11-02/)（本报告所有数字均可由此复算）
> 汇总（自动生成）：[summary.json](../data/phase-b/2026-11-02/summary.json) / [summary.md](../data/phase-b/2026-11-02/summary.md)

---

## 1. 结论摘要

| 项 | 内容 |
|---|---|
| 一句话结论 | L0 六项门禁在真实构建上全部通过、反向 6/6 拒绝；L2 兜底在 **2ms RTT** 下饱和吞吐 −0.66% / −0.71%、全量 105.7 万条语句 0 阻断、JDBC 契约 8/8 一致、资源可回收；但 **p99 预算按预登记首轮判 FAIL**（PG 写路径最差 +22.4ms），复测不可复现、且基线自身出现同量级尖峰，**高度疑似**宿主 I/O；**0-RTT 吞吐组因基线漂移作废，吞吐结论只覆盖 2ms RTT，不等于 0-RTT 达标**；NFR-09 与 24h 浸泡未执行 |
| 是否可以支撑「内部试用」 | **分两类，不得合并读**：① **L0 试用：可以**——发布制品不含组件，试用风险不进入生产；前提只有一条：接入方发布流水线实际接入并跑通 L0 门禁（本报告只证明门禁对样本工程有效，未证明业务流水线已接入）。② **研发态开启 L2 shadow：可以，但只作遥测/兜底演练，不作性能承诺**——p99 结论未取得（D-04 未关闭），TPS 只覆盖 2ms RTT（0-RTT INCONCLUSIVE），RTT <0.5ms 不适用「≤5%」。**L2 shadow 附加前提**：只连非生产库、不处理生产数据；运行期 JDK 17；在**实际运行该 trial 的机器/集群**（研发机、WSL2 或目标 Linux/K8s）完成一次开关生效冒烟（判据见 §7-14）；RTT <0.5ms 时须单独风险接受。 |
| 是否可以支撑「生产灰度（shadow）」 | **暂不可以**：缺止血演练（NFR-09）、24h/72h 浸泡与安全预算；p99 在本环境未取得稳定结论，须先完成目标环境复测（D-04 关闭，判据见 §7-14） |
| P0 缺陷 | **D-03（承诺口径，非产品缺陷）**：真库实测固定开销 19–31µs/句，「≤5%」对 RTT <0.5ms 不成立；已把承诺范围收窄到 RTT ≥0.5ms，不影响 L0 试用路径 |
| P1 缺陷 | **D-04**（p99 首轮 FAIL，高度疑似宿主 I/O，未关闭，待目标环境复测） |
| 结论适用范围 | whaleaudit-core 0.8.2（tag v0.8.2.0）+ Druid ≥ 1.2.28 + JDK 8 字节码 / **JDK 17 运行**；MySQL 8.4.13 / PostgreSQL 16.15；容器内单数据源、8 线程、200 ops/s 开环；本机 WSL2 **Reference Environment** |
| 明确不适用 | 生产真实流量结论、K8s/CFS 节流环境、未测数据库版本、RTT <0.5ms 的 L2 ≤5% 换算、`env=prod` 下**显式** `shadow=false` 的阻断形态（代码 fail-fast 拒绝启动；未显式配置 shadow 时 prod 强制 true，见 §5.4） |

> 结论只能引用第 4 节的判定表；本节不引入新数字。

---

## 2. 测试对象与环境指纹

### 2.1 被测制品

| 项 | 值 |
|---|---|
| commit | `b446338b64ae95c708ace17b482edd58ba69d030`（PR #48 合并后的 0.8.2 发布点） |
| 工作区是否干净 | **否**（`gitDirty=true`）；脏文件仅限基准工程与文档，详见 §2.3 |
| 制品 | `whaleaudit-bench.jar`（shaded，内含 `whaleaudit-core` 0.8.2） |
| 制品 SHA-256（性能数据） | `f5e20c5d304efc0381c4572f265ea0b657c689a4c9038fd95a04f7285989d906`（60 个结果文件） |
| 制品 SHA-256（功能证据） | `d59a5f1ad1da9e91394f6839a373c9f765df1cab4e28af818d7a7068ab3796ce`（6 个结果文件，见 §2.3） |
| L0 验收制品（sample 接入工程） | prod `gate-app.jar` = `eea412f918d10a78acad3a316200541b30b81bb928e9b95cc0359e494cd162a2`；dev `gate-app.jar` = `e941e03d4f04bc20fa2ccfac78366adbb10a9b520cb0cf0d80502bdc13c010c7` |
| L0 所用 core 制品 | 本地 m2 `whaleaudit-core-0.8.2.jar` = `2086fa27bb4bb0d41ffb20e3cd3d3f72603ea04ac7a2182dfce6bc37cef8339e`（由 commit `b446338` 的干净 core 源码构建，构建时间 19:14 CST，早于有效跑批） |
| 构建命令 | `JAVA_HOME=<jdk17> mvn -B -ntp -pl whaleaudit-bench -am -DskipTests package` |
| JDK（构建） | Corretto 17.0.21，`maven.compiler.release=8`（class 文件 major 52） |
| JDK（运行） | Eclipse Temurin 17.0.20.1（容器 `eclipse-temurin:17-jre`，digest `sha256:4faa9eaf440514dd4f7ef71fecb92526e13679aea039bed5d2fc98e885c60dee`） |
| JVM 参数 | `-Xms1g -Xmx1g -XX:+AlwaysPreTouch`，容器 `--network host` |
| Druid 版本 | 1.2.28（运行时下限） |
| 数据库 | MySQL 8.4.13（`127.0.0.1:3308`）、PostgreSQL 16.15（`127.0.0.1:5438`） |
| 部署形态 | 单进程容器（无 K8s、无 CPU limit、无 CFS 节流） |

### 2.2 环境

| 项 | 值 |
|---|---|
| 环境标签 | **Reference Environment**（WSL2，与宿主 Windows 共享 CPU/内存） |
| CPU | 12th Gen Intel Core i5-12400，8 逻辑核（宿主同时运行 WSL 与 Windows） |
| 内存 | 11.68 GiB（容器不限，JVM 堆固定 1 GiB） |
| 内核 | `Linux 6.18.33.1-microsoft-standard-WSL2 x86_64` |
| 网络 RTT | 直连 0ms；注入 2ms（同机用户态 TCP 代理，每方向 1ms，见 §3.4） |
| 负载种子 | `20261102`；每轮 A/B 顺序由 `20261102+round` 定种子打乱并记录在 `campaign.log` |
| 共跑轮次 | 开环延迟 4 条件 × 3 轮 + pg-rtt2 复测 3 轮；饱和 4 条件 × 3 轮（2 条件有效）；A 模式 2 库 × 3 轮；故障/契约/生命周期 2 库各 1 组；L0 正反向各 1 次 |

> WSL2 与宿主共享 CPU、且宿主同时运行其余进程，绝对延迟与 CPU 数值只能作量级参考；
> 生产结论必须在独立 Linux 或目标 K8s 环境复测。

### 2.3 工作区脏文件与影响面

`git status --porcelain` 在跑批时为非空，脏文件**不在 `whaleaudit-core` 内**：

| 路径 | 性质 | 是否影响被测组件 |
|---|---|---|
| `whaleaudit-bench/pom.xml` | 增加 HdrHistogram、MySQL/PG 驱动、shaded 主类 | 否（仅基准工程） |
| `whaleaudit-bench/src/main/java/.../nfr/**` | 新增基准命令（bench/fault/contract/lifecycle）；修复统计器并发缺陷（见 §6 D-01） | 否 |
| `scripts/nfr/bench-kit/**` | 文档与结果格式 | 否 |

`git status --porcelain -- whaleaudit-core` 为空、`git diff HEAD -- whaleaudit-core` 为空，
因此**被测 core 源码**与 commit `b446338` 的发布点一致；两次构建使用同一 JDK、Maven 与依赖树。
跑批脚本把 `gitDirty=true` 与 jar SHA-256 一并写进每个结果文件，未做任何自行申报的「已清洁」标记。

需要如实说明一项证据限制：性能制品 `f5e20c5d…` 在修复基准工具后被新构建覆盖、**未留档**，
因此无法对两个 jar 内的 `whaleaudit-core` 条目做逐字节比对。当前能证明的是
「core 源码未变 + 构建参数一致 + 差异仅限基准工程的 `NfrFaultCommand` 一个类」，
不能证明两份制品的 core 字节完全相同。该限制不影响性能结论（性能数据全部来自同一 SHA
`f5e20c5d…`），但影响「功能证据可迁移到性能制品」的严格程度；后续战役应归档每次构建的 jar。

首轮跑批（11:45–12:45 UTC）因基准工具自身的直方图并发缺陷中断，数据整体作废并归档在
`attempt1-harness-crash/`；判定只使用修复后单一制品（SHA `f5e20c5d…`）重新采集的结果。
修复不触及 `whaleaudit-core`，`summary.json` 的 `artifacts.consistent` 用于证明全量性能数据同源。

功能证据使用第二个制品 SHA `d59a5f1a…`：复核时发现 `FI-EXPLAIN-DIALECT` 在 PostgreSQL 上
配置的是**合法**方言（`postgresql`），没有覆盖「不支持方言」分支，用例名与实测内容不符。
修正仅改基准工程的方言选择（PG → `oracle`），重新构建后重跑故障/契约/生命周期；
本次改动未触及 `whaleaudit-core` 源码。`summary.json.artifacts.functional.consistent`
证明 6 个功能证据文件同源。两组 SHA 分别记录，不合并、不宣称单一制品。

L0 门禁验证的是**样本接入工程**（`scripts/release-gate/fixtures/consumer-app`）的 prod/dev
两套构建，不是 whaleaudit-core 自身的发布包：prod（`eea412f9…`）不含组件，dev（`e941e03d…`）
以本地 m2 的 `whaleaudit-core:0.8.2` 引入。它证明门禁对真实 Maven 构建、真实 jar 与运行时
证据有效，不证明某个具体业务应用的流水线已接入——后者是接入方的试用前置条件（§1）。

---

## 3. 测试设计与执行

### 3.1 对照组

| 组 | 配置 | 目的 |
|---|---|---|
| Baseline | 同一连接池、同一 SQL、不注册 `whaleAudit` Filter | 性能下限 |
| L2 | `whale.audit.enabled=true`、`env=prod`（规则 shadow 被强制）、`filters=whaleAudit` | 误发布兜底 |
| A | `env=dev`、`shadow=false`、`WH001.level=error` | 阻断能力（仅故障矩阵，不参与生产性能承诺） |

两种条件在**同一 JVM 参数、同一数据库、同一 SQL 组合、同一速率**下成对执行；
每轮 8 个条件（2 库 × 2 RTT × 2 模式）的执行顺序按种子打乱，顺序记录在 `campaign.log`。

### 3.2 用例矩阵

| 用例 ID | 场景 | 输入/参数 | 期望 | 实际 | 判定 |
|---|---|---|---|---|---|
| B-LAT | 开环延迟 A/B | 200 ops/s、8 线程、预热 60s、测量 60s | p99 增量 ≤ 2ms | 首轮最差 +22,384µs（pg-rtt2 update）；overall 最差 +13,248µs；复测分层最差 +444µs（overall +120µs）且基线同现象 | **FAIL（首轮）**；高度疑似宿主 I/O，见 §5.2/D-04 |
| B-SAT | 饱和吞吐 A/B | 无节拍（闭环饱和）、预热 60s、测量 30s | TPS 降幅 ≤ 5% | 有效条件 2/4：mysql-rtt2 −0.66%、pg-rtt2 −0.71%；0-RTT 两组基线漂移 18.80%/13.06% 作废 | **PASS（2 个有效条件）** |
| B-SHADOW | `env=prod`（shadow 未显式配置，由代码强制 true）+ error 级违规 | 真库，`UPDATE` 无 WHERE | 只记录不阻断 | 两库各 1 例：记为 shadow，业务 SQL 正常返回 | **PASS** |
| B-FAULT | fail-open 故障矩阵 8 例 | 解析器异常/EXPLAIN 队列/EXPLAIN 方言/配置缺失/配置非法/reload 损坏/DB 错误/阻断生效 | 业务不被审计打断 | 两库各 8/8 通过 | **PASS** |
| B-CONTRACT | JDBC 语义契约 | 结果集/元数据/批处理/事务/流式/生成键等 8 项 | 与无 Filter 基线逐项一致 | 两库各 8/8 一致 | **PASS** |
| B-LIFE | 资源生命周期 | 10 次 create/destroy + 30s 稳态观察 | 线程/MBean 回到基线、destroy < 1s | 稳态峰值 1 线程 / 3 MBean；销毁后 0/0；destroy 实测 0ms | **PASS** |
| B-L0 | L0 发布门禁（真实 Maven 构建） | prod/dev 两套制品与运行时证据 | 正向 0、反向 1 | 正向 6/6 PASS（退出 0）；反向 6/6 FAIL（退出 1）；selftest 退出 0 | **PASS** |

> **`env=prod` 的两种语义必须区分**：未显式配置 `whale.audit.shadow` 时，代码把 shadow
> 强制为 true（`B-SHADOW`/`FI-SHADOW-FORCED` 测的是这一条，业务不被阻断）；
> **显式**配置 `env=prod + shadow=false` 则 `RuleConfigLoader.resolveShadow` fail-fast
> 抛 `IllegalArgumentException` 拒绝启动。本报告不包含后者在运行期的降级表现，
> 它由既有单元/集成测试覆盖（`RuleConfigLoader` 注释与测试）。

### 3.3 执行记录

- 跑批：`2026-11-02T13:05:12Z` – `14:41:11Z`；异常条件复测 `14:45:31Z` – `14:55Z`；
  功能证据 `15:00:51Z` – `15:01:28Z`；L0 真实门禁 `14:59:44Z`。
- 执行命令：`bash docs/nfr/data/phase-b/2026-11-02/run-campaign.sh`（开环延迟、饱和吞吐、
  A 模式，饱和预热 60s；每轮顺序按种子打乱）→ `run-retest.sh postgresql 2`
  （仅 pg-rtt2 首轮超硬限，复测脚本预登记）→ `run-checks.sh`（故障/契约/生命周期）
  → `scripts/release-gate/fixtures/run-real-gate.sh`（L0 真实门禁）→ `py -3 analyze-phase-b.py`
- 无效轮次与作废原因：
  1. `attempt1-harness-crash/` 整批作废（D-01 统计器并发缺陷），不计入任何判定。
  2. 饱和吞吐 `mysql-rtt0`（基线轮间漂移 18.80%）与 `postgresql-rtt0`（13.06%）
     超过 `L2-TPS-DROP.invalid_if` 的 5% 上限，按预算规则作废，不参与 TPS 判定；
     这两组在同一窗口内 baseline 与 L2 均出现 −13.9% ~ +16.7% 的摆动，说明是宿主机
     调度噪声而非审计开销。
  3. 开环延迟 4 个条件的基线吞吐漂移均 ≤5%，全部有效；p99 漂移只作质量披露（预算的
     `invalid_if` 只约束吞吐漂移），其中 `postgresql-rtt0` 的 p99 漂移达 172%，
     说明该条件的尾延迟对宿主 I/O 极敏感。

### 3.4 关键方法学说明（与预算文本的偏差必须显式记录）

1. **吞吐降幅用闭环饱和测、p99 用开环恒定速率测。** `nfr-budgets.yaml` 的早期版本
   （v0.5）把 `L2-TPS-DROP.measure` 写成「开环恒定速率 + HdrHistogram」；但开环恒定速率
   按定义把 TPS 钉在目标值上，测不出吞吐上限的变化。该歧义在 attempt1 试跑时暴露，
   attempt1 因 D-01 整批作废，随后在**有效跑批启动前**把 measure 澄清为
   「无节拍饱和组测吞吐上限、开环组只测 p99」，登记在预算 v0.6 的 `changelog` 与
   `L2-TPS-DROP.measure` 中；跑批前原文快照
   `data/phase-b/2026-11-02/budget-v0.6-pre-campaign.yaml`
   （mtime 2026-11-02 19:57 CST = **11:57 UTC**，SHA-256 `e7bc01b3…a2cd34`）早于有效跑批首轮
   13:05 UTC；阈值 `hard_limit/target` 未放宽。**必须如实指出**：11:57 UTC 仍落在 attempt1
   窗口（11:45–12:45 UTC）内，因此只能声明「在**有效**数据产生前冻结」，不能声明
   「在任何数据产生前冻结」；attempt1 的全部数据随后因 D-01 作废，未参与任何判定。
   变更由组件维护方（执行人）批准并冻结；**尚无独立复核人签署**，该项列入 §9 签署前
   关闭项，签署完成前不对外引用该 PASS 的预登记强度。
2. **RTT 注入是用户态代理的近似值。** `NfrProxy` 对每个 ≤8KB 的 TCP 分片单向 sleep 1ms，
   一条语句的实测 RTT 因此是「≥2ms」而不是精确 2ms。A/B 两侧使用同一代理与同一注入值，
   差值不受影响；但 2ms 只能当**下限**读，不能当精确网络时延。
3. **压测 SQL 用字面量 `Statement`。** Druid 按 SQL 文本缓存 PreparedStatement，命中缓存时
   不再经过 Filter 链；用 PreparedStatement 会测出「只有第一次被审计」的偏乐观结果。
   字面量 `Statement` 是每语句都进审计入口的真实形态，属于**开销上界**；反之，使用
   PreparedStatement 缓存的应用，实际审计次数低于本测法。
4. **CPU 口径分两类，不能混用。** 开环组（同速率）的 `avgCoresUsed` 差值是
   `L2-CPU-DELTA` 的唯一判据：首轮最差 **+1.32 个百分点**（pg-rtt2），≤5pp，判 PASS。
   饱和组的 CPU 差值（pg-rtt2 +5.42pp 等）**不用于该预算**：饱和组两侧吞吐不同，
   CPU 差里混入了「多处理语句」的量，预算 `measure` 已限定为「开环同速率组」。
   另外，开环组每语句 CPU 增量 +33–76µs、饱和组稳态 +19–31µs，均含一次性初始化摊薄，
   只作披露。Phase A 的 JMH 2.1µs 是 H2 上单条极简 SQL 的结果，不能代表真实语句；
   本报告用饱和组的 **+19–31µs/句** 作保守换算，5% 盈亏平衡 RTT 约 **0.4–0.6ms**，见 D-03。
5. **A 模式性能组不含违规 SQL。** 压测组合刻意全部合规（见 `NfrWorkload` 注释），
   因此 A 模式算的是「审计判定一次的成本 + 阻断机制就不触发」，阻断正确性由
   `A-BLOCK-WORKS` 故障矩阵用例单独证明。A 模式的对照取同库 rtt0 的开环 baseline
   组（同一 JVM 参数与 SQL 组合），不在同一次运行内成对；因此该组只作参考，不参与预算。
6. **迟到计入尾部，不隐藏。** 开环节拍迟到（`lateOps`）表示计划发起时刻已过才提交，
   延迟仍从计划时刻起算（防 coordinated omission），只会让 L2 的尾延迟更难看、不会更乐观。
   全部 60 个性能结果文件中，baseline 侧 1,461 / 1,073,343（1.36%）、L2 侧
   1,767 / 1,057,047（1.67%），单文件最高 619（`pg-rtt2-l2-r6`，5.2%）；两侧都出现，
   未呈现与审计模式的系统性差异。逐文件数值保留在原始 JSON 的 `result.lateOps`。
7. **异常轮次的处理。** `postgresql-rtt2` 首轮 3 轮的 overall p99 增量中位数 +13,248µs、
   update 分层 +22,384µs，超过硬限；该条件**先按原始 3 轮判 FAIL**，再按预登记的复测脚本
   追加 3 轮：overall +120µs、update −1,136µs。复测期间 baseline 第 4 轮自身出现
   update p99 31,343µs 的同量级尖峰，说明该现象不依赖审计组件。首轮与复测并列披露，
   不以「第二次好看」覆盖第一次，见 §4、§5.2 与 D-04。
8. **性能与功能证据使用两个制品 SHA。** 原因与影响面见 §2.3：性能数据 `f5e20c5d…`、
   功能证据 `d59a5f1a…`；差异只在基准工程的方言选择，`whaleaudit-core` 源码未改动。
   性能制品未留档，无法做 core 条目逐字节比对，已在 §2.3 记为证据限制。

### 3.5 需求追踪矩阵

| 战役 | 验收标准（预算 / 结论级别） | 本报告用例 | 状态 |
|---|---|---|---|
| NFR-01A L0 发布门禁 | 六项 L0-* 全 PASS；含组件的 prod 制品退出 1 | §4 L0 六行、`L0 negative selftest`、§5.7 | **通过** |
| NFR-01B L2 误发布兜底 | L2-TPS-DROP / P99 / CPU / NO-BLOCK / SHADOW-FORCED / RESIDUAL | §4 前六行 | **部分通过**：TPS（有效子集）、CPU、NO-BLOCK、SHADOW、RESIDUAL 通过；P99 首轮 FAIL（D-04） |
| NFR-02 开启态性能与容量 | 按 SQL 类型 / RTT 分层的 p99、TPS、CPU | §5.1–§5.3 | **部分通过**：2 库 × 2 RTT × 4 类 SQL；无并发扫描（Phase C） |
| NFR-03 资源生命周期 | 线程/MBean 回到基线；72h 浸泡 | §5.6；`soak.*` | **部分通过**：10 次循环 + 30s 稳态；72h N/A |
| NFR-04 fail-open | 8 例故障业务成功率 1.0、逃逸异常 0 | §5.4 | **通过**（两库各 8/8） |
| NFR-05 JDBC 语义契约 | 8 项与无 Filter 基线逐项一致 | §5.5 | **通过**（两库各 8/8） |
| NFR-06 并发与热变更 | reload / kill switch / destroy 竞态 | `FI-CONFIG-RELOAD-KEEP-LAST` | **部分通过**：仅 reload 保留旧配置；并发与 kill switch 属 Phase C |
| NFR-07 安全 | 字面量泄漏 / CRLF / JMX / CVE / 病态 SQL | `security.*` | **N/A**（Phase C）；因此试用限非生产数据（§1） |
| NFR-08 兼容性 | 版本矩阵 + K8s | §2.1 环境 | **部分**：MySQL 8.4 / PG 16 / Druid 1.2.28 / JDK 17；K8s、JDK 8 运行期未测 |
| NFR-09 可观测性、止血与灰度 | KS-FILE / KS-API / KS-DESTROY / KS-CONFIG-CORRUPT | `KS-*` | **N/A**（Phase C）；生产灰度因此不开放 |

> 状态口径：**通过** = 本报告证据足以判定预算达成；**部分通过** = 已测部分达成、
> 未测部分明确列出；**N/A** = 本轮未执行，不能读作通过。
> `nfr-budgets.yaml` 的 `conclusion_levels.trial_ready` 还要求「24h 浸泡无泄漏」与
> NFR-09 全部通过；这两项未执行（24h 窗口尚无独立预算 ID，见 D-05），因此本报告
> **不宣称**达到 `trial_ready` 级别，只给出限定在 L0 + 研发态的范围性建议（§1）。

---

## 4. 预算判定

> 每行引用 `nfr-budgets.yaml` 的 ID；结论只取 PASS / FAIL / N/A。
> 数字全部来自 `summary.json`，不得手算后写入。

| 预算 ID | 指标 | 预算 | 实测 | 判定 | 证据文件 |
|---|---|---|---|---|---|
| L2-TPS-DROP | 饱和吞吐降幅（有效条件 × 3 轮中位数的最差值） | 硬限 ≤ 5%（目标 ≤ 2%） | 有效条件 2/4：mysql-rtt2 **0.66%**、pg-rtt2 **0.71%**；rtt0 两组基线漂移 18.80%/13.06% > 5%，按 `invalid_if` 作废 | **PASS（仅有效子集 2/4）**；按「4 条件全部达标」口径则**整体未达成**，0-RTT **INCONCLUSIVE** | `saturation-*.json` |
| L2-P99-DELTA | 开环 p99 增量（overall + 4 类 SQL，取最差中位数） | ≤ 2ms | 首轮 overall 最差 **+13,248µs**、分层最差 **+22,384µs**（pg-rtt2 update）；复测 overall **+120µs**、分层最差 **+444µs**（`update` 的轮差中位数 −1,136µs） | **FAIL（首轮预登记判定）**；高度疑似宿主 I/O，未关闭，见 D-04 | `latency-*.json` |
| L2-CPU-DELTA | 同速率进程 CPU 使用率增量（**仅开环组**） | ≤ 5 个百分点 | 首轮最差 **+1.32 个百分点**（pg-rtt2） | **PASS** | `latency-*.json` |
| L2-NO-BLOCK | 全轮被审计器阻断的语句数 | 0 | 1,057,047 条 L2 语句全量审计，**0 阻断、0 内部异常** | **PASS** | `latency-*.json`, `saturation-*.json` |
| L2-SHADOW-FORCED | `env=prod`（未显式 `shadow=false`）下 error 级违规只记录不阻断 | true | 两库 FI-SHADOW-FORCED 均通过（shadow+1、blocked 0）；显式 `shadow=false` 由代码 fail-fast，不在本用例内 | **PASS** | `fault-*.json` |
| L2-RESIDUAL-RESOURCES | 线程/MBean 残值、配置检查周期 | 1 线程 / 3 MBean / 30s | 稳态峰值 **1 线程 / 3 MBean**；销毁后 0/0；destroy 实测 0ms（毫秒计时分辨率下限，实际 <1ms）；周期为代码常量 30s（**未做运行时计时**） | **部分通过**：线程/MBean PASS；30s 周期 **N/A** | `lifecycle-*.json` + 代码常量 |
| L0-DEP-TREE | prod 依赖树无组件 | 0 匹配 | PASS（0 命中） | **PASS** | `l0/l0-result.json` |
| L0-ARTIFACT | 制品无组件字节码 | 0 匹配 | PASS（扫描 1 个制品，0 命中） | **PASS** | `l0/l0-result.json` |
| L0-FILTERS | 生效 filters 不含 whaleAudit | 不含 | PASS | **PASS** | `l0/l0-result.json` |
| L0-STARTUP-LOG | 启动日志无初始化痕迹 | 0 命中 | PASS | **PASS** | `l0/l0-result.json` |
| L0-RUNTIME | 无线程/MBean 残值 | 0 / 0 | PASS（无线程名/栈帧/MBean 命中） | **PASS** | `l0/l0-result.json` |
| L0-SBOM | prod 与 dev 组件集合不同 | prod 无 / dev 有 | PASS | **PASS** | `l0/sbom*.json` |
| L0 negative selftest | 含组件的 prod 制品必须被拒 | 退出码 1 | 退出 1，六项检查全部 FAIL（6/6 拒绝） | **PASS** | `l0/l0-negative-result.json` |
| A-BLOCK-WORKS | `env=dev + shadow=false + error` 时违规抛异常 | true | 两库均抛 `SQLException`，合规 SQL 不受影响 | **PASS** | `fault-*.json` |
| fault_injection | 8 例故障下业务成功率 1.0、逃逸异常 0 | 1.0 / 0 | 两库各 8/8 通过 | **PASS** | `fault-*.json` |
| KS-FILE / KS-API / KS-DESTROY / KS-CONFIG-CORRUPT | 止血通道 | 见预算 | 未在本战役执行 | N/A | Phase C |
| soak.* | 72h 浸泡 | 见预算 | 未在本战役执行 | N/A | Phase C |
| security.* | 安全预算 | 见预算 | 未在本战役执行 | N/A | Phase C |

> **判定语义**：PASS 只对「有效数据范围」成立；作废条件与未执行项都不得读作通过。
> - L2-TPS-DROP 的 PASS 只覆盖 2 个 2ms RTT 条件；0-RTT 两个条件因基线漂移超
>   `invalid_if` 没有有效数据，标 **INCONCLUSIVE**。若要求「4 条件全部达标才算通过」，
>   本预算应视为**未整体达成**；报告不把有效子集的结果外推到 0-RTT。
> - L2-CPU-DELTA 的「同吞吐」前提只对开环同速率组成立；饱和组的 CPU 差值（如 pg-rtt2
>   +5.42pp）不是该预算的判据，不能拿它反证 PASS 或 FAIL。
> - L2-RESIDUAL-RESOURCES 的 30s 一项只做了代码常量核验，没有运行时计时，因此该子项判
>   **N/A**，整行只按线程/MBean 两项给「部分通过」；目标环境应补一次 reload 周期实测。
> - §5.1 的负增量均落在该配置自身的 A/A 轮间极差（噪声带）内，不得读作「审计加速」；
>   同理，postgresql-rtt0 的 baseline p99 漂移 172% 是数据质量披露，不是组件效应。
> - D-03 已把「≤5%」的适用范围收窄到 RTT ≥0.5ms；本表的 PASS 不覆盖更低 RTT。

---

## 5. 分层数据

### 5.1 按 SQL 类型（开环 200 ops/s，首轮 3 轮中位数）

| 条件 | SQL 类型 | baseline p50 / p99 (µs) | L2 p50 / p99 (µs) | p99 增量（配对中位数） |
|---|---|---|---|---|
| mysql-rtt0 | point | 1109 / 2255 | 1062 / 2157 | −98 |
| mysql-rtt0 | join | 1145 / 2335 | 1103 / 2183 | −152 |
| mysql-rtt0 | range | 1197 / 2297 | 1150 / 2241 | −56 |
| mysql-rtt0 | update | 7371 / 14815 | 7379 / 13959 | −856 |
| mysql-rtt2 | point | 3641 / 5043 | 3617 / 4963 | −148 |
| mysql-rtt2 | join | 3673 / 4975 | 3655 / 4999 | −208 |
| mysql-rtt2 | range | 3715 / 5115 | 3683 / 5163 | +48 |
| mysql-rtt2 | update | 9879 / 23727 | 9927 / 15863 | −7824 |
| postgresql-rtt0 | point | 1013 / 2603 | 1244 / 2945 | +34 |
| postgresql-rtt0 | join | 1215 / 2869 | 1528 / 3067 | −12 |
| postgresql-rtt0 | range | 1715 / 3289 | 1900 / 3291 | +2 |
| postgresql-rtt0 | update | 3531 / 7579 | 4175 / 11079 | −356 |
| postgresql-rtt2 | point | 3759 / 5711 | 3821 / 5803 | +484 |
| postgresql-rtt2 | join | 3901 / 5839 | 3977 / 5819 | −20 |
| postgresql-rtt2 | range | 4307 / 5995 | 4443 / 6447 | +452 |
| postgresql-rtt2 | update | 6523 / 10015 | 6703 / 31711 | **+22,384** |

> PG 各分层的 p50 在 L2 侧比 baseline 高约 0.1–0.4ms（`postgresql-rtt0` 最明显）。
> 同配置的 A/A 轮间 p50 漂移也有同量级（例如 PG rtt0 baseline 的 point p50 在三轮内
> 从 925 漂到 1378µs），且饱和组实测 CPU 增量只有 +19–31µs/句，无法解释数百微秒；
> 因此这里只把 p50 作为观测值披露，判定仍以 p99 与 A/A 噪声带为准。
>
> 表中出现多个 **负增量**（如 mysql-rtt2 update −7,824µs）不代表审计加速：这些值全部
> 落在同配置的基线轮间极差内（该格极差 13,416µs），属于环境噪声；判定不看单个负数，
> 只看 |增量| 是否超出噪声带（§5.2 的 pg-rtt2 `update` 是唯一超带项）。

### 5.2 按 RTT 与数据库

| 条件 | baseline p99 (µs) | L2 p99 (µs) | 增量 (µs) | 基线 p99 漂移 | 有效 |
|---|---|---|---|---|---|
| mysql-rtt0 | 11887 | 11935 | −120 | 5.72% | 是 |
| mysql-rtt2 | 14895 | 14255 | −472 | 12.84% | 是 |
| postgresql-rtt0 | 6095 | 7115 | −104 | 172.01% | 是（吞吐漂移合格） |
| postgresql-rtt2（首轮） | 8679 | 21407 | **+13,248** | 7.37% | 是 |
| postgresql-rtt2（复测 r4–r6） | 10879 | 10999 | +120 | 122.7% | 仅作可复现性披露 |

**pg-rtt2 的异常特征（高度疑似宿主 I/O，尚未在受控环境隔离验证）**：

1. 首轮 elevation 只出现在 `update`（p90 12.7/13.4ms vs baseline 7.6/8.0ms），
   point/join/range 的 p90 正常 → 是写路径的 fsync/WAL 停顿，不是逐语句审计开销。
2. 复测 r4–r6 的 L2 为 11.0–11.0ms，baseline 为 10.7–10.9ms，增量 +120µs；
   同批复测的 **baseline r4 自身**出现 update p99 31,343µs 的同类尖峰。
3. 另一条 baseline 也出现过同现象：`postgresql-rtt0-baseline-r1` 的 update p99
   24,751µs（同条件其余两轮 6,391/7,579µs）。
4. 审计在 L2 下不借连接、不发 EXPLAIN（`explain.enabled=false`），无法在 DB 侧产生写停顿。

按预登记规则仍记 **FAIL**：数据集只有 3 轮时，A/A 噪声带（1,320µs）无法覆盖这种
偶发停顿；规则不允许用「事后解释」改写首轮判定。上述四点只能支持「**高度疑似**宿主 I/O」，
不是已证实的归因；关闭条件是在目标 Linux/K8s 上用更长轮次或业务高峰窗口复测，
且 baseline 不再出现同量级尖峰（D-04）。在关闭前，本条不得表述为「L2 性能已可接受」。

### 5.3 饱和吞吐

| 条件 | baseline (ops/s) | L2 (ops/s) | TPS 降幅 | CPU 增量 | 基线漂移 | 有效 |
|---|---|---|---|---|---|---|
| mysql-rtt0 | 1964.3 | 1897.9 | 9.66% | +2.35 pp | 18.80% | **否** |
| mysql-rtt2 | 1257.2 | 1229.0 | **0.66%** | +2.01 pp | 3.00% | 是 |
| postgresql-rtt0 | 4732.6 | 4641.7 | 1.92% | +11.39 pp | 13.06% | **否** |
| postgresql-rtt2 | 2051.0 | 2042.1 | **0.71%** | +5.42 pp | 2.29% | 是 |

> 0-RTT 两组不可用的原因不是 L2 变慢，而是**基线自身在同一窗口内摆动**：
> mysql-rtt0 的三轮 baseline 为 2277.2 → 1964.3 → 1907.9 ops/s（漂移 18.80%），
> pg-rtt0 的 L2 在第 3 轮反而比 baseline 快 13.93%。同机同核的 WSL2 饱和压测
> 无法把 DB 与客户端 CPU 隔离开，0-RTT 组只作观察值，不进入判定。

### 5.4 fail-open 故障矩阵（真库）

8 例全部在真实 MySQL/PostgreSQL 上执行，逐例断言「业务不被审计打断」：生产态阻断被强制
（FI-SHADOW-FORCED）、EXPLAIN 队列饱和/方言不支持、外部配置缺失/非法、reload 损坏保留旧配置、
数据库错误原样抛给业务，以及研发态阻断确实生效（A-BLOCK-WORKS）。逐例结果：

| 用例 | 断言 | MySQL | PostgreSQL |
|---|---|---|---|
| FI-SHADOW-FORCED | `env=prod` 下 error 级违规只记录、不阻断 | PASS — 违规被记为 shadow，业务 SQL 正常返回 | PASS — 同左 |
| FI-EXPLAIN-QUEUE | EXPLAIN 队列饱和不阻塞、不影响业务结果 | PASS — 队列满时 submit 仍立即返回 | PASS — 同左 |
| FI-EXPLAIN-DIALECT | 不支持的 EXPLAIN 方言只关闭旁路，不影响主 SQL | PASS — 在 MySQL 上配 `postgresql` 方言，主查询正常 | PASS — 在 PG 上配 `oracle` 方言，主查询正常 |
| FI-CONFIG-MISSING | 外部配置不存在时跳过并继续审计 | PASS — 缺失文件只告警，审计链路正常 | PASS — 同左 |
| FI-CONFIG-INVALID | 配置非法导致 Filter 初始化失败时整体 fail-open | PASS — 配置被拒绝，连接池与业务 SQL 仍可用 | PASS — 同左 |
| FI-CONFIG-RELOAD-KEEP-LAST | 损坏配置 reload 失败时保留旧配置 | PASS — reload 返回 false，旧配置与版本号不变 | PASS — 同左 |
| FI-DB-ERROR | 数据库错误原样抛给业务，不被审计吞掉 | PASS — SQLState `42S02` 正常传播 | PASS — SQLState `42P01` 正常传播 |
| A-BLOCK-WORKS | `env=dev + shadow=false + error` 时违规确实被阻断 | PASS — 违规抛 `SQLException`，合规 SQL 不受影响 | PASS — 同左 |

合计 **16/16 通过**；两库的 `fault-*.json` 中 `summary` 均为「业务成功率 1.0、逃逸异常 0」。
`FI-EXPLAIN-DIALECT` 在 PostgreSQL 上使用 `oracle` 而非 `postgresql`，否则该用例退化为正常配置、
测不到 unsupported 分支（该修正只改基准工程，`whaleaudit-core` 未变，见 §2.3）。

### 5.5 JDBC 语义契约（真库）

同一 SQL 在「无 Filter 基线」与「L2」两个连接上各跑一遍，比对 8 项规范化观测值
（结果集行数与 SHA-256、列元数据、参数个数、更新计数、生成键、批处理计数、回滚、
错误 SQLState/厂商码）。任一项不一致即判契约破坏：

| 检查项 | 观测口径 | MySQL（基线 = L2） | PostgreSQL（基线 = L2） | 一致 |
|---|---|---|---|---|
| queryRows | 行数 + 结果集 SHA-256 | rows=200；sha256=`5e7a71de…40d553` | rows=200；同一 SHA-256 | 是 |
| metadata | 列数 + 列名:类型:精度 | columns=3；`id:BIGINT:0`、`order_no:VARCHAR:0`、`amount:DECIMAL:0` | columns=3；`id:int8:0`、`order_no:varchar:0`、`amount:numeric:0` | 是 |
| parameterCount | 预编译参数个数 | 2 | 2 | 是 |
| updateCount | 单条 UPDATE 影响行数 | 3 | 3 | 是 |
| generatedKeys | 自增/序列回填个数 | 3 | 3 | 是 |
| batchCounts | 批处理语句数 / 已知合计 / 无信息计数 | statements=50；knownSum=0；successNoInfo=50 | statements=50；knownSum=50；successNoInfo=0 | 是 |
| rollback | 回滚前后可见行数 | before=50；after=50 | before=50；after=50 | 是 |
| errorSqlState | 错误 SQLState + 厂商码 | `23000` / `1062` | `23505` / `0` | 是 |

合计 **16/16 一致**（两库各 8 项）。结果集 SHA-256 全文为
`5e7a71dec75ef0ef9d72ed4a99c98a33565c691c4d9bbc81de40815b1840d553`，
两库、基线与 L2 四方相同；`batchCounts` 的差异来自驱动实现（MySQL 不返回批内合计，
PG 返回 50），同一库内基线与 L2 完全相同，因此不构成契约破坏。

### 5.6 资源生命周期

同一 JVM 内 10 次 `init → 查询 → destroy`，随后 30s 稳态观察线程与 MBean 数量；
销毁耗时须 <1s，稳态不得持续增长：

| 库 | 循环 | 线程 before / afterCycles / afterSteady | MBean before / afterCycles / afterSteady | 稳态峰值 线程 / MBean | destroy 最大 / 均值 (ms) | 查询失败 | 四项不变量 |
|---|---|---|---|---|---|---|---|
| mysql | 10 × 30s | 0 / 0 / 0 | 0 / 0 / 0 | 1 / 3 | 0 / 0 | 0 | 全部成立 |
| postgresql | 10 × 30s | 0 / 0 / 0 | 0 / 0 / 0 | 1 / 3 | 0 / 0 | 0 | 全部成立 |

四项不变量为 `threadsReturnToBaseline`、`mbeansReturnToBaseline`、`destroyUnder1s`、
`noThreadGrowthInSteady`，两库均为 true。

稳态峰值 **1 线程 / 3 MBean** 恰好等于 `L2-RESIDUAL-RESOURCES` 的预算上限：这说明组件在
启用期间只有 1 个调度线程与 3 个 MBean 常驻，销毁后全部回到 0，且 30s 观察窗内无增长。
`destroyMillis` 记录为 0ms（低于毫秒计时精度），满足 <1s 的硬限。

### 5.7 按并发度 / 资源时间序列

本战役固定 8 线程、单数据源、无长时间序列（无 72h 浸泡），故模板 §5.2「按并发度」与
§5.3「资源时间序列」在本报告内**不提供数据**，属 Phase C 范围（见 §7）。

---

## 6. 缺陷与异常

| ID | 级别 | 现象 | 证据 | 影响预算 | 状态 | 关联 issue |
|---|---|---|---|---|---|---|
| D-01 | P2（测试工具链，非产品） | 基准工具 `NfrStats` 的 `HdrHistogram` 不是线程安全：8 个压测线程并发记录并触发自动扩容时抛 `ArrayIndexOutOfBoundsException`，中断第 48 轮（12:45:31 UTC），此前样本也存在静默丢失风险 | [`attempt1-harness-crash/campaign.log`](../data/phase-b/2026-11-02/attempt1-harness-crash/campaign.log) 调用栈；修复：`record()` 串行化 + 显式 1µs–1h 量程 + 新增 `histogramCount` 断言 | 影响首轮数据可信度（不影响产品） | **已修复并全量重采集**；`summary.json.artifacts.consistent=true` | [#62](https://github.com/boyingliu01/whale-sql-audit/issues/62)（已修复，无独立工作项） |
| D-02 | P2（文档口径） | 报告初稿把构建 JDK 写为 Corretto 8；实际 `--release 8` 需要 JDK 9+，构建必须用 JDK 17（产物仍为 major 52） | 用 JDK 8 构建复现 `无效的标记: --release` | 无（仅口径） | 已修正 §2.1 | — |
| D-03 | P0（承诺口径，非产品缺陷） | 「L2 固定开销约 2.1µs/句、5% 盈亏平衡 RTT≈0.04ms」来自 Phase A 的 JMH 值：H2 上单条极简 `SELECT`，只覆盖解析与规则判定。Phase B 在真库上用「同速率 CPU 差值 ÷ 语句数」反推，固定成本为 **+19–31µs/句**（开环 +33–76µs，含一次性初始化摊薄）；按 25µs 中值换算，5% 盈亏平衡 RTT 约 **0.4–0.6ms** | §3.4 第 4 条；`saturation-*.json` 的 `cpu.avgCoresUsed` 与 `completed`；`latency-*.json` | L2-CPU-DELTA 仍 PASS（最差 +1.32pp）；但已发布的「≤5%」表述对 RTT <0.5ms 失效，属已批准承诺的范围失效 | 已在本报告与 Phase A 勘误中收窄口径；决策卡 **v0.3**（`docs/nfr/生产接入决策卡-v0.3.md`）同步；**关闭动作**：对外材料统一改为 RTT ≥0.5ms 的限定表述 | [#52](https://github.com/boyingliu01/whale-sql-audit/issues/52) |
| D-04 | P1（预算未达成） | 开环 p99 首轮预登记判定超硬限：pg-rtt2 overall +13,248µs、`update` 分层 +22,384µs（L2 31.7ms vs 基线 10.0ms）。复测 3 轮 overall +120µs、分层最差 +444µs（`update` 轮差中位数 −1,136µs），且基线自身在复测窗口出现 31.3ms 的同量级 `update` 尖峰；同期 `point/join/range` 无异常，审计在 L2 下不借连接、不发 EXPLAIN，无法在 DB 侧制造写停顿 | §5.2；`latency-postgresql-rtt2-*.json`、`latency-postgresql-rtt2-retest-*.json` | **L2-P99-DELTA 判 FAIL**（首轮，规则不允许事后解释改写） | **高度疑似**宿主 I/O（WSL2 共享磁盘，`update` 受 fsync 主导），**未关闭**；**关闭判据见 §7-14** | [#51](https://github.com/boyingliu01/whale-sql-audit/issues/51) |
| D-05 | P2（预算文档缺口） | `conclusion_levels.trial_ready` 要求「24h 浸泡无泄漏」，但 `soak` 块只定义了 72h 窗口（`soak.duration_hours=72`），没有独立的 24h 指标 ID 与判定口径 | `nfr-budgets.yaml` 的 `soak` 与 `conclusion_levels` 段 | 无（该项本轮未执行，不被读作通过）；Phase C 执行前需补定义 | **未关闭**；Phase C 开始前在预算中补 `trial_soak`（24h 窗口、复用 SOAK-* 指标）并登记 changelog | [#53](https://github.com/boyingliu01/whale-sql-audit/issues/53) |

**分级口径**：

- P0：可能影响业务正确性/可用性，或使已批准承诺（L0 不含组件、L2 不阻断、≤5%）失效。
- P1：预算未达成，或存在明确的生产风险但无即时业务影响。
- P2：体验/可观测性/文档问题。

**D-03 为什么定 P0**：它不是产品缺陷，但让已对外发布的「≤5%」表述在 RTT <0.5ms 时失效，
按上面的 P0 定义属于「已批准承诺失效」。它**不阻断 L0 试用**：试用路径的发布制品不含组件，
不依赖 L2 的 5% 承诺；但它阻断「拿 5% 承诺去覆盖任意 RTT 环境」的用法。
D-04 定 P1 是因为它只影响 L2 性能预算的判定，不影响 L0 与不阻断承诺。

---

## 7. 已知边界与风险

1. **环境**：WSL2 共享核、无容器 CPU limit、无 CFS 节流；`avgCoresUsed` 与绝对延迟只能作
   量级参考。目标 K8s 的 CFS 节流（R07/R14）未验证。
2. **版本矩阵**：只测 MySQL 8.4.13 与 PostgreSQL 16.15。MySQL 8.0、PG 13/14/15、
   国产/云托管变体未测（R15）；Druid 仅测 1.2.28（R17 的「低于下限」场景仍只告警不阻断）。
3. **JDK**：运行期只测 JDK 17。字节码目标是 8，JDK 8 运行期由既有 1612 例测试在
   Corretto 8 上覆盖，但**没有 JDK 8 的运行时性能数据**。§1「结论适用范围」中的
   「JDK 8 字节码」只表示兼容性目标，**不表示 JDK 8 运行性能已验证**；试用方若用 JDK 8
   运行，须把 Phase C 的 JDK 8 性能冒烟作为前置条件。
4. **部署形态**：单进程、单数据源、无 Spring 上下文、无服务注册；多数据源 dsId 冲突
   （R13）、热重载类加载器残留（R05）未在本战役验证。
5. **未执行项（Phase C）**：24h/72h 浸泡（`conclusion_levels.trial_ready` 与 `soak.*`
   的前置；其中 24h 窗口尚无独立预算 ID，见 D-05，Phase C 前补齐）、并发扫描（1/8/32/64/128 线程）、
   安全预算（字面量泄漏/CRLF/JMX/CVE/病态 SQL）、目标 K8s 兼容性、EXPLAIN 池占用比、
   止血演练（KS-FILE/KS-API/KS-DESTROY/KS-CONFIG-CORRUPT）、生产 shadow 试点。
   未执行项一律不得读作通过。
6. **结论不外推**：本报告不能替代生产流量，也不能用于「生产真实阻断」决策
   （C 状态不在本轮范围，代码在**显式** `env=prod + shadow=false` 时 fail-fast）。
7. **开放风险**：沿用 [00-总纲与风险登记册.md](../00-总纲与风险登记册.md) 的 R01–R17；
   本战役关闭/降级情况见该文档第 5 节 R 状态更新。
8. **宿主机 I/O 干扰**：WSL2 与宿主共享磁盘，`update` 是 fsync 主导的操作，尾延迟对宿主
   I/O 很敏感。首轮采集窗口内曾出现跨数据库、跨条件的同向抬升（含纯 baseline 组），
   其量级接近或超过 L2 预算；最终判定数据集为修复统计器后重采，异常条件另列复测窗口。
   本报告 p99 首轮 FAIL（D-04）**高度疑似**由此类停顿造成（未做受控隔离验证），
   不能读作组件缺陷，也不能读作「已通过」。
   这说明「单机单时段」不足以单独给 p99 结论，目标环境需要在业务高峰复测。
9. **压测工具自身缺陷**：D-01 表明基准工具也会引入系统误差；本报告在 `summary.json`
   中强制校验 `histogramCount == completed` 与全量制品 SHA 一致，任何一项不成立即判无效。
10. **安全预算未执行**：L2 审计可能记录 SQL 字面量，本报告未评估泄漏面。因此研发态试用
    必须限制在**非生产库、非生产数据**，不得把试用结论外推到敏感生产库（Phase C 关闭前）。
11. **L0 制品可追溯性**：L0 验证的是样本接入工程的两套构建（prod `eea412f9…` /
    dev `e941e03d…`），不是某个具体业务应用的发布包；业务应用须自行跑一次门禁，
    才算完成自身流水线的接入验证。
12. **时间线以 UTC 为准**：首轮（作废）11:45–12:45 UTC、有效跑批 13:05–14:41 UTC、
    复测 14:45–14:55 UTC、L0 14:59 UTC、功能证据 15:00–15:01 UTC；文中出现 CST
    的地方均已标注时区，不混用。
13. **试用期回滚路径**：见决策卡 §7。研发态最常用的是外部配置
    `whale.audit.shadow=true` 或 `whale.audit.enabled=false`，**设计目标 ≤30s 生效，
    但本战役未实测**，因此不把它当作已验证的回滚承诺；研发态 L2 shadow 的冒烟判据见 §7-14。
    另一条退路是从构建 profile 移除组件；热关闭演练（Phase C / NFR-09）仍未执行。
14. **D-04 关闭判据与 Phase C 准入映射**（避免「未执行」变成无限期口头条件）：

    **D-04 关闭判据（须全部满足，写入目标环境复测报告并签署）**：
    ① 目标 Linux/K8s，业务高峰窗口，≥3 个有效轮次；
    ② 每轮 baseline 吞吐漂移 ≤5%（`L2-TPS-DROP.invalid_if`），并给出该配置的 A/A 噪声带；
    ③ overall 与 4 类 SQL 的 p99 增量均 ≤2ms（按预登记首轮判定，不以复测覆盖首轮）；
    ④ 基线自身无同量级尖峰；出现即记为环境无效轮并重测。

    | Phase C / 未执行项 | 关闭条件 | 阻断的层级 |
    |---|---|---|
    | 开关生效冒烟（`shadow=true` / `enabled=false`） | 在**实际运行该 trial 的机器/集群**（研发机、WSL2 或目标 Linux/K8s）修改外部配置，观测开关在 ≤30s 内生效（shadow 计数增加，或 `enabled=false` 后无新增审计记录），记录起止时间；失败则停止 trial | 研发态 L2 shadow 试用 |
    | KS-FILE / KS-API / KS-DESTROY / KS-CONFIG-CORRUPT | 四项演练通过，≤30s 生效有运行时计时 | shadow 灰度 |
    | 24h 浸泡 | 先补 `trial_soak` 定义（D-05），再满足 0 泄漏 | `trial_ready`；不阻断 L0 试用 |
    | 72h 浸泡 | `SOAK-*` 全部通过 | shadow 灰度 |
    | 安全预算 | `security.*` 全部通过 + 风险接受记录 | shadow 灰度 |
    | 并发扫描（1/8/32/64/128） | 无阻断、无泄漏、无内部异常 | shadow 灰度 |
    | 目标 K8s / CFS 节流 | 兼容性矩阵通过 + 节流下 p99 复测 | shadow 灰度 |
    | JDK 8 运行性能 | 冒烟基准通过 | JDK 8 运行试用 |
    | D-04 目标环境 p99 | 上述四条关闭判据 | shadow 灰度 |

    **治理字段**：每行的「风险接受人 / 复核责任人 / 关闭时限」由批准人指定并登记到项目
    issue；**「开关生效冒烟」一行在该 trial 启动前指定，其余 Phase C 行在 Phase C 启动前
    指定**；未指定时该项视为未关闭。同一治理要求也适用于 D-03 关闭动作、D-04 复测、
    D-05 预算补齐与 §9 签署前关闭项。低 RTT（<0.5ms）环境若开启 L2，须单独做风险接受，
    **不得以 ≤5% 预算验收**。

    > L0 试用**不被**上表阻断；它的唯一未验证前提是接入方流水线实际接入门禁（§1）。

---

## 8. 复现步骤

```bash
# 0. 前置：Docker + WSL2；MySQL 8.4.13 / PostgreSQL 16.15 容器（bench/bench/bench）。
#    本报告运行镜像 eclipse-temurin:17-jre digest sha256:4faa9eaf440514dd4f7ef71fecb92526e13679aea039bed5d2fc98e885c60dee；
#    复现时请固定 digest，不要用浮动 tag。
# 1. 构建（含基准工程；Maven 需在 JDK 17 上运行，产物按 --release 8 编译）
#    构建后把 jar 复制到 data/phase-b/<date>/artifacts/ 留档，避免被下一次构建覆盖。
JAVA_HOME=<jdk17> mvn -B -ntp -pl whaleaudit-bench -am -DskipTests package

# 2. 开环延迟 + 饱和吞吐 + A 模式（各 3 轮，每轮顺序按种子打乱）
bash docs/nfr/data/phase-b/2026-11-02/run-campaign.sh

# 3. 异常条件复测（仅当首轮判定触发硬限时执行；脚本预登记）
#    本报告实际执行的是：
bash docs/nfr/data/phase-b/2026-11-02/run-retest.sh postgresql 2

# 4. fail-open / JDBC 契约 / 生命周期
bash docs/nfr/data/phase-b/2026-11-02/run-checks.sh

# 5. L0 真实门禁（需要本地 m2 有 whaleaudit-core:0.8.2）
mvn -B -ntp -pl whaleaudit-core -am -DskipTests install
bash scripts/release-gate/fixtures/run-real-gate.sh

# 6. 聚合（生成 summary.json / summary.md；需要 Python 3.12+）
py -3 docs/nfr/data/phase-b/2026-11-02/analyze-phase-b.py
```

预期耗时：约 150 分钟；所需资源：8 核 / 16GB / 20GB 磁盘。
`py -3` 是 Windows 下的启动器写法；Linux 用 `python3.12`，两者解析结果一致。

---

## 9. 签署

| 角色 | 姓名 | 结论 | 日期 |
|---|---|---|---|
| 执行人 | | | |
| 复核人（Delphi 三专家，external 通道） | | | |
| 批准人 | | | |

> 未签署的报告不得用于对外承诺；「有条件通过」必须在第 7 节列出条件与关闭时限。
> 签署流程：执行人 → Delphi 三专家复核 → 批准人；签署前本报告只用于内部评审，
> 不得对外引用，也不得把 §4 的 PASS 当作已批准的对外承诺。
>
> 评审记录：Delphi 三专家（external 通道，三席模型互异）Round 5 全票 APPROVED
> （3/3，consensus 1.0；Round 1–4 的修订过程与逐轮意见见
> `data/phase-b/2026-11-02/review/`）。Round 5 通过时的正文快照：
> `review/approved-report-round5.md`（SHA-256 `6b84cad7…b4979`）；
> 之后仅改本状态行与本节评审记录，未改判定与数据。
> 评审通过不等于已签署——签名、批准人与日期仍待填写。
