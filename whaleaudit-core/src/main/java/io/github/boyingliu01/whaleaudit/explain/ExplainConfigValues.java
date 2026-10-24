package io.github.boyingliu01.whaleaudit.explain;

import java.util.Locale;
import java.util.Properties;

/**
 * {@link ExplainConfig} 的<b>属性读取</b>：大小写不敏感 + 空白视为未配置 + 非法回落默认。
 *
 * <h3>为什么从 {@link ExplainConfig} 拆出来</h3>
 * <p>这六个方法是同一条取值管线的不同出口：取原始值 → 判「缺失」→ 按类型解析 →
 * 非法回落默认。它们与「配置有哪些项、默认值是多少、如何组装」无关，
 * 因此抽出来后 {@code ExplainConfig} 只剩下三项职责（不可变字段 + builder + toString），
 * 而这条管线可以独立审阅与测试。</p>
 *
 * <h3>为什么这里的「非法回落默认」不是缺陷</h3>
 * <p>本模块的配置项全是 <b>能力开关与容量参数</b>（阈值、队列深度、TTL、缓存条目数），
 * 写错时的正确行为是「按默认值继续服务」而不是拒绝启动 —— 采集是旁路，
 * 一个笔误的 {@code queueSize=abc} 不该让整个数据源起不来。真正的安全边界
 * （阻断/阴影/治理模式）走的是 {@code config} 包下的 fail-fast 解析，
 * 两套口径的分工是有意的，不要混用。</p>
 *
 * <p>注意 {@link #dialect(Properties)} <b>不做</b>方言合法性校验：不支持的方言必须
 * 在采集侧显式计 {@code planUnsupportedDialect} 并一次性 WARN（HC-4「不得静默降级」），
 * 若在这里静默回落到 mysql，会把 PG/Oracle 的库当 MySQL 去解析，得到错误的「无计划」。</p>
 */
final class ExplainConfigValues {

    private ExplainConfigValues() {
    }

    /**
     * 取原始值：键名大小写不敏感 + trim；空白视为未配置（返回 null）。
     *
     * <p>单独成方法是为了让「缺失」与「非法」在所有类型解析里共用同一条默认值出口。</p>
     *
     * @param props 配置（可为 null）
     * @param key   属性键
     * @return 去空白后的值；未配置或空白时 null
     */
    static String raw(Properties props, String key) {
        if (props == null) {
            return null;
        }
        String value = lookupIgnoreCase(props, key);
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /**
     * 键名大小写不敏感的查找。
     *
     * <p>为什么需要：{@link Properties} 的键通常大小写敏感，但运维书写
     * （YAML 转 properties、环境变量回灌）常混用大小写，直接 {@code getProperty}
     * 会静默取不到值 —— 而「取不到」在这里意味着配置被无视，属难以发现的故障。</p>
     *
     * @param props 配置
     * @param key   属性键
     * @return 值；未配置时 null
     */
    static String lookupIgnoreCase(Properties props, String key) {
        String value = props.getProperty(key);
        if (value != null) {
            return value;
        }
        for (String name : props.stringPropertyNames()) {
            if (key.equalsIgnoreCase(name)) {
                return props.getProperty(name);
            }
        }
        return null;
    }

    /**
     * 布尔：仅接受 true/false（大小写不敏感）；其他写法一律回落默认。
     *
     * @param props        配置
     * @param key          属性键
     * @param defaultValue 缺失/非法时返回值
     * @return 解析结果
     */
    static boolean readBoolean(Properties props, String key, boolean defaultValue) {
        String value = raw(props, key);
        if (value == null) {
            return defaultValue;
        }
        if ("true".equalsIgnoreCase(value)) {
            return true;
        }
        if ("false".equalsIgnoreCase(value)) {
            return false;
        }
        return defaultValue;
    }

    /**
     * 正整数：非数字、{@code <= 0} 一律回落默认。
     *
     * <p>为什么 0 算非法而不是「禁用」：这些键是令牌桶速率、队列深度、缓存条目数，
     * 取 0 会让对应机制失去意义（例如队列容量 0 等于丢弃一切），
     * 而用户几乎总是想写别的数字；把 0 当「禁用」会让一个笔误静默关闭整条能力。</p>
     *
     * @param props        配置
     * @param key          属性键
     * @param defaultValue 缺失/非法时返回值
     * @return 解析结果
     */
    static int readPositiveInt(Properties props, String key, int defaultValue) {
        String value = raw(props, key);
        if (value == null) {
            return defaultValue;
        }
        try {
            int parsed = Integer.parseInt(value);
            return parsed > 0 ? parsed : defaultValue;
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    /**
     * 正整数（long）：语义同 {@link #readPositiveInt}。
     *
     * @param props        配置
     * @param key          属性键
     * @param defaultValue 缺失/非法时返回值
     * @return 解析结果
     */
    static long readPositiveLong(Properties props, String key, long defaultValue) {
        String value = raw(props, key);
        if (value == null) {
            return defaultValue;
        }
        try {
            long parsed = Long.parseLong(value);
            return parsed > 0 ? parsed : defaultValue;
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    /**
     * 方言规范化：trim + 小写（{@code MySQL} 与 {@code mysql} 等价）。
     *
     * @param props          配置
     * @param key            属性键
     * @param defaultDialect 缺失时返回值
     * @return 规范化后的方言名
     */
    static String readDialect(Properties props, String key, String defaultDialect) {
        String value = raw(props, key);
        return value == null ? defaultDialect : value.toLowerCase(Locale.ROOT);
    }
}
