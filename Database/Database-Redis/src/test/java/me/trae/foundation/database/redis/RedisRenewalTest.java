package me.trae.foundation.database.redis;

import me.trae.foundation.database.redis.driver.RedisDriver;
import me.trae.foundation.database.redis.storage.RedisStorageProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(35)
final class RedisRenewalTest {

    @Test
    void renewsLeaseWhileWorkIsStillRunningAndReleasesAfterCompletion() throws Exception {
        try (final RedisDriver driver = RedisTestEnvironment.createDriver();
             final RedisDriver observer = RedisTestEnvironment.createDriver();
             final ExecutorService executor = Executors.newSingleThreadExecutor()) {
            driver.open();
            observer.open();

            final RedisStorageProvider provider = RedisStorageTest.createProvider(driver, "test");
            final String namespace = "test:%s".formatted(UUID.randomUUID());
            final UUID id = UUID.randomUUID();
            final String key = "%s:lock:%s".formatted(namespace, id);
            final CountDownLatch entered = new CountDownLatch(1);
            final CountDownLatch release = new CountDownLatch(1);

            final Future<String> result = executor.submit(() -> provider.execute(namespace, id, () -> {
                entered.countDown();

                try {
                    assertTrue(release.await(30L, TimeUnit.SECONDS));
                } catch (final InterruptedException exception) {
                    Thread.currentThread().interrupt();

                    throw new AssertionError(exception);
                }

                return "finished";
            }));

            try {
                assertTrue(entered.await(5L, TimeUnit.SECONDS));
                assertTrue(observer.getCommands().pexpire(key, 28_000L));

                final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(25L);

                while (observer.getCommands().pttl(key) <= 28_000L && System.nanoTime() < deadline) {
                    LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(50L));
                }

                assertTrue(observer.getCommands().pttl(key) > 28_000L);
                assertFalse(result.isDone());
            } finally {
                release.countDown();
            }

            assertEquals("finished", result.get(5L, TimeUnit.SECONDS));
            assertEquals(-2L, observer.getCommands().pttl(key));
        }
    }
}