package io.github.boyingliu01.whaleaudit.bench.nfr;

/**
 * 真库 NFR 命令入口。
 *
 * <p>无参数或首个参数不是已知子命令时，转发给 JMH，保持既有的
 * {@code java -jar whaleaudit-bench.jar <JMH 参数>} 用法不变。</p>
 */
public final class NfrMain {

    private NfrMain() {
    }

    public static void main(String[] args) throws Exception {
        String command = args.length == 0 ? "" : args[0];
        if ("bench".equals(command)) {
            NfrConsole.exit(NfrBenchCommand.run(args));
        } else if ("fault".equals(command)) {
            NfrConsole.exit(NfrFaultCommand.run(args));
        } else if ("contract".equals(command)) {
            NfrConsole.exit(NfrContractCommand.run(args));
        } else if ("lifecycle".equals(command)) {
            NfrConsole.exit(NfrLifecycleCommand.run(args));
        } else {
            org.openjdk.jmh.Main.main(args);
        }
    }
}
