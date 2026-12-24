# M0-lite 架构约束加固 — 设计文档

> Sprint：sprint-20261112-73 ｜ worktree：sprint-2026-11-12-02 ｜ 基线：main @ 0cd7a27（VERSION 0.8.4.0）
> 需求契约：`.sprint-state/phase-outputs/requirements-statement.md`（Round 8，R1 三席 100% APPROVED）
> 本文裁决 R1 下放的全部解析机制 + 两个开放分叉，是 R2 设计评审与 BUILD 实现的唯一机制权威。
> 包名 `io.github.boyingliu01.whaleaudit`；源码位置相对 `whaleaudit-core/src`；所有锚点行号已对 0cd7a27 逐字取证。

## 0. 设计原则（继承需求共用约定 c）

1. **纯增量**：只新增测试代码 + D3 一行 docs；不改主源码逻辑、不改 `ArchitectureConstraintTest` 现有 9 个 @Test 与方法体、不改 `architecture.yaml`、绝不改 `.ccn-baseline.json`。
2. **复用既有机制，不新发明**：D1 复用 `ArchitectureConstraintTest` 的 `globMatches`/`matchesAnyPath`/`relativeUnixPath`/`listMainJavaFiles`；D2 照 `MetricsDocConsistencyTest` 的「纯文本提取 + 双向 removeAll + resolveRepoRoot + 两次 indexOf 避 REDOS」范式。
3. **fail-closed**：0 文件/0 行/0 ID、锚点 0 或 >1 处、结构歧义、非字面量初始化器 → 一律失败不跳过；失败信息带类别标签「代码违规」或「解析契约失效→改门禁」+ 点名文件/锚点/实际读到内容 + 机器可操作修复动作。
4. **禁 REDOS**：新增正则不得含嵌套/重叠量词；定位优先 indexOf/substring/split（照 E13 两次 indexOf）。
5. **ID 取字面量**：规则 ID 一律取源文件 `static final String ID = "WHxxx"` 字面量，不按文件名编码、不按 `id()` 文本。
6. **机制下放本文裁决**：探针派生公式、文本起止锚、static 块定位、表行谓词、README 锚口径、canonical 逐字符、规范化步骤、共享辅助落点与 CCN 计数——均在本文锁定。

## 1. 分叉裁决

### Fork 1 — D2 访问机制：活体 API vs 纯文本 → **裁决 B（纯文本，四侧统一）**

**裁决**：磁盘侧、AST 注册表侧、默认级别侧、文档侧**全部纯文本提取**，gate 包零主源码 import（保 E14）。

**理由（证据链，非偏好）**：
- **AC-03.2 已强制级别侧纯文本**（禁活体 `load()`，因 E10：`test-whale-audit.properties` 污染 oracle+WH001=warn，活体不可作权威）。若 AST 侧选活体 `defaults()`，则成「一侧活体 + 三侧文本」的不一致混合，违背范式统一。
- **范本本身即纯文本**：`MetricsDocConsistencyTest.extractKnownLeafTypes`（:82-101）读 `RuleSupport.java` **源文本**的 `KNOWN_LEAF_TYPES =` 块，而非活体 `RuleSupport.KNOWN_LEAF_TYPES`。brief 明令「照此范本，不要新发明机制」→ 纯文本就是既有机制。
- **保 E14**：14 个 gate 测试无一 import 主源码。选 B 无偏离，无需 R2 登记权衡，无需把测试移出 gate 包，无 feas FC-04 等价证据负担。
- **抗例外 sprint 对撞**：例外 sprint 正在改 `RuleConfigLoader`（加 `knownRuleIds()`）。活体 `getRules()` 依赖其 load 行为；纯文本只读 `DEFAULT_RULE_LEVELS` static 块的 9 个 `m.put` 字面量（例外 sprint 不动这 9 行），锚点稳定。

**AC-02.8 语义等价契约论证（B 机制 ≡ 活体 defaults()）**：
- `defaults()` 返回 `DEFAULT_RULES = Collections.unmodifiableList(Arrays.<WhaleRule>asList(new Whale001…(), …, new Whale008…()))`（WhaleRules:21-29）。运行期列表元素与文本块内 8 个无参构造调用一一对应。
- 每元素 `.id()`：001/002/003/005 直接 `return ID;`；004/006/007/008 经 `AbstractDmlRule.id()`（:60-63）委托 `ruleId()` 返回子类 `ID` 常量。8 类均持 `public static final String ID = "WH00X";`（逐类取证：001:29/002:39/003:41/004:35/005:44/006:33/007:29/008:27）。
- 故「文本取构造类名 → 读该类 ID 字面量」产出的 ID 集合 == 「活体 defaults() 逐 .id()」产出的 ID 集合。两机制同语义，B 不改语义。
- **登记限制（与范本一致）**：提取契约假定 asList 块内为纯无参构造调用。块内若出现注释/嵌套括号/非构造行 → fail-closed（不静默跳过），降级人工修复解析器。此限制范本同样接受（`CLASS_LITERAL` 正则会命中注释内 `.class`），非 B 独有缺陷。
- **对类名/ID 偏差鲁棒（R2 arch MC-04 / feas FC-M2）**：机制取 **ID 字面量值**而非类名，故「类名与 ID 值不对应」（如 Whale001 持 `ID="WH009"`）下文本侧与活体 `.id()` 仍取同一字面量，等价不破；「同类多 ID 常量」由 `extractIdLiteral` 恰 1 命中校验（>1→fail-closed）兜底。等价性前提（asList 块纯无参构造、8 类均持 `public static final String ID` 字面量、块内无注释/嵌套）登记为**解析契约**而非运行期语义保证；负例覆盖注释/嵌套括号/非字面量 ID/重复 ID（§3.5 REQ-02）。

### Fork 2 — D1 探针集：真实文件 ∪ 派生探针 → **裁决 A（已收敛，确认）**

真实主源码文件扫描（满足 AC-01.3「扫真实文件 + 0 文件 fail-closed」）∪ 每条声明 path 派生探针（捕获尚未被真实文件实现的潜在重叠）。两者并集，缺一不完整。

### Fork 3 — D2 文档表定位：内容锚 vs 哨兵 → **裁决 A（内容锚）**

**裁决**：用内容锚（使用手册标题前缀 / 试用指引表头行），**不引入哨兵**。

**理由**：AC-04.5 已锁内容锚且要求恰好 1 处；E12 实测两表当前均单行三列**无哨兵**。选哨兵（B）须向两份文档**新增** `<!-- …:start/end -->` 标记，超出 D3「只补 README 一行」的 docs 范围，且与「纯增量、最小化文档改动」冲突。内容锚零文档改动即可定位。
- 使用手册锚＝标题前缀 `### 4.5 规则清单`（:239，章节号 4.5 固定锚、不内嵌规则号，扩规则改标题仍命中）。
- 试用指引锚＝表头行 `| 规则 | 检查什么 | 默认级别 |`（:235，该文件无「规则」标题）。
- **两表 col2 表头不同**（使用手册「检查内容」:241 vs 试用指引「检查什么」:235），故必须各用其锚，不能用统一表头锚。

### Fork 4 — README 修复 → **裁决 A（已收敛，确认）**：D3 补 README:531「MVP 规则默认级别」句的 WH009=off（详见 §4）。

### Fork 5 — D2 落点 → **裁决 A（已收敛，确认）**：D1 新增 @Test 入 `ArchitectureConstraintTest`；D2 新建 `RuleInventoryConsistencyTest`（@Test）+ `RuleInventoryParser`（package-private static 提取器，注入缝）。

## 2. D1 层 paths 两两不相交（REQ-M0L-01）

### 2.1 落点与复用

全部新增于 `ArchitectureConstraintTest` 类内部（同包同类，可直接调其 private static 辅助）。新增 2 个 @Test + 若干 private static 辅助；**现有 9 个 @Test 与所有现有方法体逐字不动**（AC-01.7，git diff 为证）。

复用：`globMatches`（:331-340）、`matchesAnyPath`（:317-325）、`relativeUnixPath`（:369-377）、`listMainJavaFiles`（:357-367）、`ArchitectureDeclaration.load`（ARCHITECTURE_YAML = `Paths.get("..","architecture.yaml")`）。

### 2.2 探针派生公式（AC-01.3，穷尽性论证）

`globMatches` 语义（:331-340）：剥 `whaleaudit-core/` 前缀 → `moduleRelative`；尾部 `/**` → `dir = moduleRelative 去 "/**"`，命中条件 `path.equals(dir) || path.startsWith(dir+"/")`；否则精确文件 `path.equals(moduleRelative)`。`path` 为**模块根相对**（`src/main/java/…`）。

**派生公式**（每条声明 path 产 1 探针，字符串比较，不做磁盘 IO）：
1. 剥前缀：`moduleRelative = raw.startsWith("whaleaudit-core/") ? raw.substring(15) : raw`（15 = `"whaleaudit-core/".length()`）。
2. **形态校验（先于派生，AC-01.3）**：`moduleRelative` 必属｛尾部 `/**`、尾部 `.java` 精确文件｝之一；其他（单星 `*`、中段 `**`、无 `/**` 的目录）→ fail-closed 点名该 path「不支持的 glob 形态，改门禁或收窄为 /** 或精确 .java」。
3. 尾部 `/**`：`dir = moduleRelative.substring(0, len-3)`；`probe = dir.isEmpty() ? "M0LProbe.java" : dir + "/M0LProbe.java"`（根 `/**`→`M0LProbe.java`；非空 dir→`dir/M0LProbe.java`）。
4. 精确 `.java`：`probe = moduleRelative`（原样）。

探针文件名 `M0LProbe.java` 为合成名，无需物理存在（AC-01.3）。

**穷尽性论证（technical mC-03 / arch mC-01：探针算法与 globMatches 同构）**：
- 两尾部 `/**`（dirA/dirB）重叠 ⟺ 一 dir 是另一 dir 的**目录级前缀**（含相等：dirB==dirA 或 `dirB.startsWith(dirA+"/")`；**非纯字符串前缀**——`a/b` 与 `a/bc` 是字符串前缀但子树不相交、探针不双命中，arch mc-02）。设 dirB 更深（dirB = dirA+"/x"），则 **dirB 的探针** `dirB+"/M0LProbe.java"` 同时 `startsWith(dirA+"/")` 与 `startsWith(dirB+"/")` → 被两层命中 → 检出。dirA==dirB 时两探针相同亦检出。非目录级前缀关系 → 子树不相交 → 无探针被双命中（无误报）。
- 精确文件 E vs glob B：重叠 ⟺ `pathE.equals(dirB) || pathE.startsWith(dirB+"/")`。**E 的探针 = pathE**，`matchesAnyPath(B, pathE)` 恰为此条件 → 检出。
- 精确 E1 vs 精确 E2：重叠 ⟺ pathE1==pathE2，E1 探针检出。
- 故「每 path 一探针 × 对全部层求命中层名集合」对 globMatches 支持的两形态**穷尽**。真实文件扫描为冗余保险 + 满足 AC-01.3 扫真实文件要求。
- **探针名碰撞非问题（R2 tech MC-04）**：探针 `M0LProbe.java` 是纯路径字符串，仅用于测层命中；若恰与某真实文件同路径，该路径已在 realFiles 中，并集去重后仍只测一次层命中，不改变哪些层匹配它 → 不影响不相交判定（无误报亦无漏报）。无需追加后缀。
- **cache 同层双路径合法（AC-01.8）**：命中层名收集为 `Set<String>`（层名去重），cache 的 cache/**+fingerprint/** 命中同一层名 "cache" → set.size()==1 → 不报。相交判定只看**不同层名**数 ≥2。

### 2.3 正向 @Test 算法

`@Test m0lReq01LayerPathsArePairwiseDisjoint()`：
1. `decl = ArchitectureDeclaration.load(ARCHITECTURE_YAML)`（解析失败 fail-closed）。
2. `realFiles = listMainJavaFiles()`；`assertTrue(!realFiles.isEmpty(), "0 主源码文件 fail-closed")`（AC-01.4）。
3. 校验每层 `paths()` 非空（AC-01.4）；校验每 path 形态（§2.2 步骤 2）；**校验层名唯一（R2 arch mc-03）**：`decl.layers()` 层名不得重复，重复 → fail-closed「层名重复，Set 去重会漏报跨层重叠」（否则同名两层被 Set 合并为 1 而漏报相交）。
4. `probes = deriveProbes(decl)`（§2.2）；`allPaths = realFiles 的 relativeUnixPath ∪ probes`，比较前统一 `replace('\\','/')`。
5. `overlaps = findOverlaps(decl, allPaths)`：对每 path 求 `matchingLayerNames(decl, path)`，size≥2 → 记所有层对 + 该 path。
6. `overlaps` 空 → 通过；非空 → 按 §2.4 失败信息 fail。

### 2.4 失败信息（AC-01.5）

- 每条冲突＝`(layerA, layerB, path)`，layerA<layerB 字典序；全体按 (layerA, layerB, path) 字典序排序。
- 最多列 20 条；超出附「另有 N 条」（**N = overlaps.size() − 展示数，精确剩余非估算**；BUILD 加单测断言 N 精确，technical mC-07 / R2 feas FC-N1）。
- 每条带两修法：「收窄 glob（把宽层 paths 改为不覆盖该 path 的子目录）/ 调层序（把更具体的层排在宽层之前——但注意本门禁要求不相交，调序只是临时缓解，根因是收窄）」。
- 类别标签：真实文件冲突＝「代码违规或声明过宽」；纯探针冲突＝「声明潜在重叠（尚未被真实文件触发）」。
- **AC-01.3/feas FC-07 边界**：本 sprint 只**报告**冲突，不改 architecture.yaml。若真实冲突出现 → 视为基线前提（E4 两两不相交）失效 → 暂停升级用户，不通过改 yaml 绕过门禁。

### 2.5 合成负例（AC-01.6，内存构造，零仓库写入）

`@Test m0lReq01SyntheticOverlappingPathsAreRejected()`：用 E3 package-private 构造器 `new LayerSpec(name, paths, allowedImports)` + `new ArchitectureDeclaration(layers, forbidden)` 在内存构造声明（同 gate 包可访问），调 `findOverlaps` 断言检出。沿用 `syntheticSqlReverseImportsAreRejected` 范式（合成入参，不写违规 YAML/源码进仓库或真实扫描路径）。

必覆盖组合（AC-01.1）：
1. **前缀嵌套 + 宽层排序在前**：层 "wide" paths=`["whaleaudit-core/src/main/java/io/github/boyingliu01/whaleaudit/**"]` 排在层 "filter" paths=`["…/whaleaudit/filter/**"]` 之前 → filter 探针被双命中 → 检出 (filter, wide)。证明静默提权路径被抓。
2. **根 `/**`**：宽层 dir 为 whaleaudit 包根（同上 wide），与任一子层重叠 → 检出。
3. **cache 多路径合法**：层 "cache" paths=`["…/cache/**","…/fingerprint/**"]` 单层 → findOverlaps 空（不误报，AC-01.8）。
4. **精确文件 vs glob 前缀重叠**：层 "exact" paths=`["…/rules/Whale001NoWhereUpdateDelete.java"]` + 层 "rules" paths=`["…/rules/**"]` → exact 探针被双命中 → 检出。
5. **精确 vs 精确**：两层同指 `…/rules/Whale001NoWhereUpdateDelete.java` → 检出。
6. **>20 对冲突截断**：构造 ≥21 对冲突的合成声明（如 21 个精确文件层两两重叠，或一个宽层 + 21 个子层），断言失败信息恰列 20 条 + 「另有 N 条」且 N 精确（technical mC-07）。
7. **形态 fail-closed**：path=`"…/rules/*"`（单星）或 `"…/r**les/**"`（中段 **）→ deriveProbes 抛 AssertionError 点名形态契约。
8. **层名重复 fail-closed（R2 arch mc-03 / G20）**：内存构造两个同名层（如两 "rules"）→ 正向 @Test 的层名唯一校验抛 AssertionError「层名重复」（防 Set 去重漏报跨层重叠）。

### 2.6 CCN 预算（AC-07.3，天花板 10）

| 方法 | 估算 CCN | 拆分策略 |
|---|---|---|
| `matchingLayerNames(decl, path)` | ~3（loop+if） | 无需拆 |
| `probeForPath(raw)` | ~5（剥前缀 if + 形态 if/else + dir.isEmpty 三元） | 形态校验抽 `validatePathForm` 若超 |
| `deriveProbes(decl)` | ~4（双 loop + 调 probeForPath） | 无需拆 |
| `findOverlaps(decl, paths)` | ~5（loop + matchingLayerNames + size≥2 + 内层配对 loop） | 配对抽 `pairsOf(names)` 若超 |
| 正向 @Test | ~7（编排 + fail 分支） | 失败信息构建抽 `formatOverlaps` |
| 负例 @Test | ~8（7 场景） | 每场景抽 `assertOverlapDetected(decl, expected)` / `assertNoOverlap(decl)` 辅助，主方法只编排 |

共享辅助 CCN 计数口径（feas FC-14）：每个 private static 方法独立计 CCN；三元运算符计 1 分支；`&&`/`||` 各计 1。超标即拆子方法，不改 `.ccn-baseline.json`。

## 3. D2 规则清单跨产物一致性（REQ-M0L-02–06）

### 3.1 落点与结构

- **`RuleInventoryConsistencyTest`**（新建，gate 包）：承载 @Test（每 REQ ≤3，正向+负例+边界），只做编排与断言，不含解析逻辑。
- **`RuleInventoryParser`**（新建，gate 包，`final class`，private 构造器）：承载全部 package-private static 提取器 + 共享辅助。**这就是 AC-02.5 注入缝**：每个提取器接受 `String`（源文本）或 `Path` 入参，负例经此缝注入合成文本，不读固定磁盘路径、不暴露生产内部状态。
- 零主源码 import（Fork 1=B，保 E14）。

### 3.2 共享辅助（RuleInventoryParser 内，六提取器共用一份）

| 辅助 | 签名 | 算法 | CCN |
|---|---|---|---|
| `resolveRepoRoot()` | `static Path` | 照 E13（MetricsDocConsistencyTest:121-133）：自 `user.dir` 向上找同含 `whaleaudit-core`+`whaleaudit-demo` 的祖先，找不到抛 AssertionError | ~3 |
| `readText(Path)` | `static String` | `new String(Files.readAllBytes(p), UTF_8)` | 1 |
| `normalizeId(String)` | `static String` | §5 规范化，**保留大写** | ~4 |
| `normalizeLevel(String)` | `static String` | §5 规范化 + 小写 | ~5 |
| `extractIdLiteral(String classSource, String className)` | `static String` | §3.3.1 ID 字面量提取 | ~5 |
| `classNameToRuleId` | — | **不采用文件名编码**；ID 一律经 `extractIdLiteral` 读源文件常量（AC-02.2） | — |

**resolveRepoRoot 落点裁决（arch mC-03 / feas FC-02）**：按既有 gate 约定**每测试自带一份**——现 7 个 gate 测试各有 private resolveRepoRoot（DocNumeric:226 / Exemption:301 / JvmConfigGuard:140 / Metrics:121 / PgRealProfile:133 / PostgresChecklist:261 / RuleSupportDispatch:307），jscpd（minTokens 70 / threshold 5%）基线容忍。D2 在 RuleInventoryParser 内放**一份**供六提取器共用，不新增跨类重复，不重构范本（保 AC-07.6 兄弟门禁逐字绿）。**回退方案**（若 jscpd 因第 8 份触阈，实测不会）：抽 `GatePaths.resolveRepoRoot()` 共享类并令 MetricsDocConsistencyTest 委托（test-only 重构，行为不变）。

### 3.3 六提取器（逐个锚点 + 算法 + fail-closed）

#### 3.3.1 磁盘实现侧 `extractDiskRuleIds(Path rulesDir)`（REQ-02）

1. 枚举 `rulesDir` 下 `*.java`（IO）；0 文件 → fail-closed。
2. **实现谓词（AC-02.1 四条件全满足）**：① 在 rules 包；② 文件名匹配 `Whale[0-9]{3}[A-Za-z0-9]*\.java`（编号无关，覆盖 WH001–WH999，扩 WH033 不误伤）；③ 类声明非 abstract；④ 类声明 `implements WhaleRule` 或 `extends AbstractDmlRule`。
   - 类声明取证：`public class Whale00X… implements WhaleRule`（001:27/002:37/003:39/005:42）或 `extends AbstractDmlRule`（004:33/006:31/007:27/008:25）。
   - 6 基础设施类（RuleSupport/AstWalker/DispatchRegistry/AbstractDmlRule/RuleAuditHook/WhaleRules）因文件名不匹配 `Whale[0-9]{3}*` 天然排除；AbstractDmlRule 另为 abstract（双保险）。
3. 对每个实现类读源文本 → `extractIdLiteral` → diskRuleIds。
4. **`extractIdLiteral(classSource, className)`**：锚定行首修饰符（容忍空白/tab 缩进，mC-05）的 `[public] static final String ID = "WHxxx";`。
   - REDOS-safe 正则：`(?m)^[ \t]*(?:public[ \t]+)?static[ \t]+final[ \t]+String[ \t]+ID[ \t]*=[ \t]*"(WH[0-9]{3})"[ \t]*;`（量词均被固定关键字分隔，无嵌套/重叠；`[ \t]*` 有界）。**public 设为可选组 `(?:public[ \t]+)?`，与文字描述 `[public]` 一致（R2 arch mc-01）**：当前 8 类均 public，未来非 public 的 ID 声明亦提取，不静默 fail-closed；行首锚 + `= "WHxxx";` 尾部仍排除 Javadoc/注释伪声明。
   - 恰 1 处命中 → 取 group(1)；0 处 → fail-closed 点名 className「找不到 ID 字面量常量，命名契约或提取契约失效」；>1 处 → fail-closed「ID 常量重复声明」。
   - 初始化器非字面量（表达式/拼接/引用，如 `ID = PREFIX+"001"`）→ 正则不命中（要求 `"WHxxx"` 纯字面量）→ fail-closed。
   - 注释/字符串内伪声明：匹配前先过 `stripComments` 剥去 `//` 与 `/* … */`（含顶格块注释），再施行首锚正则——Javadoc 行（` * …public static final String ID…`）与**无星号顶格块注释内的伪声明**都不命中（BUILD 期盲审补强：仅靠 `^[ \t]*` 行首锚挡不住 `/*` 换行后顶格书写的伪声明）。
   - 实现落地口径（偏差登记）：行首/关键字间空白类实作 `\\s` 而非本节字面的 `[ \t]`。原因＝SpotBugs REDOS 启发式对「可选量词组 `(?:public…)?` 邻接 `[ \t]` 类量词」判红，而 gate 包既有已知安全写法即 `\s`（ArchitectureConstraintTest:64、DocNumericConsistencyTest、MetricsDocConsistencyTest）；`(?m)` 下伪声明能否命中取决于其自身行首，`\s` 与 `[ \t]` 在此等价，注释防护由上一条的 `stripComments` 承担。不靠豁免、不动 exemptions.yaml。
5. diskRuleIds 空 → fail-closed。

#### 3.3.2 AST 注册表侧 `extractAstRuleIds(String whaleRulesSource, Path rulesDir)`（REQ-02，Fork 1=B 文本机制）

1. **起锚**：`indexOf("Arrays.<WhaleRule>asList(")`（E5 泛型见证，WhaleRules:21）。**计数须恰 1 处**（BUILD 期盲审补强）：0 处 → fail-closed 点名文件+锚「DEFAULT_RULES 列表锚缺失，重构后同步提取契约」；>1 处 → fail-closed「多列表块归属歧义」，不静默取首个块。
2. **止锚**：`indexOf("));", start)`（asList 闭 + unmodifiableList 闭 + 分号）；<0 → fail-closed「列表未闭合」。今 8 个无参构造 `new Whale00X()` 内无 `))`，故首个 `));` 即真列表尾；该事实**不作为静默前提**，而由步骤 3 的嵌套括号检测显式守住（AC-02.8「多 )); 歧义 fail-closed 不提前截断」）。
3. **块内歧义 fail-closed（AC-02.8）**：块 substring 内若含 `//` 或 `/*` → fail-closed「asList 块含注释，结构歧义，人工修复解析器」；含嵌套 `asList(` → fail-closed；**含 `))` → fail-closed「块含嵌套括号，首个 `));` 非真列表尾（提前截断歧义）」**——带参/工厂式构造（`named(new Whale002())`）会让首个 `));` 落在块内，届时旧行为会把「注册了无实现/实现了未注册」报成假因，现按契约报结构歧义。
4. 提取构造类名：REDOS-safe 正则 `new[ \t]+(Whale[0-9]{3}[A-Za-z0-9]*)[ \t]*\([ \t]*\)`（无参构造）；0 命中 → fail-closed。
5. 每类名 → 定位 `rulesDir/<className>.java` → `extractIdLiteral` → astRuleIds（与磁盘侧同一 ID 归约，AC-02.2/02.8）。
6. astRuleIds 空 → fail-closed。

#### 3.3.3 默认级别侧 `extractDefaultRuleLevels(String ruleConfigLoaderSource)`（REQ-03/04/05 依赖，AC-03.6）

返回 `Map<String,String>`（ID → ViolationLevel 常量名，如 "WH001"→"ERROR"）。
1. **声明锚（R2 arch mc-04 强化）**：`indexOf("DEFAULT_RULE_LEVELS")` 首次出现后，**校验所在行为独占行字段声明**——该行 trim 后须以访问修饰符/`static` 开头、以 `DEFAULT_RULE_LEVELS;` 结尾（:75 `private static final Map<String,ViolationLevel> DEFAULT_RULE_LEVELS;`），而非注释行（`//`/`*` 前缀）或块内引用（如 `buildRuleConfigs` 的 `DEFAULT_RULE_LEVELS.keySet()`）。若首次出现非字段声明 → 顺延找下一处直至命中独占行声明；无命中 → fail-closed「DEFAULT_RULE_LEVELS 字段声明锚误定位」。锚后须紧邻 static 块且其间仅空白/注释（步骤 2 强校验）。
2. **static 块定位（两次 indexOf 照 E13，feas FC-04）**：自声明锚后 `indexOf("static {")`（E6：全文仅 1 个 static 块 :77）；块止 `indexOf("}", staticStart)` 配平——**用括号计数法**找匹配闭括号（从 `static {` 的 `{` 起，depth=1，逐字符遇 `{`+1 遇 `}`-1，depth==0 即块止），避免块内嵌套（今无嵌套，但计数法对未来嵌套 fail-safe）。
   - **多/错 static 块 fail-closed**：若声明锚前已出现 `static {`，或全文 `static {` 计数 >1 → fail-closed「DEFAULT_RULE_LEVELS static 块定位歧义，人工修复」。
   - **块前新增代码 fail-closed**：校验声明锚与 static 块之间只允许空白/注释（今 :75→:77 仅空行）；若插入其他语句 → fail-closed。
3. **块内 put 解析**：REDOS-safe 正则 `m\.put\([ \t]*"(WH[0-9]{3})"[ \t]*,[ \t]*ViolationLevel\.([A-Z]+)[ \t]*\)`；逐命中取 ID + 级别常量名。
   - 重复键 → fail-closed 点名 ID；0 条 → fail-closed；非字面量键/值 → 正则不命中 → 若 put 行数与命中数不符 → fail-closed「结构歧义」。
4. **末行校验**：块后须紧接 `DEFAULT_RULE_LEVELS = Collections.unmodifiableMap`（:90，E6）；缺失 → fail-closed「赋值锚缺失」。
5. 今产出 9 条：WH001=ERROR/WH002=WARN/WH003=ERROR/WH004=WARN/WH005=WARN/WH006=WARN/WH007=WARN/WH008=OFF/WH009=OFF（:79-89）。

#### 3.3.4 计划级侧 `extractPlanRuleIds(Path explainDir)`（REQ-03，AC-03.3）

1. 枚举 explain 包全部 `*.java`（含嵌套类同文件）；0 文件 → fail-closed。
2. 每文件扫**全部** `[修饰符] static final String RULE_ID = "WHxxx"` 字面量常量（同文件多常量全取）。
   - REDOS-safe 正则：`(?m)^[ \t]*(?:public[ \t]+)?static[ \t]+final[ \t]+String[ \t]+RULE_ID[ \t]*=[ \t]*"(WH[0-9]{3})"[ \t]*;`（public 可选，与 §3.3.1 统一，R2 arch mc-01；空白类实作同 §3.3.1 落地口径＝`\s`）。**字面量与「声明存在但非字面量」两次计数均在 `stripComments` 之后进行**（BUILD 期盲审补强）：否则被注释掉的 `// String RULE_ID = OLD;` 会只进声明计数、造成「非字面量」误报。
   - 非字面量 → 不命中 → 若该文件有 `RULE_ID` 声明但无字面量命中 → fail-closed 点名类「RULE_ID 非字面量，改契约」。
3. 0 个 planRuleIds → fail-closed（E7 今 1 处：PlanRuleEvaluator:39 `RULE_ID="WH009"`）。
4. **不硬编码 "WH009"**：未来新增同形态常量自动纳入；注释/字符串内伪声明由 `stripComments` + 行首锚 + 字面量尾部共同排除。

#### 3.3.5 文档表侧 `extractDocTable(String docText, String anchor, String label)`（REQ-04，AC-04.5）

返回 `Map<String,String>`（ID → 规范化级别）。两表各调一次（anchor 不同）。
1. **锚定位**：`indexOf(anchor)`；统计出现次数（用 indexOf 循环计数，非正则）；0 或 >1 → fail-closed 点名 label+anchor「内容锚须恰 1 处」。
   - 使用手册 anchor=`"### 4.5 规则清单"`；试用指引 anchor=`"| 规则 | 检查什么 | 默认级别 |"`。
2. **表体截取**：自锚后起，逐行收集；遇首个空行后的非表行（不以 `|` 开头）即表止（两表后均接空行 + `>` blockquote，E12 :252/:246）。
3. **行分类谓词（feas FC-08 / arch mC-04）**：
   - 表头行：含 anchor 表头文本（试用指引）或锚后首行（使用手册标题下首行 `| 规则 | 检查内容 | 默认级别 |`）→ 跳过。
   - 分隔行：剥空白后匹配 `^\|?[\s:|-]+\|?$` 且仅含 `-`/`:`/`|`/空白（覆盖 `:---`/`:---:`/`---:` 对齐变体）→ 跳过。REDOS-safe：用字符集判定（逐字符属 {-,:,|,空白}）而非量词正则。
   - 数据行：以 `|` 开头（容忍前导空白/tab）→ 解析。
   - 表间分隔/空行 → 表止。
4. **数据行解析（单行三列假设，E12 已实测）**：按 `|` split → 去首尾空段 → 须恰 3 列；列数≠3 → fail-closed 点名行内容。
   - 列1 → `normalizeId` → 须匹配 `WH[0-9]{3}`（规范化后才校验，避免反引号包 ID 先判红，AC-04.2）；不匹配 → fail-closed「非 ID 数据行」。
   - 列3 → `normalizeLevel` → 须 ∈ {error,warn,off,info}（AC-04.3）；否则 fail-closed 点名 doc/行/token。
   - 列2 描述**不解析**（盲区①）。
5. 重复 ID → fail-closed；数据行数≠ID 数 → fail-closed；0 数据行 → fail-closed（AC-04.4）。
6. **失败信息区分类别 + 打印原始行（R2 feas FC-M6 / tech MC-03）**：列数≠3 / 分隔行变体不识别 / 表止异常 / 锚 0 或>1 ＝「**表结构解析契约失效→改门禁**」；列1 非 `WH[0-9]{3}` / 列3 级别未知 token / 重复 ID ＝「**文档内容违规→改文档**」。每条点名 doc 文件 + 行号 + **原始行内容**（便于调试行首空白/Tab/未转义管道符）；行首匹配容忍前导空白与 Tab（`^[ \t]*\|`）。

#### 3.3.6 README 侧（REQ-05）

**`extractReadmeRuleCount(String readmeText)`（AC-05.1）**：
- REDOS-safe 正则 `([0-9]+) 条规则` 全文匹配（阿拉伯数字+空格+条规则；中文「八/九条规则」、「每条规则」不匹配）。
- 统计命中数：恰 1 → 十进制解析 group(1)；0 或 >1 → fail-closed 列出所有位置 + 改写指引「保持恰一处 [0-9]+ 条规则」+「检查是否位于代码块内」提示（不排除代码块/注释＝fail-closed 安全口径，technical mC-01）。
- 今恰 1 处 :83「9 条规则」（已取证）。

**`extractReadmeMvpLevels(String readmeText)`（AC-05.2）**：
- **句锚**：`indexOf("MVP 规则默认级别：")`；恰 1 处（0 或 >1 → fail-closed）；今 :531。
- **锚匹配口径（feas FC-06）**：行内包含（`indexOf` 全文），因该句今为行首无前导空白；为容忍未来加粗/列表/行首空白，取锚后子串至**该行行尾**（`indexOf('\n', anchorStart)`，无换行则至文本尾）；**跨行折行 fail-closed**：若锚后子串在到达句末 `。` 前遇换行 → fail-closed「MVP 句须单行不折行」。
- 取锚后至行尾子串，截到首个 `。`（句号）止；按 `、`（中文顿号）split 得元素列表。
- 每元素：剥 `（…）`/`(…)` 括注（§5）→ 须匹配 `WH[0-9]{3}=<level>`（indexOf('=')  split）；ID 经 normalizeId 保留大写，level 经 normalizeLevel 小写；不匹配 → fail-closed 点名元素。
- 重复 ID/0 元素 → fail-closed。
- 今 8 元素（漏 WH009），D3 补后 9 元素（§4）。:85 能力一览散文非本句锚（不含「MVP 规则默认级别：」前缀）不匹配。

#### 3.3.7 配置示例侧 `extractPropertiesRuleIds(String propsText, String label)`（REQ-06）

返回 `Set<String>`（示例 ID）。core/demo 各调一次。
1. 逐行处理（split `\n`，剥 `\r`）；**注释行与生效行都提取**（E11 形态不对称：core 全注释、demo 全生效）。
2. 剥行首注释标记：若行 trim 后以 `#` 开头 → **逐层**去全部前导 `#` 及其后空白得 `effective`（`## whale.audit.rule.…` 与 `# …` 同形，BUILD 期盲审补强：只剥一层会把双井号注释误判成「前缀不符」）；否则 `effective` = 行 trim。
3. **词干过滤（AC-06.5）**：`effective` 须含规则词干 `whale.audit.rule`（indexOf）；不含 → 忽略（散文注释含 WHxxx 但无词干 → 不误报）。
4. **键值切分**：`indexOf('=')`；无 `=` → 该行非 key=value（纯散文）→ 忽略（但含词干却无 `=` 属 near-miss，见步骤 6）。key = `=` 前子串 trim，value = `=` 后子串。
5. **只对键位置含 WH[0-9]{3} 的行施 canonical（AC-06.1，feas FC-03）**：key 须含 `WH[0-9]{3}`；WHxxx 仅在 value 或散文 → 不触发 canonical。
6. **canonical 逐字符判定（AC-06.1，technical mC-02 构建期强校验）**：
   - 前缀：key `startsWith("whale.audit.rule.")`（E9 单数 RULE_KEY_PREFIX）；否 → near-miss「前缀不符」（复数 `whale.audit.rules.` 必被拒，AC-06.4）。
   - 剥前缀后 rest：`indexOf('.')` 须 >0 且非末位（ID 后须有 `.`+property）；rest=`WH001`（无 property 尾部）→ 结构不符 fail-closed（AC-06.4）。
   - ID = rest 首段，须匹配 `WH[0-9]{3}`；property = 其后段，非空。
   - **恰一个 `=`**：key/value 内不得再有 `=`（`indexOf('=')` 后再 indexOf 须 -1）；`=` 两侧无空格/制表符（原始行 `=` 前后字符非空白）；键值无引号（不含 `"`/`'`）；无续行（行尾非 `\`）；value trim 后非空。
   - 任一不满足 → fail-closed 点名该行 near-miss + 修复指引「改为 键=值，等号两侧无空格/无引号/无续行」。
7. 取 ID 入集合（**门禁只取 ID，不校验 property 名是否属已知集**——`.lvl` 拼写错误属配置加载器职责，登记已知边界，AC-06.4/mC-02）。
8. **逐份 fail-closed（AC-06.2）**：每份提取 0 ID → 失败点名该文件；文件缺失/读取失败/编码异常 → 失败不跳过。
9. 今产出：core={WH001,WH005,WH008}（6 注释行 :63-68）；demo={WH001,WH008}（2 生效行 :7/:10）。

### 3.4 一致性图（断言矩阵，RuleInventoryConsistencyTest 编排）

设 `disk`=3.3.1、`ast`=3.3.2、`levels`=3.3.3（keySet）、`plan`=3.3.4、`docManual`/`docTrial`=3.3.5、`readmeCount`/`readmeMvp`=3.3.6、`propsCore`/`propsDemo`=3.3.7。

| 断言 | 关系 | REQ/AC |
|---|---|---|
| A1 | disk ⟷ ast 双向全等（互 removeAll 空），各 isNotEmpty | 02.4 |
| A2 | levels.keySet() == ast ∪ plan，且 ast ∩ plan == ∅ | 03.1 |
| A3 | plan ∩ ast == ∅（plan 不在 defaults，守 DD-1） | 03.4 |
| A4 | docManual.keySet() == ast ∪ plan 双向 | 04.1 |
| A5 | docTrial.keySet() == ast ∪ plan 双向 | 04.1 |
| A6 | docManual 每 ID 级别 == levels 对应级别（归一后） | 04.7 |
| A7 | docTrial 每 ID 级别 == levels 对应级别 | 04.7 |
| A8 | readmeCount == levels.size()（今 9） | 05.1 |
| A9 | readmeMvp 映射 == levels 映射（归一后全等） | 05.2 |
| A10 | propsCore ⊆ ast ∪ plan；propsDemo ⊆ ast ∪ plan（单向子集） | 06.3 |

级别比较统一规范化（§5）：ID 两侧保留大写，级别两侧 trim+小写（代码侧 ViolationLevel 常量名 ERROR→error，AC-03.7）。

**A9 语义前提显式声明（R2 arch MC-03）**：「MVP 规则」== **全部登记规则**（WH001–WH009，含默认 off 的 WH008/WH009），**非子集**。证据：README:83「9 条规则」、使用手册 §4.5 标题「规则清单（WH001–WH009）」列全 9 行、`DEFAULT_RULE_LEVELS` 9 条；AC-05.2（R1 三席已批）锁 readmeMvp 映射**全等** levels 映射。故 D3 补 `WH009=off` 是**补全漏项**而非语义扩张，A9 全等成立、不过度约束。WH009 虽默认 off 仍是登记规则，须出现在「MVP 规则默认级别」句。若未来「MVP」语义收窄为子集，须**先改 AC-05.2** 再降 A9 为 ⊆（本 sprint 不改需求）。

### 3.5 注入缝与合成负例（AC-02.5/03.5/04.6/05.4/06.6）

全部经 RuleInventoryParser 的 package-private static 提取器注入**合成 String/Path/集合**，不改真实文件。每 REQ ≥1 负例 @Test（多场景合并进同一 @Test 多断言，AC-07.3）：

- **REQ-02 负例**：① 合成 rulesDir 含一个未注册 `Whale099Fake.java`（有 ID 字面量、implements WhaleRule）但 ast 文本无它 → A1 报「实现了未注册」；② 合成基础设施类（`RuleSupport.java`/abstract `AbstractFoo.java`）→ 谓词排除，不误报；③ 合成实现类**无 ID 字面量** / **双 ID 常量** / **非字面量初始化器**（`ID=PREFIX+"001"`）/ **顶格块注释内伪声明** → extractIdLiteral 0/＞1/不命中 fail-closed；④ 合成 ast 文本 asList 块内**含 `//` 注释** / **嵌套 `asList(`** / **嵌套括号 `))`（首个 `));` 落块内）** / **无参构造 0 命中** → 块歧义 fail-closed；⑤ 合成 ast 起锚 `Arrays.<WhaleRule>asList(` 缺失**或 >1 处** / 止锚 `));` 缺失 → fail-closed；⑥ disk/ast 任一侧 **0 ID** → fail-closed。（覆盖 §8 分支表 G7–G11）
- **REQ-03 负例**：① 合成 ast 文本混入 WH009 → A2/A3 报红；② 合成 levels 文本删一个 AST ID（如 WH003）→ A2 报红；③ 合成 levels 文本含 **2 个 `static {` 块** / **声明锚前已有 static 块** → 定位歧义 fail-closed；④ 声明锚与 static 块间**插入其他语句** → 块前新增代码 fail-closed；⑤ 删块后 **`DEFAULT_RULE_LEVELS = Collections.unmodifiableMap` 赋值行** → 末行锚缺失 fail-closed；⑥ 块内**同 ID 两 `m.put`**（重复键）/ **0 条 put** / **put 行数与命中数不符**（非字面量键值）→ fail-closed；⑦ 合成 explain 文件 **RULE_ID 非字面量** / **0 个 planRuleIds** → fail-closed。（覆盖 §8 分支表 G1–G6、G12）
- **REQ-04 负例**：① 删表行 → 代码有文档无；② 加不存在 ID（WH999）→ 文档有代码无；③ 级别改未知 token（`fatal`）→ 04.3；④ 重复 ID → 04.5；⑤ 合法但错误级别（doc WH001=warn vs code error）→ A6/A7 报红；⑥ **嵌套括注** `**off（默认（不报））**` → normalizeLevel indexOf 配对剥外层后内层残留 → token 非 {error,warn,off,info} → fail-closed「括注嵌套，契约失效」（R2 feas FC-N3）；⑦ 数据行**列数≠3**（增/删列）/ **0 数据行** / 锚 **0 或>1 处** → 表结构契约 fail-closed。（覆盖 §8 分支表 G13–G15）
- **REQ-05 负例**：① 删 README WH009 条目 → A9 不全等（另测改级别→「级别不一致」、改条数→「条数不一致」、多列 ID→「README 多 ID」）；② 条数短语改 0 处或 2 处 → 05.1 fail；③ MVP 句锚缺失**或 >1 处** / 锚后缺句末句号 / 句号前跨行折行 → 05.2/05.3 fail；④ 级别未知 token → **复用 REQ-04 断言 AC-04.3**（normalizeLevel 级别白名单，README MVP 句与文档表共用同一规范化，故跨 REQ 复用而非本 REQ 新断言）（R2 arch mc-03）；⑤ 元素非 `WH[0-9]{3}=<level>`（缺等号、ID 位数不足）/ 重复 ID / 0 元素 → fail-closed。
- **REQ-06 负例**：① `whale.audit.rule.WH999.level=warn` → 未知 ID（A10）；② `whale.audit.rules.WH001.level=warn` → 06.4 前缀不符；③ `whale.audit.rule.WH001.level = warn`（等号空格）**或值内多一个 `=`** → 06.1 near-miss；④ `whale.audit.rule.WH001=warn`（缺 property）→ 06.4 结构不符；⑤ 某份无任何规则行 → 06.2；⑥ 注释散文含 WH001 但无词干非 key=value → 不误报；⑦ 值加引号、行尾续行 `\` → 06.1 near-miss；⑧ `## whale.audit.rule.WH001.level=error`（双井号注释）→ 正常提取 WH001，不误判前缀不符。

### 3.6 CCN 预算与拆分（AC-07.3 / feas FC-14）

六提取器各独立 package-private static 方法，单一职责一处产物一提取器。每方法 CCN≤10，超标拆子函数：
- `extractDefaultRuleLevels`：static 块括号计数抽 `findBlockEnd(src, openIdx)`；put 解析抽 `parsePutEntries(block)`。
- `extractDocTable`：行分类抽 `classifyTableLine(line)`；数据行解析抽 `parseDataRow(line, label)`。
- `extractPropertiesRuleIds`：canonical 判定抽 `assertCanonicalKey(key, rawLine, label)`；注释剥离抽 `stripComment(line)`。
- `extractReadmeMvpLevels`：括注剥/split 复用 §5 共享 `normalizeId`/`normalizeLevel`。
- @Test 方法只编排断言，解析全在提取器；多负例场景合并进同一 @Test 多断言（不每场景独立 @Test）。

## 4. D3 README 修复（REQ-M0L-05 前置，独立 docs 提交）

**目标**：README.md:531「MVP 规则默认级别」句补 WH009=off。

**现状**（:531 单行）：
```
MVP 规则默认级别：WH001=error（归属矩阵下 demo 降 warn 观测）、WH002=warn、WH003=error、WH004=warn、WH005=warn、WH006=warn、WH007=warn、WH008=off。
```
**改为**（在 `WH008=off` 后、句号 `。` 前插入 `、WH009=off`，保持单行不折行）：
```
MVP 规则默认级别：WH001=error（归属矩阵下 demo 降 warn 观测）、WH002=warn、WH003=error、WH004=warn、WH005=warn、WH006=warn、WH007=warn、WH008=off、WH009=off。
```
- 只改这一行；README:83「9 条规则」与 :85「WH008/WH009=off」散文已正确，不动。
- **提交序**：D3 docs 先 → D1+D2 code 后（D2 的 A9 读 README，D3 未落则 A9 红，AC-07.7）。
- 扩规则责任（AC-05.2）：扩到 WH033 时该句须与两表/条数短语同一变更逐条同步，门禁全等强制，责任归扩规则变更者。

## 5. 规范化算法（AC-04.2 / 03.7，代码侧与文档侧统一）

**`normalizeId(raw)`（列1 ID / README 元素 ID，保留大写）**：
1. 剥反引号 `` ` ``（全部移除）。
2. 剥 `*`（全部移除，去加粗）。
3. 剥 `（…）`/`(…)` 括注：自首个 `（` 或 `(` 起至匹配 `）`/`)` 止移除（用 indexOf 配对，非正则）。
4. trim 首尾空白（含 tab）。
5. 取首 token（按空白 split 取 [0]；无空白则整串）。
6. **不小写**，返回（须匹配 `WH[0-9]{3}`，校验在调用方）。

**`normalizeLevel(raw)`（列3 级别 / README 元素 level / 代码侧常量名）**：
1–5 同 normalizeId（剥反引号/`*`/括注/trim/取首 token）。
6. **小写**（`toLowerCase(Locale.ROOT)`）返回。

**验证（E12 实测形态）**：
- 使用手册列3 `error` → `error`；试用指引列3 `**ERROR**` → 剥* → `ERROR` → 小写 `error`；`**off（默认不报）**` → 剥* → `off（默认不报）` → 剥括注 → `off` → `off`；`WARN` → `warn`。
- 代码侧 `ViolationLevel.ERROR` 常量名 `ERROR` → normalizeLevel → `error`（AC-03.7：不隐含代码侧已 canonical）。
- README 首元素 `WH001=error（归属矩阵下 demo 降 warn 观测）`：先按 `=` split 得 ID 段 `WH001` 与 level 段 `error（…）`；ID 段 normalizeId→`WH001`；level 段 normalizeLevel→剥括注→`error`（括注内「warn」被剥除，不误取）。
- **只用 indexOf/substring/split，禁回溯正则**（E13 REDOS）。

## 6. R8 三席 DESIGN 建议落实

| 来源 | 建议 | 本文落点 |
|---|---|---|
| feas FC-01 | 锚点稳定性 + 负例注入 + 人工修复 SOP 作可验收产物 | §3.3 每提取器锚点逐字取证 + fail-closed 类别标签「解析契约失效→改门禁」+ §3.5 负例经注入缝；SOP＝失败信息内嵌修复动作 |
| feas FC-02 | 共享辅助落点/可见性/CCN/注入缝 | §3.2（RuleInventoryParser package-private static，resolveRepoRoot 每测试一份约定）+ §3.6 CCN 拆分 |
| feas FC-03 | merge-tree 预演失败后动作 | §9 风险 R-5：SHIP 前只读 merge-tree 预演；冲突→暂停升级用户定解决序，不自动改 sibling |
| feas FC-04 | Fork1 等价论证 + 证据登记 | §1 Fork1=B 语义等价契约论证（AC-02.8）；选 B 无 E14 偏离，无需活体证据 |
| feas FC-05 | 覆盖率 N==162 重新取证 ≠ 改基线/绕棘轮 | §8：N==162 绑定 0cd7a27，漂移→fail-closed「需重新取证」，绝不改 pom 阈值/基线 |
| feas FC-06 | 「不做磁盘 IO」仅指 globMatches 比较 | §2.2 探针比较纯字符串；§2.3 真实文件枚举仍 IO（listMainJavaFiles） |
| feas FC-07 | D1 只报告冲突，真实冲突=基线前提失效=暂停 | §2.4：不改 yaml 绕过，真实冲突→暂停升级 |
| feas FC-08 | README 代码块定位/改写指引 | §3.3.6 extractReadmeRuleCount fail-closed 带「检查是否位于代码块内」提示 |
| feas FC-09 | property 拼写属加载器职责 | §3.3.7 步骤 7 + AC-06.4 已知边界登记 |
| feas FC-10 | 试用指引明确描述列不保障 | §3.3.5 列2 不解析（盲区①）；CLOSE 登记试用沟通口径 |
| feas FC-11 / arch mC | Javadoc 模板 + 多场景合并 CCN 边界 | §7 Javadoc 模板；§3.6 多负例合并进同一 @Test，每方法 CCN≤10 超标拆 |
| arch major① | AC-07.9 回滚 REQ-M0L-01–06（非通配） | §9 回滚：删 spec REQ-M0L-01–06 条目（07 无 @Test 从未写 spec） |
| arch major② | D2 有效性以命名契约为前提，显式标注 | §3.3.1 谓词② + §10 盲区②：命名契约 Whale[0-9]{3}* 是 D2 前提，破坏须先补完整 M0 规则 ID 单一权威源 |
| arch mC AC-01.1 | 穷尽性以 01.6 负例为保证 | §2.2 穷尽性论证 + §2.5 七组合负例 |
| arch mC AC-04.5 | 章节号固定锚维护责任 | §1 Fork3：4.5 固定锚，扩规则改标题仍命中；锚漂移→fail-closed 人工修复（登记维护责任） |

## 7. REQ → AC → @Test → 提取器 映射（#367 兼容）

**#367 AC-id 兼容性——已实证关闭（R2 tech MC-01 / arch MC-02 / feas FC-C1）**：读 `lib/test-alignment.ts:251` `AC_ID=/^AC-[A-Z0-9]+-(?:[A-Z0-9]+-)?\d+[a-z]?$/`（`expandAcCovers` 用它过滤 @covers token，**不匹配即丢弃**）+ `:211` spec 提取 `/- id: (AC-[\w-]+)/`（字符集 `[\w-]` **不含点**，含点 id 被截断）。最小 PoC 实测：`AC-01.1`→@covers **拒**+spec 截断为 `AC-01`；`AC-0101`→@covers **拒**（单 dash，不满足 ≥2 段）；**`AC-M0L-01-1`→@covers 接受 + spec 全取**（三段式，合 repo 既有 `AC-TDD-001-01` 惯例）。**裁决：spec acceptance_criteria id 与 @covers 统一用 `AC-M0L-RR-N`**（RR=REQ 号 2 位、N=AC 号），需求 `AC-RR.N` ↔ `AC-M0L-RR-N` 一一映射，映射登记于 spec 各 REQ description。原 §10.1 拟用的 `AC-0101` 形态经 PoC 证伪，弃用。

**Javadoc 模板（每个新增 @Test 必备，AC-07.1 / E18：#367 按 Javadoc 标签关联，非方法名前缀）**：
```java
/**
 * @test REQ-M0L-01
 * @covers AC-M0L-01-1
 * @covers AC-M0L-01-3
 * @intent 断言任意两层 paths 不覆盖同一探针（真实文件∪派生探针），堵静默提权
 */
@Test
@DisplayName("REQ-M0L-01 层 paths 两两不相交")
void m0lReq01LayerPathsArePairwiseDisjoint() { … }
```
- 方法名 `m0l+REQ编号` 前缀仅人类可读，**非 #367 匹配键**。
- `@covers` 可多个（#367 支持，E18）；AC id 须与 specification.yaml 追加条目 acceptance_criteria id **逐字一致**，统一 `AC-M0L-RR-N`（已 PoC 验证接受）。
- **`@DisplayName` 统一含 REQ 编号（R2 feas FC-N4）**：便于 surefire XML 与 #367 报告排查，格式 `REQ-M0L-RR <中文简述>`。
- spec 只登记 REQ-M0L-01–06（有 @Test）；**REQ-M0L-07 由门禁执行核验、无 @Test，不写 spec 条目**（否则 #367 spec⇒测试方向 fail-closed 报红）。

| REQ | @Test（正向 / 负例） | 提取器/辅助 | spec 登记 |
|---|---|---|---|
| 01 | m0lReq01LayerPathsArePairwiseDisjoint / m0lReq01SyntheticOverlappingPathsAreRejected | matchingLayerNames/probeForPath/deriveProbes/findOverlaps（ArchitectureConstraintTest 内） | 是 |
| 02 | m0lReq02DiskMatchesAstRegistry / m0lReq02UnregisteredImplIsRejected | extractDiskRuleIds/extractAstRuleIds/extractIdLiteral | 是 |
| 03 | m0lReq03AstPlanIdentitySeparation / m0lReq03PlanIdInAstIsRejected | extractDefaultRuleLevels/extractPlanRuleIds | 是 |
| 04 | m0lReq04DocTablesMatchCode / m0lReq04DocTableDriftIsRejected | extractDocTable/normalizeId/normalizeLevel | 是 |
| 05 | m0lReq05ReadmeCountAndMvpLevels / m0lReq05ReadmeDriftIsRejected | extractReadmeRuleCount/extractReadmeMvpLevels | 是 |
| 06 | m0lReq06PropertiesExampleIdsLegal / m0lReq06PropertiesNearMissIsRejected | extractPropertiesRuleIds/assertCanonicalKey | 是 |
| 07 | （无 @Test，门禁执行核验） | mvn verify 退出码 + 各门禁日志 + git diff | **否** |

计数：REQ-01–06 各 ≥1 正向 + ≥1 负例 = ≥12 @Test（AC-07.1）。D1 ≤3 @Test（用 2）；D2 每 REQ ≤3 @Test（各用 2）。

## 8. 质量门禁与环境前置（REQ-M0L-07）

- **环境（AC-07.0 / E21 / DR-009）**：`mvn -B -ntp verify` 须从 **ASCII 联接路径**跑（非 ASCII 路径 JaCoCo 静默跳过）；JDK21 `JAVA_HOME` 置 PATH 最前；`.java` 改动**先 git add 再 verify**（ExemptionReviewTest 工作树⇄索引一致）。
- **覆盖率（AC-07.2 / E15）**：≥0.91 行 / ≥0.81 分支；日志含 `Analyzed bundle 'whaleaudit-core' with N classes`，N>0 且 **==162**（绑定 0cd7a27，测试增量不进分母），不含 `Skipping JaCoCo execution`。N 漂移 → fail-closed「需重新取证」（预期，非缺陷；扩规则 sprint 须重新取证，**绝不改基线/阈值绕棘轮**，feas FC-05）。
- **CCN（AC-07.3 / E16）**：`.ccn-baseline.json` 逐字未改，ratchet 不变差；新增测试+辅助受 Gate 3 约束，CCN≤10 超标拆方法（§2.6/§3.6）。
- **静态（AC-07.4/07.5 / E19）**：wc-java-lint check 0 error 且无新增 warning（4 既有基线容忍，SpotBugs info 忽略）；新增正则无嵌套/重叠量词。新增豁免登记 `exemptions.yaml` **只追加不重排**，仅认 NOPMD/@SuppressFBWarnings/-@cs，追加在本 worktree/本分支。
- **兄弟门禁（AC-07.6）**：DocNumericConsistencyTest、MetricsDocConsistencyTest、ExemptionReviewTest、ArchitectureConstraintTest 现有 9 例、ResidualNamespaceTest 全绿。
- **jscpd（Gate 2）**：minTokens 70 / threshold 5%；resolveRepoRoot 第 8 份符合既有 7 份约定（§3.2），新提取器单一职责避免克隆。
- **通过数（AC-07.1 / E17）**：core ≥1595（3 跳过）/ demo ≥17 / e2e ≥53，新增门禁实际执行非 skipped（surefire XML `<testcase>` 含全部新增方法且无 `<skipped>`）。

### 8.1 fail-closed 分支 ⇔ 负例 @Test 对照表（R2 arch MC-01：新增 guard 非死代码、门禁真能抓违规）

每个新增 guard 分支至少被一个合成负例触发（经 §3.5 注入缝，零仓库写入）。BUILD 须逐行落实并跑覆盖率核验分支 ≥0.81：

| 分支 | guard | 触发负例 |
|---|---|---|
| G1 | levels 多/错 static 块、声明锚前已有 static | REQ-03 ③ |
| G2 | levels 声明锚与 static 间插入语句 | REQ-03 ④ |
| G3 | levels 末行 unmodifiableMap 赋值锚缺失 | REQ-03 ⑤ |
| G4 | levels put 重复键 | REQ-03 ⑥ |
| G5 | levels put 0 条 / 行数与命中不符（非字面量） | REQ-03 ⑥ |
| G6 | levels 声明锚误定位（注释/引用先出现） | REQ-03 ③ 变体 |
| G7 | ID 常量缺失 / 重复 / 非字面量初始化器 / 块注释内伪声明 | REQ-02 ③ |
| G8 | asList 块含注释 / 嵌套 asList / 嵌套括号 `))` | REQ-02 ④ |
| G9 | asList 无参构造 0 命中 | REQ-02 ④ |
| G10 | ast 起锚缺失或 >1 处 / 止锚缺失 | REQ-02 ⑤ |
| G11 | disk/ast 任一侧 0 ID | REQ-02 ⑥ |
| G12 | plan RULE_ID 非字面量 / 0 planRuleIds / 注释掉的声明不误报 | REQ-03 ⑦ |
| G13 | 表列数≠3 / 0 数据行 / 锚 0 或>1 | REQ-04 ⑦ |
| G14 | 表级别未知 token / 重复 ID | REQ-04 ③④ |
| G15 | 嵌套括注剥不净 | REQ-04 ⑥ |
| G16 | README 条数短语 0 或>1 | REQ-05 ② |
| G17 | README MVP 锚 0 或>1 / 缺句末句号 / 句号前跨行折行 | REQ-05 ③ + 折行变体 |
| G18 | properties 前缀不符/等号空格或多等号/缺 property/引号/续行/某份 0 ID/双井号注释正常提取 | REQ-06 ②③④⑤⑦⑧ |
| G19 | D1 glob 形态不支持（单星/中段 **） | D1 负例 ⑦ |
| G20 | D1 层名重复（Set 去重漏报防护） | D1 负例 ⑧（合成重复层名） |

正向路径（真实文件∪探针无重叠、六侧一致）由正向 @Test 覆盖；guard 分支由上表负例覆盖 → 新增代码行/分支均被测试触达。**作用域区分（R2 arch mc-02）**：≥0.91 行 / ≥0.81 分支棘轮作用于 **主源码**（`target/classes` 162 类）；RuleInventoryParser 等新增辅助为 **test-only，不进 JaCoCo 分母**，故主源码覆盖率基数由基线继承、test-only 增量不改它。G1–G20 表保证的是**新增测试/辅助代码自身**的 guard 被负例触达（非死代码、门禁有效性），而非向主源码 0.81 分母贡献分支——二者作用域不同，不可混读。

### 8.2 N==162 基线漂移处理（R2 feas FC-C4）

N 绑定 0cd7a27 主源码类数。本 sprint 纯测试增量**不进 JaCoCo 分母**（只分析 `target/classes`），故 BUILD 期 N 恒 162；sibling merge 不改本独立 worktree 类数，BUILD 期不受 sibling 影响。**若 SHIP 合并的 main 改了 core 类数 → N 漂移 → fail-closed「需重新取证」**：在新基线重跑 `mvn verify` 记录新 N（写**新日期目录**，绝不覆盖 `docs/nfr/data/**` 归档），更新本节 N 绑定值并登记取证证据；**绝不改 pom 阈值 / `.ccn-baseline.json` 绕棘轮**（feas FC-05）。重新取证是可审计流程，非缺陷。

### 8.3 jscpd 前置（R2 feas FC-M4）

BUILD 早期（D2 提取器落地后、未临近 SHIP）即跑 jscpd（minTokens 70 / threshold 5%）。若第 8 份 `resolveRepoRoot` 或新提取器触阈 → **立即**抽 `GatePaths.resolveRepoRoot()` 共享类并令 `MetricsDocConsistencyTest` 委托（test-only 重构，行为不变，保 AC-07.6 兄弟门禁逐字绿），不拖到 SHIP 才返工。

## 9. 风险与回滚

- **R-5 sibling merge 可执行退路（R2 feas FC-C3）**：例外 sprint 正 merge main（MERGE_HEAD=0cd7a27），与本 sprint 同触 **README / 使用手册 / specification.yaml**（两侧均追加 spec REQ）。具体步骤：
  1. SHIP 前 `git merge-tree --write-tree <本分支> <sibling分支>`（**只读**预演，不改任何工作树）核验冲突面。
  2. 无冲突 → 正常 PR。
  3. 有冲突 → **暂停升级用户**：呈冲突文件清单 + 两侧改动摘要，由用户定解决序；**不自动改 sibling、不 stash、不提交其成果**。
  4. **specification.yaml 合并**：两侧均向 requirements 列表追加 REQ → 保留双方追加条目（本 sprint REQ-M0L-01–06 + sibling 其 REQ），不互删；provenance 注释各自保留。
  5. **D3 保护**：D3 docs 先提交；merge 时若 sibling 也改 README:531 同句 → 以本 sprint D3（补 WH009=off）为准并保留 sibling 其他改动，冲突解决后**核验 D3 句仍在**（SHIP 验收项）。
  6. 全程 `git -C <sibling> status --porcelain` + `rev-parse HEAD` **前后只读对比为证**（AC-07.8），sibling 工作树/索引零改动。
- **R-7 源文本结构变化**：static 块/表头列/锚点改名/新 glob 致假红假绿 → 各提取器 fail-closed 点名锚点 + 类别标签，区分「代码违规」与「解析契约失效→改门禁」，降级人工修复非静默跳过。
- **回滚验收清单（AC-07.9 / R2 feas FC-M5，可重复执行）**：基线 0cd7a27。顺序**不可反**（D3 是 D2 前置，先 revert docs 会使 D2 红）：
  1. `git revert <D1+D2 code commits>`（删新增测试）。
  2. `git revert <D3 docs commit>`（README:531 复原）。
  3. 删 `exemptions.yaml` 本 sprint 追加条目（只删本 sprint，不动既有）。
  4. 删 `specification.yaml` 本 sprint 追加的 REQ-M0L-01–06 块 + provenance 注释（REQ-07 无 @Test 从未写 spec；PostgreSQL 既有条目逐字保留）。
  5. **硬验收**：`git diff 0cd7a27 --stat` 空 ∧ `git diff --cached 0cd7a27 --stat` 空 ∧ `git status --porcelain` 空 ∧ `mvn -B -ntp verify` 绿 ∧ `wc-java-lint check` 0 problem。五项全满足才算回滚完成。

## 10. R2 前置验证结论 / 未决项 / 后续步骤

### 10.1 BUILD 前置验证清单（R2 arch MC-02 / feas FC-C1/C2/M3：前置化，非编码后暴露）

| 项 | 状态 | 证据 |
|---|---|---|
| #367 AC-id 含点兼容 | **✓ 已实证** | 读 test-alignment.ts:251/211 + PoC：`AC-01.1` 拒/截断、`AC-0101` 拒、`AC-M0L-01-1` 接受。裁决用 `AC-M0L-RR-N`（§7） |
| spec 多 sprint 追加形态 | **✓ 已实证** | parseSpecification 纯正则、忽略 header/文档边界；PoC 追加 REQ-M0L-01 后 base 11 REQ+27 AC 逐字保留、M0L AC 正确提取（§10.2） |
| D1 合成声明可见性/路径 | **✓ 已实证** | ArchitectureDeclarationParser 在**测试树**同 `gate` 包；LayerSpec(:316)/ArchitectureDeclaration(:340) ctor、parseString(:73)/load(:354) 均 package-private 可达；ARCHITECTURE_YAML 相对路径由现有 9 @Test 基线绿证明 |
| jscpd 第 8 份 resolveRepoRoot | ☐ BUILD 早期跑 | §8.3：D2 落地后即跑，触阈立即抽 GatePaths |
| 覆盖率 N==162 取证 | ☐ BUILD mvn verify | §8.2：纯测试增量 N 恒 162，漂移→重新取证不改阈值 |

### 10.2 specification.yaml 追加形态——已裁决（R2 feas FC-C2）

`parseSpecification`（test-alignment.ts:185）是**纯正则**：按 `\n    - id: REQ-`（canonical 4 空格）切块，提取全文件所有 `REQ-[\w-]+` 与 `AC-[\w-]+`，**完全忽略** `sprint_id`/`design_doc`/`design_hash` 头部与 YAML `---` 文档边界；且**无 test⇒spec 规则**（测试覆盖 spec 外 REQ 不报红）。故最小化追加形态＝**在现有 requirements 列表末尾（REQ-011 后、design_decisions 前）追加 REQ-M0L-01–06 块**（canonical 4 空格缩进，AC id 用 `AC-M0L-RR-N`），**PostgreSQL 既有条目逐字不动**；M0-lite provenance（sprint-20261112-73 / design_doc / design_hash＝**最终批准版设计文档全文 SHA-256，BUILD 写 spec 时实时计算绑定、禁用历史值**，R2 arch mc-01）以 **YAML 注释块**置于追加条目上方（正则解析器忽略注释）。PoC 已验证 base 11 REQ+27 AC 全保留、M0L 正确提取。不新建第二 YAML 文档（单列表追加最简）。

### 10.3 仍开放的已知限制（CLOSE 登记，非阻断）

- **盲区①（描述列内容正确性无门禁）**：试用方只读文档规则清单，描述列错误会误导接入判断；本 sprint 不保障，CLOSE 登记试用沟通口径（feas FC-10）。
- **盲区②（命名契约前提）**：既未注册又不按 `Whale[0-9]{3}*` 命名的规则类会同时避开磁盘侧与 AST 侧集合而静默通过；D2 有效性以命名契约为前提，扩规则若破坏须先补完整 M0 的规则 ID 单一权威源不变量（arch major②）。
- **D2 是临时文本门禁（R2 feas FC-M1）**：纯文本跨产物一致性解析契约复杂、源结构微调即红，是 M0-lite 的**临时**机制而非最终架构；CLOSE 明确登记，完整 M0 的规则 ID 单一权威源不变量落地后取代。
- **resolveRepoRoot DRY（R2 tech MC-02）**：第 8 份副本当前 jscpd 容忍、维持零主源码依赖与兄弟门禁逐字绿；CLOSE 登记后续重构 sprint 抽共享 Test Utility。
- **两盲区 + D2 临时性 + DRY 均在 CLOSE 作为已知限制登记（R2 feas FC-N5）**，避免后续误以为 M0-lite 已保障文档描述正确性/完全命名空间不变量/最终架构机制。

### 10.4 版本判定（SHIP，R2 feas FC-N6）

本 sprint 只新增测试代码 + 一行 README docs，倾向**不发新版本**或走 **0.8.4.x 补丁位**（issue #63：core 自 v0.8.4.0 无代码变更）；不占用 0.7.x/0.8.0–0.8.4 已发布号。若发布产物含 README 修复，SHIP 须明确是否仅 docs patch，避免版本号与用户感知不一致。

## 11. R2 Round 1 意见逐条落实对照（Round 2 复核用）

Round 1：technical APPROVED conf9；architecture / feasibility REQUEST_CHANGES conf7（1/3=33%）。三席均认可核心机制（Fork1=B、探针穷尽性、fail-closed、禁 REDOS）成立，意见集中于**设计完整性与前置验证**而非机制错误。逐条落实如下：

| 意见 | 落实 | 位置 |
|---|---|---|
| tech MC-01 / arch MC-02 / feas FC-C1（#367 含点 AC-id） | **PoC 实证关闭**：AC-01.1 拒/截断、AC-0101 拒、AC-M0L-01-1 接受；统一 AC-M0L-RR-N，前置验证完成 | §7、§10.1 |
| feas FC-C2（spec 多 sprint 形态） | **PoC 实证关闭**：纯正则忽略 header，追加 REQ-M0L 块 + 注释 provenance，base 11 REQ+27 AC 逐字保留 | §10.2、§10.1 |
| feas FC-M3（D1 可见性/路径） | **实证关闭**：parser 测试树同 gate 包，ctor/parseString/load package-private 可达；路径由 9 @Test 基线绿证明 | §10.1 |
| arch MC-01（覆盖率分支⇔负例） | 新增 G1–G20 fail-closed 分支⇔负例对照表，每 guard ≥1 负例；§3.5 负例扩充至全覆盖 | §8.1、§3.5 |
| arch MC-03（A9 MVP==全部前提） | 显式声明 MVP 规则==全部登记规则（WH001–009 含 off），证据 README:83/手册 §4.5/levels 9 条 + AC-05.2 已批；D3 是补全非扩张 | §3.4 |
| arch MC-04 / feas FC-M2（AC-02.8 鲁棒性/前提） | 显式覆盖类名≠ID 值、多 ID 常量；前提登记为解析契约非运行期保证；负例覆盖注释/嵌套/非字面量/重复 | §1 Fork1、§3.5 REQ-02 |
| feas FC-C3（sibling merge 退路） | 6 步可执行退路：merge-tree 只读预演→冲突暂停升级→spec 双方追加保留→D3 保护核验→sibling 只读对比为证 | §9 R-5 |
| feas FC-C4（N==162 漂移） | 纯测试增量 N 恒 162；漂移→新日期目录重新取证、更新绑定值，绝不改阈值/基线 | §8.2 |
| feas FC-M4（jscpd 前置） | BUILD 早期 D2 落地后即跑，触阈立即抽 GatePaths | §8.3 |
| feas FC-M5（回滚清单） | 5 步可重复回滚验收清单 + 五项硬验收（diff/diff --cached/status/verify/lint） | §9 回滚 |
| feas FC-M6 / tech MC-03（表解析类别/鲁棒） | 失败信息区分「表结构契约失效→改门禁」vs「文档内容违规→改文档」+ 打印原始行 + 容忍行首空白/Tab | §3.3.5 步6 |
| feas FC-M1（D2 临时性） | CLOSE 登记 D2 为临时文本门禁，完整 M0 单一权威源取代 | §10.3 |
| arch mc-01（public 可选措辞） | ID/RULE_ID 正则 public 改可选组 (?:public…)?，与 [public] 描述统一 | §3.3.1、§3.3.4 |
| arch mc-02（目录级前缀措辞） | 穷尽性论证改「目录级前缀」，明确 a/b vs a/bc 字符串前缀但子树不相交 | §2.2 |
| arch mc-03（层名唯一） | 正向 @Test 增层名唯一校验 + 合成重复层名负例 G20 | §2.3 步3、§2.5 ⑧ |
| arch mc-04（声明锚误定位） | 声明锚须独占行字段声明，排除注释/块内引用，否则 fail-closed | §3.3.3 步1 |
| tech MC-04（探针名碰撞） | 论证探针纯路径字符串、并集去重不改变层命中 → 非问题，无需后缀 | §2.2 |
| feas FC-N1（N 精确） | N=overlaps.size()−展示数，BUILD 加单测断言精确 | §2.4 |
| feas FC-N3（嵌套括注） | REQ-04 负例⑥ 嵌套括注 → 剥不净 fail-closed | §3.5、§8.1 G15 |
| feas FC-N4（DisplayName） | @DisplayName 统一含 REQ 编号 | §7 |
| arch mc-05 / feas FC-N2（README 代码块） | 维持 fail-closed 安全口径 + 失败信息「检查是否位于代码块内」提示（已在设计） | §3.3.6 |
| tech MC-02（resolveRepoRoot DRY） | 当前 jscpd 容忍第 8 份、保零主源码依赖；CLOSE 登记后续抽共享 | §3.2、§10.3 |
| feas FC-N5（盲区 CLOSE 登记） | 两盲区 + D2 临时性 + DRY 均 CLOSE 登记已知限制 | §10.3 |
| feas FC-N6（版本 docs patch） | SHIP 明确是否仅 docs patch，避免版本号与感知不一致 | §10.4 |

**核心机制未改**：Fork1=B 纯文本四侧统一、D1 探针派生穷尽性、D2 六提取器锚点、A1–A10 断言矩阵、规范化算法均维持 Round 1 三席认可的原裁决；本轮仅补完整性/前置验证/措辞精确化。
