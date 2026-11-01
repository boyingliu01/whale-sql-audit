package io.github.boyingliu01.whaleaudit.explain;

import java.util.Properties;

/**
 * {@link ExplainConfig} 的<b>属性读取</b>：大小写不敏感 + 空白视为未配置 + 非法回落默认。
 *
 * <h3>为什么从 {@link ExplainConfig} 拆出来</h3>
 * <p>这些方法是同一条取值管线的不同出口：取原始值 → 判「缺失」→ 按类型解析 →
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
 * <p>注意方言与超时这两项<b>不走</b>「非法回落默认」的静默路径：方言由
 * {@link EffectiveDialect} 在装配期解析（冲突要计数 + 告警），超时由
 * {@link #readQueryTimeoutSeconds} 返回「值 + 是否非法」（非法要计数 + 告警）。
 * 不支持的方言若在这里静默回落到 mysql，会把 PG/Oracle 的库当 MySQL 去解析，
 * 得到错误的「无计划」（HC-4「不得静默降级」）。</p>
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
     * <p><b>返回值 null 只可能意味着「键不存在」</b>：{@code Properties} 继承
     * {@code Hashtable}，不接受 null 值（{@code setProperty(k, null)} 直接抛 NPE），
     * 因此不存在「键存在但值为 null」的中间态。</p>
     *
     * <p><b>直接调用方与经 {@link #raw} 调用方的口径不同</b>：本方法返回的是
     * <b>未 trim 的原值</b>，因此直接调用方（如
     * {@link #readQueryTimeoutSeconds}）能区分「未配置」（null）与
     * 「配置了空白值」（空串或全空白）——后者要判为<b>非法</b>（计数 + 告警）。
     * 而经 {@link #raw} 的调用方拿到的是 trim 后的值，空白已被折叠成
     * {@code null}，即「配置了空白」在那一侧表现为「未配置」，
     * 走的是「回落默认」的静默路径。二者都是有意设计，取值口径不同。</p>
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
     * 查询超时秒数：<b>独立解析</b>，不复用 {@link #readPositiveInt}（ADR-005）。
     *
     * <p>为什么必须独立：{@code readPositiveInt} 会接受 {@code +5}、拒绝 {@code 0}、
     * 且没有上限，与需求口径（三者都不符）。这里要精确区分四类输入：</p>
     * <ul>
     *   <li><b>未配置</b>（键不存在）→ 合法值 0，<b>不计数、不告警</b>；</li>
     *   <li><b>空白</b>（键存在但值为空白）→ <b>非法</b>（计数 + 告警）；</li>
     *   <li><b>非数字</b>（负数、小数、科学计数法、含字母）→ <b>非法</b>；</li>
     *   <li><b>超范围</b>（&gt; 86400 或超出 int）→ <b>非法</b>。</li>
     * </ul>
     *
     * <p>「未配置」与「非法」必须能区分：前者是正常态（不该在日志里制造噪音），
     * 后者是配置错误（必须让运维看见）。{@link #raw(Properties, String)} 会把两者
     * 一起折叠成 {@code null}，因此本方法改用 {@link #lookupIgnoreCase} 拿到原始值。</p>
     *
     * <p>非法时保留的是<b>运维原样写下的值</b>（未 trim）：告警要能让人看见自己
     * 到底写了什么，空白值也要能看出来是空白而不是「没配」。</p>
     *
     * @param props 配置（可为 null → 视为未配置）
     * @param key   属性键
     * @return 超时设置，永不为 null
     */
    static QueryTimeout readQueryTimeoutSeconds(Properties props, String key) {
        if (props == null) {
            return QueryTimeout.valid(0);
        }
        String value = lookupIgnoreCase(props, key);
        if (value == null) {
            return QueryTimeout.valid(0); // 未配置：正常态，不计数不告警
        }
        String trimmed = value.trim();
        if (!isUnsignedInteger(trimmed)) {
            return QueryTimeout.invalid(value);
        }
        long parsed;
        try {
            parsed = Long.parseLong(trimmed);
        } catch (NumberFormatException e) {
            return QueryTimeout.invalid(value); // 超出 long 范围
        }
        if (parsed > QueryTimeout.MAX_SECONDS) {
            return QueryTimeout.invalid(value);
        }
        return QueryTimeout.valid((int) parsed);
    }

    /**
     * 是否为纯数字串（只允许 {@code 0-9}）。
     *
     * <p>用逐字符判断而不是正则：{@code String.matches} 每次都要编译一次模式，
     * 而这里每次调用都要构造正则对象；更重要的是逐字符判断能<b>直接拒绝</b>
     * {@code +5} / {@code -5} / {@code 1.5} / {@code 1e3} / 全角数字，
     * 而 {@code Integer.parseInt} 会接受其中一部分。</p>
     *
     * @param text 已 trim 的文本
     * @return true=纯数字串
     */
    private static boolean isUnsignedInteger(String text) {
        if (text.isEmpty()) {
            return false;
        }
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }

    /**
     * 查询超时设置：<b>值 + 是否非法</b>的不可变载体（ADR-005）。
     *
     * <p>为什么需要这个载体：装配期要同时知道「用哪个秒数」与「这个值是不是非法
     * （需要计数 + 告警）」。用两个返回值（int + boolean）也能表达，但调用方很容易
     * 漏掉其中一个 —— 而漏掉的正是「非法」那一支，恰好是运维需要看见的那一支。</p>
     */
    static final class QueryTimeout {

        /** 允许的最大秒数（上限保护：一天）。 */
        static final int MAX_SECONDS = 86400;

        /** 原始文本在告警中的最大长度（超长原值会截断，避免刷屏）。 */
        static final int MAX_RAW_LENGTH = 32;

        private final int seconds;
        private final boolean invalid;
        private final String rawText;

        private QueryTimeout(int seconds, boolean invalid, String rawText) {
            this.seconds = seconds;
            this.invalid = invalid;
            this.rawText = rawText;
        }

        /** 合法值。 */
        static QueryTimeout valid(int seconds) {
            return new QueryTimeout(seconds, false, "");
        }

        /** 非法值（回落为 0 = 驱动默认）。 */
        static QueryTimeout invalid(String rawText) {
            return new QueryTimeout(0, true, truncate(rawText));
        }

        /** 秒数（非法时为 0）。 */
        int seconds() {
            return seconds;
        }

        /** 是否非法（需要计数 + 告警）。 */
        boolean isInvalid() {
            return invalid;
        }

        /**
         * 原始值（<b>未 trim</b>、截断到 32 字符），用于告警文案。
         *
         * <p>保留未 trim 的原样，是为了让告警能看出运维写下的是
         * {@code " 5x "} 还是 {@code "5x"}——空白本身可能就是配置写错的线索。</p>
         */
        String rawText() {
            return rawText;
        }

        /**
         * 截断原始文本（不追加省略号）。
         *
         * <p>为什么截断：原值可能是一段几百字符的误粘贴内容，原样打进日志会
         * 淹没真正的排查线索。截断只影响展示，不影响判定。</p>
         *
         * @param raw 原始文本
         * @return 截断后的文本；null 归一化为空串
         */
        private static String truncate(String raw) {
            if (raw == null) {
                return "";
            }
            return raw.length() <= MAX_RAW_LENGTH ? raw : raw.substring(0, MAX_RAW_LENGTH);
        }
    }
}
