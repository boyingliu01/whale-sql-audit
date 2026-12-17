package io.github.boyingliu01.whaleaudit.filter;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.HashSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class JdbcDecoratorCompletenessTest {
    @Test
    void explicitDecoratorsDeclareEveryJdbcMethodBySignature() {
        assertDeclaredMethods(Connection.class, AuditedConnection.class);
        assertDeclaredMethods(Statement.class, AuditedStatement.class);
        assertDeclaredMethods(PreparedStatement.class, AuditedPreparedStatement.class);
        assertDeclaredMethods(CallableStatement.class, AuditedCallableStatement.class);
    }

    private static void assertDeclaredMethods(Class<?> contract, Class<?> adapter) {
        Set<MethodSignature> actual = declaredMethods(adapter);
        Set<MethodSignature> missing = missingMethods(contract, actual);
        assertThat(missing).as("%s must explicitly delegate every signature in %s", adapter, contract)
                .isEmpty();
    }

    private static Set<MethodSignature> declaredMethods(Class<?> adapter) {
        Set<MethodSignature> methods = new HashSet<>();
        for (Method method : adapter.getMethods()) addConcreteMethod(methods, method);
        return methods;
    }

    private static void addConcreteMethod(Set<MethodSignature> methods, Method method) {
        if (!method.getDeclaringClass().isInterface() && Modifier.isPublic(method.getModifiers())
                && !Modifier.isStatic(method.getModifiers())) methods.add(new MethodSignature(method));
    }

    private static Set<MethodSignature> missingMethods(Class<?> contract, Set<MethodSignature> actual) {
        Set<MethodSignature> missing = new HashSet<>();
        for (Method method : contract.getMethods()) addMissingMethod(missing, actual, method);
        return missing;
    }

    private static void addMissingMethod(Set<MethodSignature> missing, Set<MethodSignature> actual, Method method) {
        if (Modifier.isStatic(method.getModifiers())) return;
        MethodSignature signature = new MethodSignature(method);
        if (!isPostJava8Method(signature) && !actual.contains(signature)) missing.add(signature);
    }

    private static final Set<String> POST_JAVA_8_METHODS = new HashSet<>(java.util.Arrays.asList(
            "beginRequest", "endRequest", "setShardingKey", "setShardingKeyIfValid",
            "enquoteIdentifier", "enquoteLiteral", "enquoteNCharLiteral", "isSimpleIdentifier"));

    private static boolean isPostJava8Method(MethodSignature signature) {
        return POST_JAVA_8_METHODS.contains(signature.name);
    }

    private static final class MethodSignature {
        private final String name;
        private final Class<?>[] parameters;

        MethodSignature(Method method) {
            this.name = method.getName();
            this.parameters = method.getParameterTypes();
        }

        @Override
        public boolean equals(Object other) {
            if (!(other instanceof MethodSignature)) {
                return false;
            }
            MethodSignature that = (MethodSignature) other;
            return name.equals(that.name) && java.util.Arrays.equals(parameters, that.parameters);
        }

        @Override
        public String toString() {
            return name + java.util.Arrays.toString(parameters);
        }

        @Override
        public int hashCode() {
            return 31 * name.hashCode() + java.util.Arrays.hashCode(parameters);
        }
    }
}
