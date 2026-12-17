package io.github.boyingliu01.whaleaudit.filter;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;

/** Runtime-only forward compatibility warning for JDKs newer than the Java 8 build API. */
final class RuntimeCompleteness {
    private static final Logger LOG = LoggerFactory.getLogger(RuntimeCompleteness.class);
    private static final AtomicBoolean WARNED = new AtomicBoolean(false);
    private static final JdbcAdapter[] ADAPTERS = {
            new JdbcAdapter(Connection.class, AuditedConnection.class),
            new JdbcAdapter(Statement.class, AuditedStatement.class),
            new JdbcAdapter(PreparedStatement.class, AuditedPreparedStatement.class),
            new JdbcAdapter(CallableStatement.class, AuditedCallableStatement.class)
    };

    private RuntimeCompleteness() {
    }

    static void check(HikariAuditDataSource source) {
        for (JdbcAdapter adapter : ADAPTERS) {
            String reason = missingReason(adapter);
            if (reason != null) {
                source.markCompletenessDirty(reason);
                warnOnce(reason);
            }
        }
    }

    private static String missingReason(JdbcAdapter adapter) {
        for (Method method : adapter.jdbcInterface.getMethods()) {
            if (!isImplemented(adapter.concreteClass, new MethodKey(method))) {
                return "JDBC runtime adds " + adapter.jdbcInterface.getSimpleName() + " method " + method.getName();
            }
        }
        return null;
    }

    private static void warnOnce(String reason) {
        if (WARNED.compareAndSet(false, true)) {
            LOG.warn("Hikari audit JDBC decorator is incomplete: {}. Upgrade the adapter to the runtime JDK.", reason);
        }
    }

    static boolean isComplete(Class<?> jdbcInterface, Class<?> concreteClass) {
        return missingMethods(jdbcInterface, concreteClass).isEmpty();
    }

    static java.util.List<String> missingMethods(Class<?> jdbcInterface, Class<?> concreteClass) {
        java.util.List<String> missing = new java.util.ArrayList<String>();
        for (Method method : jdbcInterface.getMethods()) {
            if (!isImplemented(concreteClass, new MethodKey(method))) {
                missing.add(method.toString());
            }
        }
        return missing;
    }

    private static boolean isImplemented(Class<?> concreteClass, MethodKey required) {
        for (Class<?> type = concreteClass; type != null; type = type.getSuperclass()) {
            if (declaresConcreteMethod(type, required)) {
                return true;
            }
        }
        return false;
    }

    private static boolean declaresConcreteMethod(Class<?> type, MethodKey required) {
        for (Method method : type.getDeclaredMethods()) {
            if (matchesConcreteMethod(method, required)) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchesConcreteMethod(Method method, MethodKey required) {
        return new MethodKey(method).equals(required) && !Modifier.isAbstract(method.getModifiers());
    }

    private static final class JdbcAdapter {
        private final Class<?> jdbcInterface;
        private final Class<?> concreteClass;

        JdbcAdapter(Class<?> jdbcInterface, Class<?> concreteClass) {
            this.jdbcInterface = jdbcInterface;
            this.concreteClass = concreteClass;
        }
    }

    private static final class MethodKey {
        private final String name;
        private final Class<?>[] parameters;

        MethodKey(Method method) {
            this.name = method.getName();
            this.parameters = method.getParameterTypes();
        }

        @Override
        public boolean equals(Object other) {
            if (!(other instanceof MethodKey)) {
                return false;
            }
            MethodKey that = (MethodKey) other;
            return name.equals(that.name) && Arrays.equals(parameters, that.parameters);
        }

        @Override
        public int hashCode() {
            return 31 * name.hashCode() + Arrays.hashCode(parameters);
        }
    }
}
