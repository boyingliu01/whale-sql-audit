package io.github.boyingliu01.whaleaudit.bench.nfr;

import javax.management.MBeanAttributeInfo;
import javax.management.MBeanServer;
import javax.management.ObjectName;
import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** whaleAudit MBean 的枚举与属性转储（安全预算要看 JMX 到底暴露了什么）。 */
final class NfrJmx {

    static final String DOMAIN = "whale.audit:*";

    private NfrJmx() {
    }

    static Set<ObjectName> beans() throws Exception {
        MBeanServer server = ManagementFactory.getPlatformMBeanServer();
        return server.queryNames(new ObjectName(DOMAIN), null);
    }

    static long countByType(String type) throws Exception {
        long count = 0;
        for (ObjectName name : beans()) {
            if (type.equals(name.getKeyProperty("type"))) {
                count++;
            }
        }
        return count;
    }

    /**
     * 所有属性的「名称=值」文本；值统一转字符串后再交给扫描器。
     *
     * <p>域固定为 {@code whale.audit:*}：Druid 自己的数据源 MBean 在
     * {@code com.alibaba.druid:*} 下，不会出现在这里，因此本探针不会读到连接串/账号。
     * 返回值只用于内存内扫描；<b>任何要写入证据文件的内容都必须先经 {@link #redact}</b>。</p>
     */
    static List<String> attributeDump() throws Exception {
        MBeanServer server = ManagementFactory.getPlatformMBeanServer();
        List<String> dump = new ArrayList<String>();
        for (ObjectName name : beans()) {
            for (MBeanAttributeInfo info : server.getMBeanInfo(name).getAttributes()) {
                dump.add(name + "/" + info.getName() + "=" + read(server, name, info.getName()));
            }
        }
        return dump;
    }

    /**
     * 证据落盘前的脱敏：保留「哪个 MBean 的哪个属性」，抹掉值本身。
     *
     * <p>命中敏感标记的属性值恰恰是最不该入版本库的东西；探针只需要证明
     * 「这里有泄漏」以及泄漏位置，不需要把泄漏内容一起归档。</p>
     */
    static String redact(String entry) {
        // 条目形如 "<ObjectName>/<Attr>=<value>"；ObjectName 自身也含 '='，
        // 必须从最后一个 '/' 之后再找分隔符，否则会把 MBean 定位信息一起抹掉。
        int slash = entry.lastIndexOf('/');
        int separator = slash < 0 ? entry.indexOf('=') : entry.indexOf('=', slash);
        if (separator < 0) {
            return entry;
        }
        return entry.substring(0, separator + 1) + "<redacted>";
    }

    private static String read(MBeanServer server, ObjectName name, String attribute) {
        try {
            Object value = server.getAttribute(name, attribute);
            if (value instanceof Map) {
                return value.toString();
            }
            return String.valueOf(value);
        } catch (Exception e) {
            return "<unreadable:" + e.getClass().getSimpleName() + ">";
        }
    }
}