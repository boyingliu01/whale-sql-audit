package io.github.boyingliu01.whaleaudit.attribution;

/**
 * 一条违规的<b>归因</b>：它来自哪个业务代码位置的哪一个方法。
 *
 * <p><b>这个类解决的问题</b>：审计工具报「某条 SQL 命中了 WH001」时，使用者还得自己去猜
 * 是哪段代码发出的这条 SQL。运维拿着「平均耗时 2s 的 SQL」无法派工单，
 * 拿到「{@code com.x.OrderDao#findByUser}」就能一次派对人。
 * 归因就是把前者变成后者的那一步。
 *
 * <p><b>为什么要把框架帧过滤掉</b>：Druid Filter 的调用栈天然被框架帧填满
 * （whaleAudit 自身 → Druid 连接池 → MyBatis → Spring → JDK）。
 * 直接把栈顶帧当作归因，得到的永远是 {@code com.alibaba.druid.proxy.jdbc.ConnectionProxyImpl#prepareStatement}
 * ——它对定位业务问题毫无价值，还会误导使用者去查中间件。
 * 因此解析器会跳过一组默认前缀，取第一个「看起来是业务代码」的帧。
 *
 * <p><b>脱敏契约</b>：本类<b>只</b>含「全限定类名 + 方法名」。
 * 不含文件路径、不含行号、不含参数值、不含 SQL 文本、不含时间戳。
 * 理由是归因会被写进日志并可能流向工单系统，任何随请求变化的内容（traceId、用户 ID、
 * 参数）都会同时带来隐私风险与<b>缓存失效风险</b>——见 {@link SqlMarking} 对高熵值的拦截。
 *
 * <p>不可变值对象，线程安全。
 */
public final class Attribution {

    /**
     * 无法归因时的占位值。
     *
     * <p>与 {@code null} 的区别：{@code null} 表示「没有做归因」（功能关闭或未尝试），
     * 而 {@link #UNKNOWN} 表示「尝试了，但栈里没有业务帧」。
     * 两者在指标上分开计数（{@code unknownCount}），因为前者是配置问题，后者是代码结构问题。
     */
    public static final Attribution UNKNOWN = new Attribution(null, null);

    /** 截断标记：超长文本被截断时追加，让使用者知道归因不完整。 */
    private static final String TRUNCATION_MARKER = "...";
    /** hashCode 乘子：奇数质数，JDK String#hashCode 同口径（Effective Java 第 11 条）。 */
    private static final int HASH_MULTIPLIER = 31;

    private final String className;
    private final String methodName;

    private Attribution(String className, String methodName) {
        this.className = className;
        this.methodName = methodName;
    }

    /**
     * 构造归因。
     *
     * @param className  全限定类名（{@code null} 或空串时返回 {@link #UNKNOWN}）
     * @param methodName 方法名（{@code null} 或空串时返回 {@link #UNKNOWN}）
     */
    public static Attribution of(String className, String methodName) {
        if (className == null || className.isEmpty() || methodName == null || methodName.isEmpty()) {
            return UNKNOWN;
        }
        return new Attribution(className, methodName);
    }

    /** 全限定类名；无法归因时为 {@code null} */
    public String getClassName() {
        return className;
    }

    /** 方法名；无法归因时为 {@code null} */
    public String getMethodName() {
        return methodName;
    }

    /** 是否成功归因（{@code false} 表示 {@link #UNKNOWN}） */
    public boolean isKnown() {
        return className != null;
    }

    /**
     * 归因的规范文本：{@code 全限定类名#方法名}，例如 {@code com.x.OrderDao#findByUser}。
     *
     * <p>用 {@code #} 而不是 {@code .} 分隔类与方法，是为了让人一眼区分
     * 「{@code com.x.OrderDao} 这个类的 {@code findByUser} 方法」，
     * 而不会误读成 {@code com.x.OrderDao.findByUser} 这样一个虚构的更深包名。
     *
     * @return 归因文本；{@link #UNKNOWN} 时为 {@code null}（调用方据此决定不输出）
     */
    public String asText() {
        return className == null ? null : className + '#' + methodName;
    }

    /**
     * 按最大长度截断的归因文本。
     *
     * <p>防的是「超长类名把日志行撑爆」以及「渲染进注释后注释长度不可控」。
     *
     * <p><b>截断策略：优先保留方法名与类名短名，丢掉包名前缀</b>。
     * 简单地从头部截断（{@code com.very.long.package.path.SomeDao#findBy...}）会把
     * {@code #方法名} 整个截掉，而方法名恰恰是归因里最有信息量的部分 ——
     * 只剩一长串包名对人毫无帮助。因此超长时截成
     * {@code ...path.SomeDao#findByUser} 这种形态：
     * 保留「类名尾部 + 方法名」这个能定位到人的最小信息。
     *
     * <p>若连「类短名 + # + 方法名」都放不下，则返回 {@code null},
     * 由调用方按「无法安全归因」处理（不染色/不输出），而不是输出一段半截包名。
     *
     * @param maxLength 最大长度（含截断标记），必须为正数
     * @return 截断后的文本；{@link #UNKNOWN} 或无法安全截断时为 {@code null}
     */
    public String asTextTruncatedTo(int maxLength) {
        String text = asText();
        if (text == null || maxLength <= 0) {
            return null;
        }
        if (text.length() <= maxLength) {
            return text;
        }

        // 「#方法名」是核心信息，必须保住；加上类短名构成最小可用形态
        String methodPart = '#' + methodName;
        String simpleName = simpleClassName();
        String minimal = simpleName + methodPart;
        if (minimal.length() > maxLength) {
            // 连「类短名#方法名」都放不下 → 无法产出有意义的归因
            return null;
        }

        // 剩余预算用于保留包名尾部（preceded by "..." 表明被截断）
        int budgetForPackage = maxLength - TRUNCATION_MARKER.length() - minimal.length();
        if (budgetForPackage <= 0) {
            // 预算不足以容纳 "..."，退化为不带标记的 minimal
            return minimal;
        }
        // 包名前缀 = 全限定类名去掉类短名（含末尾的点），只从这里取尾部
        String packagePrefix = className.substring(0, className.length() - simpleName.length());
        String keptPackage = packagePrefix.length() <= budgetForPackage
                ? packagePrefix
                : packagePrefix.substring(packagePrefix.length() - budgetForPackage);
        return TRUNCATION_MARKER + keptPackage + minimal;
    }

    /** 类名去掉包前缀后的短名；{@code className} 为 {@code null} 时返回 {@code null} */
    private String simpleClassName() {
        if (className == null) {
            return null;
        }
        int lastDot = className.lastIndexOf('.');
        return lastDot < 0 ? className : className.substring(lastDot + 1);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof Attribution)) {
            return false;
        }
        Attribution other = (Attribution) o;
        if (className == null ? other.className != null : !className.equals(other.className)) {
            return false;
        }
        return methodName == null ? other.methodName == null : methodName.equals(other.methodName);
    }

    @Override
    public int hashCode() {
        int result = className == null ? 0 : className.hashCode();
        return HASH_MULTIPLIER * result + (methodName == null ? 0 : methodName.hashCode());
    }

    @Override
    public String toString() {
        return className == null ? "Attribution{UNKNOWN}" : "Attribution{" + className + '#' + methodName + '}';
    }
}
