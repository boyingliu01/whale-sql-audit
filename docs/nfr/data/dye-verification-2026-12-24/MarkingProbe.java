import java.lang.reflect.Method;

/**
 * issue #59 染色开启形态验证探针。
 *
 * 直接调用 whaleaudit-bench 的 NfrContractCommand（通过反射）来跑 8 项 JDBC 语义契约；
 * 本类位于默认包，不在 AttributionResolver 的 DEFAULT_SKIP_PREFIXES 内，
 * 因此归因可以解析到本类的方法、染色真正生效（bench 类本身在跳过前缀内，不会被染色）。
 *
 * 用法：java -cp ... MarkingProbe contract --db=mysql --marking=true ...
 */
public class MarkingProbe {
    public static void main(String[] args) throws Exception {
        Class<?> cls = Class.forName("io.github.boyingliu01.whaleaudit.bench.nfr.NfrContractCommand");
        Method run = cls.getDeclaredMethod("run", String[].class);
        run.setAccessible(true);
        int rc = (Integer) run.invoke(null, (Object) args);
        System.exit(rc);
    }
}
