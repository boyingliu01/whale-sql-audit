package io.github.boyingliu01.whaleaudit.explain;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * {@link PgPlanJsonParser} 的单元测试（AC-010：JSON 解析器契约）。
 *
 * <p><b>为什么这些边界必须是硬数字</b>：本解析器读的是数据库返回的执行计划，
 * 而计划大小由用户的表规模决定。一个恶意或异常巨大的计划文本如果被无限制地读进内存，
 * 就会把「旁路审计组件」变成「可被业务 SQL 触发的内存放大器」。
 * 因此三项上限（字节 / 深度 / 节点数）不是调优参数，而是<b>安全边界</b>，
 * 每一项都要有「恰在上限内被接受、恰超上限一格被拒绝」的成对断言。</p>
 *
 * <p><b>为什么重复键取首次</b>：PG 官方 EXPLAIN 不产生重复键，但同一份 JSON 若被中间件
 * 改写、或未来 PG 改版，重复键就可能出现。取首次是<b>固定契约</b>（设计 §5.2 / MC-05），
 * 它的风险是「后值被忽略」，因此必须由契约测试锁住行为，
 * 以便将来替换解析器时能显式核对这一条。</p>
 */
@DisplayName("PG EXPLAIN JSON 解析器契约")
class PgPlanJsonParserTest { // NOPMD UseUtilityClass JUnit 测试类须可实例化且非 final

    private static final String FIXTURE_ROOT = "fixtures/pg/";

    /**
     * JSON 里的反斜杠（1 个字符）。
     *
     * <p><b>为什么不直接写转义序列</b>：Java 在<b>词法阶段</b>就处理
     * 反斜杠-u 转义，源码里写成「两个反斜杠 + u + 4 位十六进制」根本不是 6 个字符的
     * 转义序列，而是已被编译器折叠成一个字符（实测：写成
     * 「两个反斜杠 + u + d83d」得到的是 1 个代理字符，不是 6 个字符的序列）。
     * 若照常写法构造断言，期望值会与「解析器没做任何事」的巧合结果相等，
     * 测试就假绿了。所以这里用拼接绕开词法阶段，并在用例里自证序列长度。</p>
     */
    private static final String BS = "\\";

    // ------------------------------------------------------------------
    // 辅助
    // ------------------------------------------------------------------

    /** 读 classpath 下的夹具文本（UTF-8）。 */
    static String loadFixture(String name) {
        try (InputStream stream = PgPlanJsonParserTest.class.getClassLoader()
                .getResourceAsStream(FIXTURE_ROOT + name)) {
            assertThat(stream).as("夹具 %s 必须存在", FIXTURE_ROOT + name).isNotNull();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int read = stream.read(buffer);
            while (read > 0) {
                out.write(buffer, 0, read);
                read = stream.read(buffer);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("读取夹具失败: " + name, e);
        }
    }

    /** 构造深度为 {@code depth} 的嵌套数组（每层一个元素）。 */
    private static String nestedArray(int depth) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < depth; i++) {
            sb.append('[');
        }
        sb.append("1");
        for (int i = 0; i < depth; i++) {
            sb.append(']');
        }
        return sb.toString();
    }

    /** 构造含 {@code count} 个数组成员的数组（节点数 = 1 根 + count 成员）。 */
    private static String arrayOfNumbers(int count) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < count; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(i);
        }
        return sb.append(']').toString();
    }

    // ==================================================================
    // @Nested 内部类 —— 必须位于所有成员方法与字段之后（InnerTypeLastCheck）
    // ==================================================================

    @Nested
    @DisplayName("上限边界：字节 / 深度 / 节点数（恰在上限内接受，恰超一格拒绝）")
    class Limits {

        @Test
        @DisplayName("UTF-8 字节数恰为 1 MiB → 接受；1 MiB+1 字节 → 拒绝")
        void byteLimitBoundary() {
            // 多字节字符跨字节边界：中文 1 字符 = 3 字节，构造时精确控制字节数
            String head = "{\"a\":\"";
            String tail = "\"}";
            int overhead = head.getBytes(StandardCharsets.UTF_8).length
                    + tail.getBytes(StandardCharsets.UTF_8).length;
            // 载荷凑成恰好 MAX_INPUT_BYTES - overhead 字节：3 字节汉字 + 2 字节 ASCII
            int payloadBytes = PgPlanJsonParser.MAX_INPUT_BYTES - overhead;
            int chineseChars = payloadBytes / 3;
            int asciiChars = payloadBytes - chineseChars * 3;
            String exact = head + repeat("中", chineseChars) + repeat("a", asciiChars) + tail;

            assertThat(exact.getBytes(StandardCharsets.UTF_8).length)
                    .as("构造出的输入必须恰好等于 1 MiB").isEqualTo(PgPlanJsonParser.MAX_INPUT_BYTES);
            assertThat(PgPlanJsonParser.parse(exact)).as("恰好 1 MiB 必须接受").isNotNull();

            String overflow = exact + "中";
            assertThat(overflow.getBytes(StandardCharsets.UTF_8).length)
                    .isGreaterThan(PgPlanJsonParser.MAX_INPUT_BYTES);
            assertThat(PgPlanJsonParser.parse(overflow)).as("超过 1 MiB 必须拒绝").isNull();
        }

        @Test
        @DisplayName("纯 ASCII 下 1 MiB+1 字符同样被拒绝（字节数 ≥ 字符数）")
        void asciiOverLimitRejected() {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i <= PgPlanJsonParser.MAX_INPUT_BYTES; i++) {
                sb.append('a');
            }
            assertThat(PgPlanJsonParser.parse(sb.toString())).isNull();
        }

        @Test
        @DisplayName("嵌套深度 100 → 接受；101 → 拒绝")
        void depthLimitBoundary() {
            assertThat(PgPlanJsonParser.parse(nestedArray(PgPlanJsonParser.MAX_DEPTH)))
                    .as("深度 %d 必须接受", PgPlanJsonParser.MAX_DEPTH).isNotNull();
            assertThat(PgPlanJsonParser.parse(nestedArray(PgPlanJsonParser.MAX_DEPTH + 1)))
                    .as("深度 %d 必须拒绝", PgPlanJsonParser.MAX_DEPTH + 1).isNull();
        }

        @Test
        @DisplayName("节点数 10000 → 接受；10001 → 拒绝")
        void nodeLimitBoundary() {
            // 数组本身是 1 个节点，其成员各算 1 个节点
            assertThat(PgPlanJsonParser.parse(arrayOfNumbers(PgPlanJsonParser.MAX_NODES - 1)))
                    .as("节点数 %d 必须接受", PgPlanJsonParser.MAX_NODES).isNotNull();
            assertThat(PgPlanJsonParser.parse(arrayOfNumbers(PgPlanJsonParser.MAX_NODES)))
                    .as("节点数 %d 必须拒绝", PgPlanJsonParser.MAX_NODES + 1).isNull();
        }

        private String repeat(String s, int times) {
            StringBuilder sb = new StringBuilder(s.length() * times);
            for (int i = 0; i < times; i++) {
                sb.append(s);
            }
            return sb.toString();
        }
    }

    @Nested
    @DisplayName("九类非法输入：一律返回 null，绝不抛异常")
    class InvalidInputs {

        @Test
        @DisplayName("① 空串 / 纯空白 → null")
        void emptyInput() {
            assertThat(PgPlanJsonParser.parse("")).isNull();
            assertThat(PgPlanJsonParser.parse("   ")).isNull();
        }

        @Test
        @DisplayName("② null 入参 → null")
        void nullInput() {
            assertThat(PgPlanJsonParser.parse(null)).isNull();
        }

        @Test
        @DisplayName("③ 非法起始字符 → null")
        void illegalLeadingCharacter() {
            assertThat(PgPlanJsonParser.parse("x")).isNull();
            assertThat(PgPlanJsonParser.parse("@{}")).isNull();
        }

        @Test
        @DisplayName("④ 截断的对象 / 数组 → null")
        void truncatedContainer() {
            assertThat(PgPlanJsonParser.parse("{\"a\":1")).isNull();
            assertThat(PgPlanJsonParser.parse("[1,2")).isNull();
            assertThat(PgPlanJsonParser.parse("[1,")).isNull();
        }

        @Test
        @DisplayName("⑤ 缺失冒号或逗号 → null")
        void missingSeparator() {
            assertThat(PgPlanJsonParser.parse("{\"a\" 1}")).isNull();
            assertThat(PgPlanJsonParser.parse("{\"a\":1 \"b\":2}")).isNull();
        }

        @Test
        @DisplayName("⑥ 非法转义序列 → null")
        void illegalEscape() {
            assertThat(PgPlanJsonParser.parse("{\"a\":\"\\q\"}")).isNull();
            assertThat(PgPlanJsonParser.parse("{\"a\":\"\\u00zz\"}")).isNull();
            assertThat(PgPlanJsonParser.parse("{\"a\":\"\\\"")).isNull();
        }

        @Test
        @DisplayName("⑦ 数字字面量非法（缺小数位、多个符号、裸负号结尾）→ null")
        void illegalNumber() {
            assertThat(PgPlanJsonParser.parse("[1.]")).isNull();
            assertThat(PgPlanJsonParser.parse("[1e]")).isNull();
            assertThat(PgPlanJsonParser.parse("[-]")).isNull();
            assertThat(PgPlanJsonParser.parse("[01e+]")).isNull();
        }

        @Test
        @DisplayName("⑧ 文档尾部存在多余内容 → null")
        void trailingGarbage() {
            assertThat(PgPlanJsonParser.parse("{} {}")).isNull();
            assertThat(PgPlanJsonParser.parse("1 2")).isNull();
        }

        @Test
        @DisplayName("⑨ 布尔/空值字面量拼写错误 → null")
        void illegalLiteral() {
            assertThat(PgPlanJsonParser.parse("[True]")).isNull();
            assertThat(PgPlanJsonParser.parse("[nul]")).isNull();
            assertThat(PgPlanJsonParser.parse("[NULL]")).isNull();
        }

        @Test
        @DisplayName("任意非法输入都不抛异常（fail-open 铁律）")
        void neverThrows() {
            String[] inputs = {"", " ", "x", "{", "[", "{\"a\":}", "[,]", "{\"a\":\"\\", "\u0000",
                    "{\"a\":01}", "[[[[[[", "{\"a\":1,}"};
            for (String input : inputs) {
                assertThatCode(() -> PgPlanJsonParser.parse(input))
                        .as("输入 %s 不得抛异常", input).doesNotThrowAnyException();
            }
        }
    }

    @Nested
    @DisplayName("取值语义：重复键取首次，且只读取指定字段")
    class ValueSemantics {

        @Test
        @DisplayName("对象内重复键取首次出现（后值被忽略）")
        void duplicateObjectKeyKeepsFirst() {
            PgJsonValue value = PgPlanJsonParser.parse("{\"Node Type\":\"Index Scan\",\"Node Type\":\"Seq Scan\"}");

            assertThat(value).isNotNull();
            assertThat(value.member("Node Type").text()).isEqualTo("Index Scan");
        }

        @Test
        @DisplayName("重复的 Plan 键取首次（嵌套层级按首次进入）")
        void duplicatePlanKeyKeepsFirst() {
            PgJsonValue value = PgPlanJsonParser.parse(
                    "{\"Plan\":{\"Node Type\":\"Index Scan\"},\"Plan\":{\"Node Type\":\"Seq Scan\"}}");

            assertThat(value).isNotNull();
            assertThat(value.member("Plan").member("Node Type").text()).isEqualTo("Index Scan");
        }

        @Test
        @DisplayName("字符串 / 数字 / 布尔 / null 四类标量都能正确读出")
        void scalarTypes() {
            PgJsonValue value = PgPlanJsonParser.parse(
                    "{\"s\":\"abc\",\"n\":123,\"b\":true,\"z\":null,\"f\":1.5,\"neg\":-7}");

            assertThat(value).isNotNull();
            assertThat(value.member("s").isString()).isTrue();
            assertThat(value.member("s").text()).isEqualTo("abc");
            assertThat(value.member("n").isNumber()).isTrue();
            assertThat(value.member("n").isIntegerNumber()).isTrue();
            assertThat(value.member("n").asLongOrNull()).isEqualTo(123L);
            assertThat(value.member("b").boolValue()).isTrue();
            assertThat(value.member("z").type()).isEqualTo(PgJsonValue.Type.NULL);
            assertThat(value.member("f").isIntegerNumber()).as("带小数点的数字不是整数").isFalse();
            assertThat(value.member("neg").asLongOrNull()).isEqualTo(-7L);
        }

        @Test
        @DisplayName("转义序列被正确还原（含 Unicode 转义）")
        void escapesAreDecoded() {
            PgJsonValue value = PgPlanJsonParser.parse("{\"a\":\"line\\nbreak\\ttab\\\"q\\\"\"}");

            assertThat(value.member("a").text()).isEqualTo("line\nbreak\ttab\"q\"");
        }

        @Test
        @DisplayName("反斜杠-u 转义被还原为真实字符（中文）")
        void unicodeEscapeIsDecoded() {
            assertThat(BS + "u4e2d")
                    .as("测试常量必须是字面 6 字符的转义序列，否则断言会假绿").hasSize(6);

            PgJsonValue value = PgPlanJsonParser.parse("{\"a\":\"" + BS + "u4e2d" + BS + "u6587\"}");

            assertThat(value).isNotNull();
            assertThat(value.member("a").text()).isEqualTo("中文");
        }

        @Test
        @DisplayName("反斜杠-u 代理对解码为单个码点 U+1F600（两个 UTF-16 码元）")
        void surrogatePairIsDecodedAsOneCodePoint() {
            PgJsonValue value = PgPlanJsonParser.parse("{\"a\":\"" + BS + "ud83d" + BS + "ude00\"}");

            assertThat(value).isNotNull();
            String text = value.member("a").text();
            assertThat(text).as("代理对 = 2 个 UTF-16 码元").hasSize(2);
            assertThat(text.codePointAt(0)).as("高代理 + 低代理合成一个码点").isEqualTo(0x1F600);
            assertThat(text).isEqualTo(new String(Character.toChars(0x1F600)));
        }

        @Test
        @DisplayName("原文里成对出现的代理项被完整保留（不高代理 + 丢低代理）")
        void rawSurrogatePairIsKeptIntact() {
            String emoji = new String(Character.toChars(0x1F600));
            PgJsonValue value = PgPlanJsonParser.parse("{\"a\":\"" + emoji + "\"}");

            assertThat(value).isNotNull();
            assertThat(value.member("a").text())
                    .as("代理对的两个码元都必须进模型，否则写出去是非法 UTF-16")
                    .isEqualTo(emoji);
        }

        @Test
        @DisplayName("孤立代理项（转义 / 原文）一律判非法 → null（fail-open）")
        void loneSurrogateIsRejected() {
            assertThat(PgPlanJsonParser.parse("{\"a\":\"" + BS + "ud83d\"}"))
                    .as("高代理后缺少低代理 → 非法").isNull();
            assertThat(PgPlanJsonParser.parse("{\"a\":\"" + BS + "ude00\"}"))
                    .as("落单的低代理 → 非法").isNull();
            assertThat(PgPlanJsonParser.parse("{\"a\":\"" + BS + "ud83d" + BS + "u0041\"}"))
                    .as("高代理后跟的不是低代理 → 非法").isNull();
            assertThat(PgPlanJsonParser.parse("{\"a\":\"" + (char) 0xD83D + "\"}"))
                    .as("原文里的落单高代理 → 非法").isNull();
        }

        @Test
        @DisplayName("成员不存在与成员值为 JSON null 是两回事")
        void missingMemberVsNullMember() {
            PgJsonValue value = PgPlanJsonParser.parse("{\"z\":null}");

            assertThat(value.member("missing")).isNull();
            assertThat(value.member("z")).isNotNull();
            assertThat(value.member("z").type()).isEqualTo(PgJsonValue.Type.NULL);
        }
    }

    @Nested
    @DisplayName("固定种子模糊测试：1000 条随机截断 / 插错输入，一律不抛异常")
    class Fuzz {

        @Test
        @DisplayName("1000 条固定种子随机破坏输入：解析器不抛异常，返回 null 或合法结果")
        void fuzzNeverThrows() {
            String seed = loadFixture("plan-60-nodes.json");
            DeterministicRandom random = new DeterministicRandom(20261031L);

            for (int i = 0; i < 1000; i++) {
                String mutated = mutate(seed, random, i);
                final String current = mutated;
                assertThatCode(() -> {
                    PgJsonValue result = PgPlanJsonParser.parse(current);
                    if (result != null) {
                        // 合法结果也必须是可安全遍历的（不会在遍历时炸）
                        result.type();
                        result.items();
                    }
                }).as("第 %d 条随机输入不得抛异常", i).doesNotThrowAnyException();
            }
        }

        /** 按三种固定策略破坏输入：截断、插错字节、整体替换为随机字符。 */
        private String mutate(String source, DeterministicRandom random, int caseIndex) {
            int mode = caseIndex % 3;
            if (mode == 0) {
                int cut = random.nextInt(source.length() + 1);
                return source.substring(0, cut);
            }
            if (mode == 1) {
                int pos = random.nextInt(source.length());
                char bad = (char) (random.nextInt(0x20) + 1);
                return source.substring(0, pos) + bad + source.substring(pos + 1);
            }
            int len = random.nextInt(64);
            StringBuilder sb = new StringBuilder(len);
            for (int i = 0; i < len; i++) {
                sb.append((char) (random.nextInt(0x7f) + 1));
            }
            return sb.toString();
        }
    }

    // ==================================================================
    // 内部类型 —— 必须置于所有成员之后（InnerTypeLastCheck）
    // ==================================================================

    /**
     * 固定种子线性同余发生器（刻意替代 {@code java.util.Random}）。
     *
     * <p><b>为什么不用 JDK 的 {@code Random}</b>：静态分析把 {@code Random} 判为
     * {@code PREDICTABLE_RANDOM}（在生产代码里用它生成口令/令牌会是真实缺陷）。
     * 而本用例恰恰<b>需要</b>可预测：模糊输入必须在每次运行中逐字节一致，
     * 否则一次失败无法复现。可预测在这里是契约，不是缺陷，因此显式实现
     * 一个 48 位 LCG，把「可预测」变成可见的意图而非隐式行为。</p>
     */
    private static final class DeterministicRandom {

        private static final long MULTIPLIER = 0x5DEECE66DL;
        private static final long ADDEND = 0xBL;
        private static final long MASK = (1L << 48) - 1L;

        private long state;

        DeterministicRandom(long seed) {
            this.state = (seed ^ MULTIPLIER) & MASK;
        }

        int nextInt(int bound) {
            if (bound <= 0) {
                throw new IllegalArgumentException("bound 必须为正数");
            }
            state = (state * MULTIPLIER + ADDEND) & MASK;
            return (int) ((state >>> 16) % bound);
        }
    }
}
