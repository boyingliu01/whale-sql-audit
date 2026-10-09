package io.github.boyingliu01.whaleaudit.gate;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * 命名空间残留门禁：受版本控制的文本文件中，旧命名空间字面量计数必须为 0。
 *
 * <p>设计要点（sprint-20261009-15 / requirements v3 AC-3.3、AC-3.4）：
 * <ul>
 *   <li>探测词以常量拼接构造，本文件源码中不落地旧命名空间字面量（自指排除）。</li>
 *   <li>白名单为行级哨兵：仅 {@code legacy-refs} 注释对之间的行豁免（迁移说明必须引用旧坐标），
 *       哨兵必须成对且不嵌套，任何畸形态即失败（fail-closed）。</li>
 *   <li>扫描根 = git ls-files（受版本控制文件），排除构建产物目录；UTF-8 校验失败按二进制跳过。</li>
 * </ul>
 */
class ResidualNamespaceTest {

    /** 旧命名空间点形态（拼接构造，避免自命中）。 */
    private static final String LEGACY_DOT = "com" + "." + "hj";
    /** 旧命名空间斜杠形态（拼接构造，避免自命中）。 */
    private static final String LEGACY_SLASH = "com" + "/" + "hj";

    private static final String SENTINEL_START = "<!-- legacy-refs:start -->";
    private static final String SENTINEL_END = "<!-- legacy-refs:end -->";

    private static final Pattern BINARY_EXT = Pattern.compile(
            "(?i)\\.(png|jpe?g|gif|ico|jar|class|zip|gz|tar|pdf|woff2?|ttf|eot)$");

    private static final List<String> EXCLUDED_DIRS = List.of(
            ".git", "target", "repository", ".xp-gate", ".archlint-cache",
            ".sprint-state", ".worktrees", "node_modules", ".idea");

    /** 从测试工作目录向上定位同时含两模块子目录的仓库根；找不到即失败（fail-closed）。 */
    private static Path repoRoot() throws IOException {
        Path dir = Paths.get("").toAbsolutePath();
        while (dir != null) {
            if (Files.isDirectory(dir.resolve("whaleaudit-core"))
                    && Files.isDirectory(dir.resolve("whaleaudit-demo"))) {
                return dir;
            }
            dir = dir.getParent();
        }
        throw new IOException("repo root not found (expected ancestor containing "
                + "whaleaudit-core and whaleaudit-demo); refuse to run the gate on a wrong root");
    }

    private static List<Path> trackedTextFiles(Path root) throws IOException {
        ProcessBuilder pb = new ProcessBuilder(
                "git", "-c", "core.quotepath=off", "ls-files");
        pb.directory(root.toFile());
        pb.redirectErrorStream(false);
        Process p = pb.start();
        List<String> lines;
        try {
            lines = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8)
                    .lines().map(String::trim).filter(s -> !s.isEmpty()).toList();
        } finally {
            try {
                int code = p.waitFor();
                if (code != 0) {
                    throw new IOException("git ls-files exited " + code + "; fail-closed");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted while waiting for git ls-files", e);
            }
        }
        List<Path> files = new ArrayList<>();
        for (String rel : lines) {
            if (BINARY_EXT.matcher(rel).find()) {
                continue;
            }
            Path f = root.resolve(rel);
            if (!Files.isRegularFile(f)) {
                continue;
            }
            byte[] raw = Files.readAllBytes(f);
            try {
                StandardCharsets.UTF_8.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(java.nio.ByteBuffer.wrap(raw));
            } catch (CharacterCodingException e) {
                continue; // 非 UTF-8 文本按二进制跳过（如 UTF-16 properties）
            }
            files.add(f);
        }
        return files;
    }

    /** 返回该文件中未命中白名单的行；哨兵畸形态直接失败。 */
    private static List<String> nonWhitelistedLines(Path f, List<String> all) {
        List<String> result = new ArrayList<>();
        boolean inWhitelist = false;
        for (String line : all) {
            boolean hasStart = line.contains(SENTINEL_START);
            boolean hasEnd = line.contains(SENTINEL_END);
            if (hasStart && hasEnd) {
                fail("malformed sentinels (start and end on one line): " + f);
            }
            if (hasStart && inWhitelist) {
                fail("nested sentinel start while already inside whitelist: " + f);
            }
            if (hasEnd && !inWhitelist) {
                fail("sentinel end without start: " + f);
            }
            if (hasStart) {
                inWhitelist = true;
                continue;
            }
            if (hasEnd) {
                inWhitelist = false;
                continue;
            }
            if (!inWhitelist) {
                result.add(line);
            }
        }
        if (inWhitelist) {
            fail("unclosed sentinel start at EOF: " + f);
        }
        return result;
    }

    @Test
    void noLegacyNamespaceLiteralInTrackedFiles() throws IOException {
        Path root = repoRoot();
        List<String> offenders = new ArrayList<>();
        // 路径形态检查：受版本控制文件的路径本身也不得含旧包目录（内容替换但路径漏动的漏报面）
        for (Path f : trackedTextFiles(root)) {
            String rel = root.relativize(f).toString().replace('\\', '/');
            if (rel.contains(LEGACY_SLASH)) {
                offenders.add("(path) " + rel);
            }
        }
        for (Path f : trackedTextFiles(root)) {
            List<String> lines;
            try (Stream<String> s = Files.lines(f, StandardCharsets.UTF_8)) {
                lines = s.toList();
            } catch (IOException e) {
                throw new IOException("unreadable tracked file: " + f, e);
            }
            List<String> scoped = nonWhitelistedLines(f, lines);
            for (int i = 0; i < scoped.size(); i++) {
                String line = scoped.get(i);
                if (line.contains(LEGACY_DOT) || line.contains(LEGACY_SLASH)) {
                    offenders.add(f + ":" + (i + 1) + " -> " + line.trim());
                }
            }
        }
        assertTrue(offenders.isEmpty(),
                () -> "legacy namespace literals found (" + offenders.size() + "):\n"
                        + String.join("\n", offenders));
    }
}
