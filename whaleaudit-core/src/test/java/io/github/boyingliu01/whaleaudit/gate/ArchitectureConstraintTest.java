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
import java.util.Collections;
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
}
