# 贡献指南（CONTRIBUTING）

感谢关注 whaleAudit。本文档说明如何参与本项目的开发与提交。

## 1. 开发环境

| 项 | 要求 |
|---|---|
| JDK | 构建/验证用 JDK 21（CI 口径）；编译 target 为 **Java 8**，提交的代码不得使用 Java 8 之后的语言/API 特性 |
| Maven | 3.8+ |
| 依赖 | 运行时 Druid **≥1.2.28** + SLF4J；测试面含 JUnit 5 / AssertJ / Mockito / H2 |

### 1.1 开工前先验一次 JDK 版本（30 秒，省掉一次误判）

**构建 JDK 必须 ≥ 9**（`<maven.compiler.release>8</maven.compiler.release>` 要求
`javac --release`，该参数自 JDK 9 起才提供）。跑一次：

```bash
java -version 2>&1 | head -1; mvn -v 2>&1 | grep -i "java version"
```

两行里的主版本号都要 ≥ 9。若 < 9，**先换 JDK 再继续**。

**为什么这条要单独写**：用 JDK 8 构建时，失败点埋在编译器里，报错是

```
Fatal error compiling: 无效的标记: --release
```

它**只提标记、不提 JDK**，与「代码用了新语法」的错误长得几乎一样，
极易被误判成代码问题而去翻最近的改动。看到这句话时，第一个要查的是 `java -version`。

> 为什么不在构建里做前置检查：标准做法是 `maven-enforcer-plugin` 的
> `requireJavaVersion`，但本仓库日常用 `mvn -o` 离线构建，引入该插件会让
> **所有离线构建在首次联网拉取插件前直接失败**——用一个小摩擦换一个更大的摩擦。
> 因此选择「文档前置 + 可复制命令」；CI 固定 JDK 21，不受此影响。

## 2. 构建与测试

```bash
# 全量构建 + 测试 + 覆盖率（与 CI 等价）
mvn -B -ntp verify

# 只跑单模块测试
mvn -B -ntp -pl whaleaudit-core test
```

全部测试必须通过才可合并。**测试数量不在文档中写死**（历史数字腐化见技术债评估 D-02），权威数字以 `mvn test` 的控制台汇总为准。

## 3. 项目结构

```
whaleaudit-core/                  # 运行时库（接入方唯一依赖的 jar）
  src/main/java/.../whaleaudit/
    api/                          # SPI 契约 + 值对象（叶子层，零内部依赖）
    config/                       # 配置加载、G1 环境防护、归因配置
    cache/                        # 模板缓存 / 负缓存 / LruCache 骨架
    fingerprint/                  # SQL 指纹（归在 cache 层，不单列）
    sql/                          # 解析入口、方言盲区恢复
    rules/                        # WH001–WH008 规则（纯 AST，零 DB 依赖）
    probe/                        # dbType 探测降级链
    metrics/                      # JMX 指标与周期汇总日志
    governance/                   # 分阶段治理（模式/基线/rollup/热操作）
    explain/                      # 执行计划采集与佐证（旁路异步，fail-open）
    attribution/                  # SQL 归因（抓栈）与染色（注释标记）
    filter/                       # Druid Filter 入口，唯一允许依赖所有层的编排层
whaleaudit-demo/                  # Spring Boot 2.7 + H2 可重放 harness（7 场景，CI 可跑）
docs/                             # 使用手册与设计/评估文档
```

- 架构分层约束见 `architecture.yaml`（11 个层，每层声明 allowed_imports），
  由 `ArchitectureConstraintTest` 强制执行。**新增包必须先归层**，否则该测试直接失败——
  历史上 `sql` 层曾存在 3 个月却未声明，期间没有门禁能发现。
- 各规则一个类（`Whale001~008` 前缀，如 `Whale001NoWhereUpdateDelete`），互不依赖；新增规则请遵循同模式并同步使用手册。

## 4. 本项目的特殊门禁（提交前必读）

以下测试是**行为守卫**，改动相关代码时必须保持或同步更新：

| 守卫 | 作用 |
|---|---|
| `RuleSupportParityTest` | 规则输出 parity 快照（语料 digest 基线，条数以 `src/test/resources/regression/rule-parity-baseline.properties` 为准）。**禁止在 CI 上 regenerate**（`-Dparity.regenerate` 仅本地有效，CI 环境硬拒）。行为变化需评审后本地重拍基线 |
| `RuleSupportDispatchStructureTest` | `RuleSupport` 注册表分发结构守卫（issue #8）：四个 `*_DISPATCH` 锚点存在、每条目单行落行（`entry(` 配对右括号同行）、dispatch 方法体零 instanceof。**纪律**：新增节点类型 = 对应声明块加一行 `entry(...)`，复杂处置提取为具名 `handleXxx` 方法引用；勿在 dispatch 方法体内写内联 instanceof |
| `DispatchRegistryInvariantTest` | 注册不变量（运行时）：条目锚点两两无祖先-后代关系、条目↔已知叶子白名单交叉无关、反 catch-all。新增条目若与既有条目构成父子关系会 fail——属契约演进，须显式豁免并记录理由 |
| `MetricsDocConsistencyTest` | 使用手册分类表 ↔ `RuleSupport` 源文本双向同源校验 |
| `DocNumericConsistencyTest` | 活文档数字 ⇄ 权威来源：README 的 jacoco 阈值 ⇄ `pom.xml` 的 `coverage.*.minimum`、活文档中的项目版本号 ⇄ `VERSION`。改阈值/升版本时忘记同步文档会失败 |
| `ArchitectureConstraintTest` | `architecture.yaml` 分层声明 ⇄ 实际 import 的 6 项强制检查（新增包必须先归层） |
| `ExemptionReviewTest` | 豁免清单评审工作树守卫 |
| VERSION ↔ 活文档数字一致性 | 活文档中的三段式版本号 / 覆盖率阈值与 `VERSION`、`pom.xml` 一致由测试锁定 |

## 5. Issue / PR 流程

1. **先提 issue**：描述问题/建议，附最小复现 SQL 与 dbType。现有 issue 若已覆盖请补充场景而非重复开帖。
2. **分支命名**：`fix/<issue号>-<短描述>` 或 `feat/<短描述>`。
3. **PR 要求**：
   - 标题格式：`fix:` / `feat:` / `refactor:` / `docs:` 前缀 + 简述；正文引用 issue（`Refs #N` / `Closes #N`）。
   - 行为变化必须附 CHANGELOG 条目（`CHANGELOG.md` 新增小节）。
   - 涉及规则输出变化的：parity 基线重拍需在 PR 中说明评审结论。
   - CI 全绿 + 至少一名维护者 review 通过后合并。
4. **合并策略**：main 保护，PR squash 或 merge commit 均可；发布以 PR 整体为单位回退（revert merge commit），不做单切片回退。

## 6. 版本与发布

- 版本号 `MAJOR.MINOR.PATCH`，**五处同步**：`VERSION` / 三个 `pom.xml` / `CHANGELOG.md` /
  `package.json` + `package-lock.json`（后者为内部质量工具链包，与发布 jar 无关但须同版本）。
- 发布流程：PR 合并 → 打 tag（`v<major>.<minor>.<patch>.0`）→ GitHub Release（自动收集除 bench 外的全部 jar，见 `.github/workflows/release.yml`）。

## 7. 行为约定

- 提交信息使用英文祈使句，正文可中文。
- 文档（README / 使用手册）与代码同 PR 更新，不留「代码先行、文档后补」。
- 不要在 issue/PR/提交信息中粘贴带真实业务数据或内网信息的 SQL。
