package io.github.boyingliu01.whaleaudit.bench.nfr;

import java.util.HashMap;
import java.util.Map;

/** {@code --key=value} / {@code --key value} 形式的命令行参数。 */
final class NfrOptions {

    /** 压测进程与被测库之间的本机回环地址：RTT 代理与容器端口映射都只监听回环。 */
    static final String LOOPBACK = "127.0.0.1"; // NOPMD AvoidUsingHardCodedIP 默认本机目标，可被 --host / --url 覆盖

    private final Map<String, String> values = new HashMap<String, String>();

    private NfrOptions() {
    }

    static NfrOptions parse(String[] args, int from) {
        NfrOptions options = new NfrOptions();
        // 显式游标而非 for(;;i++)：--key value 需要吞掉后一个 token，
        // 在 for 头之外改循环变量会被 Checkstyle 的 ModifiedControlVariable 判为缺陷。
        int i = from;
        while (i < args.length) {
            String arg = args[i];
            i++;
            if (!arg.startsWith("--")) {
                throw new IllegalArgumentException("无法识别的参数: " + arg);
            }
            String body = arg.substring(2);
            int eq = body.indexOf('=');
            if (eq >= 0) {
                options.values.put(body.substring(0, eq), body.substring(eq + 1));
            } else if (i < args.length && !args[i].startsWith("--")) {
                options.values.put(body, args[i]);
                i++;
            } else {
                options.values.put(body, "true");
            }
        }
        return options;
    }

    String get(String key, String defaultValue) {
        String value = values.get(key);
        return value == null ? defaultValue : value;
    }

    String require(String key) {
        String value = values.get(key);
        if (value == null || value.isEmpty()) {
            throw new IllegalArgumentException("缺少必填参数 --" + key);
        }
        return value;
    }

    int getInt(String key, int defaultValue) {
        return Integer.parseInt(get(key, String.valueOf(defaultValue)));
    }

    long getLong(String key, long defaultValue) {
        return Long.parseLong(get(key, String.valueOf(defaultValue)));
    }

    double getDouble(String key, double defaultValue) {
        return Double.parseDouble(get(key, String.valueOf(defaultValue)));
    }

    boolean has(String key) {
        return values.containsKey(key);
    }

    void override(String key, String value) {
        values.put(key, value);
    }

    /** 复制一份参数，供「每个数据源一个 dsId」的场景使用，避免污染调用方的环境指纹。 */
    NfrOptions copy() {
        NfrOptions copy = new NfrOptions();
        copy.values.putAll(values);
        return copy;
    }

    String jdbcUrl() {
        String explicit = get("url", "");
        if (!explicit.isEmpty()) {
            return explicit;
        }
        String db = require("db");
        String host = get("host", LOOPBACK);
        int port = getInt("port", "mysql".equals(db) ? 3308 : 5438);
        String database = get("database", "bench");
        if ("mysql".equals(db)) {
            return "jdbc:mysql://" + host + ":" + port + "/" + database
                    + "?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC"
                    + "&rewriteBatchedStatements=true";
        }
        if ("postgresql".equals(db)) {
            return "jdbc:postgresql://" + host + ":" + port + "/" + database;
        }
        throw new IllegalArgumentException("--db 只支持 mysql / postgresql，收到: " + db);
    }
}
