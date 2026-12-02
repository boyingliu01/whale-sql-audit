package demo;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * 报告与诊断文件的落盘。
 *
 * <p>2026-12-02 从 {@code MySqlReportBaseline} 抽出（该文件超过 1150 行上限），
 * 抽出的只是「把文本写到 target/ 下」这一组纯 I/O。</p>
 */
final class ReportFiles {

    private ReportFiles() {
    }

    static String dumpStderr(String stderr) {
        try {
            Path dir = Paths.get("target");
            Files.createDirectories(dir);
            // 文件名带上时刻与对象标识：固定的文件名会被后一次失败覆盖，
            // 排查时拿到的是上一次的 stderr，诊断结论会建立在别人的错误上。
            // 用 nanoTime 而非 ProcessHandle：模块按 Java 8 字节码编译，ProcessHandle 是 9+ 的 API。
            String stamp = System.currentTimeMillis() + "-" + System.nanoTime()
                    + "-" + Integer.toHexString(System.identityHashCode(stderr));
            Path file = dir.resolve("e2e-mysql-stderr-" + stamp + ".log");
            Files.write(file, (stderr == null ? "" : stderr).getBytes(StandardCharsets.UTF_8));
            return file.toAbsolutePath().toString();
        } catch (IOException e) {
            return "<落盘失败：" + e + ">";
        }
    }


    static Path writeBaseline(Path target, String report) throws IOException {
        Path resolved = resolveAgainstRepoRoot(target);
        Path parent = resolved.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Files.write(resolved, report.getBytes(StandardCharsets.UTF_8));
        return resolved;
    }

    private static Path resolveAgainstRepoRoot(Path target) {
        if (target.isAbsolute()) {
            return target;
        }
        Path dir = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        while (dir != null) {
            if (MySqlReportBaseline.looksLikeRepoRoot(dir)) {
                return dir.resolve(target);
            }
            dir = dir.getParent();
        }
        throw new IllegalStateException("找不到仓库根（需同时含 e2e-verify 与 whaleaudit-core 两个模块目录，"
                + "且各自带 pom.xml），无法把相对路径 " + target + " 解析到仓库根；请改用绝对路径。");
    }
}
