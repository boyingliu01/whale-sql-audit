package io.github.boyingliu01.whaleaudit.config;

import com.alibaba.druid.VERSION;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Druid 版本下限：构建实际解析到的版本必须满足要求，比较逻辑覆盖常见版本串。
 */
class DruidVersionGuardTest {

    @Test
    void resolvedDruidVersionSatisfiesMinimum() {
        assertThat(DruidVersionGuard.isBelowMinimum(VERSION.getVersionNumber()))
                .as("pom 实际解析到的 Druid 版本必须 >= %s", DruidVersionGuard.MINIMUM)
                .isFalse();
        assertThat(DruidVersionGuard.warning(VERSION.getVersionNumber())).isNull();
    }

    @Test
    void comparesVersionsNumerically() {
        assertThat(DruidVersionGuard.isBelowMinimum("1.2.25")).isTrue();
        assertThat(DruidVersionGuard.isBelowMinimum("1.2.27")).isTrue();
        assertThat(DruidVersionGuard.isBelowMinimum("1.2.9")).isTrue();
        assertThat(DruidVersionGuard.isBelowMinimum("1.2.28")).isFalse();
        assertThat(DruidVersionGuard.isBelowMinimum("1.2.28-SNAPSHOT")).isFalse();
        assertThat(DruidVersionGuard.isBelowMinimum("1.2.28.1")).isFalse(); // NOPMD AvoidUsingHardCodedIP 这是版本号，不是 IP
        assertThat(DruidVersionGuard.isBelowMinimum("1.3.0")).isFalse();
        assertThat(DruidVersionGuard.isBelowMinimum("2.0")).isFalse();
    }

    @Test
    void unparseableVersionIsTreatedAsBelowMinimum() {
        assertThat(DruidVersionGuard.isBelowMinimum(null)).isTrue();
        assertThat(DruidVersionGuard.isBelowMinimum("")).isTrue();
        assertThat(DruidVersionGuard.isBelowMinimum("unknown")).isTrue();
        assertThat(DruidVersionGuard.isBelowMinimum("1..2")).isTrue();
    }

    @Test
    void warningExplainsThePerformanceImpact() {
        String warning = DruidVersionGuard.warning("1.2.25");
        assertThat(warning).isNotNull()
                .contains(DruidVersionGuard.MINIMUM)
                .contains("1.2.25")
                .contains("130µs")
                .contains("2µs");
    }
}
