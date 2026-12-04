package me.trae.foundation.database.redis;

import io.lettuce.core.ClientListArgs;
import me.trae.foundation.database.redis.driver.RedisDriver;
import me.trae.foundation.database.redis.storage.RedisStorageProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

@Timeout(25)
final class RedisResourceLifecycleTest {

    @Test
    void driverShutdownReleasesSubscriptionsAndCommandConnections() {
        try (final RedisDriver observer = RedisTestEnvironment.createDriver()) {
            observer.open();

            final String namespace = "test:%s".formatted(UUID.randomUUID());
            final String channel = "%s:coherence:0".formatted(namespace);
            final byte[] message = new byte[32];

            for (int attempt = 0; attempt < 5; attempt++) {
                final long clientId;

                try (final RedisDriver driver = RedisTestEnvironment.createDriver()) {
                    driver.open();

                    clientId = driver.getCommands().clientId();

                    final RedisStorageProvider provider = RedisStorageTest.createProvider(driver, "test");

                    provider.openChannel(namespace, _ -> {});

                    assertEquals(1L, observer.getCommands().publish(channel, message));
                }

                final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2L);

                while (observer.getCommands().publish(channel, message) != 0L && System.nanoTime() < deadline) {
                    LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10L));
                }

                assertEquals(0L, observer.getCommands().publish(channel, message));
                assertFalse(observer.getCommands().clientList(new ClientListArgs().ids(clientId)).contains("id=%d ".formatted(clientId)));
            }
        }
    }
}