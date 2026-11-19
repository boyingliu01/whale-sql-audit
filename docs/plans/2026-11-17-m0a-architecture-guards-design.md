# M0-a 架构守卫加固 — 设计文档

- sprint：`sprint-2026-11-17-01`（分支 `sprint/2026-11-17-01`，基线 main `f5fdf19`，VERSION 0.8.5.0）
- 范围：层依赖方向的**独立第二信源**、内部依赖识别的**通配/内联 FQCN 补口**、**WhaleRule SPI 签名锁定**
- 硬约束：纯增量——零主源码改动、零 `architecture.yaml` 内容与 schema 改动、零现有断言修改、零新增第三方依赖（含 test scope）
- 需求基线：`.sprint-state/phase-outputs/r1-payload-v6.md`（REQ-M0A-01…05；主矩阵 1–40 ∪ `SPI-①…⑩` = 50 条）
- 评审轨迹：v1（1 APPROVED / 2 RC）→ v2（1 APPROVED / 2 RC）→ v3（3 席全部回执：2 RC / 1 APPROVED，技术席 8 分片）→ v4（架构 RC / 可行性 APPROVED / 技术席 8 分片全 RC）→ v5（架构 RC：6 Critical + 9 Major + 15 Minor；可行性 APPROVED(9)）→ **v6（架构 APPROVED(8) / 可行性 APPROVED(9) / 技术席 8 分片复核）**。v6 轮 11 条意见的 DESIGN 落点见 §7

---

## 1. 机制选型（Fork 决策）

### F-1 第二信源用什么机制？→ **A：自研词法剥离扫描器（release-8 安全、零依赖）**

> 本项原选 `com.sun.source` javac Tree API，**已被实测证伪并改选**，证伪过程见下表「采用/否决」列的依据。

| 选项 | 判定 | 依据 |
|---|---|---|
| A 词法剥离扫描器（先剥注释与字面量，再取全部「点分名」token + 通配按磁盘展开） | **采用** | 零依赖、零构建配置改动；**实测 `--release 8` 编译通过**；core 124 文件 **202 ms**；与 AST 基准对同一源码集给出**同样的 0 违规、同样的 2 处正则盲区命中**；注释/字符串天然不计入依赖（实测见 §2） |
| B `com.sun.source` javac Tree API | **否决（实测证伪）** | 机制本身极佳（parse-only 就能拿到语义级引用，实测 124 文件 1935 ms、0 违规），但 **`--release 8` 下 `com.sun.source.tree` / `com.sun.source.util` 不存在**（javac 直接报「程序包不存在」；同一份代码 `--release 11` 编译通过）。而根 `pom.xml:27` 的 `maven.compiler.release=8` 对主源码与测试源码**同时生效**，要用 B 必须引入 `maven.compiler.testRelease` —— 那是动构建口径、放开测试的 Java 版本纪律，与本 sprint「纯测试增量、不动构建面」的约束冲突。 |
| C ArchUnit | 不采用 | 未获授权（DR-001）。离线可解析但 `pom.xml:38` 钉 slf4j 1.7.36 与 archunit 1.0.0 期望的 slf4j-api 2.0.3 落差需先处置；未缓存 archunit-junit5 |
| D javap / 手写字节码常量池解析 | 不采用 | 依赖构建产物（fresh worktree 无 `target/`）；把外部进程或自造 class 解析器变成门禁依赖，失败模式与「工具缺失即 SKIP」纠缠 |
| E 反射已加载类的**声明面**（字段/方法签名/父类，介质独立于源码） | 本 sprint 不做，记 M0-b 备选 | 它能抓的引用是 A 的**真子集**（声明面类型必然在源码文本出现），且看不到方法体——而本 sprint 要堵的正是体内内联 FQCN。它的唯一增量是「抓 A 自身的实现 bug」，而 A 的正确性由合成负例矩阵（§3 形态清单）直接证明，比引入一个受类加载副作用（`NoClassDefFoundError`、静态初始化、可选依赖）与构建产物枚举影响的信源更可控 |

选 A 的实质理由：现有门禁的失效模式是「一条正则写漏 → 约束静默失效」。A 把证据来源从「`^import` 行锚定的文本模式」换成「词法状态机 + 全域点分名 + 通配按磁盘展开」，与正则**不共享任何解析假设**，两者对同一份源码的违规判定才构成真正的交叉校验；只改判定路径，不改被判定对象（`architecture.yaml` 与主源码）。

诚实边界（必须写进测试 javadoc，不得读成「绝对识别」）：A 的独立性是**判定机制级**，不是**证据介质级**——同一份 `.java` 文本，换一套识别器。真正介质独立的信源是字节码（D/E），其代价与收益见上表。B 的完整可行性证据（AST 路在同一源码集上给出相同判定）**保留为一次性 PoC 基准**，用作 BUILD 阶段 A 的对照靶子，但不进入测试运行时依赖。

### F-2 差分断言锁在「违规集」还是「引用集」？→ **锁违规集；引用集只作可观测输出**

REQ-M0A-01-2 / 02-3 的差分若锁在「引用集合」层面，会立即变红——实测 AST 路比正则路**多看见 2 个文件的真实内部引用**（§2），而它们都是合法依赖。把 AC 读成「引用集必须相同」等于要求新信源没有比旧信源强，与本 sprint 目的自相矛盾。

裁定：**违规集合（层→层边 ∉ allowed_imports）必须两路一致且为空**；引用集合的差集必须**打印并落档**，作为「盲区确实存在」的证据。这条同时回答 R1 质疑点 1：若将来差集里出现真实越层，属 AC-01-2 的 fail-loud 路径——此时本 sprint 不得改主源码、不得改声明，唯一正当出口是**停下来报给用户**（新增工作项），不得放宽断言蒙混。

### F-3 通配 import 展开的归属规则 → **三分：包通配按磁盘顶层类型展开；静态通配归宿主类；成员通配不覆盖**

三种合法形态必须分别定义，否则「确定预期」不成立：

| 形态 | 裁定 | 依据 |
|---|---|---|
| `import io.github...x.*;`（包通配） | 展开为候选 FQCN 集合 = 该包**目录下的顶层 `.java` 文件**，然后按层判定 | 包通配的语义就是「该包的顶层类型」 |
| `import static io.github...p.C.*;`（静态成员通配） | **计入**，归属宿主类型 `C` 所在层 | 真正的依赖对象是 `C`；旧正则对该形态零匹配，属逃逸通道之一 |
| `import io.github...p.Outer.*;`（成员通配） | **不覆盖、不判红**，写入 javadoc 与矩阵（N/A） | 候选类型定义在 `Outer.java` 文件内部，磁盘目录里没有对应条目；强行解析等于自造 Java 语义 |

包通配的判定规则：
- 候选全部落在同一合法层 → 按该层判定；
- 候选跨多个层 → **红**（歧义依赖不允许被静默解释）；
- 候选所在包未归层 → **红**（与 M0-lite 的 D1「paths 两两不相交」同源，且把「空转通配」也算违规：候选集为空即红，杜绝 `import pkg.*` 指向空包蒙过）；
- 候选跨层但**每一层都合法** → 仍红（歧义本身就是不可审计）；
- **不递归子包**：只收该包目录的直接 `.java`，递归会把子包类型算进来并制造假红。

### F-4 SPI 契约权威源 → **从 `WhaleRule.class` 运行时推导，绝不硬编码方法名**

契约集合 = `WhaleRule.class.getDeclaredMethods()`（含 `default`，Java 会列出）减去 `Object` 已有签名，并排除 static 与 synthetic/bridge（推导侧与校验侧对称）；对每个实现类沿继承链收集**声明的** public 方法，遇到 `WhaleRule`、`Object` 即停；额外 public 声明方法 → 违规。非 `WhaleRule` 来源的接口 default 方法**一律不计**——否则某规则实现顺带 `implements Comparable` 就会假红。

比对规则（R1 CR-01 修正，Java 语义对齐）：
- 方法名必须相同；参数类型序列按**擦除后类型**比较；
- **返回类型按可赋值性判定**：允许协变收窄（覆写返回 SPI 返回类型的子类型，编译合法且常见），只禁止与 SPI 声明返回类型**不相容**的类型；
- 签名严格按 JLS 定义 = 方法名 + 参数类型序列（**不含返回类型**），因此「`cacheable()` 允许覆写但签名不变」与「允许协变收窄」不再互相矛盾；
- 「改宽返回类型」在 Java 里**无法通过编译**（覆写时返回类型不兼容是编译错误），故此形态不作为负例，矩阵中记 **N/A（javac 编译期拦截，无法构造可加载类）**，并以「协变收窄 → 合规」作为正例覆盖同一判定分支。

反射副作用：加载实现类会触发静态初始化。测试在 `@AfterEach` 内恢复被改动的静态状态；**不改 surefire fork/reuse**（受 AC-05-6 冻结构建口径约束）。若核实确无静态状态被改动，javadoc 写明核实结论与方式。

关键实测（§2）：现有 8 个实现类的 public 实例方法面**恰好只含 SPI 四方法**（`id` / `nodeTypes` / `check` / `cacheable`），因此该断言今天落地即为绿；`public static final` 常量与 `public static` 工具方法**不在**实例方法面，天然不受影响。

范围必须限定为**注册表实际返回的类**，不得对 rules 包全部文件做断言——已证伪：`AstWalker`（public 工具类，7 个 public 方法）、`RuleAuditHook`（public 接口）、`DispatchRegistry`、`RuleSupport`、`WhaleRules` 都不是规则实现，全量扫包会当场假红。

### F-5 作用域必须与 Oracle A 逐字对齐 → **仅 `whaleaudit-core/src/main/java`**

差分比较的前提是两路看同一份文件集。已证伪的反例：`whaleaudit-demo` 有 `io.github.boyingliu01.whaleaudit.demo` 包（不在任何层内），纳入即产生「未归层 owner」的无定义行为。demo 属 `architecture.yaml` forbidden 条款显式排除的对象。裁定：新信源作用域 = Oracle A 作用域（同一 `listMainJavaFiles()`），且**owner 无法归属层时必须红而不是跳过**（fail-closed；跳过会让新加的 core 包在两路都隐形）。

### F-6 违规元素的形状与去重键 → **五元组，比对用四键，另设两列分类证据**

两路差分要可机检，元素必须先定义。裁定：违规元素 = `(相对路径, 行号, owner 层, 目标 FQCN, 命中原文)`；**比对与去重键 = `(相对路径, 行号, 目标 FQCN)`**（owner 层由路径唯一决定，重复计入键无增量信息；命中原文随剥离实现变化，不参与比对）。旧路对该命中无对应时显式取 `old=none`，禁止空串或省略——否则「两路一致」在盲区命中处无法表达。

差分记录另须携带**两列不参与键的证据**：`目标层` 与 `allowed_imports 查表结果`（AC-01-2）。缺这两列，AC-01-7 的分类只能在评审时口头复算，不可复现。

新增引用（新信源比旧信源多看见的合法依赖）不构成差分失败，但必须以固定前缀行 `extra-ref <相对路径>:<行号> <目标FQCN>` 输出，**同时写入断言消息与 `target/gate-evidence/lexical-scan.log`**（构建产物，不入库）——不能只依赖 surefire 是否开启 `redirectTestOutputToFile`。

### F-6b 旧路误报的出口 → **修正版旧路，原版并行留证**

零改动既有文件（AC-05-2）与「旧路在注释/字符串里误报伪 import」之间存在死结：既不能改旧路，又不能把误报当真阳性。裁定：差分对照器内提供**两个**判定器——

- **原版旧路**：逐字复刻既有模式与行锚定语义，只作证据源，输出 `old-false-positive <路径>:<行号> <目标FQCN>`；
- **修正版旧路**：模式与行锚定语义不变，仅在判定前排除「命中处位于注释/字符串内」的位置（位置证据由新信源词法层给出）；**门禁一致性判定用它**。

修正版不是「放宽」：它排除的只是文本上根本不是 import 的行，对真正的 `^import` 行判定与旧路逐字相同。该差异必须逐条落档并在 PR 与 `decisions.md` 记录，同时登记为 M0-b 技术债；原版旧路的额外命中若出现**非**「注释/字符串内」的情形，即视为对照器实现错误，直接红。

### F-6c 旧路模式的权威源 → **运行时提取 + 全等对拍，不用弱比对**

对照器不能硬编码一份可能与既有文件漂移的模式。裁定：运行时从 `gate/ArchitectureConstraintTest.java` 源文件按 **Java 字符串字面量**扫描（处理转义），候选 = 以 `(?m)` 开头且含 `io\.github` 的字符串字面量；候选数 **0 或 ≥2 一律红**，失败消息给出「既有文件内**全部**含 `io\.github` 的字符串字面量清单（原文 + 行号）+ 复刻常量原文 + 文件相对路径 + 该文件 SHA-256」。提取值必须与对照器常量**逐字符相等**（含空白与转义原始形态）；**任何归一化（子串包含、空白折叠、转义还原）都算弱比对，禁止**——归一化正是让复刻常量悄悄漂移的通道。该耦合是有意设计：既有文件改变字面量形态时红，是唯一能让「对照器仍对应当前旧路」这件事保持为真的机制。提取只接受**单个完整字面量**：相邻字面量拼接或 `+` 拼接一律判为「非单字面量」→ 红并给出「字面量已被重构，请同步复刻常量并刷新证据」；候选数 = 1 但内容改变 → 逐字符不等 → 红。两条红指向同一修复动作，故不存在「候选为 1 且静默通过」的中间态。

### F-7 行号判据分级 → **已闭合精确行号；未闭合报偏移+片段**

行号要求与「未闭合一律红」存在张力：未闭合状态下剥离本身已失去可信边界，此时按近似回推行号会引入新错报。裁定：
- **已闭合**源码内的命中：必须报精确行号；
- **未闭合构造**（未闭合注释/字符串/文本块分隔符）：豁免精确行号，改报「起始偏移 + 上下文片段」，且禁止猜测行号；
- **行锚**统一定义为引用 token 首字符所在行（跨行泛型实参、跨行调用链同此），使同一构造在两条路给出同一预期；
- 同一目标在多文件多处命中时**逐处列出**，不得只报首处。

### F-8 AST 基准 → **证据文件入库，但不写成常驻断言**

R1 两席同时指出的两难：一次性口头结论会沦为注释；而把「恰好 2 个真实文件」写成永久断言会随合法重构腐烂。裁定：
- **证据文件入库**，记录基线 commit、`java -version` 原文、生成命令/步骤、两项实测数值（违规集 0；盲区命中 2 个文件及其相对路径）；
- 该基准**不进常驻 @Test**：常驻断言只承担不变量——违规集为空由 AC-01-6、形态覆盖由合成负例矩阵承担；
- 可选提交不接线的复现脚本，同样不接入测试运行时；
- 证据文件是「合并时点的事实快照」，不是长期契约。

### F-9 差分非空的出口 → **四类分类、两条闭环、三条解锁条件**

出口四要素（缺一即退化为口头约定）：①分类证据 = 逐条四列追溯（owner 包→声明层 / 目标 FQCN→所属层 / `allowed_imports` 查表结果 / **命中处是否位于注释或字符串内**），据此归入四类：

| 类 | 判据 | 出口 |
|---|---|---|
| (i) 新信源误报 | 查表合法且命中处为代码 | 内核缺陷 → 用负例修正内核，不放宽断言 |
| (ii) 旧路误报 | 命中处位于注释/字符串 | 见 F-6b：修正版旧路承担判定，原版留证并登记 M0-b 技术债 |
| (iii) 新信源漏检 | 旧有新无 | **阻塞缺陷** → 定位并修内核，不得以 `extra-ref` 解释 |
| (iv) 真阳性 | 查表越层且命中处为代码 | 独立工作项（M0-b / hotfix），由用户裁定归属 |

②裁定人 = 用户（无用户参与时 BLOCK 等待，不得自行裁定）；③记录 = PR 描述「差分分类」块 + `decisions.md` DR 条目 + 外部工作项编号；④CI 表达 = 该 REQ 的 @Test 保持红、该 REQ 不合入，禁止注释断言 / `@Disabled` / surefire exclude。**解锁条件**：四类全部结案，且重跑后新信源、修正版旧路、两路差分同时为空；原版旧路的额外命中全部属 (ii)。

基准刷新不得成为绕过通道：刷新须附每条被纳入内联 FQCN 的 owner 层与查表结果，并经四类复核；**BLOCK 期间禁止刷新**。

拆分顺序：**REQ-02 → REQ-01**（REQ-01 的运行时依赖是 REQ-02 的扫描设施），REQ-03 独立。REQ-01 BLOCK 不阻塞 REQ-02/03 合入，也不得为规避 BLOCK 把两项并成同一 PR。

### F-10 形态矩阵的 ID 空间 → **1–40 与 SPI-①…⑩ 两段，映射表按两段核对**

主矩阵只占 `1–40`（引用识别 35 + 差分与执行性 5），SPI 10 形态以 `SPI-①…SPI-⑩` 表达、不占主编号；全集 = 1–40 ∪ SPI-①…⑩ = 50 条。映射表（AC-04-1）须含「类型」列，且「全集相等」断言按这两个 ID 段核对——否则 SPI 条目要么被漏检、要么被重复计数。矩阵条目与 AC 的对应关系就地标注（如 17 ↔ AC-02-1 ⑧ 的通配形态）。

---

## 2. 实测证据（设计前置 PoC，非猜测）

探针已存档（物证，不进测试运行时）：`.sprint-state/phase-outputs/poc/` 下 `JavacParseProbe.java`、`JavacScanProbe.java`（AST 基准）、`LexProbe.java`（拟采用机制）、`ProbeSubject.java`（混合形态样本）、`ProbeRelease8.java`（构建口径证伪），命令行与实测输出见同目录 `README.md`。

| 项 | 实测值 |
|---|---|
| **构建口径闸（决定性）** | `javac --release 8` 对使用 `com.sun.source.tree/util` 的代码报「程序包不存在」；同一文件 `--release 11` 编译通过。根 `pom.xml:27` `maven.compiler.release=8` 无 testRelease 覆盖，主源与测试源同受约束 → AST 路线出局 |
| **词法路线 release-8 可行性** | `LexProbe.java` 以 `--release 8` 编译通过（仅过时警告），在 JDK 21 运行正常 |
| AST 基准（JDK 21 直接跑，不受 release 约束） | `ToolProvider.getSystemJavaCompiler()` → `com.sun.tools.javac.api.JavacTool`；core **124 文件全部 parse 成功、0 失败、1935 ms**；违规 **0** |
| 词法路线对同一源码集 | core **124 文件、202 ms、违规 0**；跨层边 **24** 条（极大链去重后的纯 owner→target 对；AST 探针报的 63 是「边×具体 FQCN」的未去重计数，两者不可直接比较，可比的是违规集） |
| **正则盲区实证（两条路互相印证）** | AST 路与词法路**各自独立**得出「2 个文件存在 `^import` 正则完全看不见的内联 FQCN」：`metrics/AuditMetrics.java:80`、`rules/Whale005DeepPagination.java:92,108,130`，均为 `io.github.boyingliu01.whaleaudit.api.ViolationLevel` 写在方法参数上（方向合法故不违规，但**证据链此前不存在**） |
| 假红防线（形态样本） | javadoc 里的 `...filter.StatementEvaluator`、行注释里的 `...cache.LruCache`、字符串字面量里的 `...explain.PlanCollector` —— **两条路都未计为依赖** |
| 通配 import | core 主源码通配 internal import **0 命中**，**外部通配同样 0 命中**（全仓无任何 `.*` import）→ 「外部通配误红」是未来正确性问题，不是今日缺陷；词法路对合成样本的 `import io.github...api.*` 在目标包目录不存在时给出 `WILDCARD_TO_NONEXISTENT_DIR` 红，证明 fail-closed 分支可达 |
| 判定内核可注入性 | 词法路以「(层声明, 相对路径, 源码文本)」为输入，合成负例可直接喂字符串，无需落盘违规代码（沿用既有 `scanSourceViolations` 范式） |
| SPI 面 | rules 包 8 个 `implements WhaleRule` 类的 public 实例方法面恰为 SPI 四方法（`id`/`nodeTypes`/`check`/`cacheable`）；`AbstractDmlRule:61` `final id()`、`Whale005:61` `cacheable()` 为合法覆写 → 断言今天落地即绿 |
| SPI 范围反证 | 同包内 `AstWalker`（7 个 public 方法）、`RuleAuditHook`（public 接口）、`DispatchRegistry`、`RuleSupport`、`WhaleRules` 均非规则实现 → **全量扫包必假红**，范围只能取注册表实际返回的类 |
| SPI 推导前提（已核实） | `WhaleRule` **无父接口**（`getInterfaces().length == 0`），今天 `getDeclaredMethods` 已足够；契约集仍按「递归父接口」定义，使将来加父接口时断言零维护 |
| 注册表不可污染（已核实） | `WhaleRules.defaults()` 返回 `Collections.unmodifiableList` 的固定列表，无注册入口 → 合成 fixture 无法进入注册表；实现集合 = 该列表实例的 `getClass()` 去重集 |
| 编码与换行前提（已核实） | 根 `pom.xml:25` `project.build.sourceEncoding=UTF-8`；`whaleaudit-core/pom.xml` 未覆盖该属性（继承）；`core.autocrlf=input`；`gate/` 目录现有 **17** 个文件（2 个目标文件 + 15 个同样受纯增量保护的既有文件） |
| **零改动机检的陷阱（判据级）** | 裸 `git diff --quiet` 只比较工作区与索引——本 sprint 要求「.java 改动先 `git add` 再 `mvn verify`」，`add` 之后该命令**恒为空**，等于把不变量变成永真。必须用 `git diff HEAD --quiet`，并补 `git status --porcelain -- <路径>`（限定路径）与目录级 `--name-status` 只允许 `A` |
| 逐类公开方法面核对（8 个实现 + 基类） | 每个 `implements WhaleRule` / `extends AbstractDmlRule` 类的 public 方法名集合 ⊆ `{id, nodeTypes, check, cacheable}`；`Whale001` 的 `nodeTypes()` 用内联外部 FQCN `Set<Class<? extends com.alibaba.druid.sql.ast.SQLObject>>`（证明内联形态是本仓既有写法，不只是理论风险） |
| **字符串剥离规则的必要性有真实反例背书** | core 主源码唯一的 `org.springframework` 出现处是 `attribution/AttributionResolver.java:62` 的**字符串字面量** `"org.springframework."`（栈帧前缀匹配用，不是编译依赖）。若不剥字面量，M0-b 的 forbidden-Spring 断言会在今天唯一命中点上直接假红 → 剥离规则是对的；同时它也精确划出了「反射字符串」这条被有意留下、且已被量过代价的残留通道 |
| 实现细节坑 | `fm.getJavaFileObjectsFromFiles(...)` 返回 `Iterable<? extends JavaFileObject>`（写成 `List<JavaFileObject>` 编译失败）；词法状态机须处理转义（`"a\\\\"`、`'\"'`）否则字符串边界误判；`.class` 后缀须剥离；`String.replace`/`split` 在 release 8 下的 API 子集需自查 |
| **复刻常量提取前提（已实测，回应技术席 MC-01）** | 既有 `ArchitectureConstraintTest.java` 共 **202** 个字符串字面量；同时满足「以 `(?m)` 开头」且「含 `io\.github`（源文形态）」的候选**恰为 1 个**（`:68`）。故「候选数 0 或 ≥2 → 红」在基线上有唯一通过路径；该数字随文件改动会变，运行时断言仍按 0/≥2 判红 |
| 既有 gate 源文件的读取基准（回应技术席 MC-04） | surefire 工作目录为模块目录 → 相对路径 `src/test/java/io/github/boyingliu01/whaleaudit/gate/ArchitectureConstraintTest.java`；读不到即**红**（fail-closed），不回退到类路径或仓库根猜测 |

---

## 3. 交付物形态

| 新文件（全部在 `whaleaudit-core/src/test/java/io/github/boyingliu01/whaleaudit/gate/`） | 职责 |
|---|---|
| `InternalReferenceScanner.java` | 纯判定内核：词法状态机（剥行注释/块注释/字符串/字符字面量，处理转义）+ 全域点分名采集 + `import`（含通配、static）解析 + 通配按磁盘真实包内容展开 + 层归属与越层判定。输入为「层声明 + 模块相对路径 + 源码文本 + 包内容视图」，**全部可注入**，供合成负例直接喂字符串 |
| `OldPathComparator.java` | 旧路两个判定器：**原版**（逐字复刻既有模式与行锚定，只产 `old-false-positive` 证据）与**修正版**（排除注释/字符串内命中，供门禁比对）；模式字面量运行时从既有 gate 源文件提取并与常量全等对拍 |
| `LayerDependencyOracleTest.java` | Oracle B 的门禁：全量 core 主源码 → 层边 → 越层判定；**两路违规集差分**（含目标层/查表两列）；通配展开歧义/空转必红；owner 无法归属层、同包被多层覆盖、多源根 → fail-closed；`extra-ref` 与 `old-false-positive` 落 `target/gate-evidence/lexical-scan.log` |
| `WhaleRuleSpiSignatureTest.java` | 契约从 `WhaleRule.class` 动态推导；对 `WhaleRules.defaults()` 每个实现断言公开签名面；嵌套类合成负例（新增 public 方法 / 不同参数重载 / 静态成员不计 / 协变收窄合规 / 注册表为空），`@AfterEach` 恢复静态状态 |

不改动的既有文件：`ArchitectureConstraintTest.java`（12 @Test 语义原样）、`ArchitectureDeclarationParser.java`、`architecture.yaml`、任何 `src/main`。

断言强度要求（沿用本仓门禁范式）：
- 每条新断言都有**合成负例**证明「会红」，且负例不落主源码；
- 扫到 0 文件、0 注册规则、解析异常、owner 无法归属 → 一律红（不 SKIP）；
- 差分/引用集输出走断言消息，失败时人能直接看出「哪条边、哪个文件、哪一路看不见」。

## 4. 计划新增 @Test 数量与判据

预计 **28–36** 个，下限锁死 **≥18**（AC-04-1）：扫描器内核（词法状态机各形态）、层判定与差分（含两个旧路判定器）、fail-closed 路径、SPI 签名面各自成组。形态矩阵 50 条与 @Test 的映射表以**测试代码内静态常量表**承载（ID 空间 = 主矩阵 1–40 ∪ `SPI-①…⑩`），并由一条 @Test 断言「矩阵 ID 全集 == 表内 ID 全集」；N/A 条目入表但不计入 ≥18。验收判据（REQ-M0A-04）：surefire 报告里逐个以「已执行且非 skipped」出现；`mvn verify` 全绿；line ≥0.91 / branch ≥0.81 棘轮不变差；`.ccn-baseline.json` 不触碰；静态 0 problem；code 与 docs 分开提交；不占已发布版本号。

## 5. 已知风险与处置

| 风险 | 处置 |
|---|---|
| surefire 工作目录是模块目录，相对路径 `src/main/java` 解析依赖 cwd | 与 Oracle A 完全一致地复用同一常量与 `Paths.get("..","architecture.yaml")`，不新造路径口径 |
| 词法状态机把注释/字符串边界判错 → 假红或漏判 | 负例矩阵必须覆盖：连续注释、注释里的引号、字符串里的 `//`、转义反斜杠结尾的字符串、字符字面量 `'"'` 与 `'\\'`、块注释跨行、含 FQCN 的 javadoc `{@link}`；每条都要有「计入/不计入」的确定预期 |
| **零改动机检假绿**：`git diff --quiet` 在 `git add` 后恒为空 | 一律用 `git diff HEAD --quiet`；补限定路径的 `git status --porcelain`、目录级 `--name-status` 只允许 `A`、`core.autocrlf ∈ {input,false,空}` 三条前置检查 |
| **旧路在注释/字符串内误报伪 import** | 修正版旧路承担门禁判定，原版并行留证（`old-false-positive` 行）并登记 M0-b 技术债；出现非「注释/字符串内」的额外命中即视为对照器实现错误 |
| **外部通配 import 被当内部依赖** | 通配展开只对内部前缀包生效；外部包通配既不展开也不判红（今日实测 0 命中，纯未来正确性） |
| **简单名逃逸**：多源根或 layer paths 同包拆分会使「不解析简单名」失效 | 扫描前 fail-closed：单源根断言 + 同一包名不得被 ≥2 个 layer paths 覆盖，违反即红并点名 |
| **基准刷新成为绕过通道** | 刷新须附 owner 层与查表结果并经四类复核；BLOCK 期间禁止刷新 |
| 上下文片段截断落在代理对中间 | 截断扩展到完整 code point 边界，禁止输出孤立代理 |
| **反射字符串是残留逃逸通道**：`Class.forName("io.github...filter.X")` 一类真实运行时依赖被字面量剥离规则排除在外 | **本 sprint 明确不覆盖，并把它写进 javadoc 与 M0-b 清单**。不得让读者把 B 读成「绝对识别」——A 的独立性是判定机制级，不是证据介质级。若要覆盖，需专门判定「字符串字面量内容命中内部 FQCN 且被用于反射 API」，属新断言面，不能顺手塞进本 sprint |
| 点分名采集在极大链与前缀之间取舍 | 只保留完整链并剥离 `.class` 后缀；同层引用不计边；前缀链（`io.github...whaleaudit` 单独出现）不产生边——由负例锁定 |
| 通配按磁盘展开与「包内容为空」交互 | 候选目录不存在或无 `.java` → 红（fail-closed，PoC 已实证该分支可达）；候选跨层即使每层都合法也红（歧义不可审计） |
| 匿名类 / lambda / 局部变量声明位置的体内引用 | 词法扫描天然位置无关（全域点分名），仍需各形态负例，防止将来为「优化性能」把它改回行锚定 |
| 未来规则扩到 WH033 时 SPI 断言维护成本 | 契约动态推导（AC-03-1/03-5），加规则不需改门禁 |
| Gate 6 钩子对 list 形态 `architecture.yaml` 恒假红（xp-gate #811） | 按非阻断处理，但**不得据此放宽任何真实断言**；本 sprint 不碰 `architecture.yaml`，也不碰 archlint 配置 |
| 源文件字符集依赖平台默认值 → 同仓库在不同机器判定漂移 | 一律按 UTF-8 读取；解码失败映射为「非法字节 → 红并点名」，不降级、不回退 |
| 跨行构造（跨行泛型实参、跨行调用链）行号不唯一 | 行锚固定为**引用 token 首字符所在行**，矩阵中逐条给确定预期，不留给实现临场判断 |

## 6. 留给 M0-b（明确排除，本 sprint 不做）
`forbidden` 结构化可执行化、filter 层结构守卫与 per-class CCN 上限、ViolationDisposer 重构、规则 ID 单一权威源不变量（含 D2 的 abstract/命名违约盲区 P-04）、字节码级介质独立信源（F-1 的 D/E 选项）、反射字符串识别、外部依赖（`org.springframework.*`）的内联识别（Oracle B 的采集内核不限内部前缀，届时是加法不是返工）、`import p.Outer.*` 成员通配识别。

其中反射字符串与成员通配**不要求覆盖，覆盖亦不判红**——它们是有意留下的、已量过代价的残留通道，须在测试 javadoc 与矩阵中显式列名。

---

## 7. R1 第 4 轮（v6）意见的 DESIGN 落点

架构席 APPROVED(8)、可行性席 APPROVED(9)，两席均无 Critical；下列意见为 Major/Minor，全部落在实现层，此处逐条给出裁定，变化不回流需求层判据（除 mc-01 为文本笔误修正）。

| 意见 | 来源 | DESIGN 裁定 |
|---|---|---|
| MC-01 提取算法遇拼接/常量引用；「候选=1 但语义已变」中间态 | 架构 Major | 提取只接受单个完整字面量；拼接 → 「非单字面量」红；候选=1 但内容变 → 逐字符不等 → 红。两条红同一修复动作（改复刻常量 + 刷新证据），无静默通道 |
| MC-02 差分集为空时，修正版旧路是否仍须存在 | 架构 Major | 须存在且**无条件执行**：两个判定器在同一 @Test 内总是运行。「三者同时为空」= 新信源违规集、修正版旧路违规集、两路差分（按键比较）均为空；原版旧路的 `old-false-positive` 属 (ii) 证据，不进解锁判据 |
| MC-03 layer path 含中段 `*`/`**` | 架构 Major | 规范化只认两种形态：尾部 `/**` 的递归目录，或无通配的字面目录；其余（中段 `*`、非尾部 `**`、`?`、字符类）→ fail-closed 红并点名该 path |
| MC-04 本机 5 s 与绝对 10 s 双阈值冲突 | 架构 Major | 断言只保留**一个**阈值：10 s 绝对硬上限（跨机器一律适用）。本机 5 s 不是断言，只写证据日志并在超 5 s 时打印 `SLOW`。CI 中位数采样口径保留，但中位数 >10 s 即失败，不得以 DR 放宽 |
| MC-05 javax.tools 在 `--release 8` 下可用性 | 架构 Major | **已实测**：`javac --release 8` 编译 `import javax.tools.*` 通过；JDK 21 运行 `ToolProvider.getSystemJavaCompiler() != null`。故 `SPI-④` 保持 javax.tools 编译期负例，不回退 N/A |
| mc-01 矩阵「差分与执行性 4 条」笔误 | 架构 Minor | 正文实列 36–40 共 5 条；规格落库时改「5 条」。判据不变，记 DR 为文本修正 |
| mc-02 目标 FQCN 的 `$` 与数组写法 | 架构 Minor | 一律写源码形态点分名：嵌套类 `Outer.Inner`（不用 `$`），剥泛型实参与数组后缀（`Foo[]`→`Foo`）。去重键同形态 |
| mc-03 上下文片段截断标记 | 架构 Minor | 被截断的一侧加 `…`（U+2026）；未截断不加 |
| mc-04 WhaleRule 将来引入父接口 | 架构 Minor | 「来源」= 契约集内（`WhaleRule` 或其可传递父接口）声明的 default 方法；实现类其它接口的 default 仍不计 |
| mc-05 非目标文件被重命名 | 架构 Minor | `R` 一律红并点名，并按「范围变更」停下报用户，不得自行接受 |
| mc-06 「旧路」与「复刻旧路」歧义 | 架构 Minor | javadoc 固定两术语：**旧路（既有 `ArchitectureConstraintTest`，逐字不改）** 与 **复刻旧路（新增文件内等价复刻，含原版/修正版）**；「两路」= 新信源 + 复刻旧路 |
| mc-07 刷新遇 (iv) 真阳性 | 架构 Minor | 刷新**直接失败**并点名 FQCN，不得静默跳过；只在四类全部结案后允许刷新 |
| FC-01 反射取 `pattern()` 更稳 | 可行性 Major | 否决（事实性）：既有正则以**内联字面量**传给 `Pattern.compile`（`ArchitectureConstraintTest.java:68`），无字段可反射；为反射先改既有文件即违反 AC-05-2。保留 F-6c 源文本提取 + 逐字符全等 |
| FC-02 基准自动生成 | 可行性 Minor | 提供 `-Dgate.evidence.write=true`：**只写** `target/gate-evidence/`（证据日志 + 基准候选文件），不改变任何断言与退出码；人工复核后入库。不引入常驻生成脚本 |
| FC-03 映射表腐化 | 可行性 Minor | 映射表行含 `@Test` 方法名，并加一条反射自检 @Test：每个方法名必须存在于本类 `getDeclaredMethods()`，重命名即红 |
| FC-04 证据输出混淆 | 可行性 Minor | 证据日志按前缀分区：`new-ref` / `extra-ref` / `old-false-positive` / `diff`；新门禁独立执行复刻判定器，不依赖既有 @Test 的通过状态 |


## 8. R1 v8.0 定稿契约的文档接入（Q01–Q12 单一来源）

需求层最终口径是 `.sprint-state/phase-outputs/contract_m0a.md`（Q01–Q12 共 12 条）。本文件 §1–§7 中与之冲突的表述以该契约为准；契约 Q11 把机制细节下放到本节，因此 §8 是这些细节的**唯一落点**，R2 只审本节与契约是否自洽。

### 8.1 常量与单一权威源（Q01/Q02/Q10）

| 常量 | 值 | 唯一定义位置 |
|---|---|---|
| `GATE_DIR` | `whaleaudit-core/src/test/java/io/github/boyingliu01/whaleaudit/gate/` | 新增测试类内的 `private static final String` |
| `BASE_SHA` | `f5fdf19` | 同上一处 |
| `GATE_FILES` | 17 项显式 `List<String>`（名字集合，逐字符） | 同上一处 |
| `RULES_STARTERS` | 8 条启动清单（== `WhaleRules.defaults()` 当前注册的 Whale001–Whale008；反射校验器要求清单与注册表逐条相等，缺项或多项都红。原始 brief 的「扩到 33 条」属后续 M0 阶段，本 sprint 不预留空条目） | 同上一处 |
| `MATRIX_IDS` | 主矩阵 1–40 ∪ `SPI-①…SPI-⑩` = 50 | 同上一处 |
| `FAIL_CLOSED_IDS` | 15 条 | 同上一处 |

DocNumeric 断言只做「文档文本 == 上述常量」的比对；**不引入第二份常量**，也不从 `ls-tree` 反推 17（`ls-tree` 只用于集合相等断言）。

**零改动的两条向量（Q02）**：主源码/主资源目录的「未改动」由**两条**命令共同成立，缺一即漏 ——
`git diff --name-status BASE_SHA -- <dir>`（已提交/已暂存的改动）**与** `git status --porcelain -- <dir>`（含**未跟踪**的新文件）。后者是必需品：`git diff` 对 untracked 文件不产生任何记录，只跑前者会让「新增一个主源码文件但不提交」静默通过。故 `MAIN_SOURCE_DIRS = {whaleaudit-core/src/main/java/, whaleaudit-core/src/main/resources/}`，两目录各自两条命令都须为空（`GuardInvariantsTest#mainSourcesAreUnchangedSinceBase`）。
**整面兜底**：上述两目录之外仍可能有新的 `src/main/`（新模块、`src/main/kotlin` 等），untracked 新文件同样不产生 diff。因此该用例还从 `ls-tree` 归纳出基线提交里的**全部** `*/src/main/` 目录（`e2e-verify`、`whaleaudit-bench`、`whaleaudit-demo`、`whaleaudit-core` 及 fixtures 共 5 个），逐个跑同样两条命令；`MAIN_SOURCE_DIRS.get(0)` 必须落在其中之一，否则视为目录归纳失效而红。

### 8.2 文件落点（Q01 新增测试一律写在 GATE_DIR 之外）

新增测试放 `whaleaudit-core/src/test/java/io/github/boyingliu01/whaleaudit/gateext/`（相对 `BASE_SHA` 的全部新增文件，逐个列出；`GuardInvariantsTest#sprintChangeSurfaceIsPureAdditive` 按本清单核验）：

| 文件 | 面 |
|---|---|
| `LayerDependencySecondSourceTest.java` | Q04/Q07 层归属与差分 |
| `ImportBlindSpotTest.java` | Q03/Q05/Q06 通配/内联/常量折叠/取键 |
| `SpiSignatureLockTest.java` | SPI-①…⑩ |
| `GuardInvariantsTest.java` | Q01/Q02/Q10/Q11/Q12 + DocNumeric（常量唯一权威源） |
| `GateEvidenceTest.java` | Q08/Q09 + 计数分母/分子 |
| `GateEvidence.java` | Q08/Q09 判定内核（位置证据、证据 JSON、短路、环境与代际） |
| `SpiView.java` | SPI 签名收窄面（`WhaleRule.class` 推导 + 继承链收集） |
| `DependencyReference.java` | 命中记录（五元组、去重键、位置证据） |
| `OffsetSource.java` | 多文件拼接缓冲（归属注释 + 正文坐标系） |
| `InternalReferenceScanner.java` | 新信源扫描内核 |
| `JavaLexer.java` | 词法剥离扫描器（与旧路正则零共享假设） |
| `LayerLayers.java` | 层前缀集合与 `canon`/`prefixOf` |
| `OldPath.java` | 复刻旧路（原版 / 修正版） |
| `KeyTable.java` | Q06 取键表 |
| `ConstantFold.java` | Q05 常量折叠与证据 |
| `ExactSearch.java` | release-8 无 `String.indexOf(int)` 的替身 |

夹具以字符串常量 + 临时目录在测试内合成，不落地到仓库。

Q10 的「判定面闭包」落点（`GuardInvariantsTest#constantClosureReachesLayersAndRuleImplementations`）：

- 闭包 = 从 `GuardInvariantsTest` 的常量表出发，沿 `static final` 初始化与辅助方法链（`repoRoot` / `runGit` / `lsTreeFiles` / `architectureEdges` / `ruleClass` / `packageLayer`）正向遍历，最终落到既有 `architecture.yaml` 的「层 → `allowed_imports` 边」与包名。闭包**不另立支持层表**：INFO 层集合（`config`/`sql`/`probe`/`explain`/`metrics`/`governance`/`attribution`）只要求「在 `architecture.yaml` 中存在且声明了 `INFO` 边」，层集与边以既有声明为唯一权威，本文件不复制第二份层表。
- 规则实现经 `WhaleRules.defaults()` 取真实类 → 包名 → 层；结论要么归 `rules` 层，要么复用既有 `api` 层 utility（`rules` 依赖 `ri` 属 M0-b，此处不预留）。
- 扫描面 = `git diff BASE_SHA --name-status -- <gateext>`：只许 `A<TAB>*.java`，修改/删除一律红（`M`/`D`）。
- **重命名/复制（`R`/`C`/`T`）的口径**：一律按红处理并点名，**不依赖 `--find-renames`**。理由：重命名检测是否把 `D`+`A` 折叠成一条 `R` 取决于相似度阈值与 git 默认开启的 rename detection，判定结果会随 git 版本/配置漂移；本设计与实现**显式加 `--no-renames`**，使「删 + 增」始终保持两条记录 —— 删（`D`）与增（`A`，若落在 `gateext/*.java` 之外）都会独立判红，结论与是否开启检测无关。§7 mc-05 的「`R` 一律红」由此等价落实为「`--no-renames` 下 `D` 一律红」。

下沉锚点映射（Q11 自检按此表核验）：Q01/Q02 → §8.1；Q03/Q04 → §8.4；Q05 → §8.5；Q06 → §8.8；Q07 → §8.4（`E` 取原版−修正版的集合差，见 F-6b）；Q08 → §8.3；Q09 → §8.6/§8.9；Q10 → §8.2/§8.7；Git 前提 → §8.10。

### 8.3 位置证据算法（Q08）

1. 以 UTF-8 解码文件字节；若 BOM（EF BB BF）存在则丢弃，记 `char_offset_origin = after_bom`。
2. 以 `\n` 切行（`\r\n` 的 `\r` 保留在行尾，不计入列）。
3. 列 = `codePointOffset` 换算的 **UTF-16 code unit 数 + 1**；代理对计 2。
4. 区间起点/终点各自按「本行第 1 个 code unit = 列 1」计算；终点为开区间。

### 8.4 Q03 规范化与 Q04 `canon` 的参考实现

均为 `static` 纯函数，输入输出 `String`，逐条对应契约中的「期望值」表，表本身以静态常量数组承载并由一条 @Test 全量比对（含 `x` 幂等性）。

### 8.5 Q05 `jdk.internal` / 恒等检查的机检面

机检只读两处载体：`RULES_STARTERS` 常量文本、证据 JSON 的 `source`/`literal` 字段。反射校验器 = 对 `WhaleRules.defaults()` 枚举结果做集合比较，缺项即红。

### 8.6 Q09 计数与短路

`Outcome = {RED, GREEN, ENV}`；甲段产出 `RED` 即 `throws` 终止（乙段不进入）。分子用 `Method[]` 反射 + `@Test`/`@Disabled` 判定；surefire 侧按去尾 `[...]` 的 `testcase@name` 归并。

**两条规则的作用域互不重叠**（按原文分别实现任一条都会误判）：① **去重**只作用于带 `[...]` 后缀的参数化用例（同一参数化方法的多个调用形态互相去重，合并计 1）；② **同名多次 ⇒ 红**（MC-02）只作用于**不带**后缀的非参数化用例（同一方法名出现两次说明报告本身不可信）。两者不叠加：先去后缀、再按「是否原本带后缀」分流。

### 8.7 Q10 A44 两层清单的「落点」定义

人工举证只需给出「落点」= `相对路径:行`，并在 PR/issue 中说明该行属于哪一类禁止项；不需要代码 diff、不需要复现步骤。机检红优先于人工举证（同一项不同时走两条）。

### 8.8 Q06 真值表与取键表的实现形态

**真值表**：8 种组合（①块注释样本非空 × ②同行字符串样本非空 × ③真 import 命中）按序首命中求色，落表结果为**恰 1 绿 7 红**（绿 = ①=②=空 ∧ ③命中；①非空独占 4 行、①空∧②非空 2 行、①空∧②空∧③未命中 1 行皆为红）。断言逐行枚举并对四种红因分别点名，**不写死红行总数**（写死数字会让漏实现 3 条红路径时仍绿）。

**取键表**：以`static` 有序 `List<Row>` 承载，`Row` 含 `(匹配谓词, 结果)`；首命中即返回。三形状由 `Result` 区分：`key != null` 为键（`K0…K9`）、`blocked != null` 为阻塞态（`K7c`/`K7d`，**不是键**）、两者皆空不可构造；`X0` 不进入形状，由调用点 `throw new AssertionError("未定义出口 X0 …")` 承担（fail-closed，见 `KeyTable.pick`）。

**K7c 重取可达集**：按上表的**执行序**，`K1/K2` 在 `K7c` 重取中**不可构造**——它们只来自「仅新信源命中」，而进入 `K7c` 的前提是两路都命中（第 2 行先于第 4/5 行）。故重取的可达集 = `K7/K8/K9` 与「保持 `blocked:K7c`」，`K1/K2` 列在契约里是字面读表的结果，不是重取语义。`K7` 只认「非代码区 ∧ 误报」，非代码区不走 `crossLayer` 分叉；双路 ∧ 三重门成立 ∧ 非代码区 ∧ 真违规 ⇒ 上表无对应行 ⇒ `X0`。

**四条 fail-closed 出口统一以 `AssertionError` 表达**：结论为空、上表无对应行（`X0`）、`Result` 同时具空或同时具值、`K7c` 重取越界或撞上 `K7d`。测试侧只捕获 `AssertionError`，不引入专用异常类型。

**R1 评审期文档（过程档案）的落点**：`contract_m0a.md` 与 `slices-manifest.json` 属 sprint 过程档案（仓库含内部规范与带客户名的数据集，此二件不入库）。Q11 的「每条不变量都有判据与负例」与 AC-M0A-05-1 的「规格行数」直接对它们求值，故在 R1 归档时于工作区根留 `contract-m0a.md` / `specification-m0a.yaml` / `slices-manifest-m0a.json` 三份副本（已 exclude，不入库）；原位置与副本**都不存在**时才整体跳过，存在则照常判红。两份文档与规格文本是**过程产物，不构成运行期门禁**，故不以第二权威副本的形式入库。硬编码数值、fail-closed 条数、启动清单、矩阵 ID 与 DocNumeric 的机检**不受影响**，仍然全量执行。同理，surefire 报告在运行模式下若不落盘（如 `-Dtest=类#方法`），「真实报告分母」用例跳过并把失败面收敛到反射枚举；报告存在则格式错误仍 fail-closed。

### 8.9 环境与代际（Q09）

`WHALEAUDIT_GATE_ENV` 用 `System.getenv`；`jdk.compiler` 可用性用 `ToolProvider.getSystemJavaCompiler() != null`（结论写入证据，不参与判定分支之外）；JUnit 代际 = `Class.forName("org.junit.jupiter.api.Test")` 探针 + surefire 生效版本读取，二者皆缺 → 红。

### 8.10 Git 环境前提（可行性 FC-02）

断言只依赖 `f5fdf19` 的固定对象，不依赖 `autocrlf`：`git diff`/`ls-tree`/`cat-file` 三者都带 `-c core.autocrlf=false`；Git 版本下限记为本机实测版本并在失败信息中打印 `git --version`（不设硬性版本断言，只作证据）。
