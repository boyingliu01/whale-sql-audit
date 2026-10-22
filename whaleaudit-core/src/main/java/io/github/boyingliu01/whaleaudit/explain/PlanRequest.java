package io.github.boyingliu01.whaleaudit.explain;

/**
 * 一次计划采集请求（不可变值对象）。
 *
 * <h3>一、为什么需要一个显式的请求体，而不是「裸 SQL 字符串」入队</h3>
 * <p>队列元素若只是 {@code String sql}，采样侧就必须自己重新推导下面三件事，
 * 而这三件事的推导在<b>主路径</b>（业务线程）上做才有意义：</p>
 * <ul>
 *   <li>{@code sqlDigest}：SHA-256 摘要，一次 1KB SQL 约 1–2µs。放到采样侧做，
 *       等于把同一份 CPU 成本从「每 N 次提交一次」放大成「每个元素一次」，
 *       而且是在唯一的采样线程上做（会直接吃掉限流预算）；</li>
 *   <li>{@code observedAtNanos}：观测时刻必须取<b>提交时</b>的时间，
 *       才能回答「这条计划对应的是什么时刻的业务 SQL」。若在采样侧取，
 *       排队 200ms 的请求会被伪装成「刚刚观测到」，缓存 TTL 口径随之失真；</li>
 *   <li>{@code dbType}/{@code schemaVersion}/{@code configVersion}：planKey 的另外三段，
 *       它们由提交处的上下文决定，采样侧无从得知。</li>
 * </ul>
 * <p>结论：入队前就把 planKey 的全部原料固定成一个不可变对象，
 * 采样侧只负责「执行 + 解析 + 写缓存 + 计数」，不再做任何推导。</p>
 *
 * <h3>二、为什么字段是 6 个、且不含 {@code planKey}</h3>
 * <p>{@code planKey} 可以用 {@link PlanCache#planKey(String, String, String, String)}
 * 从 {@code dbType + sqlDigest + schemaVersion + configVersion} 现拼。
 * <b>刻意不冗余存一份</b>：两份表示同一个键的状态一旦不同步（例如有人在提交点就地改了
 * {@code sqlDigest}），缓存会写进一个谁都读不到的键，且不会报错。
 * 6 个字段也远低于 Checkstyle {@code ParameterNumberCheck} 的 10 参上限。</p>
 *
 * <h3>三、为什么 {@code sql} 原文要保留</h3>
 * <p>EXPLAIN 必须执行「原 SQL」才能拿到真实的计划（参数化/去字面量会改变优化器的选择性判断 ——
 * spike §5 实测同一形态不同字面量计划完全不同）。因此原文必须随请求带到采样侧。
 * <b>但原文绝不进日志、不进指标、不进缓存</b>：日志与证据只允许使用 {@code sqlDigest}
 * （SF-5 / NFR-9）。本类的 {@link #toString()} 也遵守这条：只输出摘要，不输出 SQL。</p>
 *
 * <h3>四、不可变性与线程安全</h3>
 * <p>全部字段 {@code final}，构造后不再改变；对象跨线程传递（主路径 → 队列 → 采样线程），
 * 因此不可变是「无需额外同步」的前提。空值规范化：{@code dbType}/{@code sqlDigest}/
 * {@code schemaVersion}/{@code configVersion} 收敛为 {@code null}（{@link PlanCache#planKey}
 * 会把 null 当空串拼），{@code sqlDigest} 为 null 的请求在采样侧被计
 * {@code planSqlUnavailable} 并丢弃。</p>
 */
public final class PlanRequest {

    private final String sqlDigest;
    private final String dbType;
    private final String schemaVersion;
    private final String configVersion;
    private final String sql;
    private final long observedAtNanos;

    /**
     * 全字段构造器（6 参，未触及 {@code ParameterNumberCheck} 的 10 参上限）。
     *
     * <p>不做 Builder：这是值对象而非配置对象（与 {@link PlanResult} / {@link PlanEvidence} 同理），
     * 调用方只有采样器与测试，且全部字段一次给全；Builder 只会让「不可变」这件事变得不明显。</p>
     *
     * @param sqlDigest      {@link PlanCache#sqlDigest(String)} 的输出，可为 null
     * @param dbType         库类型（planKey 第 1 段），可为 null
     * @param schemaVersion  库结构版本（planKey 第 3 段），可为 null
     * @param configVersion  规则/配置版本（planKey 第 4 段），可为 null
     * @param sql            原始 SQL 原文（只用于 EXPLAIN，<b>绝不进日志</b>），可为 null
     * @param observedAtNanos 提交时刻的单调纳秒读数（{@link NanoClock}），决定证据的时间戳
     */
    public PlanRequest(String sqlDigest, String dbType, String schemaVersion,
                       String configVersion, String sql, long observedAtNanos) {
        this.sqlDigest = blankToNull(sqlDigest);
        this.dbType = blankToNull(dbType);
        this.schemaVersion = blankToNull(schemaVersion);
        this.configVersion = blankToNull(configVersion);
        this.sql = sql;
        this.observedAtNanos = observedAtNanos;
    }

    /**
     * 空白串收敛为 null。
     *
     * <p>为什么不是「保留空串」：{@link PlanCache#planKey} 本来就把 null 与空串拼成同一段，
     * 保留两种表示只会让 {@link #toString()} 与判空逻辑出现两条等价路径。
     * 统一收敛后「缺失」只有一种表示。</p>
     */
    private static String blankToNull(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /** SQL 摘要（{@code sha256:...}），可为 null（此时采样侧计 {@code planSqlUnavailable} 并丢弃）。 */
    public String sqlDigest() {
        return sqlDigest;
    }

    /** 库类型（planKey 第 1 段），可为 null。 */
    public String dbType() {
        return dbType;
    }

    /** 库结构版本（planKey 第 3 段），可为 null。 */
    public String schemaVersion() {
        return schemaVersion;
    }

    /** 规则/配置版本（planKey 第 4 段），可为 null。 */
    public String configVersion() {
        return configVersion;
    }

    /**
     * 原始 SQL 原文。
     *
     * <p><b>只允许喂给 {@code "EXPLAIN " + sql}</b>。落日志、落指标、进证据都必须改用
     * {@link #sqlDigest()}（SF-5 / NFR-9）。</p>
     */
    public String sql() {
        return sql;
    }

    /** 提交时刻的单调纳秒读数（只做差，绝对值无外部含义，见 {@link NanoClock}）。 */
    public long observedAtNanos() {
        return observedAtNanos;
    }

    /**
     * 拼出本请求的 planKey（等价于 {@link PlanCache#planKey} 的四段拼接）。
     *
     * <p>收敛成一个方法，是为了让「键的拼法只有一处」这条约束在类型系统之外也可见 ——
     * 采样侧若自己拼一遍，就会出现两处拼法。</p>
     *
     * @return 永不为 null 的键
     */
    public String planKey() {
        return PlanCache.planKey(dbType, sqlDigest, schemaVersion, configVersion);
    }

    /**
     * 诊断输出：<b>不含 SQL 原文</b>。
     *
     * <p>为什么连 {@code toString()} 都要管：日志框架（以及失败时的异常消息）会调用
     * {@code toString()}，若这里带上原文，SF-5「采样 SQL 不得以明文进入日志」就被
     * 一次无意的 {@code log.debug("{}", request)} 绕过。只输出摘要，日志天然合规。</p>
     */
    @Override
    public String toString() {
        return "PlanRequest{planKey='" + planKey() + "', observedAtNanos=" + observedAtNanos
                + ", sqlLength=" + (sql == null ? 0 : sql.length()) + '}';
    }
}
