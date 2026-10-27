package io.github.boyingliu01.whaleaudit.attribution;

import com.alibaba.druid.DbType;
import io.github.boyingliu01.whaleaudit.api.AttributionMetricsSink;
import io.github.boyingliu01.whaleaudit.cache.LruCache;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 归因解析器：从当前线程栈里找出「业务代码」帧，并把结果按 SQL 模板缓存起来。
 *
 * <p><b>为什么必须缓存</b>：抓一次调用栈实测约 <b>4.4 微秒</b>
 * （{@code Thread.currentThread().getStackTrace()}，空循环基线 0.02 微秒）。
 * 这比普通判断贵两个数量级，绝不能每条 SQL 都抓。
 * 但同一条 SQL 模板（同一指纹）几乎总是由同一个 DAO 方法发出的，
 * 所以「每个模板抓一次」既足够准确，又把开销摊薄到可忽略。
 *
 * <p><b>并发正确性（本类最容易被写错的地方）</b>：
 * 「未命中 → 抓栈 → 写入」这三步<b>必须</b>在同一个临界区内完成。
 * 若拆成「先查、再抓、后写」（Check-Then-Act），8 线程并发首次命中同一模板时，
 * 实测会抓栈 <b>2–8 次</b>且次数不稳定；放进同一临界区后稳定 <b>1 次</b>。
 * 因此本类用 {@code synchronized} 内的 double-check，而<b>不是</b>先 get 后 put。
 *
 * <p>为什么不用 {@code ConcurrentHashMap.putIfAbsent}：它保证的是「只有一个值被写入」，
 * 不保证「只抓一次栈」—— 多个线程都会先各自抓完栈再去 putIfAbsent，
 * 抓栈开销照样发生 N 次。这正是需要临界区而不是并发容器的原因。
 *
 * <p><b>fail-open</b>：任何异常（含栈抓取异常、缓存异常）都返回 {@link Attribution#UNKNOWN}，
 * 绝不向上抛 —— 归因是锦上添花的能力，不能让它的故障影响业务 SQL 执行。
 */
public final class AttributionResolver {

    /**
     * 默认框架前缀白名单：命中这些前缀的栈帧一律跳过。
     *
     * <p>用「常量数组 + 前缀匹配」而不是正则或集合，原因有三：
     * <ol>
     *   <li>栈解析处在高频路径（虽然已缓存，但每次新模板都会跑），正则编译开销不值得；</li>
     *   <li>前缀匹配语义直白，不会写出「{@code com.x.*} 误匹配 {@code com.xy.*}」这类经典错误；</li>
     *   <li>配置需要<b>追加</b>项时，直接往这个数组之后追加即可，不必改比较逻辑。</li>
     * </ol>
     *
     * <p><b>只增不减</b>：配置项 {@code skipPackages} 只能往里加，不能移除这里的任何一项。
     * 原因：若允许移除 {@code com.alibaba.druid.}，归因会退回成
     * {@code ConnectionProxyImpl#prepareStatement} 这种无用结果，
     * 使用者会以为工具坏了 —— 这种「配置能把自己弄坏」的开关不该存在。
     */
    private static final String[] DEFAULT_SKIP_PREFIXES = {
            // whaleAudit 自身：归因绝不能定位到审计组件内部
            "io.github.boyingliu01.whaleaudit.",
            // Druid 连接池：Filter 的直接调用方
            "com.alibaba.druid.",
            // JDK / 扩展
            "java.",
            "javax.",
            "sun.",
            "jdk.",
            // Spring：AOP 代理会让栈变得很深
            "org.springframework.",
            // 持久层框架：MyBatis / Hibernate 都在业务 DAO 之上再包一层
            "org.apache.ibatis.",
            "org.mybatis.",
            "org.hibernate.",
            "jakarta.persistence.",
            "javax.persistence.",
    };

    /** 默认最大栈深度：足够跨过常见框架深度，又不至于让 getStackTrace 变慢。 */
    public static final int DEFAULT_MAX_STACK_DEPTH = 64;

    /** 默认缓存容量 */
    public static final int DEFAULT_CACHE_MAX_ENTRIES = 2000;

    private final String[] skipPrefixes;
    private final int maxStackDepth;
    private final AttributionCache cache;
    private final StackCapture stackCapture;
    private final SafeMetrics metrics;

    /**
     * 全量构造器：缓存实例由调用方提供。
     *
     * <p><b>为什么解析器应当接受缓存而不是自己创建</b>：缓存容量来自配置，属于装配决定，
     * 不是解析器的职责。由调用方传入之后，解析器只依赖 {@link AttributionCache} 的
     * 行为契约，未来换成带过期语义的缓存实现时不必改动解析逻辑。
     *
     * @param extraSkipPrefixes 配置追加的框架前缀（只加不减）
     * @param maxStackDepth     最大栈深度
     * @param stackCapture      抓栈实现（{@code null} 用默认）
     * @param metrics           指标汇点（{@code null} 用 NOOP）
     * @param cache             归因缓存，不得为 {@code null}
     * @throws IllegalArgumentException {@code maxStackDepth <= 0} 或 {@code cache == null}
     */
    public AttributionResolver(List<String> extraSkipPrefixes,
                               int maxStackDepth,
                               StackCapture stackCapture,
                               AttributionMetricsSink metrics,
                               AttributionCache cache) {
        if (maxStackDepth <= 0) {
            throw new IllegalArgumentException("maxStackDepth 必须为正整数: " + maxStackDepth);
        }
        if (cache == null) {
            throw new IllegalArgumentException("cache 不得为 null");
        }
        this.skipPrefixes = mergeSkipPrefixes(extraSkipPrefixes);
        this.maxStackDepth = maxStackDepth;
        this.cache = cache;
        this.stackCapture = stackCapture == null ? StackCapture.THREAD : stackCapture;
        this.metrics = SafeMetrics.forAttribution(metrics);
    }

    /**
     * 把配置的前缀合并到默认前缀之后（默认项永远在前，即永远生效）。
     */
    private static String[] mergeSkipPrefixes(List<String> extra) {
        List<String> merged = new ArrayList<String>(DEFAULT_SKIP_PREFIXES.length + (extra == null ? 0 : extra.size()));
        Collections.addAll(merged, DEFAULT_SKIP_PREFIXES);
        if (extra != null) {
            for (String p : extra) {
                if (p != null && !p.isEmpty()) {
                    merged.add(p);
                }
            }
        }
        return merged.toArray(new String[0]);
    }

    /**
     * 解析归因（带缓存）。
     *
     * <p>语义：同一个 {@code (dbType, configVersion, fingerprint)} 只抓一次栈。
     *
     * @return 归因；无法归因或发生任何异常时返回 {@link Attribution#UNKNOWN}（永不为 {@code null}）
     */
    public Attribution resolve(DbType dbType, long configVersion, String fingerprint) {
        try {
            final String key = AttributionCache.buildKey(dbType, configVersion, fingerprint);
            final AtomicBoolean loaded = new AtomicBoolean(false);

            // 把「查缓存 → 抓栈 → 写缓存」整体交给 getOrLoad，由缓存在自己的锁内串行化。
            // 先前是 synchronized (cache) 包着 cache.get()/cache.put()：能工作，但依赖
            // "调用方拿到的锁对象恰好就是缓存内部的锁"这个未写进任何签名的巧合 ——
            // get/put 各自 synchronized，嵌套重入之所以安全只因为监视器同源。
            // 缓存若改成分段锁，那段代码会静默失去原子性（并发下重复抓栈），不会有任何告警。
            // 现在只依赖 getOrLoad 的契约。
            Attribution result = cache.getOrLoad(key, new LruCache.Loader<Attribution>() {
                @Override
                public Attribution load() {
                    long start = System.nanoTime();
                    Attribution resolved = captureAndResolve();
                    metrics.onStackCaptured(System.nanoTime() - start);
                    loaded.set(true);
                    return resolved;
                }
            });

            // loader 未被执行 ⇒ 本次是缓存命中（与原实现 cached != null 分支同义）
            if (!loaded.get()) {
                metrics.onCacheHit();
            }
            return result == null ? Attribution.UNKNOWN : result;
        } catch (Throwable t) { // NOPMD AvoidCatchingThrowable 归因是旁路能力，内部异常一律降级为 UNKNOWN
            // 归因失败绝不影响业务：降级为 UNKNOWN
            metrics.onError(t);
            return Attribution.UNKNOWN;
        }
    }

    /**
     * 真正抓栈并解析（不加锁，由 {@link #resolve} 在临界区内调用）。
     */
    private Attribution captureAndResolve() {
        StackTraceElement[] stack = stackCapture.capture();
        if (stack == null || stack.length == 0) {
            metrics.onUnknown();
            return Attribution.UNKNOWN;
        }
        Attribution result = findFirstBusinessFrame(stack);
        if (!result.isKnown()) {
            metrics.onUnknown();
        }
        return result;
    }

    /**
     * 从栈中找第一个不在跳过前缀内的帧。
     *
     * <p>从索引 0 开始扫描（而非从栈底），因为索引 0 是最贴近故障现场的位置；
     * 跳过前缀会滤掉框架帧，剩下的第一个就是最内层的业务代码。
     */
    private Attribution findFirstBusinessFrame(StackTraceElement[] stack) {
        int limit = Math.min(stack.length, maxStackDepth);
        Attribution found = null;
        int i = 0;
        while (found == null && i < limit) {
            StackTraceElement frame = stack[i];
            if (frame != null && isBusinessFrame(frame)) {
                found = Attribution.of(frame.getClassName(), frame.getMethodName());
            }
            i++;
        }
        return found == null ? Attribution.UNKNOWN : found;
    }

    /** 该帧是否为业务帧（非 null、类名非空、且不在跳过前缀内） */
    private boolean isBusinessFrame(StackTraceElement frame) {
        String className = frame.getClassName();
        return className != null && !shouldSkip(className);
    }

    /** 判断某个类名是否属于应跳过的框架前缀 */
    private boolean shouldSkip(String className) {
        for (String prefix : skipPrefixes) {
            if (className.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    /** 缓存统计：命中次数（供 JMX 与测试） */
    public long getCacheHits() {
        return cache.getHits();
    }

    /** 缓存统计：未命中次数 */
    public long getCacheMisses() {
        return cache.getMisses();
    }

    /** 缓存当前条目数 */
    public int getCacheSize() {
        return cache.size();
    }

    /**
     * 抓栈动作的可注入抽象。
     *
     * <p>抽象出接口不是为了「将来可能换实现」，而是为了<b>可测</b>：
     * AC-2.5 要求断言「8 线程并发首命中恰好抓栈 1 次」，
     * 而真实 {@code getStackTrace()} 的次数无法从外部观测。
     */
    public interface StackCapture {
        /** @return 栈帧数组，索引 0 为最近调用 */
        StackTraceElement[] capture();

        /** 默认实现：抓当前线程栈 */
        StackCapture THREAD = () -> Thread.currentThread().getStackTrace();
    }

}
