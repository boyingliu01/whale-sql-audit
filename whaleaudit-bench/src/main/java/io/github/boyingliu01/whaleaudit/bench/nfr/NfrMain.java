package io.github.boyingliu01.whaleaudit.bench.nfr;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeSet;

/**
 * 真库 NFR 命令入口。
 *
 * <p>JMH 只接受显式的 {@code jmh} 子命令转发。未知子命令若悄悄落到 JMH，
 * 拼错的 NFR 命令会以 JMH 的「无匹配 benchmark」退出，跑批脚本分不清
 * 「参数写错了」和「基准没跑」，所以这里对未知输入直接报错退出。</p>
 */
public final class NfrMain {

    private static final Map<String, Handler> COMMANDS = new HashMap<String, Handler>();

    static {
        COMMANDS.put("bench", NfrBenchCommand::run);
        COMMANDS.put("fault", NfrFaultCommand::run);
        COMMANDS.put("contract", NfrContractCommand::run);
        COMMANDS.put("lifecycle", NfrLifecycleCommand::run);
        COMMANDS.put("security", NfrSecurityCommand::run);
        COMMANDS.put("dos", NfrDosCommand::run);
        COMMANDS.put("multids", NfrMultiDsCommand::run);
        COMMANDS.put("explain-pool", NfrExplainPoolCommand::run);
        COMMANDS.put("cardinality", NfrCardinalityCommand::run);
    }

    private NfrMain() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length > 0 && "jmh".equals(args[0])) {
            org.openjdk.jmh.Main.main(Arrays.copyOfRange(args, 1, args.length));
            return;
        }
        Handler handler = args.length == 0 ? null : COMMANDS.get(args[0]);
        if (handler == null) {
            NfrConsole.print("usage: <command> [options] | jmh <JMH args>");
            NfrConsole.print("commands: " + new TreeSet<String>(COMMANDS.keySet()));
            NfrConsole.exit(64);
            return;
        }
        NfrConsole.exit(handler.run(args));
    }

    @FunctionalInterface
    private interface Handler {
        int run(String[] args) throws Exception;
    }
}
