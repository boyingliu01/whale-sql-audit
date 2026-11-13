package io.github.boyingliu01.whaleaudit.explain;

import com.alibaba.druid.DbType;

import java.util.Locale;

/**
 * <b>有效方言</b>（ADR-004）：装配期解析一次的实例级常量。
 *
 * <h3>一、为什么是「装配期解析一次」而不是「每请求解析」</h3>
 * <p>有效方言由两个来源决定：显式 {@code whale.audit.explain.dialect} 与
 * {@code AuditConfig.dbType}。两者都是<b>实例级</b>常量（配置不参与热加载，
 * Druid 对每个 Filter 实例的每个数据源只调用一次 {@code init}），
 * 而采集路径每条 SQL 都要用到它。若每请求都重新解析，就等于把「一次判断」
 * 放大成「每条 SQL 一次字符串比较 + 一次分支」，而它本可以是常量。</p>
 * <p>更重要的收益在<b>可观测性</b>：方言冲突（mismatch）只在装配期可能出现，
 * 因此它天然「每 Filter 实例 × 每数据源一次」—— 计数与 WARN 都不需要额外的去重机制。</p>
 *
 * <h3>二、解析规则（与 REQ-001 逐条对应）</h3>
 * <table border="1">
 *   <caption>有效方言解析</caption>
 *   <tr><th>来源</th><th>规则</th></tr>
 *   <tr><td>{@code dbtype}</td><td>{@code normalize(AuditConfig.dbType)}：缺省 mysql；
 *       mariadb→mysql；postgresql→postgresql；其他→{@link #OTHER}</td></tr>
 *   <tr><td>{@code explicit}</td><td>{@code normalize(explain.dialect)}；未显式配置时为空</td></tr>
 *   <tr><td>{@code effective}</td><td>显式非空时取显式值，否则取 {@code dbtype}</td></tr>
 *   <tr><td>mismatch</td><td>显式非空 <b>且</b> dbtype 属已知方言 <b>且</b> 两者规范化后不同</td></tr>
 * </table>
 *
 * <h3>三、为什么 mismatch 与 unsupported 是正交的两件事</h3>
 * <p>「显式方言与 dbtype 冲突」是<b>配置问题</b>（多半是运维写错了）；</p>
 * <p>「有效方言不可采集」是<b>能力边界</b>（本项目没做这个方言的计划解析）。</p>
 * <p>把两者混成一个计数，运维看到「unsupportedDialect=1」时会去查「是不是配置写错了」，
 * 而真相可能是「我们只支持 mysql/postgresql」。因此本类提供两个独立标志，
 * 两个计数器也各自独立（{@code planDialectMismatch} 与 {@code planUnsupportedDialect}）。</p>
 *
 * <h3>四、为什么 mariadb 归一为 mysql</h3>
 * <p>MySQL 与 MariaDB 的 EXPLAIN 表格式同源，采集侧一直把它们当同一套处理。
 * 若此处把它们当成两个方言，{@code explain.dialect=mariadb} 会从「支持」变成
 * 「不支持」，是一次静默的能力回退。归一后 mariadb 在 dbtype 与显式方言两侧
 * 都落回 mysql，既有行为零变化。</p>
 *
 * <h3>五、为什么 unsupported 之前不借连接</h3>
 * <p>{@code effective} 不在 {@code {mysql, postgresql}} 内时，采集层<b>连连接都不借</b>：
 * 对一个本项目不理解的方言发 EXPLAIN，要么报错（每次 SQL 一条 WARN），
 * 要么被误解析成「无计划」（更糟，等于静默降级，HC-4 明令禁止）。
 * 因此 {@link PlanAdmission} 把方言判定放在整个采集链路的第一位。</p>
 */
final class EffectiveDialect {

    /** MySQL（MariaDB 归一后同此值）。 */
    static final String MYSQL = "mysql";

    /** PostgreSQL。 */
    static final String POSTGRESQL = "postgresql";

    /** 不在本项目采集能力范围内的方言（Oracle / SQL Server / 其他）。 */
    static final String OTHER = "other";

    /** MySQL / MariaDB 的 EXPLAIN 前缀（表格式）。 */
    static final String EXPLAIN_PREFIX_MYSQL = "EXPLAIN ";

    /** PostgreSQL 的 EXPLAIN 前缀（JSON 输出，交给内置 JSON 解析器）。 */
    static final String EXPLAIN_PREFIX_POSTGRESQL = "EXPLAIN (FORMAT JSON) ";

    /** 归一后的有效方言（{@link #MYSQL} / {@link #POSTGRESQL} / 其他原样小写）。 */
    private final String effective;

    /** 归一后的 dbType 类别（{@link #MYSQL} / {@link #POSTGRESQL} / {@link #OTHER}）。 */
    private final String dbTypeKind;

    /** 显式配置的方言（未显式配置时为空串）。 */
    private final String explicitDialect;

    /** 显式方言与已知 dbType 冲突。 */
    private final boolean mismatch;

    private EffectiveDialect(String effective, String dbTypeKind, String explicitDialect, boolean mismatch) {
        this.effective = effective;
        this.dbTypeKind = dbTypeKind;
        this.explicitDialect = explicitDialect;
        this.mismatch = mismatch;
    }

    /**
     * 装配期解析：显式方言 + dbType → 有效方言。
     *
     * <p>纯函数：同样的入参永远得到同样的结果，因此可以在测试里直接断言
     * 「7 种组合各自的 effective / mismatch / 是否可采集」。</p>
     *
     * @param config 采集配置（不可为 null）
     * @param dbType 数据源类型（可为 null → 按 mysql 处理）
     * @return 有效方言，永不为 null
     */
    static EffectiveDialect resolve(ExplainConfig config, DbType dbType) {
        String kind = normalizeDbType(dbType);
        String explicit = config.isDialectExplicit() ? normalizeDialect(config.getDialect()) : "";
        if (explicit.isEmpty()) {
            return new EffectiveDialect(kind, kind, "", false);
        }
        // dbType 为「其他」时不判定冲突：它本来就是「本项目不认识这个库」，
        // 与「运维写错了方言」是两回事，混在一起会让运维查错方向。
        boolean conflict = !OTHER.equals(kind) && !explicit.equals(kind);
        return new EffectiveDialect(explicit, kind, explicit, conflict);
    }

    /**
     * 直接构造一个有效方言（测试与「已知有效值」的快捷入口）。
     *
     * <p>不走 {@link #resolve}：调用方已经知道结果，只需要一个载体。</p>
     *
     * @param effective 有效方言名（大小写不敏感；null/空白 → {@link #OTHER}）
     * @return 有效方言，永不为 null
     */
    static EffectiveDialect of(String effective) {
        String normalized = normalizeDialect(effective);
        String value = normalized.isEmpty() ? OTHER : normalized;
        return new EffectiveDialect(value, value, "", false);
    }

    /**
     * dbType 归一：mariadb→mysql，postgresql 保持，其余（含 null）按类别处理。
     *
     * @param dbType 数据源类型
     * @return {@link #MYSQL} / {@link #POSTGRESQL} / {@link #OTHER}
     */
    private static String normalizeDbType(DbType dbType) {
        if (dbType == null) {
            return MYSQL;
        }
        if (DbType.mariadb == dbType) {
            return MYSQL;
        }
        if (DbType.postgresql == dbType) {
            return POSTGRESQL;
        }
        if (DbType.mysql == dbType) {
            return MYSQL;
        }
        return OTHER;
    }

    /**
     * 方言名归一：trim + 小写；mariadb 归一为 mysql（见类注释「四」）。
     *
     * @param raw 原始方言名
     * @return 归一后的方言名；null/空白返回空串
     */
    private static String normalizeDialect(String raw) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.trim().toLowerCase(Locale.ROOT);
        if (trimmed.isEmpty()) {
            return "";
        }
        return "mariadb".equals(trimmed) ? MYSQL : trimmed;
    }

    /** 有效方言名（{@link #MYSQL} / {@link #POSTGRESQL} / 其他原样小写）。 */
    String effective() {
        return effective;
    }

    /** dbType 类别（{@link #MYSQL} / {@link #POSTGRESQL} / {@link #OTHER}）。 */
    String dbTypeKind() {
        return dbTypeKind;
    }

    /** 显式配置的方言（未显式配置时为空串）。 */
    String explicitDialect() {
        return explicitDialect;
    }

    /** 显式方言与已知 dbType 冲突（配置问题）。 */
    boolean isMismatch() {
        return mismatch;
    }

    /** 是否显式配置过方言。 */
    boolean isExplicit() {
        return !explicitDialect.isEmpty();
    }

    /** 有效方言是否在本项目的采集能力范围内。 */
    boolean isSupported() {
        return MYSQL.equals(effective) || POSTGRESQL.equals(effective);
    }

    /** 是否 PostgreSQL。 */
    boolean isPostgresql() {
        return POSTGRESQL.equals(effective);
    }

    /** 是否 MySQL / MariaDB。 */
    boolean isMysql() {
        return MYSQL.equals(effective);
    }

    /**
     * 该方言的 EXPLAIN 前缀。
     *
     * <p>MySQL 用表格式（{@code EXPLAIN }），PostgreSQL 用 JSON 格式
     * （{@code EXPLAIN (FORMAT JSON) }）—— 后者是内置 JSON 解析器的输入契约，
     * 不可用文本格式代替（文本格式随版本漂移，ADR-003 已否决）。</p>
     *
     * @return EXPLAIN 前缀，永不为 null
     */
    String explainPrefix() {
        return isPostgresql() ? EXPLAIN_PREFIX_POSTGRESQL : EXPLAIN_PREFIX_MYSQL;
    }

    /**
     * 该方言对应的 Druid 解析类型（用于语句解析与指纹）。
     *
     * @return Druid {@link DbType}
     */
    DbType druidDbType() {
        return isPostgresql() ? DbType.postgresql : DbType.mysql;
    }

    @Override
    public String toString() {
        return "EffectiveDialect{effective='" + effective + "', dbType='" + dbTypeKind
                + "', explicit='" + explicitDialect + "', mismatch=" + mismatch + '}';
    }
}
