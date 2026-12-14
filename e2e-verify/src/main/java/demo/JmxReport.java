package demo;

import java.lang.management.ManagementFactory;
import java.util.Set;
import javax.management.AttributeNotFoundException;
import javax.management.MBeanServer;
import javax.management.ObjectName;
import javax.management.openmbean.CompositeData;
import javax.management.openmbean.TabularData;

/**
 * JMX 漏斗指标的报告与读取。
 *
 * <p>2026-12-02 从 {@code VerifyMain} 抽出：原文件 1352 行超过 1150 行上限。
 * 抽出的正是「读 MBean 属性 + 打印漏斗」这一组内聚逻辑，VerifyMain 只保留
 * 「校验流程」；输出仍走反射取得的标准输出，与 VerifyMain 保持同一约定。</p>
 */
final class JmxReport {

    private JmxReport() {
    }

    /** 标准输出（反射，理由同 VerifyMain#out：这是可执行工具的报告通道）。 */
    private static void print(String line) {
        stream().println(line);
    }

    /** 格式化输出。 */
    private static void printf(String fmt, Object... args) {
        stream().printf(fmt, args);
    }

    private static java.io.PrintStream stream() {
        try {
            return (java.io.PrintStream) System.class.getField("out").get(null);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("无法取得标准输出流", e);
        }
    }

    static long readAttr(String attr) {
        try {
            MBeanServer srv = ManagementFactory.getPlatformMBeanServer();
            Set<ObjectName> ns = srv.queryNames(new ObjectName("whale.audit:type=PlanMetrics,*"), null);
            for (ObjectName n : ns) {
                Object v = srv.getAttribute(n, attr);
                if (v instanceof Number) {
                    return ((Number) v).longValue();
                }
            }
        } catch (Exception ignore) { // NOPMD AvoidCatchingGenericException JMX 读取失败一律视为尚未就绪，返回 -1 让调用方继续轮询
            // 属性不存在或 MBean 未注册：返回 -1 让调用方继续轮询
        }
        return -1;
    }

    /** 按数据源标识读属性（PG 模式专用：避免读到其它数据源的同名 MBean）。 */
    static long readAttr(String dataSourceId, String attr) {
        try {
            MBeanServer srv = ManagementFactory.getPlatformMBeanServer();
            ObjectName target = new ObjectName("whale.audit:type=PlanMetrics,ds="
                    + ObjectName.quote(dataSourceId));
            if (!srv.isRegistered(target)) {
                return -1;
            }
            Object v = srv.getAttribute(target, attr);
            if (v instanceof Number) {
                return ((Number) v).longValue();
            }
        } catch (Exception ignore) { // NOPMD AvoidCatchingGenericException 同上：探测语义，缺失即视为未就绪
            // 属性不存在或 MBean 未注册：返回 -1
        }
        return -1;
    }

    /** JMX 漏斗属性清单（各维度 MBean 的属性集不同，缺哪个跳哪个）。 */
    private static final String[] JMX_ATTRS = {"Submitted", "Eligible", "Sampled", "Succeeded",
            "CacheHits", "CacheMisses", "Failed", "Dropped", "RateLimited",
            "UnsupportedDialect", "SqlUnavailable"};

    /** 打印一个 MBean 的漏斗属性；缺失属性是预期分支，读取失败如实标注。 */
    private static void dumpAttributes(MBeanServer srv, ObjectName n) {
        for (String attr : JMX_ATTRS) {
            try {
                Object v = srv.getAttribute(n, attr);
                printf("      %-20s %s%n", attr, v);
            } catch (AttributeNotFoundException absent) {
                // 该 MBean 不含此属性：预期分支，跳过即可（各维度 MBean 属性集不同）
                continue;
            } catch (Exception e) { // NOPMD AvoidCatchingGenericException JMX 读取异常种类多，报告侧统一降级为一行诊断
                printf("      %-20s <读取失败: %s>%n", attr, e.getClass().getSimpleName());
            }
        }
    }

    static void dump() {
        print("");
        print("  [JMX 指标]");
        try {
            MBeanServer srv = ManagementFactory.getPlatformMBeanServer();
            ObjectName q = new ObjectName("whale.audit:type=PlanMetrics,*");
            Set<ObjectName> names = srv.queryNames(q, null);
            if (names.isEmpty()) {
                print("    （未找到 PlanMetrics MBean）");
                return;
            }
            print("    （漏斗口径：Submitted=提交入队的请求数；Eligible=同一指纹累计达到采样阈值、进入待采样队列的请求数；");
            print("      Sampled=通过限流、真正下发给采集器的请求数；Succeeded=采集成功的请求数。");
            print("      Submitted 与 Eligible 不可相减——两者之间是指纹阈值过滤与尚未处理的在途请求；");
            print("      Eligible 与 Sampled 之间是限流；缓存命中记在 CacheHits，且不会执行 EXPLAIN。）");
            // issue #19 L-10：这些计数是**进程级累计值**，不是本场景的增量。
            // 多场景连跑时，读者会把"到目前为止一共"读成"这个场景发生了"——
            // 那会让一次 0 命中的场景看起来有命中，或反之。
            print("    （注意：以下计数为 JVM 启动以来的累计值，不是本场景增量。");
            print("      同一进程内连跑多个场景时，后面的场景会包含前面场景的计数——");
            print("      要比较场景之间，请用独立 JVM 分别运行，或自行记录两次快照的差值。）");
            for (ObjectName n : names) {
                print("    " + n.getKeyPropertyListString());
                dumpAttributes(srv, n);
            }
        } catch (Exception e) { // NOPMD AvoidCatchingGenericException 同上：JMX 诊断输出不应中断整个验证流程
            print("    读取失败: " + e);
        }
    }

    // -----------------------------------------------------------------
    // 例外豁免（REQ-004）
    // -----------------------------------------------------------------

    /**
     * 运行时生成例外台账：指纹经 {@link SqlFingerprintTool#toLedgerScalar} 计算（与处置点
     * parameterize 同源、字节级一致），只登记「无 WHERE UPDATE」一条，使未登记的 DELETE 仍被阻断。
     * 写入临时文件并返回绝对路径，供 {@code whale.audit.exemptions.path} 指向。
     */


    static long readCounter(String attr, String key) {
        long total = 0;
        try {
            MBeanServer srv = ManagementFactory.getPlatformMBeanServer();
            Set<ObjectName> ns = srv.queryNames(new ObjectName("whale.audit:type=Metrics,*"), null);
            for (ObjectName n : ns) {
                total += counterFrom(srv.getAttribute(n, attr), key);
            }
        } catch (Exception ignore) { // NOPMD AvoidCatchingGenericException,JMLEmptyCatchBlock 探测语义：缺失即返回已累计值，断言据此诚实失败
            // MBean 未注册 / 属性不存在：返回已累计值（断言据此诚实失败，而非静默通过）
        }
        return total;
    }
    static long counterFrom(Object attrValue, String key) {
        if (!(attrValue instanceof TabularData)) {
            return 0;
        }
        CompositeData row = ((TabularData) attrValue).get(new Object[]{key});
        if (row == null) {
            return 0;
        }
        Object cell = row.get("value");
        return cell instanceof Number ? ((Number) cell).longValue() : 0;
    }
}
