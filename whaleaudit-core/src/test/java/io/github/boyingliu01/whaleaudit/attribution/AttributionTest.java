package io.github.boyingliu01.whaleaudit.attribution;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link Attribution} 值对象测试。
 *
 * <p>重点覆盖两件容易出错的事：{@link Attribution#UNKNOWN} 与 {@code null} 的语义区分，
 * 以及截断时不产生「看起来完整但其实被截断」的误导性文本。
 */
class AttributionTest {

    @Test
    void ofBuildsKnownAttribution() {
        Attribution a = Attribution.of("com.x.OrderDao", "findByUser");

        assertThat(a.isKnown()).isTrue();
        assertThat(a.getClassName()).isEqualTo("com.x.OrderDao");
        assertThat(a.getMethodName()).isEqualTo("findByUser");
        assertThat(a.asText()).isEqualTo("com.x.OrderDao#findByUser");
    }

    @Test
    void asTextUsesHashSeparatorNotDot() {
        // 用 # 而非 . 区分「类#方法」，避免误读成更深一层的包名
        assertThat(Attribution.of("a.B", "c").asText()).isEqualTo("a.B#c");
    }

    // ---- UNKNOWN 语义 ----

    @Test
    void unknownIsNotKnownAndHasNoText() {
        assertThat(Attribution.UNKNOWN.isKnown()).isFalse();
        assertThat(Attribution.UNKNOWN.asText()).isNull();
        assertThat(Attribution.UNKNOWN.getClassName()).isNull();
        assertThat(Attribution.UNKNOWN.getMethodName()).isNull();
    }

    @Test
    void nullOrEmptyPartsYieldUnknown() {
        assertThat(Attribution.of(null, "m")).isSameAs(Attribution.UNKNOWN);
        assertThat(Attribution.of("c.C", null)).isSameAs(Attribution.UNKNOWN);
        assertThat(Attribution.of("", "m")).isSameAs(Attribution.UNKNOWN);
        assertThat(Attribution.of("c.C", "")).isSameAs(Attribution.UNKNOWN);
    }

    // ---- 截断 ----

    @Test
    void shortTextIsNotTruncated() {
        Attribution a = Attribution.of("com.x.A", "b");
        assertThat(a.asTextTruncatedTo(100)).isEqualTo("com.x.A#b");
    }

    @Test
    void longTextIsTruncatedKeepingMethodAndSimpleName() {
        Attribution a = Attribution.of("com.really.long.package.name.SomeVeryLongDaoName", "findSomething");
        // "SomeVeryLongDaoName#findSomething" 共 35 字符，取 40 时仍有空间放 "..." 和部分包名
        String truncated = a.asTextTruncatedTo(40);

        assertThat(truncated).hasSize(40);
        assertThat(truncated).endsWith("#findSomething");
        assertThat(truncated).startsWith("...");
        // 类短名必须保住——它才是能定位到人的部分
        assertThat(truncated).contains("SomeVeryLongDaoName");
    }

    @Test
    void returnsNullWhenSimpleNamePlusMethodExceedsMax() {
        // "SomeVeryLongDaoName#findSomething" 35 字符 > 30，连核心信息都放不下 → null
        Attribution a = Attribution.of("com.really.long.package.name.SomeVeryLongDaoName", "findSomething");
        assertThat(a.asTextTruncatedTo(30)).isNull();
    }

    @Test
    void truncationDropsPackagePrefixNotMethodName() {
        // 从头部截断会得到 "com.very.long.pack..." 这种既没方法名也没类名的废文本
        Attribution a = Attribution.of("com.very.long.package.path.SomeDao", "findByUser");

        String truncated = a.asTextTruncatedTo(20);

        assertThat(truncated).contains("#findByUser");
        assertThat(truncated).contains("SomeDao");
        assertThat(truncated.length()).isLessThanOrEqualTo(20);
    }

    @Test
    void exactlyMaxLengthIsNotTruncated() {
        Attribution a = Attribution.of("a.B", "c");
        String text = a.asText(); // 5 字符
        assertThat(a.asTextTruncatedTo(text.length())).isEqualTo(text);
    }

    @Test
    void returnsNullWhenEvenSimpleNameAndMethodDoNotFit() {
        // 连「类短名#方法名」都放不下 → 不能输出没有 # 的半截包名，应返回 null
        Attribution a = Attribution.of("com.x.LongDao", "findByUser");
        String minimal = "LongDao#findByUser"; // 17 字符

        assertThat(a.asTextTruncatedTo(minimal.length() - 2)).isNull();
        // 刚好放得下时返回可用的归因
        assertThat(a.asTextTruncatedTo(minimal.length())).contains("#findByUser");
    }

    @Test
    void unknownStaysNullWhenTruncated() {
        assertThat(Attribution.UNKNOWN.asTextTruncatedTo(10)).isNull();
    }

    @Test
    void nonPositiveMaxLengthYieldsNull() {
        Attribution a = Attribution.of("a.B", "c");
        assertThat(a.asTextTruncatedTo(0)).isNull();
        assertThat(a.asTextTruncatedTo(-5)).isNull();
    }

    // ---- 值语义 ----

    @Test
    void equalsAndHashCodeByValue() {
        Attribution a = Attribution.of("a.B", "c");
        Attribution b = Attribution.of("a.B", "c");
        Attribution c = Attribution.of("a.B", "d");

        assertThat(a).isEqualTo(b);
        assertThat(a).hasSameHashCodeAs(b);
        assertThat(a).isNotEqualTo(c);
        assertThat(Attribution.UNKNOWN).isEqualTo(Attribution.UNKNOWN);
        assertThat(Attribution.UNKNOWN).isNotEqualTo(a);
    }

    @Test
    void toStringIsReadable() {
        assertThat(Attribution.of("a.B", "c").toString()).contains("a.B#c");
        assertThat(Attribution.UNKNOWN.toString()).contains("UNKNOWN");
    }
}
