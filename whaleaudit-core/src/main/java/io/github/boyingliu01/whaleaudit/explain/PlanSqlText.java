package io.github.boyingliu01.whaleaudit.explain;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * 计划键里的 SQL 文本归一与摘要（REQ-E3 的 {@code sqlDigest} 口径）。
 *
 * <h3>一、为什么单独成类，而不是留在 {@link PlanCache} 里</h3>
 * <ol>
 *   <li><b>Checkstyle {@code InnerTypeLast} 允许内部类型、但只允许在类的最末尾</b>：
 *       {@link PlanCache} 末尾要放什么内部类型（若有）就必须让纯函数让位；
 *       把「文本变换」抽成独立类后，缓存类只剩状态与行为，职责边界也更清楚。</li>
 *   <li><b>可单测</b>：摘要规则（空白折叠、字面量保留）是 HC-3 的落点，
 *       值得被独立断言，而不是只能「顺带」通过缓存的行为间接验证。</li>
 * </ol>
 *
 * <h3>二、为什么不能复用 {@code SqlFingerprints}</h3>
 * <p>{@code SqlFingerprints} 生成的是<b>参数化指纹</b>（字面量掩码成 {@code ?}）。
 * spike §5 实测同一指纹下 {@code IN(1..15000)} 走全表扫、{@code IN(999997..)} 走索引 ——
 * 用参数化指纹做计划键会把计划完全不同的两条 SQL 混成一个键（HC-3 明令禁止）。
 * 因此这里<b>不做字面量掩码</b>，只做「空白折叠」这一种纯格式归一。</p>
 *
 * <h3>三、为什么只折叠空白、不做大小写归一</h3>
 * <p>MySQL 的标识符大小写敏感性与 {@code lower_case_table_names} 有关，
 * SQL 文本里的大小写还可能落在字符串字面量里。归一会让两条<b>语义可能不同</b>的 SQL
 * 共用同一份计划证据，方向上是漏报风险。宁可少命中，不可错命中。</p>
 *
 * <p>本类无状态、线程安全。</p>
 */
final class PlanSqlText {

    private PlanSqlText() {
    }

    /**
     * SQL 摘要：{@code "sha256:" + hex(SHA-256(空白折叠后的完整文本))}。
     *
     * <p>折叠规则：去首尾空白，任意连续空白（空格/制表/换行，按
     * {@link Character#isWhitespace(char)} 判定）折叠为单个空格；
     * <b>大小写与字面量一律保留</b>。</p>
     *
     * @param sql 原始 SQL，可为 null（按其空文本计算摘要，调用方仍能拼出稳定的键）
     * @return 带 {@code sha256:} 前缀的摘要，永不为 null
     */
    static String digest(String sql) {
        return PlanCache.DIGEST_PREFIX + sha256Hex(collapseWhitespace(sql));
    }

    /**
     * 首尾去空白 + 连续空白折叠为单空格。
     *
     * <p>实现用「待补空格标记」而不是正则：正则替换在长 SQL（数十 KB）上是线性但常数很大的操作，
     * 而计划采集发生在旁路线程里、对 CPU 更敏感；这里一趟扫描即可，且无回溯风险。</p>
     */
    static String collapseWhitespace(String sql) {
        if (sql == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(sql.length());
        boolean pendingSpace = false;
        for (int i = 0; i < sql.length(); i++) {
            char c = sql.charAt(i);
            if (Character.isWhitespace(c)) {
                // 只有已经写出过内容时才需要「记一个空格」，天然去掉首部空白
                pendingSpace = sb.length() > 0;
                continue;
            }
            if (pendingSpace) {
                sb.append(' ');
                pendingSpace = false;
            }
            sb.append(c);
        }
        return sb.toString();
    }

    /**
     * SHA-256 十六进制（小写，64 字符）。
     *
     * <p>只用 JDK（不引入新依赖）。{@code MessageDigest} 是<b>非线程安全</b>的，
     * 因此每次调用取一个新实例、不做字段缓存 —— 字段缓存正是 PMD 规则
     * {@code AvoidMessageDigestField} 要拦的缺陷；而哈希是一次性调用，
     * 实例创建成本相对旁路线程每秒数次的频率可忽略。</p>
     *
     * @throws IllegalStateException JVM 缺少 SHA-256（标准实现必然具备，此处不可达）
     */
    static String sha256Hex(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return toHex(digest.digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            // 抛 IllegalStateException 而非吞掉：若吞掉，摘要会恒为同一值，
            // 所有 SQL 撞进同一个计划键 —— 比直接失败危险得多。
            throw new IllegalStateException("JVM 缺少 SHA-256 支持", e);
        }
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            int v = b & 0xFF;
            if (v < 0x10) {
                sb.append('0');
            }
            sb.append(Integer.toHexString(v));
        }
        return sb.toString();
    }
}
