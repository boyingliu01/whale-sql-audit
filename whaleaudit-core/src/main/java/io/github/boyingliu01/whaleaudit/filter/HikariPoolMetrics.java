package io.github.boyingliu01.whaleaudit.filter;

import javax.management.MBeanServer;
import javax.management.ObjectName;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Method;
import java.util.Set;

/** Read-only view of the exact Hikari pool supplied to this data source. */
public final class HikariPoolMetrics {
    private static final Logger LOG = LoggerFactory.getLogger(HikariPoolMetrics.class);
    private volatile String unavailableReason = "NOT_YET_PROBED";
    private volatile ObjectName poolName;
    private volatile Object poolBean;

    /** Resolve only the supplied pool's identity; never select another pool from the JVM. */
    synchronized void probe(DataSource source) {
        if (!isNotProbed()) {
            return;
        }
        attemptResolution(source);
        logUnavailable();
    }

    private void attemptResolution(DataSource source) {
        try {
            resolvePool(source);
        } catch (Exception | LinkageError e) {
            markQueryFailed();
        }
    }

    private boolean isNotProbed() {
        return "NOT_YET_PROBED".equals(unavailableReason);
    }

    private void logUnavailable() {
        if (unavailableReason != null) {
            LOG.warn("Hikari pool metrics unavailable: {} (enable registerMbeans=true)", unavailableReason);
        }
    }

    private void resolvePool(DataSource source) throws Exception {
        Class<?> hikari = hikariType(source);
        if (!registrationEnabled(hikari, source)) {
            unavailableReason = "MBEANS_NOT_REGISTERED";
            return;
        }
        resolvePoolName(source, hikari);
    }

    private boolean registrationEnabled(Class<?> hikari, DataSource source) throws Exception {
        return hikari == null || Boolean.TRUE.equals(hikari.getMethod("isRegisterMbeans").invoke(source));
    }

    private void resolvePoolName(DataSource source, Class<?> hikari) throws Exception {
        String name = hikari == null ? null : (String) hikari.getMethod("getPoolName").invoke(source);
        if (name == null || name.isEmpty()) {
            unavailableReason = "POOL_NAME_NOT_FOUND";
            return;
        }
        bindPool(source, name);
    }

    private void bindPool(DataSource source, String name) throws Exception {
        bindPool(source, name, ManagementFactory.getPlatformMBeanServer());
    }

    private void bindPool(DataSource source, String name, MBeanServer server) throws Exception {
        if (!hasHikariMBeans(server)) {
            unavailableReason = "MBEANS_NOT_REGISTERED";
            return;
        }
        bindPoolBean(source, name, server);
    }

    private boolean hasHikariMBeans(MBeanServer server) throws Exception {
        Set<ObjectName> names = server.queryNames(new ObjectName("com.zaxxer.hikari:*"), null);
        return !names.isEmpty();
    }

    private void bindPoolBean(DataSource source, String name, MBeanServer server) throws Exception {
        Object bean = findPoolBean(source);
        if (bean == null) {
            unavailableReason = "POOL_MXBEAN_NOT_FOUND";
            return;
        }
        bindRegisteredPool(bean, name, server);
    }

    private void bindRegisteredPool(Object bean, String name, MBeanServer server) throws Exception {
        ObjectName expected = findRegisteredPoolName(server, name);
        if (expected == null) {
            unavailableReason = "MBEAN_NOT_FOUND";
            return;
        }
        publishPool(bean, expected);
    }

    private void publishPool(Object bean, ObjectName name) {
        poolBean = bean;
        poolName = name;
        unavailableReason = null;
    }

    private static Class<?> hikariType(Object source) {
        for (Class<?> type = source == null ? null : source.getClass(); type != null; type = type.getSuperclass()) {
            if (type.getName().equals("com.zaxxer.hikari.HikariDataSource")) {
                return type;
            }
        }
        return null;
    }

    private static ObjectName findRegisteredPoolName(MBeanServer server, String name) throws Exception {
        ObjectName expected = new ObjectName("com.zaxxer.hikari", "type", "Pool (" + name + ")");
        return server.isRegistered(expected) ? expected : null;
    }

    private static Object findPoolBean(Object source) throws ReflectiveOperationException {
        Class<?> hikari = hikariType(source);
        if (hikari == null) {
            return null;
        }
        Method getter = hikari.getMethod("getHikariPoolMXBean");
        return getter.invoke(source);
    }

    public boolean isAvailable() { return poolName != null && unavailableReason == null; }
    public String getUnavailableReason() { return unavailableReason; }
    public int getActiveConnections() { return readAttribute("ActiveConnections"); }
    public int getIdleConnections() { return readAttribute("IdleConnections"); }
    public int getTotalConnections() { return readAttribute("TotalConnections"); }
    public int getThreadsAwaitingConnection() { return readAttribute("ThreadsAwaitingConnection"); }

    synchronized void markQueryFailed() {
        unavailableReason = "QUERY_FAILED";
        poolName = null;
        poolBean = null;
        LOG.warn("Hikari pool metrics unavailable: {} (enable registerMbeans=true)", unavailableReason);
    }

    private synchronized int readAttribute(String attribute) {
        return poolName == null ? -1 : readBeanAttribute(poolBean, attribute);
    }

    private int readBeanAttribute(Object bean, String attribute) {
        try {
            return invokeAttribute(bean, attribute);
        } catch (Exception | LinkageError e) {
            markQueryFailed();
            return -1;
        }
    }

    private int invokeAttribute(Object bean, String attribute) throws ReflectiveOperationException {
        return ((Number) bean.getClass().getMethod("get" + attribute).invoke(bean)).intValue();
    }
}
