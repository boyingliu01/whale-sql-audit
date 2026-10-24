package io.github.boyingliu01.whaleaudit.explain;

/**
 * 系统单调时钟：{@link System#nanoTime()} 的直接委托。
 *
 * <p>独立成包级类（而不是接口内的嵌套类）有两个原因：
 * ① Checkstyle {@code FinalClass} 要求「只有私有构造器的类必须 final」，
 *    而接口内嵌套类显式 {@code final} 会被 {@code InterfaceIsType} 视为可疑；
 * ② 包级类可给构造器默认可见性，既不被外部实例化，也不必声明 {@code final}。</p>
 *
 * <p>无状态、线程安全。</p>
 */
final class SystemNanoClock implements NanoClock {

    @Override
    public long nanoTime() {
        return System.nanoTime();
    }
}
