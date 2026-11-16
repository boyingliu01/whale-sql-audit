package io.github.boyingliu01.whaleaudit.gate;

import io.github.boyingliu01.whaleaudit.gate.ArchitectureDeclarationParser.ArchitectureDeclaration;
import io.github.boyingliu01.whaleaudit.gate.ArchitectureDeclarationParser.LayerSpec;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * 架构分层约束门禁：architecture.yaml 的声明必须被真实执行，而不只是写下来。
 *
 * <p><b>为什么需要这个测试</b>：Gate 6（archlint）对 Java 是空转——仓库有 171 个
 * {@code .java}，它只分析 1 个 {@code .cjs} 就给出 10.0 满分（上游缺陷，
 * 见 docs/xp-gate-defect-report-2026-10-22.md，xp-gate#590）。
 * 因此 architecture.yaml 里那份写得相当仔细的分层白名单，
 * <b>此前没有任何执行者</b>：一个越界 import 就能打破分层，而所有门禁依然全绿。
 *
 * <p><b>本测试校验四件事</b>：</p>
 * <ol>
 *   <li><b>无越层依赖</b>——每个 {@code .java} 的 import 只能指向
 *       {@code allowed_imports} 里列出的层；</li>
 *   <li><b>无未归层的包</b>——主源码下每个包都必须被某个层的 paths 覆盖
 *       （否则它是无人看守的"法外之地"，新增代码可以直接绕开所有约束）；</li>
 *   <li><b>无空转的层</b>——每个层声明的 paths 必须至少命中一个文件
 *       （否则声明与代码已经脱节，是失效的约束）；</li>
 *   <li><b>无环</b>——层之间的依赖图必须是有向无环图（允许的依赖也不能构成环）。</li>
 * </ol>
 *
 * <p><b>fail-closed 原则</b>：解析失败、目录不存在、找不到任何源文件，一律失败而不是跳过。
 * 一个"扫到 0 个文件就通过"的架构门禁，正是 Gate 6 当前被诟病的形态。</p>
 *
 * <p>本门禁同时是 sprint-20261112-52 REQ-006 / AC-006-02 的执行者：例外机制要求 config 层
 * allowed_imports 保持 [api]、rules 层零改动、architecture.yaml 无需改动——这些分层不变量由
 * 本测试的越层/归层/无环校验强制，而非仅写在文档里。</p>
 */
class ArchitectureConstraintTest {

    /** 架构声明的权威位置。 */
    private static final Path ARCHITECTURE_YAML = Paths.get("..", "architecture.yaml");

    /** 主源码根（相对 whaleaudit-core 模块目录，surefire 的工作目录就是模块目录）。 */
    private static final Path CORE_MAIN = Paths.get("src", "main", "java");

    /** 单条 import 语句（含 static import）。 */
    private static final Pattern IMPORT_LINE =
            Pattern.compile("(?m)^\\s*import\\s+(?:static\\s+)?(io\\.github\\.boyingliu01\\.whaleaudit\\.[\\w.]+)\\s*;");

    /** ADR-001：cache 层允许触达 sql 层的唯一类。 */
    private static final String SQL_PARSER_FQCN = "io.github.boyingliu01.whaleaudit.sql.SqlParser";

    @Test
    @DisplayName("架构声明可被严格解析，且层名不重复、依赖均指向已声明层")
    void declarationParsesAndIsInternallyConsistent() throws IOException {
        ArchitectureDeclaration decl = ArchitectureDeclaration.load(ARCHITECTURE_YAML);
        assertTrue(decl.layers().size() >= 10,
                "architecture.yaml 应声明全部层，实际只有 " + decl.layers().size() + " 个");
        List<String> names = decl.layers().stream().map(LayerSpec::name).collect(Collectors.toList());
        assertEquals(names.size(), new LinkedHashSet<>(names).size(), "层名必须唯一: " + names);
        // 解析器已在 build() 阶段校验 allowed_imports 指向已声明层；此处再断言一次以防回归
        for (LayerSpec spec : decl.layers()) {
            for (String dep : spec.allowedImports()) {
                assertTrue(names.contains(dep),
                        "层 '" + spec.name() + "' 的 allowed_imports 引用了未声明层 '" + dep + "'");
            }
        }
    }

    @Test
    @DisplayName("主源码每个包都被某个层覆盖——不允许存在无约束的包")
    void everyPackageBelongsToSomeLayer() throws IOException {
        ArchitectureDeclaration decl = ArchitectureDeclaration.load(ARCHITECTURE_YAML);
        Set<String> packages = listMainPackages();
        assertTrue(!packages.isEmpty(), "未发现任何主源码包，门禁无法生效（fail-closed）");

        List<String> orphans = new ArrayList<>();
        for (String pkg : packages) {
            String file = CORE_MAIN.toString().replace('\\', '/') + "/" + pkg.replace('.', '/') + "/PlaceholderProbe.java";
            boolean covered = decl.layers().stream().anyMatch(spec -> matchesAnyPath(spec, file));
            if (!covered) {
                orphans.add(pkg);
            }
        }
        if (!orphans.isEmpty()) {
            fail("以下包没有被 architecture.yaml 的任何层覆盖，等于不受任何分层约束："
                    + orphans + "。处理：在 architecture.yaml 为它声明一个层，"
                    + "或把它并入已有的层（不要让一个包「存在但没声明」）。");
        }
    }

    @Test
    @DisplayName("每个层声明的 paths 至少命中一个文件——不允许空转的层")
    void everyLayerMatchesAtLeastOneFile() throws IOException {
        ArchitectureDeclaration decl = ArchitectureDeclaration.load(ARCHITECTURE_YAML);
        List<Path> javaFiles = listMainJavaFiles();
        assertTrue(!javaFiles.isEmpty(), "未发现任何主源码文件，门禁无法生效（fail-closed）");

        List<String> empty = new ArrayList<>();
        for (LayerSpec spec : decl.layers()) {
            boolean hit = javaFiles.stream().anyMatch(f -> matchesAnyPath(spec, relativeUnixPath(f)));
            if (!hit) {
                empty.add(spec.name());
            }
        }
        if (!empty.isEmpty()) {
            fail("以下层声明的 paths 一个文件都没命中（声明已与代码脱节）: " + empty
                    + "。处理：修正 paths，或删除该层。");
        }
    }

    @Test
    @DisplayName("没有越层依赖：每个 import 只指向 allowed_imports 列出的层")
    void noCrossLayerViolations() throws IOException {
        ArchitectureDeclaration decl = ArchitectureDeclaration.load(ARCHITECTURE_YAML);
        List<Violation> violations = scanViolations(decl);
        if (!violations.isEmpty()) {
            StringBuilder sb = new StringBuilder();
            sb.append("发现 ").append(violations.size())
                    .append(" 处越层依赖。分层白名单见 architecture.yaml：\n");
            for (Violation v : violations) {
                sb.append("  - ").append(v.describe()).append('\n');
            }
            sb.append("\n处理方式（二选一，不接受静默放宽）：\n")
                    .append("  1) 改代码：让调用方回到它被允许的层，或把共享能力下沉到公共层；\n")
                    .append("  2) 改声明：如果这个依赖方向确实合理且不成环，")
                    .append("在 architecture.yaml 的 allowed_imports 里显式加上它，并写明理由。");
            fail(sb.toString());
        }
    }

    @Test
    @DisplayName("层依赖图无环——允许的依赖方向也不能绕成环")
    void layerDependencyGraphIsAcyclic() throws IOException {
        ArchitectureDeclaration decl = ArchitectureDeclaration.load(ARCHITECTURE_YAML);
        Map<String, Set<String>> graph = new LinkedHashMap<>();
        for (LayerSpec spec : decl.layers()) {
            graph.put(spec.name(), new LinkedHashSet<>(spec.allowedImports()));
        }
        List<String> cycle = findCycle(graph);
        if (cycle != null) {
            fail("architecture.yaml 的 allowed_imports 构成环: " + String.join(" -> ", cycle)
                    + "。分层约束出现环时，「允许依赖」和「禁止依赖」会失去意义。");
        }
    }

    @Test
    @DisplayName("api 层必须是叶子：不依赖本项目任何其它层")
    void apiLayerIsALeaf() throws IOException {
        ArchitectureDeclaration decl = ArchitectureDeclaration.load(ARCHITECTURE_YAML);
        LayerSpec api = decl.layers().stream()
                .filter(s -> "api".equals(s.name()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("architecture.yaml 缺少 api 层声明"));
        assertTrue(api.allowedImports().isEmpty(),
                "api 层必须是纯契约层（allowed_imports: []），实际: " + api.allowedImports());
    }

    @Test
    @DisplayName("cache 层访问 sql 层只允许 SqlParser 一个类（ADR-001），且该依赖确实存在")
    void cacheLayerMayOnlyReachSqlParser() throws IOException {
        ArchitectureDeclaration decl = ArchitectureDeclaration.load(ARCHITECTURE_YAML);
        List<String> illegal = new ArrayList<>();
        int allowedCount = 0;
        for (Path file : listMainJavaFiles()) {
            String rel = relativeUnixPath(file);
            String source = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
            illegal.addAll(illegalCacheToSqlImports(decl, rel, source));
            Matcher m = IMPORT_LINE.matcher(source);
            while (m.find()) {
                if (SQL_PARSER_FQCN.equals(m.group(1))) {
                    LayerSpec owner = layerOf(decl, rel);
                    if (owner != null && "cache".equals(owner.name())) {
                        allowedCount++;
                    }
                }
            }
        }
        if (!illegal.isEmpty()) {
            fail("cache/fingerprint 层只允许依赖 sql.SqlParser（ADR-001），发现越界 import: " + illegal
                    + "。dollar-quote 归一化必须收敛到 SqlParser.normalizeForDialect 唯一入口。");
        }
        assertTrue(allowedCount > 0,
                "未发现 cache/fingerprint -> sql.SqlParser 的 import，ADR-001 唯一链路可能已断开（fail-closed）");
    }

    @Test
    @DisplayName("合成负例：指纹层直接 import PgDollarQuoteRewriter 必须被判定为越层依赖")
    void syntheticFingerprintImportingRewriterIsRejected() throws IOException {
        ArchitectureDeclaration decl = ArchitectureDeclaration.load(ARCHITECTURE_YAML);
        String rel = "src/main/java/io/github/boyingliu01/whaleaudit/fingerprint/FakeProbe.java";
        String source = "package io.github.boyingliu01.whaleaudit.fingerprint;\n"
                + "import io.github.boyingliu01.whaleaudit.sql.PgDollarQuoteRewriter;\n";
        List<String> illegal = illegalCacheToSqlImports(decl, rel, source);
        assertEquals(Collections.singletonList("io.github.boyingliu01.whaleaudit.sql.PgDollarQuoteRewriter"),
                illegal, "直接引用 sql 包内非 SqlParser 的类必须被拒绝");

        String allowedSource = "package io.github.boyingliu01.whaleaudit.fingerprint;\n"
                + "import io.github.boyingliu01.whaleaudit.sql.SqlParser;\n";
        assertTrue(illegalCacheToSqlImports(decl, rel, allowedSource).isEmpty(),
                "SqlParser 是 ADR-001 明确允许的唯一入口");
    }

    @Test
    @DisplayName("合成负例：sql 层反向 import cache/fingerprint/explain 必须被判定为越层依赖")
    void syntheticSqlReverseImportsAreRejected() throws IOException {
        ArchitectureDeclaration decl = ArchitectureDeclaration.load(ARCHITECTURE_YAML);
        String rel = "src/main/java/io/github/boyingliu01/whaleaudit/sql/FakeProbe.java";
        String[] forbidden = {
            "io.github.boyingliu01.whaleaudit.fingerprint.SqlFingerprints",
            "io.github.boyingliu01.whaleaudit.cache.LruCache",
            "io.github.boyingliu01.whaleaudit.explain.PlanCollector",
        };
        for (String fqcn : forbidden) {
            String source = "package io.github.boyingliu01.whaleaudit.sql;\nimport " + fqcn + ";\n";
            List<Violation> violations = scanSourceViolations(decl, rel, source);
            assertEquals(1, violations.size(),
                    "sql -> " + fqcn + " 是反向依赖，必须恰好报 1 处越层");
        }
    }

    /**
     * @test REQ-M0L-01
     * @covers AC-M0L-01-1
     * @covers AC-M0L-01-2
     * @covers AC-M0L-01-3
     * @covers AC-M0L-01-4
     * @covers AC-M0L-01-5
     * @covers AC-M0L-01-7
     * @covers AC-M0L-01-8
     * @intent 断言任意两层 paths 不覆盖同一探针（真实主源码文件∪派生探针），堵「宽 glob 排序在前静默重新归层到更宽松白名单」的提权路径
     */
    @Test
    @DisplayName("REQ-M0L-01 层 paths 两两不相交")
    void m0lReq01LayerPathsArePairwiseDisjoint() throws IOException {
        ArchitectureDeclaration decl = ArchitectureDeclaration.load(ARCHITECTURE_YAML);
        List<Path> realFiles = listMainJavaFiles();
        assertTrue(!realFiles.isEmpty(), "未发现任何主源码文件，门禁无法生效（fail-closed）");
        assertLayerNamesUnique(decl);
        assertPathsNonEmptyAndWellFormed(decl);

        Set<String> realPaths = new LinkedHashSet<>();
        for (Path f : realFiles) {
            realPaths.add(relativeUnixPath(f).replace('\\', '/'));
        }
        Set<String> allPaths = new LinkedHashSet<>(realPaths);
        allPaths.addAll(deriveProbes(decl));

        List<Overlap> overlaps = findOverlaps(decl, allPaths);
        if (!overlaps.isEmpty()) {
            fail(formatOverlaps(overlaps, realPaths));
        }
    }

    /**
     * @test REQ-M0L-01
     * @covers AC-M0L-01-1
     * @covers AC-M0L-01-3
     * @covers AC-M0L-01-4
     * @covers AC-M0L-01-5
     * @covers AC-M0L-01-6
     * @covers AC-M0L-01-8
     * @intent 内存合成重叠声明证明门禁真能抓到（宽 glob 排序在前、包根 glob、精确 vs glob、精确 vs 精确、
     *         >20 截断 N 精确、形态 fail-closed、层名重复、裸根/模块根 glob、空层列表与空白层名），
     *         cache 同层多路径判合法不误报
     */
    @Test
    @DisplayName("REQ-M0L-01 合成负例：重叠 paths 必须被检出")
    void m0lReq01SyntheticOverlappingPathsAreRejected() {
        String base = "whaleaudit-core/src/main/java/io/github/boyingliu01/whaleaudit/";

        // 场景 1+2：宽 glob（包根 /**）排序在 filter 之前 → filter 探针被双命中（静默提权路径）
        LayerSpec wide = new LayerSpec("wide",
                Collections.singletonList(base + "**"), Collections.emptyList());
        LayerSpec filter = new LayerSpec("filter",
                Collections.singletonList(base + "filter/**"), Collections.emptyList());
        assertOverlapDetected(syntheticDecl(wide, filter), "filter", "wide");

        // 场景 3：cache 同层双路径（cache/** + fingerprint/**）合法，不得误报为相交
        LayerSpec cache = new LayerSpec("cache",
                Arrays.asList(base + "cache/**", base + "fingerprint/**"), Collections.emptyList());
        assertNoOverlap(syntheticDecl(cache));

        // 场景 4：精确文件 vs glob 前缀重叠
        LayerSpec exact = new LayerSpec("exact",
                Collections.singletonList(base + "rules/Whale001NoWhereUpdateDelete.java"), Collections.emptyList());
        LayerSpec rules = new LayerSpec("rules",
                Collections.singletonList(base + "rules/**"), Collections.emptyList());
        assertOverlapDetected(syntheticDecl(exact, rules), "exact", "rules");

        // 场景 5：精确 vs 精确（两层同指一文件）
        LayerSpec exact2 = new LayerSpec("exact2",
                Collections.singletonList(base + "rules/Whale001NoWhereUpdateDelete.java"), Collections.emptyList());
        assertOverlapDetected(syntheticDecl(exact, exact2), "exact", "exact2");

        // 场景 6：>20 对冲突截断，「另有 N 条」N 精确
        assertTruncationExactN(base);

        // 场景 7：不支持的 glob 形态 fail-closed（单星 / 中段 **）
        assertFormFailClosed(base + "rules/*");
        assertFormFailClosed(base + "r**les/**");

        // 场景 8：层名重复 fail-closed（防 Set 去重把同名两层合并为 1 而漏报跨层重叠）
        LayerSpec dup1 = new LayerSpec("rules",
                Collections.singletonList(base + "rules/**"), Collections.emptyList());
        LayerSpec dup2 = new LayerSpec("rules",
                Collections.singletonList(base + "cache/**"), Collections.emptyList());
        assertDuplicateLayerNameRejected(syntheticDecl(dup1, dup2));

        // 场景 9：裸根 glob「/**」在共享 globMatches 下 dir 为空 → 匹配 0 文件＝静默放行，
        //         与模块根「whaleaudit-core/**」同属不可判定形态，必须 fail-closed 而非派生探针假装审过
        assertFormFailClosed("/**");
        assertFormFailClosed("whaleaudit-core/**");

        // 场景 10：空层列表 / 空白层名 fail-closed（否则两两不相交判定对空声明空跑通过）
        assertDeclarationFailClosed(syntheticDecl(), "层列表为空");
        assertDeclarationFailClosed(syntheticDecl(new LayerSpec("  ",
                Collections.singletonList(base + "rules/**"), Collections.emptyList())), "层名为空白");
    }

    /**
     * @test REQ-M0L-01
     * @covers AC-M0L-01-1
     * @covers AC-M0L-01-2
     * @covers AC-M0L-01-3
     * @intent 真实主源码路径（非派生探针）与声明模式同走模块根相对基准：宽层+窄层同时命中仓库里真实
     *         存在的文件即证明重叠判定不依赖探针；若两侧基准不一致，真实跨层重叠会被静默漏报而门禁全绿
     */
    @Test
    @DisplayName("REQ-M0L-01 真实文件基准：重叠必须用仓库实际路径检出")
    void m0lReq01OverlapUsesRealFilePaths() throws IOException {
        String scanRoot = "whaleaudit-core/src/main/java";
        List<Path> realFiles = listMainJavaFiles();
        Set<String> realPaths = new LinkedHashSet<>();
        for (Path f : realFiles) {
            realPaths.add(relativeUnixPath(f).replace('\\', '/'));
        }
        assertTrue(!realPaths.isEmpty(), "主源码扫描 0 文件（扫描根 " + scanRoot + "），真实路径基准失效");
        String sample = null;
        for (String p : realPaths) {
            if (p.indexOf("/whaleaudit/rules/") > 0 && p.endsWith(".java")) {
                sample = p;
                break;
            }
        }
        assertTrue(sample != null, "真实路径基准缺失：扫描根 " + scanRoot + " 下未找到 rules 包文件");
        String rulesPrefix = sample.substring(0, sample.lastIndexOf('/') + 1);
        LayerSpec broad = new LayerSpec("broad",
                Collections.singletonList(rulesPrefix + "**"), Collections.emptyList());
        LayerSpec narrow = new LayerSpec("narrow",
                Collections.singletonList(sample), Collections.emptyList());
        List<Overlap> overlaps = findOverlaps(syntheticDecl(broad, narrow), realPaths);
        assertEquals(1, overlaps.size(), "窄层只精确匹配基准文件，重叠应恰 1 条（基准文件 "
                + sample + "），实际: " + describeOverlaps(overlaps));
        Overlap hit = overlaps.get(0);
        assertEquals(sample, hit.path, "重叠路径必须等于基准真实文件（模块根相对基准）");
        assertTrue("broad".equals(hit.layerA) && "narrow".equals(hit.layerB),
                "重叠必须同时点名两层（broad/narrow），实际: " + hit.layerA + "/" + hit.layerB);
    }

    // ---------- 扫描与判定 ----------

    /** 扫描主源码，收集全部越层依赖。 */
    private static List<Violation> scanViolations(ArchitectureDeclaration decl) throws IOException {
        List<Violation> violations = new ArrayList<>();
        for (Path file : listMainJavaFiles()) {
            String rel = relativeUnixPath(file);
            String source = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
            violations.addAll(scanSourceViolations(decl, rel, source));
        }
        return violations;
    }

    /**
     * 扫描一段源码里的越层依赖。单独拆出以便用合成源码做负例
     * （真实的「不该出现」的 import 无法写进仓库，否则编译/门禁先失败）。
     */
    private static List<Violation> scanSourceViolations(ArchitectureDeclaration decl,
                                                        String relPath, String source) {
        LayerSpec owner = layerOf(decl, relPath);
        if (owner == null) {
            return Collections.emptyList(); // 已由 everyPackageBelongsToSomeLayer 单独报告
        }
        List<Violation> violations = new ArrayList<>();
        Matcher m = IMPORT_LINE.matcher(source);
        while (m.find()) {
            String targetFqcn = m.group(1);
            LayerSpec target = layerOfFqcn(decl, targetFqcn);
            if (target == null || target.name().equals(owner.name())) {
                continue;
            }
            if (!owner.allowedImports().contains(target.name())) {
                violations.add(new Violation(owner.name(), target.name(), relPath,
                        lineOf(source, m.start()), packageOfFqcn(targetFqcn)));
            }
        }
        return violations;
    }

    /** cache 层对 sql 层的 import 中，除 SqlParser 之外的全部越界项。 */
    private static List<String> illegalCacheToSqlImports(ArchitectureDeclaration decl,
                                                         String relPath, String source) {
        LayerSpec owner = layerOf(decl, relPath);
        if (owner == null || !"cache".equals(owner.name())) {
            return Collections.emptyList();
        }
        List<String> illegal = new ArrayList<>();
        Matcher m = IMPORT_LINE.matcher(source);
        while (m.find()) {
            String targetFqcn = m.group(1);
            LayerSpec target = layerOfFqcn(decl, targetFqcn);
            if (target != null && "sql".equals(target.name()) && !SQL_PARSER_FQCN.equals(targetFqcn)) {
                illegal.add(targetFqcn);
            }
        }
        return illegal;
    }

    /** 一个文件归属的层；不属于任何层返回 null。 */
    private static LayerSpec layerOf(ArchitectureDeclaration decl, String relPath) {
        for (LayerSpec spec : decl.layers()) {
            if (matchesAnyPath(spec, relPath)) {
                return spec;
            }
        }
        return null;
    }

    /** 一个全限定类名归属的层；不在本项目内或不属于任何层返回 null。 */
    private static LayerSpec layerOfFqcn(ArchitectureDeclaration decl, String fqcn) {
        String fakeFile = CORE_MAIN + "/" + fqcn.replace('.', '/') + ".java";
        return layerOf(decl, relativeUnixPath(Paths.get(fakeFile)));
    }

    /** 取包的 FQCN 前缀（最后一段是类名，去掉）。 */
    private static String packageOfFqcn(String fqcn) {
        int idx = fqcn.lastIndexOf('.');
        return idx < 0 ? fqcn : fqcn.substring(0, idx);
    }

    /** 判断文件路径是否命中层声明的任一路径模式。 */
    private static boolean matchesAnyPath(LayerSpec spec, String relPath) {
        String normalized = relPath.replace('\\', '/');
        for (String raw : spec.paths()) {
            if (globMatches(raw, normalized)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 极简 glob：只支持 architecture.yaml 用到的形态——结尾 {@code /**} 表示该目录递归，
     * 其余按字面前缀匹配。刻意不引入完整 glob 语义，避免"看起来匹配了其实没匹配"。
     */
    private static boolean globMatches(String pattern, String path) {
        String p = pattern.replace('\\', '/');
        // architecture.yaml 的 paths 以 "whaleaudit-core/" 开头，而我们在模块目录下扫描
        String moduleRelative = p.startsWith("whaleaudit-core/") ? p.substring("whaleaudit-core/".length()) : p;
        if (moduleRelative.endsWith("/**")) {
            String dir = moduleRelative.substring(0, moduleRelative.length() - 3);
            return path.equals(dir) || path.startsWith(dir + "/");
        }
        return path.equals(moduleRelative);
    }

    // ---------- D1：层 paths 两两不相交（REQ-M0L-01，纯增量，复用 globMatches/matchesAnyPath） ----------

    /** 命中给定路径的全部层名（去重；cache 同层多路径只产一个层名）。复用 matchesAnyPath，不新写 glob 语义。 */
    private static Set<String> matchingLayerNames(ArchitectureDeclaration decl, String path) {
        Set<String> names = new LinkedHashSet<>();
        String normalized = path.replace('\\', '/');
        for (LayerSpec spec : decl.layers()) {
            if (matchesAnyPath(spec, normalized)) {
                names.add(spec.name());
            }
        }
        return names;
    }

    /**
     * 由一条声明 path 派生一个合成探针（纯字符串，不做磁盘 IO）。与 globMatches 同构：
     * 尾部 {@code dir/**} → {@code dir/M0LProbe.java}；精确 {@code .java} → 原样。
     * 先校验形态，不支持的形态（单星 / 中段 ** / 无 /** 目录 / 无目录前缀的裸根 glob）fail-closed。
     */
    private static String probeForPath(String raw) {
        String p = raw.replace('\\', '/');
        String moduleRelative = p.startsWith("whaleaudit-core/")
                ? p.substring("whaleaudit-core/".length()) : p;
        validatePathForm(moduleRelative, raw);
        if (moduleRelative.endsWith("/**")) {
            return moduleRelative.substring(0, moduleRelative.length() - 3) + "/M0LProbe.java";
        }
        return moduleRelative;
    }

    /**
     * 形态校验：只支持｛带目录前缀的尾部 {@code /**}（stem 无 *）、精确 {@code .java}（无 *）｝；
     * 其余 fail-closed 点名该 path。裸根 {@code /**} 在共享 globMatches 下 dir 为空、匹配 0 文件，
     * 等于把「静默放行」伪装成「已审」，故与单星/中段 ** 同列不可判定形态。
     */
    private static void validatePathForm(String moduleRelative, String raw) {
        boolean trailingGlob = moduleRelative.endsWith("/**");
        String stem = trailingGlob
                ? moduleRelative.substring(0, moduleRelative.length() - 3) : moduleRelative;
        boolean exactFile = !trailingGlob && moduleRelative.endsWith(".java");
        boolean supported = (trailingGlob || exactFile) && !stem.contains("*") && !stem.isEmpty();
        if (!supported) {
            throw new AssertionError("不支持的 glob 形态: '" + raw + "'（moduleRelative='" + moduleRelative
                    + "'）。本门禁探针派生只支持带目录前缀的尾部 /** 或精确 .java 文件；"
                    + "裸根 /** 与模块根形态在共享 globMatches 下匹配 0 文件（＝静默放行），单星/中段 ** 无法判定；"
                    + "请收窄为 dir/** 或精确 .java，或扩展门禁探针派生契约（不要静默跳过）。");
        }
    }

    /** 每条声明 path 派生一个探针，汇成集合（与真实文件并集后做不相交判定）。 */
    private static Set<String> deriveProbes(ArchitectureDeclaration decl) {
        Set<String> probes = new LinkedHashSet<>();
        for (LayerSpec spec : decl.layers()) {
            for (String raw : spec.paths()) {
                probes.add(probeForPath(raw));
            }
        }
        return probes;
    }

    /** 对每个路径求命中层名集合，≥2 个不同层名即记所有层对（layerA&lt;layerB 字典序）。 */
    private static List<Overlap> findOverlaps(ArchitectureDeclaration decl, Set<String> paths) {
        List<Overlap> overlaps = new ArrayList<>();
        for (String path : paths) {
            Set<String> names = matchingLayerNames(decl, path);
            if (names.size() >= 2) {
                for (String[] pair : pairsOf(names)) {
                    overlaps.add(new Overlap(pair[0], pair[1], path));
                }
            }
        }
        overlaps.sort(Comparator.comparing((Overlap o) -> o.layerA)
                .thenComparing(o -> o.layerB)
                .thenComparing(o -> o.path));
        return overlaps;
    }

    /** 一组层名（≥2）的全部两两配对，按字典序排序。 */
    private static List<String[]> pairsOf(Set<String> names) {
        List<String> sorted = new ArrayList<>(names);
        Collections.sort(sorted);
        List<String[]> pairs = new ArrayList<>();
        for (int i = 0; i < sorted.size(); i++) {
            for (int j = i + 1; j < sorted.size(); j++) {
                pairs.add(new String[]{sorted.get(i), sorted.get(j)});
            }
        }
        return pairs;
    }

    /** 层名唯一校验：重复层名会被 Set 去重合并为 1 而漏报跨层重叠，故 fail-closed。 */
    private static void assertLayerNamesUnique(ArchitectureDeclaration decl) {
        List<String> names = new ArrayList<>();
        for (LayerSpec spec : decl.layers()) {
            names.add(spec.name());
        }
        if (new LinkedHashSet<>(names).size() != names.size()) {
            throw new AssertionError("层名重复: " + names
                    + "。Set 去重会把同名两层合并为 1 而漏报跨层重叠；architecture.yaml 层名必须唯一。");
        }
    }

    /** 层列表非空 + 层名非空白 + 每层 paths 非空 + 每 path 形态合法（各 fail-closed，空声明不得让判定空跑）。 */
    private static void assertPathsNonEmptyAndWellFormed(ArchitectureDeclaration decl) {
        if (decl.layers().isEmpty()) {
            throw new AssertionError("层列表为空：两两不相交判定对空声明会空跑通过（fail-closed，"
                    + "architecture.yaml 必须声明全部层）。");
        }
        for (LayerSpec spec : decl.layers()) {
            if (spec.name().trim().isEmpty()) {
                throw new AssertionError("层名为空白（fail-closed）：空白层名无法在重叠报告里定位冲突层。");
            }
            if (spec.paths().isEmpty()) {
                throw new AssertionError("层 '" + spec.name()
                        + "' 的 paths 为空（fail-closed）：空 paths 层无法参与不相交判定。");
            }
            for (String raw : spec.paths()) {
                probeForPath(raw);
            }
        }
    }

    /** 失败信息：冲突层对 + 双重覆盖路径 + 类别 + 两修法，字典序排序，最多 20 条，超出附精确剩余 N。 */
    private static String formatOverlaps(List<Overlap> overlaps, Set<String> realPaths) {
        int shown = Math.min(20, overlaps.size());
        StringBuilder sb = new StringBuilder();
        sb.append("发现 ").append(overlaps.size())
                .append(" 处层 paths 重叠（任意两层不得覆盖同一文件/探针）：\n");
        for (int i = 0; i < shown; i++) {
            Overlap o = overlaps.get(i);
            String category = realPaths.contains(o.path)
                    ? "代码违规或声明过宽" : "声明潜在重叠（尚未被真实文件触发）";
            sb.append("  - [").append(o.layerA).append(" ↔ ").append(o.layerB).append("] ")
                    .append(o.path).append("  （").append(category).append("）\n");
        }
        if (overlaps.size() > shown) {
            sb.append("  另有 ").append(overlaps.size() - shown).append(" 条\n");
        }
        sb.append("\n处理方式（二选一，根因是收窄）：\n")
                .append("  1) 收窄 glob：把宽层 paths 改为不覆盖该 path 的子目录；\n")
                .append("  2) 调层序：把更具体的层排在宽层之前——但本门禁要求不相交，调序只是临时缓解。\n")
                .append("注意：本 sprint 只报告冲突，不改 architecture.yaml；真实冲突＝基线前提（两两不相交）失效，须暂停升级用户。");
        return sb.toString();
    }

    /** 内存构造合成声明（E3 package-private 构造器，零仓库写入）。 */
    private static ArchitectureDeclaration syntheticDecl(LayerSpec... layers) {
        return new ArchitectureDeclaration(Arrays.asList(layers), Collections.emptyList());
    }

    /** 负例辅助：断言指定层对的重叠被检出。 */
    private static void assertOverlapDetected(ArchitectureDeclaration decl, String expectA, String expectB) {
        List<Overlap> overlaps = findOverlaps(decl, deriveProbes(decl));
        boolean found = false;
        for (Overlap o : overlaps) {
            if (o.layerA.equals(expectA) && o.layerB.equals(expectB)) {
                found = true;
            }
        }
        assertTrue(found, "应检出层对 (" + expectA + ", " + expectB + ") 重叠，实际: " + describeOverlaps(overlaps));
    }

    /** 负例辅助：断言无重叠（同层多路径合法）。 */
    private static void assertNoOverlap(ArchitectureDeclaration decl) {
        List<Overlap> overlaps = findOverlaps(decl, deriveProbes(decl));
        assertTrue(overlaps.isEmpty(), "不应检出重叠（同层多路径合法），实际: " + describeOverlaps(overlaps));
    }

    /** 负例辅助：宽层 + 25 子层产恰 25 对冲突，失败信息恰列 20 条 + 「另有 5 条」（N 精确）。 */
    private static void assertTruncationExactN(String base) {
        List<LayerSpec> layers = new ArrayList<>();
        layers.add(new LayerSpec("wide", Collections.singletonList(base + "**"), Collections.emptyList()));
        int subCount = 25;
        for (int i = 0; i < subCount; i++) {
            layers.add(new LayerSpec("sub" + i,
                    Collections.singletonList(base + "sub" + i + "/**"), Collections.emptyList()));
        }
        ArchitectureDeclaration decl = syntheticDecl(layers.toArray(new LayerSpec[0]));
        List<Overlap> overlaps = findOverlaps(decl, deriveProbes(decl));
        assertEquals(subCount, overlaps.size(), "宽层 + 25 子层应恰产 25 对重叠");
        String msg = formatOverlaps(overlaps, Collections.emptySet());
        assertTrue(msg.contains("另有 " + (subCount - 20) + " 条"),
                "失败信息须含精确剩余 N=" + (subCount - 20) + "，实际: " + msg);
        assertEquals(20, countOccurrences(msg, "  - ["), "最多列 20 条");
    }

    /** 负例辅助：不支持的 glob 形态必须抛 AssertionError 点名形态契约。 */
    private static void assertFormFailClosed(String rawPath) {
        boolean threw = false;
        try {
            probeForPath(rawPath);
        } catch (AssertionError e) {
            threw = true;
            assertTrue(e.getMessage().contains("不支持的 glob 形态"),
                    "形态 fail-closed 信息须点名形态契约: " + e.getMessage());
        }
        assertTrue(threw, "不支持的 glob 形态必须 fail-closed: " + rawPath);
    }

    /** 负例辅助：空层列表 / 空白层名必须 fail-closed（否则不相交判定对空声明空跑）。 */
    private static void assertDeclarationFailClosed(ArchitectureDeclaration decl, String expectFragment) {
        boolean threw = false;
        try {
            assertPathsNonEmptyAndWellFormed(decl);
        } catch (AssertionError e) {
            threw = true;
            assertTrue(e.getMessage().contains(expectFragment),
                    "空声明 fail-closed 信息须点名 '" + expectFragment + "': " + e.getMessage());
        }
        assertTrue(threw, "空层列表/空白层名必须 fail-closed（期望片段: " + expectFragment + "）");
    }

    /** 负例辅助：重复层名必须抛 AssertionError（防 Set 去重漏报）。 */
    private static void assertDuplicateLayerNameRejected(ArchitectureDeclaration decl) {
        boolean threw = false;
        try {
            assertLayerNamesUnique(decl);
        } catch (AssertionError e) {
            threw = true;
            assertTrue(e.getMessage().contains("层名重复"), "层名重复 fail-closed 信息须点名: " + e.getMessage());
        }
        assertTrue(threw, "重复层名必须 fail-closed（防 Set 去重漏报跨层重叠）");
    }

    /** 诊断用：把重叠列表渲染成可读串。 */
    private static String describeOverlaps(List<Overlap> overlaps) {
        StringBuilder sb = new StringBuilder();
        for (Overlap o : overlaps) {
            sb.append('(').append(o.layerA).append(',').append(o.layerB).append(',').append(o.path).append(") ");
        }
        return sb.toString();
    }

    /** REDOS-safe 计数（indexOf 循环，照 MetricsDocConsistencyTest 口径，不用重叠量词正则）。 */
    private static int countOccurrences(String text, String token) {
        int count = 0;
        int idx = text.indexOf(token);
        while (idx >= 0) {
            count++;
            idx = text.indexOf(token, idx + token.length());
        }
        return count;
    }

    /** 主源码下所有含 {@code .java} 的包名。 */
    private static Set<String> listMainPackages() throws IOException {
        Set<String> packages = new LinkedHashSet<>();
        Path root = CORE_MAIN.toAbsolutePath().normalize();
        try (Stream<Path> walk = Files.walk(root)) {
            for (Path p : walk.filter(f -> f.toString().endsWith(".java")).collect(Collectors.toList())) {
                Path dir = p.getParent();
                String rel = root.relativize(dir).toString().replace('\\', '/');
                packages.add(rel.replace('/', '.'));
            }
        }
        return packages;
    }

    /** 主源码下所有 {@code .java}，路径相对模块目录。 */
    private static List<Path> listMainJavaFiles() throws IOException {
        if (!Files.isDirectory(CORE_MAIN)) {
            throw new IOException("找不到主源码目录 '" + CORE_MAIN.toAbsolutePath().normalize()
                    + "'。本测试必须在 whaleaudit-core 模块目录下运行（fail-closed，不跳过）。");
        }
        try (Stream<Path> walk = Files.walk(CORE_MAIN)) {
            return walk.filter(f -> f.toString().endsWith(".java"))
                    .sorted()
                    .collect(Collectors.toList());
        }
    }

    private static String relativeUnixPath(Path file) {
        String abs = file.toAbsolutePath().normalize().toString().replace('\\', '/');
        String marker = "/" + CORE_MAIN.toString().replace('\\', '/') + "/";
        int idx = abs.indexOf(marker);
        if (idx >= 0) {
            return CORE_MAIN.toString().replace('\\', '/') + "/" + abs.substring(idx + marker.length());
        }
        return file.toString().replace('\\', '/');
    }

    private static int lineOf(String text, int offset) {
        int line = 1;
        for (int i = 0; i < offset && i < text.length(); i++) {
            if (text.charAt(i) == '\n') {
                line++;
            }
        }
        return line;
    }

    /** 在层依赖图里找一个环；无环返回 null。 */
    private static List<String> findCycle(Map<String, Set<String>> graph) {
        for (String start : graph.keySet()) {
            List<String> path = new ArrayList<>();
            if (dfsCycle(start, graph, new LinkedHashSet<>(), path)) {
                path.add(start);
                return path;
            }
        }
        return null;
    }

    private static boolean dfsCycle(String node, Map<String, Set<String>> graph,
                                    Set<String> visited, List<String> path) {
        if (!visited.add(node)) {
            return false;
        }
        path.add(node);
        for (String next : graph.getOrDefault(node, Collections.emptySet())) {
            if (path.contains(next)) {
                path.add(next);
                return true;
            }
            if (dfsCycle(next, graph, visited, path)) {
                return true;
            }
        }
        path.remove(path.size() - 1);
        return false;
    }

    /** 一处越层依赖。 */
    private static final class Violation {
        private final String fromLayer;
        private final String toLayer;
        private final String file;
        private final int line;
        private final String targetPackage;

        Violation(String fromLayer, String toLayer, String file, int line, String targetPackage) {
            this.fromLayer = fromLayer;
            this.toLayer = toLayer;
            this.file = file;
            this.line = line;
            this.targetPackage = targetPackage;
        }

        String describe() {
            return fromLayer + " -> " + toLayer + "  (" + file + ":" + line
                    + "，import " + targetPackage + ".*)";
        }
    }

    /** 一处层 paths 重叠：两个不同层名 + 被双重覆盖的路径。findOverlaps 按 (layerA, layerB, path) 字典序排序。 */
    private static final class Overlap {
        private final String layerA;
        private final String layerB;
        private final String path;

        Overlap(String layerA, String layerB, String path) {
            this.layerA = layerA;
            this.layerB = layerB;
            this.path = path;
        }
    }
}
