package io.github.boyingliu01.whaleaudit.config;

/**
 * Druid 运行时版本下限检查。
 *
 * <p><b>为什么需要</b>：whaleAudit 在每条待审计语句上都要取 SQL 方言。
 * Druid 1.2.25 的 {@code SQLDialect.of} 每次调用都重读方言与关键字资源
 * （实测约 130µs/句）；1.2.28 改为静态缓存后降到约 2µs/句。
 * L2 兜底场景「性能损耗 ≤5%」只在 1.2.28+ 上成立，因此把下限写进代码而不仅是文档。</p>
 *
 * <p><b>只告警、不抛出</b>：审计组件的第一原则是绝不打断业务。版本过低意味着
 * 性能承诺不成立，但功能仍可用；启动时给出明确告警，由接入方决定是否升级，
 * 比让连接池启动失败更合适。</p>
 */
public final class DruidVersionGuard {

    /** 支持的最低 Druid 版本。 */
    public static final String MINIMUM = "1.2.28";

    private DruidVersionGuard() {
    }

    /**
     * 实际版本是否低于下限；无法识别的版本按「低于」处理（保守）。
     */
    public static boolean isBelowMinimum(String actualVersion) {
        int[] actual = parse(actualVersion);
        return actual == null || compare(actual, parse(MINIMUM)) < 0;
    }

    /**
     * 生成启动告警文本；版本满足要求时返回 {@code null}。
     */
    public static String warning(String actualVersion) {
        if (!isBelowMinimum(actualVersion)) {
            return null;
        }
        return "whaleAudit 需要 Druid >= " + MINIMUM + "，当前运行时为 "
                + (actualVersion == null ? "unknown" : actualVersion)
                + "：审计仍可工作，但 L2 兜底场景的 ≤5% 性能承诺不成立"
                + "（1.2.25 的 SQLDialect.of 每句重读资源约 130µs，1.2.28 改为缓存后约 2µs）";
    }

    /**
     * 解析 {@code 1.2.28} / {@code 1.2.28-SNAPSHOT} / {@code 1.2.28.1}；非法返回 null。
     *
     * <p>只比较版本号开头的数字段：预发布后缀（{@code -SNAPSHOT}、{@code -beta}）
     * 不参与比较，因此 {@code 1.2.28-SNAPSHOT} 视为满足下限。这里假定预发布构建
     * 已包含对应的性能修复；若某次预发布没有，仍会漏报——这是「只告警」的刻意取舍，
     * 不影响审计功能。数字限定为 ASCII，避免 Unicode 数字带来与部署版本号无关的判定。</p>
     */
    private static int[] parse(String version) {
        if (version == null) {
            return null; // NOPMD ReturnEmptyCollectionRatherThanNull 语义不同：null=无法解析，空数组=解析出零段版本
        }
        String text = version.trim();
        int end = 0;
        while (end < text.length()
                && (isAsciiDigit(text.charAt(end)) || text.charAt(end) == '.')) {
            end++;
        }
        if (end == 0) {
            return null; // NOPMD ReturnEmptyCollectionRatherThanNull 同上：非法输入必须与"零段"区分
        }
        String[] parts = text.substring(0, end).split("\\.", -1);
        int[] nums = new int[parts.length];
        for (int i = 0; i < parts.length; i++) {
            if (parts[i].isEmpty()) {
                return null; // NOPMD ReturnEmptyCollectionRatherThanNull 同上
            }
            try {
                nums[i] = Integer.parseInt(parts[i]);
            } catch (NumberFormatException e) {
                return null; // NOPMD ReturnEmptyCollectionRatherThanNull 同上
            }
        }
        return nums;
    }

    private static boolean isAsciiDigit(char c) {
        return c >= '0' && c <= '9';
    }

    /** 逐段比较，缺失段按 0 处理。 */
    private static int compare(int[] left, int[] right) {
        int len = Math.max(left.length, right.length);
        for (int i = 0; i < len; i++) {
            int a = i < left.length ? left[i] : 0;
            int b = i < right.length ? right[i] : 0;
            if (a != b) {
                return a < b ? -1 : 1;
            }
        }
        return 0;
    }
}
