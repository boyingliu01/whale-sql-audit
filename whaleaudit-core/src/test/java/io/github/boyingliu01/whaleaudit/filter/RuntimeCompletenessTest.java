package io.github.boyingliu01.whaleaudit.filter;

import org.junit.jupiter.api.Test;

import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;

import static org.assertj.core.api.Assertions.assertThat;

class RuntimeCompletenessTest {
    @Test
    void detectsMissingRuntimeMethodsAndAcceptsInheritedConcreteMethods() {
        assertThat(RuntimeCompleteness.missingMethods(Connection.class, Object.class))
                .anyMatch(method -> method.contains("prepareStatement"));
        assertThat(RuntimeCompleteness.missingMethods(Statement.class, AuditedCallableStatement.class))
                .noneMatch(method -> method.contains("executeUpdate(java.lang.String)"));
    }

    @Test
    void runtimeReportAgreesWithCompletenessForEveryJdbcInterface() {
        assertReportConsistent(Connection.class, AuditedConnection.class);
        assertReportConsistent(Statement.class, AuditedStatement.class);
        assertReportConsistent(PreparedStatement.class, AuditedPreparedStatement.class);
        assertReportConsistent(CallableStatement.class, AuditedCallableStatement.class);
    }

    private static void assertReportConsistent(Class<?> contract, Class<?> adapter) {
        assertThat(RuntimeCompleteness.isComplete(contract, adapter))
                .as(contract.getName()).isEqualTo(RuntimeCompleteness.missingMethods(contract, adapter).isEmpty());
    }
}
