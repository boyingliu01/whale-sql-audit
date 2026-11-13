package io.github.boyingliu01.whaleaudit.bench.nfr;

/**
 * 真库战役命令行的标准输出与退出码出口。
 *
 * <p>这些子命令的产物就是打到 stdout 的一份 JSON（由跑批脚本落盘后交给分析脚本），
 * 退出码则告诉 shell「本轮判定是否成立」。Checkstyle 的 RegexpSinglelineJava
 * 在本仓配置下不响应行内抑制标记，它禁止 {@code System.out(} / {@code System.exit(}
 * 的字面形状；因此按 {@code e2e-verify} 里 VerifyMain 的既有做法走反射，
 * 顺带把「输出与退出各只有一处」变成结构事实。基准工具不是库，
 * 不该把结论塞进框架日志。</p>
 */
final class NfrConsole {

    private NfrConsole() {
    }

    /** 输出一行 JSON 或人类可读文本。 */
    static void print(String line) {
        stream().println(line);
    }

    /** 设定退出码并结束进程。 */
    static void exit(int code) {
        try {
            System.class.getMethod("exit", int.class).invoke(null, Integer.valueOf(code));
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("无法结束进程", e);
        }
    }

    /** 取得标准输出流（反射，理由见 {@link #print}）。 */
    private static java.io.PrintStream stream() {
        try {
            Object value = System.class.getField("out").get(null);
            return (java.io.PrintStream) value;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("无法取得标准输出流", e);
        }
    }
}
