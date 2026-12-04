package me.trae.foundation.database.postgres;

import me.trae.foundation.database.postgres.driver.PostgresDriver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(20)
final class PostgresResourceLifecycleTest {

    @Test
    void shuttingDownRepeatedPoolsReleasesTheirServerSessions() {
        try (final PostgresDriver observer = PostgresTestEnvironment.createDriver(1)) {
            observer.open();

            for (int attempt = 0; attempt < 5; attempt++) {
                final int pid;

                try (final PostgresDriver driver = PostgresTestEnvironment.createDriver(1)) {
                    driver.open();

                    pid = driver.getContext().fetchSingle("select pg_backend_pid()").get(0, Integer.class);

                    assertTrue(isConnected(observer, pid));
                }

                final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2L);

                while (System.nanoTime() < deadline && isConnected(observer, pid)) {
                    LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10L));
                }

                assertFalse(isConnected(observer, pid));
            }
        }
    }

    private static boolean isConnected(final PostgresDriver observer, final int pid) {
        return Boolean.TRUE.equals(observer.getContext().fetchSingle("select exists(select 1 from pg_stat_activity where pid = ?)", pid).get(0, Boolean.class));
    }
}