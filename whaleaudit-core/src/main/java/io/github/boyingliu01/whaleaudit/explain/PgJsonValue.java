package io.github.boyingliu01.whaleaudit.explain;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * PG {@code EXPLAIN (FORMAT JSON)} 的最小 JSON 值模型（包私有）。
 *
 * <h3>为什么自带一个 JSON 模型，而不是直接用现成的 JSON 库</h3>
 * <p>本项目是 <b>Druid Filter 形态的旁路组件</b>，最终会随宿主应用一起进 classpath。
 * 为了读一条执行计划而给接入方引入一个 JSON 库（Jackson / Gson / JSON-P），
 * 意味着「一个 SQL 审计组件」变成了「一个带传递依赖的组件」——版本冲突、jar 体积、
 * 安全扫描告警都会落到接入方头上。而计划解析的输入形状是<b>已知且极窄</b>的：
 * 一个数组，一个 {@code Plan} 对象，节点类型固定几个字段。</p>
 *
 * <h3>维护边界（替换点在哪）</h3>
 * <p>本类只服务于「读出 {@code Node Type} / {@code Plan Rows} / {@code Index Name} /
 * {@code Index Cond} / {@code Plans} 这几个字段」这一件事，
 * <b>不承诺完整 JSON 规范</b>：不做 Unicode 归一化、不做数字精度扩展、
 * 不保留重复键（取首次）。若将来换成熟 JSON 库，只需替换
 * {@link PgPlanJsonParser}，输出契约（本类的取值语义）不变。</p>
 *
 * <h3>为什么数字保留原文而不是 double</h3>
 * <p>{@code Plan Rows} 是「预估扫描行数」，本项目用它跟阈值比较（WH009）。
 * 用 {@code double} 会让 {@code 9007199254740993} 这类值失真，
 * 也让「是不是整数」这件事无法判定。保留<b>字面量原文</b>，由调用方按需解析成
 * {@code long}，既能精确比较，也能在「不是整数」时明确拒绝。</p>
 */
final class PgJsonValue {

    /** JSON 值类型。 */
    enum Type {
        /** 对象。 */
        OBJECT,
        /** 数组。 */
        ARRAY,
        /** 字符串。 */
        STRING,
        /** 数字。 */
        NUMBER,
        /** 布尔。 */
        BOOLEAN,
        /** {@code null}。 */
        NULL
    }

    private final Type type;
    private final Map<String, PgJsonValue> members;
    private final List<PgJsonValue> items;
    private final String text;
    private final boolean boolValue;

    private PgJsonValue(Type type, Map<String, PgJsonValue> members, List<PgJsonValue> items,
                        String text, boolean boolValue) {
        this.type = type;
        this.members = members;
        this.items = items;
        this.text = text;
        this.boolValue = boolValue;
    }

    static PgJsonValue object(Map<String, PgJsonValue> members) {
        return new PgJsonValue(Type.OBJECT,
                Collections.unmodifiableMap(new LinkedHashMap<String, PgJsonValue>(members)),
                null, null, false);
    }

    static PgJsonValue array(List<PgJsonValue> items) {
        return new PgJsonValue(Type.ARRAY, null,
                Collections.unmodifiableList(new ArrayList<PgJsonValue>(items)), null, false);
    }

    static PgJsonValue string(String text) {
        return new PgJsonValue(Type.STRING, null, null, text, false);
    }

    static PgJsonValue number(String literal) {
        return new PgJsonValue(Type.NUMBER, null, null, literal, false);
    }

    static PgJsonValue bool(boolean value) {
        return new PgJsonValue(Type.BOOLEAN, null, null, null, value);
    }

    static PgJsonValue nullValue() {
        return new PgJsonValue(Type.NULL, null, null, null, false);
    }

    Type type() {
        return type;
    }

    boolean isObject() {
        return type == Type.OBJECT;
    }

    boolean isArray() {
        return type == Type.ARRAY;
    }

    boolean isString() {
        return type == Type.STRING;
    }

    boolean isNumber() {
        return type == Type.NUMBER;
    }

    /**
     * 取对象成员；非对象或成员不存在时返回 null。
     *
     * <p>返回 null 表示「没有这个成员」，与「成员的值是 JSON null」区分开：
     * 后者由 {@link #member(String)} 返回一个 {@link Type#NULL} 的值对象。</p>
     */
    PgJsonValue member(String key) {
        if (members == null) {
            return null;
        }
        return members.get(key);
    }

    /** 数组元素；非数组时返回空列表（调用方不必判空）。 */
    List<PgJsonValue> items() {
        if (items == null) {
            return Collections.emptyList();
        }
        return items;
    }

    /** 字符串内容（{@link Type#STRING}）；数字返回其<b>字面量原文</b>；其余类型返回 null。 */
    String text() {
        return text;
    }

    /** 布尔值；非布尔类型返回 false。 */
    boolean boolValue() {
        return boolValue;
    }

    /**
     * 数字字面量是否是整数（无小数点、无指数）。
     *
     * <p>用于「{@code Plan Rows} 必须是整数」的类型校验：PG 恒给整数，
     * 出现小数说明形状变了，按类型不符处理（整个计划 unknown）比猜一个值安全。</p>
     */
    boolean isIntegerNumber() {
        if (type != Type.NUMBER || text == null) {
            return false;
        }
        return text.indexOf('.') < 0 && text.indexOf('e') < 0 && text.indexOf('E') < 0;
    }

    /** 数字字面量 → long；非整数或越界返回 0。 */
    long asLong() {
        if (!isIntegerNumber()) {
            return 0L;
        }
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    /**
     * 数字字面量 → long；非整数或越界返回 {@code null}。
     *
     * <p>与 {@link #asLong()} 的区别在于「越界」：{@code asLong()} 把越界兜底成 0，
     * 于是「0 行」与「读不出来」无法区分；本方法让调用方能把越界当作
     * 「形状变了、读不出来」处理（整份计划作废）。</p>
     *
     * @return 整数取值；非整数或越界返回 {@code null}
     */
    Long asLongOrNull() {
        if (!isIntegerNumber()) {
            return null;
        }
        try {
            return Long.valueOf(text);
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
