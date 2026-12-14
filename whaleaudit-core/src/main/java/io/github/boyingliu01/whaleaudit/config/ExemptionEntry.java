package io.github.boyingliu01.whaleaudit.config;

import java.time.LocalDate;
import java.util.Locale;

/**
 * 单条违规例外（豁免）记录：不可变值对象（REQ-001 / REQ-EX-01）。
 *
 * <p>四元组 {@code appName + fingerprint + rule + dbType} 精确匹配一条经人工审批放行的违规。
 * 其中 {@code fingerprint} 是 {@code SqlFingerprints.parameterize} 的输出文本（绑定变量归一为
 * {@code ?}），<b>不是</b>哈希；比较时严格逐字符等于，不做额外归一。</p>
 *
 * <p>{@code reviewBy} 为可选到期日（{@link LocalDate}，UTC 口径）：{@code null} 表示长期有效；
 * 非空时<b>当日 inclusive 有效、次日 UTC 失效</b>（见 {@link #isEffectiveOn}）。到期失效语义由
 * {@link ExemptionSet#match} 在处置点执行，本类只提供纯函数判定。</p>
 *
 * <p>本类是纯数据 + 纯函数，不持有可变状态，可安全跨线程共享（随 {@link ExemptionSet} 原子发布）。</p>
 */
public final class ExemptionEntry {

    /** 四元组比较键的分隔符：NUL 不会出现在 appName / 指纹文本中，避免拼接歧义。 */
    private static final String SEP = String.valueOf((char) 0);

    private final String id;
    private final String appName;
    private final String dbType;
    private final String rule;
    private final String fingerprint;
    private final String reason;
    private final String owner;
    private final LocalDate reviewBy;

    // -@cs[ParameterNumberCheck] 8 字段不可变值对象，解析器是唯一生产者；与 AuditConfig 同口径登记豁免
    public ExemptionEntry(String id, String appName, String dbType, String rule,
                          String fingerprint, String reason, String owner, LocalDate reviewBy) {
        this.id = id;
        this.appName = appName;
        this.dbType = dbType;
        this.rule = rule;
        this.fingerprint = fingerprint;
        this.reason = reason;
        this.owner = owner;
        this.reviewBy = reviewBy;
    }

    public String id() {
        return id;
    }

    public String appName() {
        return appName;
    }

    public String dbType() {
        return dbType;
    }

    public String rule() {
        return rule;
    }

    public String fingerprint() {
        return fingerprint;
    }

    public String reason() {
        return reason;
    }

    public String owner() {
        return owner;
    }

    /** 到期日（UTC 口径）；{@code null} 表示长期有效。 */
    public LocalDate reviewBy() {
        return reviewBy;
    }

    /**
     * 四元组比较键：appName / dbType / rule 经 trim + 转小写归一，fingerprint 严格原样拼接。
     * 解析器去重与 {@link ExemptionSet} 索引/查询共用此键，保证两侧归一口径一致。
     */
    public String comparisonKey() {
        return keyOf(appName, dbType, rule, fingerprint);
    }

    /** 由四元组原始值构造比较键（供 {@link ExemptionSet#match} 查询侧复用，避免归一逻辑分叉）。 */
    static String keyOf(String appName, String dbType, String rule, String fingerprint) {
        return norm(appName) + SEP + norm(dbType) + SEP + norm(rule) + SEP + fingerprint;
    }

    private static String norm(String s) {
        return s.trim().toLowerCase(Locale.ROOT);
    }

    /**
     * 到期判定（纯函数）：{@code reviewBy == null} 长期有效；否则 {@code today <= reviewBy} 有效
     * （当日 inclusive，次日失效）。{@code today} 由处置点按注入 Clock 每批算一次传入。
     */
    public boolean isEffectiveOn(LocalDate today) {
        return reviewBy == null || !today.isAfter(reviewBy);
    }

    /** 回显解析后的 UTC 失效日（REQ-001 / AC-001-08，降低跨时区误读）；长期有效显式标注。 */
    @Override
    public String toString() {
        return "ExemptionEntry{id=" + id + ", appName=" + appName + ", dbType=" + dbType
                + ", rule=" + rule + ", fingerprint=" + fingerprint + ", owner=" + owner
                + ", reviewBy=" + (reviewBy == null ? "长期有效" : reviewBy + " (UTC 失效日)") + '}';
    }
}
