package me.trae.foundation.database.redis;

import me.trae.foundation.database.api.storage.Storage;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.concurrency.DistributedLock;
import me.trae.foundation.database.redis.driver.RedisDriver;
import me.trae.foundation.database.redis.lock.RedisLockBackend;
import me.trae.foundation.database.redis.storage.RedisStorageProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(20)
final class RedisLeaseTest {

    @Test
    void leaseRenewalAndReleaseRequireTheCurrentOwner() {
        try (final RedisDriver driver = RedisTestEnvironment.createDriver();
             final RedisDriver otherDriver = RedisTestEnvironment.createDriver()) {
            driver.open();
            otherDriver.open();

            final RedisLockBackend backend = new RedisLockBackend(driver);
            final DistributedLock first = new DistributedLock(backend);
            final DistributedLock second = new DistributedLock(new RedisLockBackend(otherDriver));
            final String key = "test:lock:%s".formatted(UUID.randomUUID());

            try (final DistributedLock.Lease old = first.tryAcquire(key, 5_000L).orElseThrow()) {
                assertTrue(second.tryAcquire(key, 5_000L).isEmpty());
                assertTrue(old.renew(30_000L));
                assertTrue(driver.getCommands().pttl(key) > 5_000L);

                driver.getCommands().pexpireat(key, 1L);

                try (final DistributedLock.Lease current = second.tryAcquire(key, 30_000L).orElseThrow()) {
                    assertNotEquals(old.getToken(), current.getToken());
                    assertFalse(old.renew(30_000L));
                    assertFalse(backend.release(key, old.getToken()));
                    assertTrue(current.renew(30_000L));
                }

                assertEquals(-2L, driver.getCommands().pttl(key));
            } finally {
                driver.getCommands().del(key);
            }
        }
    }

    @Test
    void expiredLeaseRejectsGuardedWritesAndClearsThreadContext() {
        try (final RedisDriver driver = RedisTestEnvironment.createDriver()) {
            driver.open();

            final RedisStorageProvider provider = RedisStorageTest.createProvider(driver, "test");
            final String namespace = "test:%s".formatted(UUID.randomUUID());
            final UUID id = UUID.randomUUID();
            final String lockKey = "%s:lock:%s".formatted(namespace, id);
            final Storage<String, String> storage = provider.create(namespace, TenantScope.SHARED);

            try {
                assertThrows(IllegalStateException.class, provider::verifyLease);
                assertThrows(IllegalStateException.class, () -> provider.execute(namespace, id, () -> {
                    storage.save("key", "committed");

                    assertTrue(driver.getCommands().pexpireat(lockKey, 1L));

                    final RuntimeException failure = assertThrows(RuntimeException.class, () -> storage.save("key", "stale owner"));
                    assertTrue(failure.getMessage().contains("Distributed lock lease lost"));

                    return null;
                }));

                assertNull(driver.getLockContext());
                assertEquals("committed", storage.get("key").orElseThrow());
                assertEquals("available", provider.execute(namespace, id, () -> "available"));
            } finally {
                storage.delete("key");
            }
        }
    }

    @Test
    void driverOpenAndCloseAreIdempotentAndCloseIsTerminal() {
        final RedisDriver driver = RedisTestEnvironment.createDriver();

        try (driver) {
            assertThrows(IllegalStateException.class, driver::getCommands);
            assertThrows(IllegalStateException.class, driver::openPubSub);

            driver.open();

            final Object commands = driver.getCommands();

            driver.open();

            assertSame(commands, driver.getCommands());
            assertEquals("PONG", driver.getCommands().ping());
        }

        driver.close();

        assertThrows(IllegalStateException.class, driver::getCommands);
        assertThrows(IllegalStateException.class, driver::open);
    }
}