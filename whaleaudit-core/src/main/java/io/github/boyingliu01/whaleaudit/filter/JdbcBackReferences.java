package io.github.boyingliu01.whaleaudit.filter;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.Statement;

/** Wraps JDBC objects whose standard back-reference would otherwise expose an unwrapped delegate. */
final class JdbcBackReferences {
    private JdbcBackReferences() {}

    static ResultSet resultSet(ResultSet target, Statement owner) {
        if (target == null) return null;
        return proxy(ResultSet.class, (wrapper, method, args) ->
                invokeResultSet(target, owner, wrapper, method, args));
    }

    private static Object invokeResultSet(ResultSet target, Statement owner, Object wrapper,
                                         Method method, Object[] args) throws Throwable {
        if (isNoArg(method, "getStatement")) return owner;
        Object wrapperResult = wrapperMethodResult(method, args, wrapper);
        return wrapperResult != NOT_HANDLED ? wrapperResult : invoke(target, method, args);
    }

    static DatabaseMetaData metadata(DatabaseMetaData target, Connection owner) {
        if (target == null) return null;
        return proxy(DatabaseMetaData.class, (wrapper, method, args) ->
                invokeMetadata(target, owner, wrapper, method, args));
    }

    private static Object invokeMetadata(DatabaseMetaData target, Connection owner, Object wrapper,
                                         Method method, Object[] args) throws Throwable {
        if (isNoArg(method, "getConnection")) return owner;
        Object wrapperResult = wrapperMethodResult(method, args, wrapper);
        if (wrapperResult != NOT_HANDLED) return wrapperResult;
        Object result = invoke(target, method, args);
        return method.getReturnType() == ResultSet.class
                ? resultSet((ResultSet) result, null) : result;
    }

    private static final Object NOT_HANDLED = new Object();

    private static Object wrapperMethodResult(Method method, Object[] args, Object wrapper) throws Throwable {
        if (!isWrapperMethod(method, args)) return NOT_HANDLED;
        Class<?> type = (Class<?>) args[0];
        if (type == null || !type.isInstance(wrapper)) return NOT_HANDLED;
        return method.getName().equals("isWrapperFor") ? Boolean.TRUE : type.cast(wrapper);
    }

    private static boolean isWrapperMethod(Method method, Object[] args) {
        String name = method.getName();
        return args != null && args.length == 1
                && (name.equals("unwrap") || name.equals("isWrapperFor"));
    }

    private static boolean isNoArg(Method method, String name) {
        return method.getName().equals(name) && method.getParameterTypes().length == 0;
    }

    private interface Invocation {
        Object call(Object wrapper, Method method, Object[] args) throws Throwable;
    }

    private static <T> T proxy(Class<T> api, Invocation invocation) {
        InvocationHandler handler = (wrapper, method, args) -> invocation.call(wrapper, method, args);
        return api.cast(Proxy.newProxyInstance(api.getClassLoader(), new Class<?>[]{api}, handler));
    }

    private static Object invoke(Object target, Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException error) {
            throw error.getCause();
        }
    }
}
