package io.github.boyingliu01.whaleaudit.gate;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * 命名空间残留门禁：受版本控制的文本文件中，旧命名空间字面量与新坐标畸形态计数必须为 0。
 *
 * <p>设计要点（sprint-20261009-15 / requirements v3 AC-3.3、AC-3.4）：
 * <ul>
 *   <li>探测词以常量拼接构造，本文件源码中不落地任何探测字面量（自指排除）。</li>
 *   <li>白名单为行级哨兵：仅 {@code legacy-refs} 注释对之间的行豁免（迁移说明必须引用旧坐标），
 *       哨兵必须成对且不嵌套，任何畸形态即失败（fail-closed）。</li>
 *   <li>扫描根 = git ls-files（受版本控制文件，git 只列 tracked 文件故无需目录排除）；
 *       UTF-8 校验失败按二进制跳过。</li>
 *   <li>本测试是本地护栏（可被 -DskipTests 跳过、依赖 .git 存在）；权威静态门禁在 XP-Gate。
 *       无 .git 的源码分发形态（ZIP/tarball）下本测试失败属预期，见 README 运维小节。</li>
 * </ul>
 */
class ResidualNamespaceTest {

    /** 旧命名空间点形态（拼接构造，避免自命中）。 */
    private static final String LEGACY_DOT = "com" + "." + "hj";
    /** 旧命名空间斜杠形态（拼接构造，避免自命中）。 */
    private static final String LEGACY_SLASH = "com" + "/" + "hj";

    /** 新 groupId 畸形态：误把 artifactId 拼进 groupId（docs/CHANGELOG 曾写错的真实缺陷，正向探针）。 */
    private static final String MALFORMED_GROUP_ID =
            "<groupId>io.github.boyingliu01" + "." + "whaleaudit</groupId>";
    /** 本地仓库路径畸形态：误多出 artifactId 一级目录。 */
    private static final String MALFORMED_REPO_PATH =
            "io/github/boyingliu01" + "/" + "whaleaudit" + "/whaleaudit-core";

    private static final String SENTINEL_START = "<!-- legacy-refs:start -->";
    private static final String SENTINEL_END = "<!-- legacy-refs:end -->";

    private static final Pattern BINARY_EXT = Pattern.compile(
            "(?i)\\.(png|jpe?g|gif|ico|jar|class|zip|gz|tar|pdf|woff2?|ttf|eot)$");

    /** 带原始行号的行（哨兵剥离后仍可准确定位）。 */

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

    /** git ls-files 全量 tracked 文件（读取进程输出，Java 8 无 InputStream.readAllBytes）。 */
    private static String readProcessOutput(InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) >= 0) {
            bos.write(buf, 0, n);
        }
        return new String(bos.toByteArray(), StandardCharsets.UTF_8);
    }

    private static List<Path> trackedTextFiles(Path root) throws IOException {
        ProcessBuilder pb = new ProcessBuilder(
                "git", "-c", "core.quotepath=off", "ls-files");
        pb.directory(root.toFile());
        pb.redirectErrorStream(false);
        Process p = pb.start();
        List<String> lines;
        try {
            lines = Arrays.asList(
                    readProcessOutput(p.getInputStream()).split("\n"));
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
        for (String rawLine : lines) {
            String rel = rawLine.trim();
            if (rel.isEmpty() || BINARY_EXT.matcher(rel).find()) {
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

    private static List<String> readLines(Path f) throws IOException {
        return Files.readAllLines(f, StandardCharsets.UTF_8);
    }

    /** 返回该文件中未命中白名单的行（携带原始行号）；哨兵畸形态直接失败。 */
    private static List<SrcLine> nonWhitelistedLines(Path f, List<String> all) {
        List<SrcLine> result = new ArrayList<>();
        boolean inWhitelist = false;
        for (int i = 0; i < all.size(); i++) {
            String line = all.get(i);
            boolean hasStart = line.contains(SENTINEL_START);
            boolean hasEnd = line.contains(SENTINEL_END);
            validateSentinels(f, hasStart, hasEnd, inWhitelist);
            if (hasStart) {
                inWhitelist = true;
                continue;
            }
            if (hasEnd) {
                inWhitelist = false;
                continue;
            }
            if (!inWhitelist) {
                result.add(new SrcLine(i + 1, line));
            }
        }
        if (inWhitelist) {
            fail("unclosed sentinel start at EOF: " + f);
        }
        return result;
    }

    /** 哨兵形态校验：同行首尾、嵌套起、孤立止三种畸形均直接失败。 */
    private static void validateSentinels(Path f, boolean hasStart, boolean hasEnd, boolean inWhitelist) {
        if (hasStart && hasEnd) {
            fail("malformed sentinels (start and end on one line): " + f);
        }
        if (hasStart && inWhitelist) {
            fail("nested sentinel start while already inside whitelist: " + f);
        }
        if (hasEnd && !inWhitelist) {
            fail("sentinel end without start: " + f);
        }
    }

    @Test
    void noLegacyNamespaceLiteralInTrackedFiles() throws IOException {
        Path root = repoRoot();
        List<String> offenders = new ArrayList<>();
        for (Path f : trackedTextFiles(root)) {
            String rel = root.relativize(f).toString().replace('\\', '/');
            // 路径形态检查：受版本控制文件的路径本身也不得含旧包目录（内容替换但路径漏动的漏报面）
            if (rel.contains(LEGACY_SLASH)) {
                offenders.add("(path) " + rel);
            }
            List<SrcLine> scoped = nonWhitelistedLines(f, readLines(f));
            for (SrcLine line : scoped) {
                if (line.text.contains(LEGACY_DOT) || line.text.contains(LEGACY_SLASH)) {
                    offenders.add(rel + ":" + line.no + " -> " + line.text.trim());
                }
            }
        }
        assertTrue(offenders.isEmpty(),
                () -> "legacy namespace literals found (" + offenders.size() + "):\n"
                        + String.join("\n", offenders));
    }

    /** 正向探针：新坐标的两种曾真实写错的畸形态（groupId 拼接 artifactId / 仓库路径多一级）必须为 0。 */
    @Test
    void noMalformedNewCoordinateInTrackedFiles() throws IOException {
        Path root = repoRoot();
        List<String> offenders = new ArrayList<>();
        for (Path f : trackedTextFiles(root)) {
            String rel = root.relativize(f).toString().replace('\\', '/');
            // 路径探针：合法源码路径形如 .../io/github/boyingliu01/whaleaudit/<pkg>/X.java，
            // 不含 MALFORMED_REPO_PATH 所需的 ".../whaleaudit/whaleaudit-core" 片段，无误伤
            if (rel.contains(MALFORMED_REPO_PATH)) {
                offenders.add("(path) " + rel);
            }
            List<SrcLine> scoped = nonWhitelistedLines(f, readLines(f));
            for (SrcLine line : scoped) {
                if (line.text.contains(MALFORMED_GROUP_ID)) {
                    offenders.add(rel + ":" + line.no + " (malformed groupId) -> " + line.text.trim());
                }
                if (line.text.contains(MALFORMED_REPO_PATH)) {
                    offenders.add(rel + ":" + line.no + " (malformed repo path) -> " + line.text.trim());
                }
            }
        }
        assertTrue(offenders.isEmpty(),
                () -> "malformed new-coordinate literals found (" + offenders.size() + "):\n"
                        + String.join("\n", offenders));
    }

    // ---------- 嵌套类型（置于类末尾以满足 InnerTypeLast；Java 前向引用无需前置声明） ----------

    private static final class SrcLine {
        final int no;
        final String text;

        SrcLine(int no, String text) {
            this.no = no;
            this.text = text;
        }
    }
}
