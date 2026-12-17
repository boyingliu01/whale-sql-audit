package io.github.boyingliu01.whaleaudit.demo;

import com.zaxxer.hikari.HikariDataSource;
import io.github.boyingliu01.whaleaudit.pool.HikariAuditDataSource;

import java.util.Properties;

/** Explicit HikariCP integration example. */
public final class HikariWrapperDemo {
    private HikariWrapperDemo() {
    }

    /**
     * Wrap an application-owned pool and use the returned DataSource for JDBC calls.
     * Close the audit wrapper first and the pool separately at application shutdown.
     * Closing the wrapper stops auditing only; it does not close the pool.
     */
    public static HikariAuditDataSource wrap(HikariDataSource pool, Properties auditProperties) {
        return HikariAuditDataSource.wrap(pool, auditProperties);
    }
}
