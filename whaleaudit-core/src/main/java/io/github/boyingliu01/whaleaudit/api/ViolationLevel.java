package io.github.boyingliu01.whaleaudit.api;

/**
 * 违规级别。OFF 表示规则关闭（不判定、不上报）。
 */
public enum ViolationLevel {
    WARN,
    ERROR,
    OFF
}
