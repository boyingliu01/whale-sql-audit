package io.github.boyingliu01.whaleaudit.bench.nfr;

/** 最小 JSON 构造器：不引入额外依赖，只覆盖本战役需要的对象/数组/标量。 */
final class NfrJson {

    private final StringBuilder out = new StringBuilder(2048);

    NfrJson beginObject() {
        out.append('{');
        return this;
    }

    NfrJson endObject() {
        trimComma();
        out.append('}');
        return this;
    }

    NfrJson beginArray(String name) {
        key(name);
        out.append('[');
        return this;
    }

    /** 根数组（无键名），用于先独立构造一个数组再 {@code raw} 嵌入。 */
    NfrJson arrayStart() {
        out.append('[');
        return this;
    }

    NfrJson endArray() {
        trimComma();
        out.append(']');
        return this;
    }

    NfrJson field(String name, String value) {
        key(name);
        string(value);
        return this;
    }

    NfrJson field(String name, long value) {
        key(name);
        out.append(value);
        return this;
    }

    NfrJson field(String name, double value) {
        key(name);
        if (Double.isNaN(value) || Double.isInfinite(value)) {
            out.append("null");
        } else {
            out.append(value);
        }
        return this;
    }

    NfrJson field(String name, boolean value) {
        key(name);
        out.append(value);
        return this;
    }

    NfrJson raw(String name, String json) {
        key(name);
        out.append(json);
        return this;
    }

    NfrJson objectStart(String name) {
        key(name);
        out.append('{');
        return this;
    }

    /** 字符串数组元素（无键名）。 */
    NfrJson value(String value) {
        int last = out.length() - 1;
        if (last >= 0 && out.charAt(last) != '[') {
            out.append(',');
        }
        string(value);
        return this;
    }

    /** 数组元素用的匿名对象（无键名）。 */
    NfrJson objectStart() {
        int last = out.length() - 1;
        if (last >= 0 && out.charAt(last) != '[' && out.charAt(last) != '{') {
            out.append(',');
        }
        out.append('{');
        return this;
    }

    @Override
    public String toString() {
        return out.toString();
    }

    private void key(String name) {
        int last = out.length() - 1;
        if (last >= 0 && out.charAt(last) != '{' && out.charAt(last) != '[') {
            out.append(',');
        }
        string(name);
        out.append(':');
    }

    private void trimComma() {
        int last = out.length() - 1;
        if (last >= 0 && out.charAt(last) == ',') {
            out.deleteCharAt(last);
        }
    }

    private void string(String value) {
        if (value == null) {
            out.append("null");
            return;
        }
        out.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"':
                    out.append("\\\"");
                    break;
                case '\\':
                    out.append("\\\\");
                    break;
                case '\n':
                    out.append("\\n");
                    break;
                case '\r':
                    out.append("\\r");
                    break;
                case '\t':
                    out.append("\\t");
                    break;
                default:
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
            }
        }
        out.append('"');
    }
}
