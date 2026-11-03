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

    /** 所有属性的「名称=值」文本；值统一转字符串后再交给扫描器。 */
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