# Phase C 本地六项测试报告评审包（Round 1）

## 评审对象
- 主文档：docs/nfr/reports/Phase-C-本地六项安全与容量-2026-11-03.md（全文见下）
- 机器可复算汇总：docs/nfr/data/phase-c/2026-11-03/summary.json（全文见下）
- 原始证据：docs/nfr/data/phase-c/2026-11-03/ 下 10 个探针 JSON，同一制品 SHA-256 `36c874e82eae82fc7376fb2a4a287d8fcc20f015d585ccf99e8c6a69464baf5a`
- 预算口径：docs/nfr/nfr-budgets.yaml v0.7（本次未附全文，报告已引用其判据）

## 背景与边界
whaleAudit 是 Druid Filter 形态的 SQL 审计组件，编译进生产包但发布态默认关闭；研发/测试态可显式开启阻断。Phase C 在真实 MySQL 8.4.13 / PostgreSQL 16.15 上执行本地六项：安全日志、病态 SQL、多数据源隔离、EXPLAIN 池占用、高基数缓存、依赖 CVE。结论只用于「研发/测试试用」，不用于生产放量。已知 D-07（超长 OR 链触发审计解析 StackOverflowError，fail-open 保住业务但审计盲区）未关闭。

## 请重点核验
1. 报告中的数字是否与 summary.json 及原始证据自洽，是否存在无法由数据支撑的结论。
2. 预算判定是否越权：SEC-DOS 仅判 bounded 且审计内部异常非 0，R14 不得关闭；SEC-CVE 仅覆盖运行时依赖，R15 不得关闭。
3. 结论是否过度承诺，是否明确 L0/研发测试试用边界。
4. 证据可复现性：同一制品 SHA、commit、JDK/DB 版本、重跑步骤是否足以复算。
5. 缺口与风险是否如实声明（72h 浸泡、并发、K8s、止血演练、p99 未做）。

## 输出要求
严格按系统提示的 JSON schema 返回 verdict / confidence / summary / critical_issues / major_concerns / minor_concerns。

---

## 附一：Phase C 报告全文

# NFR 战役报告：Phase C 本地六项（安全、DoS、多数据源、EXPLAIN 池、高基数缓存、CVE）

> 状态：待评审（未经 Delphi 复核，未签署）｜ 版本：v0.1 ｜ 日期：2026-11-03
> 预算来源：[../nfr-budgets.yaml](../nfr-budgets.yaml)（引用预算 ID，不重复阈值）
> 原始数据：[../data/phase-c/2026-11-03/](../data/phase-c/2026-11-03/)（本报告数字均可由此复算）
> 汇总（自动生成）：[summary.json](../data/phase-c/2026-11-03/summary.json) / [summary.md](../data/phase-c/2026-11-03/summary.md)
> 复算脚本：[analyze-phase-c.py](../data/phase-c/2026-11-03/analyze-phase-c.py)；
> 可复现性测试：[analyze-phase-c_test.py](../data/phase-c/2026-11-03/analyze-phase-c_test.py)

---

## 1. 结论摘要

| 项 | 内容 |
|---|---|
| 一句话结论 | 本地六项 **32/32 用例通过**：安全 12/12、DoS 8/8、多数据源 8/8、EXPLAIN 池 2/2、高基数缓存 2/2；运行时依赖扫描在修复后为 0 条漏洞。**但 DoS 探针发现一个真实产品缺陷**：269KB 的超长 `OR` 链会让审计解析抛 `StackOverflowError`，靠 fail-open 保住业务，R14 不能关闭。 |
| 是否可以支撑「内部试用」 | **不改变 Phase B 的结论**：仍限 **L0 试用 + 研发态 shadow**。本报告补齐的是安全日志与容量边界的本地证据，**不包含**生产灰度所需的止血演练、24h/72h 浸泡、目标 K8s 与 p99 复测。 |
| 是否可以支撑「生产灰度（shadow）」 | **仍不可以**：NFR-09 止血演练、浸泡、目标环境兼容性与 D-04（p99）均未闭环；本报告只关闭其中的安全与容量子项。 |
| 本批修复的产品问题 | **D-06（P1，已修复）**：解析失败日志的 `sample` 原样打印 SQL 并带原始 `\r`；违规日志的指纹/表名/归因未压平控制字符，可被 CRLF 伪造日志行。已实现样本脱敏与统一压平，并补 6 个单测。 |
| 本批发现、未关闭的产品问题 | **D-07（P1）**：`SEC-DOS/long-or` 在 20,000 个 `OR` 项（268,931 字节）下，审计解析每次执行都抛 `StackOverflowError`；fail-open 使业务 SQL 正常返回（增量 +9.7～+22.7ms），但审计覆盖丢失且每次告警，**无显式长度/深度上限**。 |
| 结论适用范围 | whaleaudit-core **0.8.3.0 + 本批未发布修复**（commit `17eb376` + 工作区改动）；Druid 1.2.28；MySQL 8.4.13 / PostgreSQL 16.15；客户端 JDK 21（编译目标 8）；Windows 11 宿主机 + WSL2 Docker 数据库；8 线程；单机 **Reference Environment** |
| 明确不适用 | 并发扫描（1/8/32/64/128 线程，R03）、72h 浸泡、K8s/CFS、JDK 8 运行期、生产日志管道、全量 SBOM/Trivy、p99（D-04） |

> 结论只能引用第 4 节的判定表；本节不引入新数字。
> 本报告的「通过」只表示**本地探针**在所述环境下通过，不表示生产环境已验收。

---

## 2. 测试对象与环境指纹

### 2.1 被测制品

| 项 | 值 |
|---|---|
| commit | `17eb37636ca8ebcce5bbdff12d19a81b217fbc15`（HEAD，未提交本批修复） |
| 工作区是否干净 | **否**（`gitDirty=true`）；脏文件见 §2.3 |
| 制品 | `whaleaudit-bench.jar`（shaded，内含 `whaleaudit-core`） |
| 制品 SHA-256 | `36c874e82eae82fc7376fb2a4a287d8fcc20f015d585ccf99e8c6a69464baf5a`（10 个证据文件全部同源） |
| 构建命令 | `JAVA_HOME=<jdk21> mvn -B -ntp -pl whaleaudit-bench -am -DskipTests package` |
| JDK（构建/运行） | OpenJDK 21.0.12.1，`maven.compiler.release=8`（class 文件 major 52） |
| JVM 参数 | 未显式设置（结果文件的 `jvmArgs` 为空串） |
| Druid | 1.2.28 |
| 数据库 | MySQL 8.4.13（`127.0.0.1:3308`）、PostgreSQL 16.15（`127.0.0.1:5438`），均为 WSL2 Docker 容器 |
| 客户端 OS | Windows 11 10.0 amd64，12 逻辑处理器，堆上限约 5.92 GiB |
| 网络 | 本机回环映射，`injectedRttMs=0.0`（未注入延迟） |

### 2.2 环境口径

| 项 | 值 |
|---|---|
| 环境标签 | **Reference Environment**（Windows 客户端 + WSL2 Docker 数据库，与宿主共享 CPU/磁盘） |
| 与 Phase B 的差异 | Phase B 的性能数据在 WSL2 + JDK 17 容器内采集；本批是功能/上界探针，客户端在 Windows + JDK 21。**因此本报告不提供可与 Phase B 直接相减的延迟数字。** |
| 负载种子 | `20261102`（沿用既有基准的环境字段；本批无 A/B 随机化） |
| 数据库版本来源 | 由 JDBC 元数据读取，写入每个结果文件的 `env.dbVersion` |

### 2.3 工作区脏文件与影响面

跑批时 `git status --porcelain` 非空，包含：

| 路径 | 性质 | 是否影响被测组件 |
|---|---|---|
| `whaleaudit-core/.../ViolationReporter.java` | 本批安全修复（D-06） | **是**（这是本报告要验证的改动） |
| `whaleaudit-bench/.../nfr/**` | Phase C 探针与统计修正 | 否（仅基准工程） |
| `pom.xml` / `whaleaudit-bench/pom.xml` | commons-lang3 3.18.0；logback 改 `compile` scope 以运行期抓日志 | 核心运行时依赖变更，见 §5.6 |
| `e2e-verify/.../e2e-mysql-report.baseline.txt` | 因 D-06 压平指纹而刷新 | 只影响 e2e 基线 |

> 因此本批证据**不能**直接等同于某个已发布 tag 的产物；`VERSION` 仍为 `0.8.3.0`，
> 修复与证据拟随下一版发布。报告在签署前只用于内部评审。

---

## 3. 测试设计与执行

### 3.1 六项与被覆盖风险

| 项 | 覆盖风险 / 预算 | 关键问题 |
|---|---|---|
| 安全日志 | R10 / `SEC-LITERAL-LEAK`、`SEC-CRLF` | 违规与解析失败日志里会不会出现 SQL 字面量、未转义换行、伪造日志行 |
| 病态 SQL | R14 / `SEC-DOS` | 超长/深嵌套/巨大 `IN`/宽列选择下，业务是否被审计拖垮或抛异常 |
| 多数据源 | R01、R13 | 三个数据源是否各自计数、销毁是否隔离、`dsId` 冲突是否告警并降级 |
| EXPLAIN 池 | R07 / `A-EXPLAIN-POOL` | 旁路占用池容量的比例是否 ≤10%，负载停止后是否归零 |
| 高基数缓存 | R04 | 20,000 个不同模板、上限 1,000 时是否按上限淘汰、堆增量是否有界 |
| 依赖 CVE | R15（部分）/ `SEC-CVE` | 运行时依赖是否有可利用的 Critical/High CVE |

### 3.2 执行命令

```bash
JAVA_HOME=<jdk21> mvn -B -ntp -pl whaleaudit-bench -am -DskipTests package
JAR=whaleaudit-bench/target/whaleaudit-bench.jar
D=docs/nfr/data/phase-c/2026-11-03
for db in mysql postgresql; do
  for cmd in security dos multids explain-pool cardinality; do
    java -jar "$JAR" "$cmd" --db=$db --out="$D/$cmd-$db.json"
  done
done
python docs/nfr/data/phase-c/2026-11-03/analyze-phase-c.py
```

每项都为两库各跑一次，共 10 个结果文件；`summary.json` 强制核对 10 个文件的
`artifactSha256` 完全一致（`artifacts.consistent=true`），否则判定作废。

### 3.3 方法学修正（必须显式记录）

本批的证据不是「一次跑完」的：探针本身在过程中被修正，最终 10 个文件均来自
**同一个最终制品** `36c874e8…`。修正项如下（均有代码与单测）：

1. **`A-EXPLAIN-POOL` 的分母**：初版用「峰值活跃连接数」作分母，旁路自身会把分母抬高，
   占比被系统性低估；改为「(峰值活跃 − 业务线程) / 池容量」。
2. **`A-EXPLAIN-POOL` 的采样概率**：初版 3,000 次业务查询只产生约 30 次 EXPLAIN（限流 10/s、
   且同一指纹命中计划缓存），2ms 采样很容易得到 0% 的假象；改为 1,008 种不同 SQL 形状、
   `explain-rate=1000/s`，使旁路在测量窗口内持续占用连接。
3. **`A-EXPLAIN-POOL` 的归零判据**：初版固定等待 800ms，队列未排空时会误判泄漏；
   改为轮询等待（上限 30s）并记录 `idleWaitMillis`。
4. **`SEC-DOS` 的审计内部异常**：初版只看业务是否抛异常，fail-open 会把审计器自身的
   `StackOverflowError` 藏起来；改为在探针内挂 logback appender，逐用例记录
   `auditInternalErrors`。
5. **`MULTIDS/independent-beans` 的计数**：建表等初始化评估会污染计数；改为按数据源取
   `after − before` 的增量。

> 这些修正不改变产品代码（D-06 除外），但会改变探针数值。**本报告只引用最终制品的数字**，
> 修正前的中间结果不参与判定。

---

## 4. 预算判定

> 每行引用 `nfr-budgets.yaml` 的 ID；结论只取 PASS / FAIL。
> 数字全部来自 `summary.json`，不得手算后写入。

| 预算 ID | 指标 | 预算 | 实测 | 判定 | 证据文件 |
|---|---|---|---|---|---|
| SEC-LITERAL-LEAK | 违规/解析失败日志中的 SQL 字面量泄漏 | 0 | 两库各 2 例：违规日志只含指纹；解析失败 `sample` 已把字符串/数字掩码为 `?`，金丝雀字面量 0 命中 | **PASS** | `security-*.json` |
| SEC-CRLF | CRLF / 日志注入 | 0 | 两库各 3 例：违规、解析失败、引号标识符中的 CRLF 均被压平；所有抓取消息 0 个 `\r`/`\n` | **PASS** | `security-*.json` |
| SEC-JMX | JMX 属性不得含原始 SQL/参数值 | 0 | 两库均 3 个 MBean / 31 个属性；金丝雀与原始 SQL 标记 0 命中 | **PASS** | `security-*.json` |
| SEC-DOS | 病态 SQL 导致业务线程 CPU/内存失控 | bounded（qualitative） | 两库各 4 例业务均正常返回；最大耗时增量 **22.70ms**（269KB `OR` 链）；最大堆增量 **370,520B**（1,000 列宽表）；**审计内部异常 12 次**（两库各 6 次，均来自 `long-or`） | **PASS（bounded）**，但见 D-07 | `dos-*.json` |
| SEC-CVE | 可利用的 Critical/High CVE | 0 | 运行时依赖 3 个；修复前 1 条 **MODERATE**（GHSA-j288-q9x7-2f5v / commons-lang3 3.12.0）；升级到 3.18.0 后复扫 **0 条**；Critical/High 0 | **PASS** | `osv-*.json`、`deps-core-runtime.txt` |
| MULTIDS（R01/R13） | 多数据源计数隔离、销毁隔离、`dsId` 冲突降级 | 全部用例通过 | 两库各 4 例：3 个数据源各自计数 `[1,1,1]`；销毁一个不影响其余；重复 `dsId` 告警且 JMX 只保留先注册方；全部销毁后 0 线程 / 0 MBean | **PASS** | `multids-*.json` |
| A-EXPLAIN-POOL | EXPLAIN 旁路占用池容量比例 | ≤10% | 两库均：池容量 16、业务线程 8、峰值活跃 9、旁路占比 **6.25%**；负载停止后空闲连接 0（等待 1155ms / 52ms） | **PASS** | `explain-pool-*.json` |
| R04-CARDINALITY | 高基数 SQL 的缓存淘汰与内存上界 | 按上限淘汰、堆增量有界、内部异常 0 | 两库均：20,000 模板、上限 1,000、淘汰 19,004、内部异常 0；最大堆增量 **1,928,224B**（约 1.84MiB） | **PASS** | `cardinality-*.json` |

**判定语义**：

- `SEC-DOS` 的预算是 `bounded`，不设固定毫秒阈值。因此本行 PASS 的含义是
  「业务未被审计异常打断，且耗时/内存上界已量化」，**不是**「病态 SQL 的开销已被限制到某个数」。
  审计器自身的 12 次 `StackOverflowError` 是独立披露项（D-07），不能被 PASS 掩盖。
- `SEC-CVE` 只对 Critical/High 判 FAIL。修复前的 MODERATE 不构成本预算的 FAIL，
  但报告不把它洗成「从未发现」；修复记录见 §6 D-08。
- `A-EXPLAIN-POOL` 的 6.25% 是「采样到的峰值旁路连接数 / 池容量」，采样间隔 2ms；
  真实瞬时占用可能更高，但不可能超过「单线程旁路 × 1 连接」的结构上限。本报告不把 6.25%
  读成「平均占用」。

---

## 5. 分层数据

### 5.1 安全日志（每库 6 例）

| 用例 | 注入内容 | MySQL | PostgreSQL |
|---|---|---|---|
| SEC-LITERAL-LEAK/violation | `LIKE '%CANARY…'` 等金丝雀字面量 | PASS——日志只有 `fingerprint="SELECT … LIKE ? AND customer_id = ?"` | PASS——同左 |
| SEC-LITERAL-LEAK/parse | 无法解析的 SQL + 字符串/手机号字面量 | PASS——`sample="SELEC '?' FORM nfr_orders WEHRE customer_id = ? (((("` | PASS——同左 |
| SEC-CRLF/violation | 指纹中注入 `\r\n` + 伪造 WARN 行 | PASS——单行 | PASS——单行 |
| SEC-CRLF/parse | `sample` 中注入 CRLF + 伪造行 | PASS——单行，伪造行被压平到样本内 | PASS——同左 |
| SEC-CRLF/identifier | 引号标识符内注入 CRLF + 伪造行 | PASS——``SELECT * FROM `nfr_orders whaleAudit violation …` `` 压成一行 | PASS——`"nfr_orders whaleAudit violation …"` 压成一行 |
| SEC-JMX | 查询包含金丝雀字面量/原始 SQL 标记 | PASS——31 个属性全部为计数/标识，`offenders=[]` | PASS——同左 |

安全修复的行为变化：解析失败日志不再打印原始 SQL，而是打印**保留结构、掩码字面量、
压平控制字符、截断到 200 字符**的样本。这会让排障时看不到参数值（这是有意的），
但保留 `SELEC/FORM/WEHRE` 等形状信息。回归单测覆盖：字面量掩码、CRLF 压平、长 SQL 截断、
违规指纹与归因的 CRLF 压平。

### 5.2 病态 SQL（每库 4 例，5 次取中位数）

| 用例 | SQL 规模 | MySQL 基线 / 审计 (ms) | MySQL 增量 | PG 基线 / 审计 (ms) | PG 增量 | 审计内部异常 |
|---|---|---|---|---|---|---|
| long-or | 268,931B，20,000 个 `OR` | 22.70 / 45.41 | **+22.70ms** | 27.33 / 37.03 | **+9.71ms** | **6 次 / 库（StackOverflowError）** |
| deep-nest | 438B，200 层括号 | 0.52 / 1.01 | +0.49ms | 0.66 / 1.08 | +0.42ms | 0 |
| big-in | 48,933B，10,000 个 `IN` 项 | 14.32 / 14.78 | +0.46ms | 17.73 / 17.40 | −0.33ms | 0 |
| wide-select | 11,924B，1,000 列 | 2.81 / 6.34 | +3.54ms | 2.38 / 7.54 | +5.16ms | 0 |

**D-07 的关键事实**：`long-or` 的审计内部异常不是偶发——两库各 6 次（1 次预热 + 5 次测量），
即**每次执行都抛 `StackOverflowError`**。探针捕获的是 `WhaleAuditFilter` 的 WARN
「审计器内部异常，fail-open 放行」，业务 SQL 本身正常返回。也就是说：

- 业务可用性守住了（fail-open 有效）；
- 审计覆盖丢了（该 SQL 永远不会被规则判定）；
- 每次执行都写一条 WARN，重复病态 SQL 会放大日志量；
- 代码里没有显式的 SQL 长度或嵌套深度上限，失败边界由 JVM 栈决定，跨 JDK/线程栈配置不稳定。

### 5.3 多数据源（每库 4 例）

| 用例 | 断言 | MySQL | PostgreSQL |
|---|---|---|---|
| independent-beans | 3 个数据源各自计数，不串扰 | PASS——`metricsBeans=3`，`evaluationsPerDs=[1,1,1]` | PASS——同左 |
| destroy-isolation | 销毁一个不影响其余 | PASS——被销毁的 MBean 已注销，其余仍在 | PASS——同左 |
| duplicate-id | 重复 `dsId` 后注册失败并告警 | PASS——`conflictWarned=true`，JMX 可见 1 个计数，不合并 | PASS——同左 |
| residual | 全部销毁后无线程/MBean | PASS——`whaleThreads=0`、`metricsBeans=0` | PASS——同左 |

> 边界：只测了单 JVM 内 3 个数据源；未测多副本共享治理状态文件、Spring 上下文销毁顺序、
> 以及 `dsId` 冲突后业务是否仍能完整使用审计（当前证据只证明「降级 + 告警 + 不合并计数」）。

### 5.4 EXPLAIN 旁路连接（每库 1 例）

| 项 | MySQL | PostgreSQL |
|---|---|---|
| 业务线程 | 8 | 8 |
| 池容量 | 16 | 16 |
| 峰值活跃连接 | 9 | 9 |
| 旁路占比 `(9−8)/16` | **6.25%** | **6.25%** |
| 负载停止后空闲连接 | 0（等待 1155ms） | 0（等待 52ms） |
| 业务操作数 / 错误 / 超时 | 3,000 / 0 / false | 3,000 / 0 / false |

> 6.25% 低于 10% 预算。探针让每条语句使用不同列组合/谓词数，避免计划缓存把旁路压成一次
> EXPLAIN；即便如此，2ms 采样仍只能看到「采样瞬间」的占用，不能当作连续占用曲线。

### 5.5 高基数缓存（每库 1 例）

| 项 | MySQL | PostgreSQL |
|---|---|---|
| 不同模板数 | 20,000 | 20,000 |
| 缓存上限 | 1,000 | 1,000 |
| 淘汰次数 | 19,004 | 19,004 |
| 内部异常 | 0 | 0 |
| 堆增量（System.gc 后） | 1,928,224B（≈1.84MiB） | 1,927,688B（≈1.84MiB） |
| 未命中扫描均值 / 命中均值 | 390.5µs / 325.8µs | 375.0µs / 315.2µs |

> 堆增量是用 `System.gc()` 取基线后的**净增量**，只证明「缓存上限把常驻集压住了」，
> 不等于 72h 浸泡下的堆稳定性（未做）。

### 5.6 依赖 CVE（R15 部分）

运行时依赖树（`deps-core-runtime.txt`）只有 3 个坐标：

| 依赖 | 版本 |
|---|---|
| `com.alibaba:druid` | 1.2.28 |
| `org.apache.commons:commons-lang3` | **3.18.0**（本批从 3.12.0 升级） |
| `org.slf4j:slf4j-api` | 1.7.36 |

OSV 批量查询（`osv-core-runtime.json`，升级前）：

- 命中 1 条：`GHSA-j288-q9x7-2f5v` / `CVE-2025-48924`，**MODERATE**，
  commons-lang3 < 3.18.0 的 `ClassUtils.getClass` 可被超长输入触发 `StackOverflowError`；
- 不是 Critical/High，因此 `SEC-CVE` 预算在修复前也未被判 FAIL；仍按「可利用性低但
  修复成本低」处理，升级到 3.18.0。

升级后复扫（`osv-core-runtime-3.18.0.json`）：`{"results":[{},{},{}]}`，0 条漏洞。

> 边界：只扫描了 `whaleaudit-core` 的 **runtime scope** 依赖，未覆盖测试/构建依赖、
> 未使用 Trivy/Grype 扫镜像层、未覆盖接入方自身的传递依赖。R15 不能因本行 PASS 关闭。

---

## 6. 缺陷与异常

| ID | 级别 | 现象 | 证据 | 影响预算 | 状态 |
|---|---|---|---|---|---|
| D-06 | P1（安全，已修复） | 解析失败日志的 `sample` 原样输出 SQL，含字符串/手机号字面量与原始 `\r`；违规日志的指纹/表名/归因未压平控制字符，可通过引号标识符注入伪造日志行 | 修复前 `ViolationReporter.reportParseFailure` 直接打印 `sql`；修复后 `security-*.json` 6/6 ×2 库；6 个回归单测（字面量掩码、CRLF、截断、指纹、归因） | `SEC-LITERAL-LEAK`、`SEC-CRLF` | **已修复**；修复前原始输出未单独留档（见 §7-2） |
| D-07 | P1（产品，未关闭） | 20,000 个 `OR` 项（268,931B）的 SQL 使审计解析每次执行抛 `StackOverflowError`；fail-open 保住业务（增量 +9.7～+22.7ms），但审计盲区 + 每次 WARN，且无显式长度/深度上限 | `dos-*.json` 的 `SEC-DOS/long-or`：`auditInternalErrors=6`（每库）；日志「审计器内部异常，fail-open 放行: java.lang.StackOverflowError」 | `SEC-DOS` 判 PASS（bounded），但 R14 不能关闭 | **未关闭**；建议：解析前按字节/项数做上限（超限直接走「解析失败」耗尽的负缓存），或对内部异常 WARN 做限频；阈值需单独评审，不能由本报告拍定 |
| D-08 | P2（依赖，已修复） | commons-lang3 3.12.0 命中 `GHSA-j288-q9x7-2f5v`（MODERATE），`ClassUtils.getClass` 超长输入可控递归 | `osv-core-runtime.json`（1 条）→ `osv-core-runtime-3.18.0.json`（0 条） | `SEC-CVE` 未 FAIL（非 Critical/High） | **已修复**：`commons-lang3.version=3.18.0` |
| D-09 | P2（基准工具，已修复） | `A-EXPLAIN-POOL` 初版分母用峰值活跃、采样窗口只覆盖一次 EXPLAIN、固定 800ms 归零等待；`MULTIDS` 计数被建表评估污染。会分别造成「占比低估」「0% 假象」「假泄漏」「计数翻倍」 | 本报告 §3.3；最终 `explain-pool-*.json` / `multids-*.json` | 无（不改变产品） | **已修复并重采集**；最终 10 个文件同源 |

**分级口径**（沿用 Phase B）：P0 = 影响业务正确性/可用性或使已批准承诺失效；
P1 = 预算未达成或存在明确生产风险但无即时业务影响；P2 = 体验/可观测性/文档/工具链。

**为什么 D-07 不是 P0**：业务 SQL 每次都正常返回，fail-open 生效；受影响的是审计覆盖率、
日志量与 JVM 栈边界的可预测性。它阻断的是「宣称病态 SQL 已被完整防护」，不阻断
「研发态 shadow 试用」。但若接入方的日志管道按 WARN 计费/告警，重复病态 SQL 会放大成本，
这一点必须在试用前告知。

**D-06 的修复前证据限制**：修复前的失败输出来自本批探针的中间运行，未单独写入
`data/phase-c/`（当时的 JSON 已被最终同源制品覆盖）。可复核的是：`git show 17eb376:whaleaudit-core/
src/main/java/io/github/boyingliu01/whaleaudit/filter/ViolationReporter.java` 中原始的
`reportParseFailure` 直接打印 `sql`；以及本批 6 个回归单测在当前代码上通过。若评审要求
「失败态原始证据」，需在临时构建上回放旧版本，本报告不把后者伪装成已归档。

---

## 7. 已知边界与风险

1. **制品与版本**：证据来自未提交的工作区（`gitDirty=true`），`VERSION` 仍为 0.8.3.0；
   本批修复未发布。报告签署前只能用于内部评审，不能对外引用为「0.8.3.0 已具备该安全能力」。
2. **D-06 失败态未归档**：见 §6；修复后的通过证据与单测已归档。
3. **D-07 未关闭**：`SEC-DOS` 的 PASS 只表示 fail-open 与上界量化成立；
   「病态 SQL 被完整防护」不成立。R14 保持开放，试用方若存在超长动态 `OR`/`IN` 生成器，
   应单独做长度上限或改造 SQL。
4. **单机 Reference**：Windows 客户端 + WSL2 Docker，共享宿主 CPU/磁盘；绝对耗时只作量级参考。
   本报告不提供生产延迟结论，也不能替代 Phase B 的 p99 复测（D-04 仍开放）。
5. **采样口径**：EXPLAIN 池占比是 2ms 采样，6.25% 是观测到的峰值而非平均/连续曲线；
   高基数缓存的堆增量是 `System.gc()` 后的净增量，不等于长跑稳定性。
6. **安全覆盖面**：日志探针覆盖违规、解析失败、引号标识符；JMX 覆盖 3 个 MBean 的 31 个属性。
   未覆盖：下游日志采集/索引系统的转义、审计 `attribution` 的完整注入矩阵（只做了单测）、
   Spring 环境下的日志配置覆盖、以及日志限流的压力场景。
7. **CVE 覆盖面**：只扫 `whaleaudit-core` 的 3 个 runtime 依赖；未扫镜像/构建依赖/接入方传递依赖。
8. **多数据源**：3 个数据源、单 JVM；未测多副本共享状态文件、Spring 上下文销毁顺序、
   `dsId` 冲突后审计是否仍可用（只证明降级与告警）。
9. **并发**：所有探针固定 8 线程（DoS 2 线程），未做 1/8/32/64/128 并发扫描；R03 的
   LRU 竞争未验证。
10. **未执行项**：止血演练（KS-*）、24h/72h 浸泡、目标 K8s/CFS、JDK 8 运行期、生产 shadow 试点。
11. **结论不外推**：本报告的 PASS 不改变 Phase B 的试用边界；生产灰度仍被 NFR-09、浸泡、
    K8s 与 D-04 阻断。
12. **数据纪律**：10 个证据文件必须同一 `artifactSha256`；`summary.json` 的
    `artifacts.consistent` 为 false 时整批作废。`summary.md` 与判定数字由
    `analyze-phase-c.py` 生成，`analyze-phase-c_test.py` 逐字比对归档汇总。

---

## 8. 对风险登记册的影响

| 风险 | 本批后的状态 | 依据 |
|---|---|---|
| R01 多数据源放大 | **本地部分验证**：3 个数据源计数/销毁/冲突降级通过；多副本与容量放大未测 | §5.3 |
| R04 高基数缓存抖动 | **本地验证通过**：20,000 模板、上限 1,000、淘汰 19,004、堆增量约 1.84MiB | §5.5 |
| R07 EXPLAIN 借连接 | **本地验证通过**：旁路峰值 6.25%、负载后归零、0 错误 | §5.4 |
| R10 日志泄漏/CRLF | **本地验证通过（修复后）**：字面量、CRLF、JMX 全部 0 命中；生产日志管道未测 | §5.1 |
| R13 `dsId` 冲突 | **本地部分验证**：后者告警并降级、计数不合并；业务可用性与多副本未测 | §5.3 |
| R14 病态 SQL DoS | **未关闭**：fail-open 有效、上界已量化，但 `long-or` 触发 `StackOverflowError`（D-07），无显式上限 | §5.2 |
| R15 依赖 CVE | **部分验证**：3 个 runtime 依赖 Critical/High 0，MODERATE 1 条已修复；镜像/构建/传递依赖未扫 | §5.6 |

未在本表列出的风险（R02/R03/R05/R06/R08/R09/R11/R12/R16/R17）状态不变，见
[00-总纲与风险登记册](../00-总纲与风险登记册.md)。

---

## 9. 复现步骤

```bash
# 0. 前置：WSL2 + Docker；MySQL 8.4.13:3308 / PostgreSQL 16.15:5438（bench/bench/bench）。
# 1. 构建（JDK 21 运行 Maven，产物按 --release 8 编译）
JAVA_HOME=<jdk21> mvn -B -ntp -pl whaleaudit-bench -am -DskipTests package
sha256sum whaleaudit-bench/target/whaleaudit-bench.jar
#    期望 36c874e82eae82fc7376fb2a4a287d8fcc20f015d585ccf99e8c6a69464baf5a

# 2. 跑 10 个探针（覆盖原文件）
JAR=whaleaudit-bench/target/whaleaudit-bench.jar
D=docs/nfr/data/phase-c/2026-11-03
for db in mysql postgresql; do
  for cmd in security dos multids explain-pool cardinality; do
    java -jar "$JAR" "$cmd" --db=$db --out="$D/$cmd-$db.json"
  done
done

# 3. 重算汇总（必须与归档 summary.json/summary.md 逐字一致，生成时间除外）
python docs/nfr/data/phase-c/2026-11-03/analyze-phase-c.py
python -m pytest docs -q --cov
```

预期耗时：约 1 分钟；所需资源：8 核 / 8GB 可用内存 / 两个数据库容器。
`python` 在 Windows 上可用 Python 3.12（本批实际使用 3.12.10）。

---

## 10. 签署

| 角色 | 姓名 | 结论 | 日期 |
|---|---|---|---|
| 执行人 | | | |
| 复核人（Delphi 三专家，external 通道） | | | |
| 批准人 | | | |

> 本报告尚未经过 Delphi 评审；签署前只能用于内部评审与缺陷闭环，不得对外引用。
> D-07 的处置（是否加上限、阈值多少）必须单独评审并留下决策记录。

---

## 附二：summary.json 全文

```json
{
  "campaign": "phase-c/2026-11-03",
  "generatedAt": "2026-11-03T07:52:57.987310+00:00",
  "artifacts": {
    "sha256": [
      "36c874e82eae82fc7376fb2a4a287d8fcc20f015d585ccf99e8c6a69464baf5a"
    ],
    "consistent": true,
    "evidenceFiles": 10
  },
  "environment": {
    "commit": "17eb37636ca8ebcce5bbdff12d19a81b217fbc15",
    "gitDirty": true,
    "jdkVersion": "21.0.12.1",
    "druidVersion": "1.2.28",
    "os": "Windows 11 10.0 amd64",
    "databases": {
      "mysql": "8.4.13",
      "postgresql": "PostgreSQL 16.15 (Debian 16.15-1.pgdg13+2) on x86_64-pc-linux-gnu, compiled by gcc (Debian 14.2.0-19) 14.2.0, 64-bit"
    }
  },
  "budgets": {
    "SEC-LITERAL-LEAK": {
      "name": "违规/解析失败日志字面量泄漏",
      "status": "PASS",
      "cases": 4,
      "failed": []
    },
    "SEC-CRLF": {
      "name": "CRLF 日志注入",
      "status": "PASS",
      "cases": 6,
      "failed": []
    },
    "SEC-JMX": {
      "name": "JMX 属性不含原始 SQL/字面量",
      "status": "PASS",
      "cases": 2,
      "beans": {
        "mysql": 3,
        "postgresql": 3
      },
      "attributes": {
        "mysql": 31,
        "postgresql": 31
      },
      "offenders": 0
    },
    "SEC-DOS": {
      "name": "病态 SQL 的 CPU/内存上界",
      "status": "PASS",
      "cases": 8,
      "bounded": true,
      "maxOverheadMs": 22.7039,
      "maxHeapDeltaBytes": 370520,
      "auditInternalErrors": 12,
      "internalErrorCases": [
        "SEC-DOS/long-or@mysql",
        "SEC-DOS/long-or@postgresql"
      ]
    },
    "SEC-CVE": {
      "name": "运行时依赖的 Critical/High CVE",
      "status": "PASS",
      "scannedDependencies": 3,
      "postFixFindings": 0,
      "preFixFindings": 1,
      "preFixAdvisories": [
        "GHSA-j288-q9x7-2f5v"
      ],
      "preFixSeverity": "MODERATE",
      "criticalHigh": 0,
      "remediatedVersion": "3.18.0"
    },
    "MULTIDS": {
      "name": "多数据源隔离（R01/R13）",
      "status": "PASS",
      "cases": 8,
      "failed": []
    },
    "A-EXPLAIN-POOL": {
      "name": "EXPLAIN 旁路占用池容量比例",
      "status": "PASS",
      "cases": 2,
      "maxSidecarShare": 0.0625,
      "poolCapacity": [
        16
      ],
      "idleAfterLoad": [
        0
      ],
      "errors": 0
    },
    "R04-CARDINALITY": {
      "name": "高基数 SQL 的缓存淘汰与内存上界（R04）",
      "status": "PASS",
      "cases": 2,
      "templates": [
        20000
      ],
      "cacheMaxEntries": [
        1000
      ],
      "maxEvictions": 19004,
      "maxHeapDeltaBytes": 1928224,
      "internalErrors": 0
    }
  },
  "cases": {
    "total": 32,
    "passed": 32,
    "allPassed": true
  }
}

```
