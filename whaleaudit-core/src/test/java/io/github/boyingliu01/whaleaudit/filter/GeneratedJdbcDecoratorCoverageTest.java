package io.github.boyingliu01.whaleaudit.filter;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Properties;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** Exercises every generated forwarding entry point while retaining SQL audit coverage. */
class GeneratedJdbcDecoratorCoverageTest {
    private static final String SQL = "SELECT 1";

    @Test
    void connectionMethodsForwardToOriginal() throws Exception {
        RecordingHandler calls = new RecordingHandler();
        HikariAuditDataSource audit = auditDataSource();
        try {
            verifyConnectionForwarding(audit, calls);
        } finally {
            audit.close();
        }
    }

    @Test
    void statementMethodsForwardToOriginal() throws Exception {
        RecordingHandler calls = new RecordingHandler();
        HikariAuditDataSource audit = auditDataSource();
        try {
            verifyStatementForwarding(audit, calls);
        } finally {
            audit.close();
        }
    }

    @Test
    void preparedStatementMethodsForwardToOriginal() throws Exception {
        RecordingHandler calls = new RecordingHandler();
        HikariAuditDataSource audit = auditDataSource();
        try {
            verifyPreparedForwarding(audit, calls);
        } finally {
            audit.close();
        }
    }

    @Test
    void callableStatementMethodsForwardToOriginal() throws Exception {
        RecordingHandler calls = new RecordingHandler();
        HikariAuditDataSource audit = auditDataSource();
        try {
            verifyCallableForwarding(audit, calls);
        } finally {
            audit.close();
        }
    }

    private static HikariAuditDataSource auditDataSource() {
        JdbcDataSource h2 = new JdbcDataSource();
        h2.setURL("jdbc:h2:mem:generated_decorators;DB_CLOSE_DELAY=-1");
        Properties properties = new Properties();
        properties.setProperty("whale.audit.env", "test");
        properties.setProperty("whale.audit.shadow", "false");
        return HikariAuditDataSource.wrap(h2, properties);
    }

    private static AuditedConnection auditedConnection(HikariAuditDataSource audit, RecordingHandler calls) {
        Connection physical = proxy(Connection.class, calls);
        return new AuditedConnection(physical, audit);
    }

    private static void verifyConnectionForwarding(HikariAuditDataSource audit, RecordingHandler calls) throws Exception {
        AuditedConnection connection = auditedConnection(audit, calls);
        invokeInterfaceMethods(Connection.class, connection, calls,
                names("createStatement", "prepareStatement", "prepareCall", "getConnection"));
        assertThat(calls.called).contains("setAutoCommit", "getAutoCommit", "commit", "rollback", "close");
    }

    private static void verifyStatementForwarding(HikariAuditDataSource audit, RecordingHandler calls) throws Exception {
        AuditedConnection connection = auditedConnection(audit, new RecordingHandler());
        AuditedStatement statement = new AuditedStatement(proxy(Statement.class, calls), audit, connection);
        invokeInterfaceMethods(Statement.class, statement, calls, auditedStatementMethods());
        assertThat(calls.called).contains("getMaxRows", "setFetchSize", "executeBatch", "getLargeMaxRows");
    }

    private static void verifyPreparedForwarding(HikariAuditDataSource audit, RecordingHandler calls) throws Exception {
        AuditedConnection connection = auditedConnection(audit, new RecordingHandler());
        AuditedPreparedStatement prepared = new AuditedPreparedStatement(proxy(PreparedStatement.class, calls), audit, connection);
        invokeInterfaceMethods(PreparedStatement.class, prepared, calls, auditedPreparedMethods());
        assertThat(calls.called).contains("setInt", "clearParameters", "getMetaData", "getParameterMetaData");
    }

    private static void verifyCallableForwarding(HikariAuditDataSource audit, RecordingHandler calls) throws Exception {
        AuditedConnection connection = auditedConnection(audit, new RecordingHandler());
        AuditedCallableStatement callable = new AuditedCallableStatement(proxy(CallableStatement.class, calls), audit, connection);
        invokeInterfaceMethods(CallableStatement.class, callable, calls, auditedCallableMethods());
        assertThat(calls.called).contains("registerOutParameter", "getInt", "setString", "getObject");
    }

    private static Set<String> auditedStatementMethods() {
        return names("executeQuery", "executeUpdate", "execute", "addBatch", "executeLargeUpdate");
    }

    private static Set<String> auditedPreparedMethods() {
        return names("executeQuery", "executeUpdate", "execute");
    }

    private static Set<String> auditedCallableMethods() {
        return Collections.emptySet();
    }

    private static Set<String> names(String... values) {
        return new HashSet<>(Arrays.asList(values));
    }

    private static void invokeInterfaceMethods(Class<?> iface, Object wrapper, RecordingHandler calls,
                                               Set<String> excludedNames) throws Exception {
        for (Method method : iface.getMethods()) {
            if (shouldSkip(method, wrapper, excludedNames)) continue;
            invokeAndVerify(wrapper, calls, method);
        }
    }

    private static boolean shouldSkip(Method method, Object wrapper, Set<String> excludedNames) throws Exception {
        if (excludedNames.contains(method.getName()) || method.getName().equals("getConnection") || isAuditedSql(method)) {
            return true;
        }
        return wrapper.getClass().getMethod(method.getName(), method.getParameterTypes()).getDeclaringClass().isInterface();
    }

    private static void invokeAndVerify(Object wrapper, RecordingHandler calls, Method method) throws Exception {
        Object[] args = arguments(method.getParameterTypes());
        calls.lastMethod = null;
        Object result = invokeMethod(wrapper, method, args);
        assertThat(calls.lastMethod).as("forwarded method %s", method).isEqualTo(method);
        assertThat(Arrays.equals(calls.lastArgs == null ? new Object[0] : calls.lastArgs, args))
                .as("forwarded arguments %s", method).isTrue();
        assertResult(result, calls.lastResult, method);
    }

    private static Object[] arguments(Class<?>[] types) {
        Object[] args = new Object[types.length];
        fillArguments(types, args);
        return args;
    }

    private static void fillArguments(Class<?>[] types, Object[] args) {
        for (int i = 0; i < types.length; i++) args[i] = argument(types[i]);
    }

    private static Object invokeMethod(Object wrapper, Method method, Object[] args) throws Exception {
        try {
            return method.invoke(wrapper, args);
        } catch (InvocationTargetException e) {
            throw new AssertionError("Unexpected exception forwarding " + method, e.getCause());
        }
    }

    private static void assertResult(Object actual, Object expected, Method method) {
        if (actual != null && Proxy.isProxyClass(actual.getClass())) {
            assertThat(actual.getClass()).isEqualTo(expected.getClass());
        } else {
            assertThat(actual).as("forwarded result %s", method).isEqualTo(expected);
        }
    }

    private static boolean isAuditedSql(Method method) {
        Class<?>[] types = method.getParameterTypes();
        return Statement.class.isAssignableFrom(method.getDeclaringClass()) && types.length > 0
                && types[0] == String.class && auditedStatementMethods().contains(method.getName());
    }

    private static Object argument(Class<?> type) {
        if (type == String.class) return SQL;
        if (type == Class.class) return Object.class;
        if (type.isPrimitive()) return primitiveResult(type);
        return referenceResult(type);
    }

    private static Object referenceResult(Class<?> type) {
        if (type.isArray()) return java.lang.reflect.Array.newInstance(type.getComponentType(), 0);
        if (type.isInterface()) return proxy(type, new RecordingHandler());
        return null;
    }

    private static Object primitiveResult(Class<?> type) {
        if (type == boolean.class) return false;
        if (type == char.class) return '\0';
        return numericResult(type);
    }

    private static Object numericResult(Class<?> type) {
        if (type == byte.class) return (byte) 0;
        if (type == short.class) return (short) 0;
        if (type == int.class) return 0;
        return wideNumericResult(type);
    }

    private static Object wideNumericResult(Class<?> type) {
        if (type == long.class) return 0L;
        if (type == float.class) return 0F;
        if (type == double.class) return 0D;
        return null;
    }

    private static <T> T proxy(Class<T> iface, RecordingHandler handler) {
        return iface.cast(Proxy.newProxyInstance(iface.getClassLoader(), new Class<?>[]{iface}, handler));
    }

    private static final class RecordingHandler implements InvocationHandler {
        final Set<String> called = new HashSet<>();
        Method lastMethod;
        Object[] lastArgs;
        Object lastResult;

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) {
            called.add(method.getName());
            lastMethod = method;
            lastArgs = args == null ? new Object[0] : args.clone();
            lastResult = defaultResult(method.getReturnType());
            return lastResult;
        }

        private Object defaultResult(Class<?> type) {
            if (type == void.class) return null;
            if (type.isPrimitive()) return primitiveResult(type);
            if (type.isArray()) return java.lang.reflect.Array.newInstance(type.getComponentType(), 0);
            if (type.isInterface()) return Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, this);
            return null;
        }
    }
}
