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
     * 所有属性快照；值统一转字符串后再交给扫描器。
     *
     * <p>域固定为 {@code whale.audit:*}：Druid 自己的数据源 MBean 在
     * {@code com.alibaba.druid:*} 下，不会出现在这里，因此本探针不会读到连接串/账号。
     * 返回值只用于内存内扫描；<b>任何要写入证据文件的内容都必须改用 {@link Entry#redacted}</b>。</p>
     */
    static List<Entry> attributeDump() throws Exception {
        MBeanServer server = ManagementFactory.getPlatformMBeanServer();
        List<Entry> dump = new ArrayList<Entry>();
        for (ObjectName name : beans()) {
            for (MBeanAttributeInfo info : server.getMBeanInfo(name).getAttributes()) {
                dump.add(new Entry(String.valueOf(name), info.getName(),
                        read(server, name, info.getName())));
            }
        }
        return dump;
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

    /**
     * 一条 JMX 属性快照。
     *
     * <p>不拼成字符串再解析：属性值里完全可能含 {@code /}、{@code =}（SQL 除法、
     * 日期、URL），从拼接文本反推分隔符会把值当成定位信息写入证据。</p>
     */
    static final class Entry {
        private final String objectName;
        private final String attribute;
        private final String value;

        Entry(String objectName, String attribute, String value) {
            this.objectName = objectName;
            this.attribute = attribute;
            this.value = value;
        }

        String render() {
            return objectName + "/" + attribute + "=" + value;
        }

        String redacted() {
            return objectName + "/" + attribute + "=<redacted>";
        }
    }
}
