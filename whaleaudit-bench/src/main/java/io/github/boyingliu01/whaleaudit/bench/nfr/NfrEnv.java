package io.github.boyingliu01.whaleaudit.bench.nfr;

import com.alibaba.druid.pool.DruidDataSource;
import io.github.boyingliu01.whaleaudit.filter.WhaleAuditFilter;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.management.ManagementFactory;
import java.lang.management.OperatingSystemMXBean;
import java.lang.management.RuntimeMXBean;
import java.nio.charset.Charset;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Properties;
import java.util.concurrent.TimeUnit;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;

/**
 * 环境指纹。预算 §methodology.environment 要求「脱离环境的单点数字不作数」，
 * 因此每个原始结果文件都带同一份指纹，报告只引用带指纹的数据。
 */
final class NfrEnv {

    private NfrEnv() {
    }

    static NfrJson fingerprint(NfrOptions options, String dbVersion) {
        RuntimeMXBean runtime = ManagementFactory.getRuntimeMXBean();
        OperatingSystemMXBean os = ManagementFactory.getOperatingSystemMXBean();
        NfrJson json = new NfrJson().beginObject()
                .field("capturedAt", java.time.Instant.now().toString())
                // 容器里的 JRE 镜像没有 git 二进制，由编排脚本在宿主机取 HEAD 后传入；
                // 通过 --commit 显式覆盖时同样记录来源，避免指纹变成无法追溯的自述。
                .field("commit", options.get("commit", git("rev-parse", "HEAD")))
                .field("gitDirty", options.has("git-dirty")
                        ? Boolean.parseBoolean(options.get("git-dirty", "true"))
                        : git("status", "--porcelain").length() > 0)
                .field("artifactSha256", artifactSha256(options))
                .field("druidVersion", druidVersion())
                .field("jdkVersion", System.getProperty("java.version"))
                .field("javaVm", System.getProperty("java.vm.name") + " " + System.getProperty("java.vm.version"))
                .field("jvmArgs", join(runtime.getInputArguments()))
                .field("os", System.getProperty("os.name") + " " + System.getProperty("os.version") + " "
                        + System.getProperty("os.arch"))
                .field("processors", os.getAvailableProcessors())
                .field("maxHeapBytes", Runtime.getRuntime().maxMemory())
                .field("db", options.get("db", "unknown"))
                .field("dbVersion", dbVersion)
                .field("injectedRttMs", options.getDouble("rtt-ms", 0.0))
                .field("loadSeed", options.getLong("seed", 20261102L));
        return json.endObject();
    }

    private static String artifactSha256(NfrOptions options) {
        String explicit = options.get("artifact", "");
        File file = explicit.isEmpty() ? codeSourceFile() : new File(explicit);
        if (file == null || !file.isFile()) {
            return "classes-or-unknown";
        }
        try (InputStream in = new FileInputStream(file)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) >= 0) {
                digest.update(buffer, 0, read);
            }
            StringBuilder out = new StringBuilder();
            for (byte b : digest.digest()) {
                out.append(String.format("%02x", b & 0xFF));
            }
            return out.toString();
        } catch (IOException e) {
            return "unreadable: " + e.getMessage();
        } catch (NoSuchAlgorithmException e) {
            return "sha256-unavailable";
        }
    }

    private static File codeSourceFile() {
        try {
            return new File(WhaleAuditFilter.class.getProtectionDomain()
                    .getCodeSource().getLocation().toURI());
        } catch (Exception e) {
            return null;
        }
    }

    private static String druidVersion() {
        String version = DruidDataSource.class.getPackage().getImplementationVersion();
        if (version != null) {
            return version;
        }
        Properties props = new Properties();
        try (InputStream in = DruidDataSource.class.getResourceAsStream(
                "/META-INF/maven/com.alibaba/druid/pom.properties")) {
            if (in != null) {
                props.load(in);
                String fromPom = props.getProperty("version");
                if (fromPom != null && !fromPom.isEmpty()) {
                    return fromPom;
                }
            }
        } catch (IOException e) {
            return "unknown";
        }
        return "unknown";
    }

    // argv 由本类内部拼定：command[0] 恒为 "git"，其余是写死的子命令与 --format 选项，
    // 不拼任何来自环境/命令行的字符串。取制品指纹是为了让报告能证明数据同源。
    @SuppressFBWarnings(value = "COMMAND_INJECTION", justification = "命令表全部为内置常量，无外部输入")
    private static String git(String... args) {
        String[] command = new String[args.length + 1];
        command[0] = "git";
        System.arraycopy(args, 0, command, 1, args.length);
        Process process = null;
        try {
            process = new ProcessBuilder(command).redirectErrorStream(true).start();
            process.getOutputStream().close();
            String output = readAll(process.getInputStream()).trim();
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return "timeout";
            }
            return output.isEmpty() ? "unknown" : output;
        } catch (IOException e) {
            return "unknown";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "interrupted";
        } finally {
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }

    private static String readAll(InputStream in) throws IOException {
        StringBuilder out = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(in, Charset.forName("UTF-8")))) {
            String line;
            while ((line = reader.readLine()) != null) {
                out.append(line).append('\n');
            }
        }
        return out.toString();
    }

    private static String join(java.util.List<String> values) {
        StringBuilder out = new StringBuilder();
        for (String value : values) {
            if (out.length() > 0) {
                out.append(' ');
            }
            out.append(value);
        }
        return out.toString();
    }
}
