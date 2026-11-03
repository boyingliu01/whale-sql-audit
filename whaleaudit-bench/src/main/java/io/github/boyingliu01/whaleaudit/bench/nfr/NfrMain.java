package io.github.boyingliu01.whaleaudit.bench.nfr;

import java.util.HashMap;
import java.util.Map;

/**
 * 真库 NFR 命令入口。
 *
 * <p>无参数或首个参数不是已知子命令时，转发给 JMH，保持既有的
 * {@code java -jar whaleaudit-bench.jar <JMH 参数>} 用法不变。</p>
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
        Handler handler = COMMANDS.get(args.length == 0 ? "" : args[0]);
        if (handler == null) {
            org.openjdk.jmh.Main.main(args);
            return;
        }
        NfrConsole.exit(handler.run(args));
    }

    @FunctionalInterface
    private interface Handler {
        int run(String[] args) throws Exception;
    }
}
