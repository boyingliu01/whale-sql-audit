package io.github.boyingliu01.whaleaudit.config;

import com.alibaba.druid.DbType;

import io.github.boyingliu01.whaleaudit.api.GovernanceMode;
import io.github.boyingliu01.whaleaudit.api.RuleGovernance;
import io.github.boyingliu01.whaleaudit.api.ViolationLevel;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;

/**
 * 配置值的<b>严格解析</b>：字符串 → 强类型值，非法即 fail-fast。
 *
 * <h3>为什么从 {@link RuleConfigLoader} 拆出来</h3>
 * <p>这里的每个方法都做同一件事：<b>给定属性键与原始字符串，返回强类型值；
 * 非法时抛出可定位的 {@link IllegalArgumentException}</b>。它不关心配置从哪来
 * （classpath / 文件 / JDBC 参数 / 测试注入），也不关心解析出的值装进哪个对象 ——
 * 那是 {@link RuleConfigLoader} 的职责（装配顺序、来源合并、版本签名）。</p>
 * <p>拆分前这些方法散落在 557 行加载器的中后段，与装配逻辑交错。「非法值怎么办」
 * 是这个项目里最容易出错也最需要被单独审阅的一条口径（见下），
 * 混在加载器里既难通读也难以在测试中逐一覆盖。</p>
 *
 * <h3>核心纪律：严格优先，回退必须显式且有理由</h3>
 * <p>一次拼错的配置（{@code shadow=fales}）若被静默吸收成默认值，就会变成
 * 「配置写了但不生效」—— 运维以为已开启阴影模式，实际仍在真实阻断，反之亦然。
 * 这类错误只能在上线前拒绝，不能等上线后从日志里翻。因此：</p>
 * <ul>
 *   <li><b>严格</b>（抛异常）：{@code dbtype}、缓存容量/TTL 等正整数、
 *       {@code parseFailAction}、全局 {@code governance.mode}，以及<b>所有规则级布尔</b>
 *       （{@code enabled} / {@code shadow}）与规则 {@code level}、{@code governance}。
 *       这些要么决定阻断行为，要么写错后行为不可预期。</li>
 *   <li><b>回退到保守值并 WARN</b>：仅 {@code env} 一个（见 {@link #parseEnv}）。</li>
 * </ul>
 *
 * <h3>为什么全是静态方法</h3>
 * <p>无状态：输入是属性表 + 键，输出是值。做成实例方法只会诱发「解析器自带默认值」
 * 这类隐式状态，而默认值恰恰应该由调用点显式传入（不同键的默认值语义不同）。</p>
 */
final class ConfigValueParser {

    /** 环境名（whale.audit.env 的可接受取值，小写）。 */
    private static final String ENV_DEV = "dev";
    private static final String ENV_TEST = "test";
    private static final String ENV_PROD = "prod";

    private static final Logger LOG = LoggerFactory.getLogger(ConfigValueParser.class);

    /** 支持的方言集合（v0.4 口径：oracle / mysql / postgresql）。 */
    private static final Set<String> SUPPORTED_DB_TYPES;

    static {
        Set<String> s = new LinkedHashSet<String>();
        s.add(DbType.oracle.name());
        s.add(DbType.mysql.name());
        s.add(DbType.postgresql.name());
        SUPPORTED_DB_TYPES = Collections.unmodifiableSet(s);
    }

    private ConfigValueParser() {
    }

    /**
     * 严格布尔解析（全局键，无默认值）：只接受 true/false（大小写不敏感）。
     *
     * <p>与 {@link #parseBoolean} 的差别：缺失<b>没有</b>默认值，调用方负责先判断
     * 「是否显式配置」。用于 {@code shadow} 这类「未配置时语义不等于取默认值」的键 ——
     * 那里需要知道用户到底有没有写，而不是简单地取值。</p>
     *
     * @param key 属性键
     * @param raw 原始值（调用方保证非 null）
     * @return 布尔值
     * @throws IllegalArgumentException 值不是 true/false
     */
    static boolean parseStrictBoolean(String key, String raw) {
        String v = raw.trim();
        if ("true".equalsIgnoreCase(v) || "false".equalsIgnoreCase(v)) {
            return Boolean.parseBoolean(v);
        }
        throw new IllegalArgumentException(key + " 非法布尔值: " + raw);
    }

    /**
     * 全局治理模式解析（REQ-G1）：缺省 {@code OFF}（治理关闭行为与 v0.1 一致）；
     * 非法值 fail-fast（fail-closed：拒绝带病配置启动）。
     *
     * @param props 合并后的配置
     * @return 治理模式，永不为 null
     */
    static GovernanceMode parseGovernanceMode(Properties props) {
        String v = props.getProperty(RuleConfigLoader.KEY_GOVERNANCE_MODE);
        if (v == null || v.trim().isEmpty()) {
            return GovernanceMode.OFF;
        }
        return parseGovernanceModeStrict(RuleConfigLoader.KEY_GOVERNANCE_MODE, v);
    }

    /**
     * 严格治理模式解析。
     *
     * @param key 属性键（错误消息定位）
     * @param raw 原始值
     * @return 治理模式
     * @throws IllegalArgumentException 值不是 off/baseline（大小写不敏感）
     */
    static GovernanceMode parseGovernanceModeStrict(String key, String raw) {
        String name = raw.trim().toLowerCase(Locale.ROOT);
        if (GovernanceMode.OFF.name().equalsIgnoreCase(name)) {
            return GovernanceMode.OFF;
        }
        if (GovernanceMode.BASELINE.name().equalsIgnoreCase(name)) {
            return GovernanceMode.BASELINE;
        }
        throw new IllegalArgumentException(key + " 非法值: " + raw + "（支持 off/baseline）");
    }

    /**
     * G1 fail-closed：解析运行环境。
     *
     * <p>缺省按 {@code prod}（保守）；dev/test/prod 大小写不敏感；
     * <b>无法识别的值按 prod 处理并 WARN</b>。</p>
     *
     * <p>这是本类<b>唯一不抛异常</b>的解析，理由见类注释：拼错的 {@code env} 若拒绝启动，
     * 会把一个纯配置笔误升级成业务不可用；而 prod 是最保守的解释
     * （强制 shadow=true、禁止降级），因此回退到 prod 不会放松任何安全边界。</p>
     *
     * @param props 合并后的配置
     * @return 运行环境，永不为 null
     */
    @SuppressFBWarnings(value = "CRLF_INJECTION_LOGS",
            justification = "CRLF_INJECTION_LOGS 日志实参为内部配置键/值，非外部不可信输入，无日志注入面")
    static AuditConfig.Env parseEnv(Properties props) {
        String v = props.getProperty(RuleConfigLoader.KEY_ENV);
        if (v == null || v.trim().isEmpty()) {
            return AuditConfig.Env.PROD;
        }
        String name = v.trim().toLowerCase(Locale.ROOT);
        if (ENV_DEV.equals(name)) {
            return AuditConfig.Env.DEV;
        }
        if (ENV_TEST.equals(name)) {
            return AuditConfig.Env.TEST;
        }
        if (ENV_PROD.equals(name)) {
            return AuditConfig.Env.PROD;
        }
        if (LOG.isWarnEnabled()) {
            LOG.warn("whaleAudit {} 无法识别的值: {}（支持 dev/test/prod），按 prod 处理（fail-closed）",
                    RuleConfigLoader.KEY_ENV, v);
        }
        return AuditConfig.Env.PROD;
    }

    /**
     * 严格布尔解析：只接受 true/false（大小写不敏感）。
     *
     * @param key          属性键（错误消息定位）
     * @param props        配置
     * @param defaultValue 缺失（null 或空白）时返回值
     * @return 布尔值
     * @throws IllegalArgumentException 值存在但不是 true/false
     */
    static boolean parseBoolean(String key, Properties props, boolean defaultValue) {
        String v = props.getProperty(key);
        if (v == null || v.trim().isEmpty()) {
            return defaultValue;
        }
        String trimmed = v.trim();
        if ("true".equalsIgnoreCase(trimmed) || "false".equalsIgnoreCase(trimmed)) {
            return Boolean.parseBoolean(trimmed);
        }
        throw new IllegalArgumentException(key + " 非法布尔值: " + v);
    }

    /**
     * 严格布尔解析（规则级）。
     *
     * <p>与 {@link #parseBoolean} 的差别只在错误消息：规则级属性以
     * {@code whale.audit.rule.<id>.<prop>} 形式出现，错误里必须同时给出 ruleId 与 prop，
     * 否则在几百行的配置文件里根本定位不到。</p>
     *
     * @param ruleId       规则 ID
     * @param prop         属性名（{@code enabled} / {@code shadow}）
     * @param value        原始值；null 或空白返回默认值
     * @param defaultValue 缺失时返回值
     * @return 布尔值
     * @throws IllegalArgumentException 值存在但不是 true/false
     */
    static boolean parseRuleBoolean(String ruleId, String prop, String value, boolean defaultValue) {
        if (value == null || value.trim().isEmpty()) {
            return defaultValue;
        }
        String v = value.trim();
        if ("true".equalsIgnoreCase(v) || "false".equalsIgnoreCase(v)) {
            return Boolean.parseBoolean(v);
        }
        throw new IllegalArgumentException("规则 " + ruleId + " " + prop + " 非法布尔值: " + value);
    }

    /**
     * 严格正整数解析：缺失返回默认值，非正整数或无法解析则 fail-fast。
     *
     * <p>「必须为正」不是苛求：这些键是缓存容量、TTL 秒数，取 0 或负数会让容量语义
     * 变成「永不缓存」或未定义行为，而用户几乎总是想写别的数字。</p>
     *
     * @param key          属性键
     * @param props        配置
     * @param defaultValue 缺失时返回值
     * @return 正整数
     * @throws IllegalArgumentException 值存在但不是正整数
     */
    static int parsePositiveInt(String key, Properties props, int defaultValue) {
        String v = props.getProperty(key);
        if (v == null || v.trim().isEmpty()) {
            return defaultValue;
        }
        int value;
        try {
            value = Integer.parseInt(v.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(key + " 非法整数值: " + v, e);
        }
        if (value <= 0) {
            throw new IllegalArgumentException(key + " 必须为正整数: " + v);
        }
        return value;
    }

    /**
     * 严格方言解析：缺省 {@code mysql}（与 v0.1 行为一致），非法值 fail-fast。
     *
     * <p>为什么不「交给驱动推断」：方言决定 SQL 解析器如何理解语句，猜错会让合法 SQL
     * 被判为解析失败，而解析失败是 fail-open 的 —— 配错方言的表现是「审计静默失效」，
     * 不会有任何报错。因此必须在启动时挡住。</p>
     *
     * @param props 配置
     * @return Druid 方言
     * @throws IllegalArgumentException 值不在支持的方言集合内
     */
    static DbType parseDbType(Properties props) {
        String v = props.getProperty(RuleConfigLoader.KEY_DB_TYPE);
        if (v == null || v.trim().isEmpty()) {
            return DbType.mysql;
        }
        String name = v.trim().toLowerCase(Locale.ROOT);
        if (!SUPPORTED_DB_TYPES.contains(name)) {
            throw new IllegalArgumentException(
                    RuleConfigLoader.KEY_DB_TYPE + " 非法值: " + v + "（支持 " + SUPPORTED_DB_TYPES + "）");
        }
        return DbType.valueOf(name);
    }

    /**
     * 严格解析失败处置动作：缺省 {@code ALLOW}（fail-open，与 v0.1 一致），非法值 fail-fast。
     *
     * @param props 配置
     * @return ALLOW / BLOCK
     * @throws IllegalArgumentException 值无法识别
     */
    static AuditConfig.ParseFailAction parseFailAction(Properties props) {
        String v = props.getProperty(RuleConfigLoader.KEY_PARSE_FAIL_ACTION);
        if (v == null || v.trim().isEmpty()) {
            return AuditConfig.ParseFailAction.ALLOW;
        }
        try {
            return AuditConfig.ParseFailAction.valueOf(v.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(RuleConfigLoader.KEY_PARSE_FAIL_ACTION + " 非法值: " + v, e);
        }
    }

    /**
     * 严格治理档位解析（规则级，REQ-G2）。
     *
     * @param ruleId 规则 ID
     * @param value  原始值（baseline / enforced，大小写不敏感）
     * @return 治理档位
     * @throws IllegalArgumentException 值无法识别
     */
    static RuleGovernance parseRuleGovernance(String ruleId, String value) {
        String name = value.trim().toLowerCase(Locale.ROOT);
        if (RuleGovernance.BASELINE.name().equalsIgnoreCase(name)) {
            return RuleGovernance.BASELINE;
        }
        if (RuleGovernance.ENFORCED.name().equalsIgnoreCase(name)) {
            return RuleGovernance.ENFORCED;
        }
        throw new IllegalArgumentException("规则 " + ruleId + " governance 非法值: " + value
                + "（支持 baseline/enforced）");
    }

    /**
     * 严格告警级别解析。
     *
     * @param ruleId 规则 ID
     * @param value  原始值（OFF/INFO/WARN/ERROR，大小写不敏感）
     * @return 告警级别
     * @throws IllegalArgumentException 值无法识别（级别直接决定是否阻断，不能静默回退）
     */
    static ViolationLevel parseLevel(String ruleId, String value) {
        try {
            return ViolationLevel.valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("规则 " + ruleId + " level 非法值: " + value, e);
        }
    }
}
