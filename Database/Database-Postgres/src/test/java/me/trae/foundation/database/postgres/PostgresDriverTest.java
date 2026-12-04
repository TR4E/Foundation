package me.trae.foundation.database.postgres;

import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.postgres.PostgresTestEnvironment.Item;
import me.trae.foundation.database.postgres.driver.PostgresDriver;
import me.trae.foundation.database.postgres.storage.PostgresStorage;
import org.jooq.DSLContext;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

@Timeout(20)
final class PostgresDriverTest {

    @Test
    void advisoryLockExcludesOtherSessionsAndReleasesOnFailure() {
        try (final PostgresDriver driver = PostgresTestEnvironment.createDriver(2);
             final PostgresDriver observer = PostgresTestEnvironment.createDriver(1)) {
            driver.open();
            observer.open();

            final String table = PostgresTestEnvironment.newTable();

            try {
                final PostgresStorage<Item> storage = PostgresTestEnvironment.createStorage(driver, table, TenantScope.ISOLATED, "tenant");
                final UUID id = UUID.randomUUID();
                final String key = "public:%s:tenant:%s".formatted(table, id);

                assertThrows(IllegalStateException.class, () -> storage.execute(id, () -> {
                    assertEquals(Boolean.FALSE, observer.getContext().fetchSingle("select pg_try_advisory_lock(hashtextextended(?, 0))", key).get(0, Boolean.class));

                    throw new IllegalStateException("operation failed");
                }));

                observer.getContext().connection(connection -> {
                    final DSLContext context = DSL.using(connection);

                    assertEquals(Boolean.TRUE, context.fetchSingle("select pg_try_advisory_lock(hashtextextended(?, 0))", key).get(0, Boolean.class));
                    assertEquals(Boolean.TRUE, context.fetchSingle("select pg_advisory_unlock(hashtextextended(?, 0))", key).get(0, Boolean.class));
                });
            } finally {
                driver.getContext().dropTableIfExists(DSL.name("public", table)).execute();
            }
        }
    }

    @Test
    void exhaustedPoolRecoversAndDriverCloseIsTerminal() {
        final PostgresDriver driver = PostgresTestEnvironment.createDriver(1);

        try (driver) {
            assertThrows(IllegalStateException.class, driver::getContext);

            driver.open();

            final DSLContext context = driver.getContext();

            driver.open();

            assertSame(context, driver.getContext());

            context.connection(_ -> assertThrows(DataAccessException.class, () -> context.fetchSingle("select 1")));

            assertEquals(1, context.fetchSingle("select 1").get(0, Integer.class));
        }

        driver.close();

        assertThrows(IllegalStateException.class, driver::getContext);
        assertThrows(IllegalStateException.class, driver::open);
    }

    @Test
    void poolReplacesTerminatedPostgresSession() {
        try (final PostgresDriver driver = PostgresTestEnvironment.createDriver(1);
             final PostgresDriver observer = PostgresTestEnvironment.createDriver(1)) {
            driver.open();
            observer.open();

            final DSLContext context = driver.getContext();
            final int pid = context.fetchSingle("select pg_backend_pid()").get(0, Integer.class);

            assertEquals(Boolean.TRUE, observer.getContext().fetchSingle("select pg_terminate_backend(?, 5000)", pid).get(0, Boolean.class));

            try {
                assertNotEquals(pid, context.fetchSingle("select pg_backend_pid()").get(0, Integer.class));
            } catch (final DataAccessException exception) {
                assertNotEquals(pid, context.fetchSingle("select pg_backend_pid()").get(0, Integer.class));
            }
        }
    }
}