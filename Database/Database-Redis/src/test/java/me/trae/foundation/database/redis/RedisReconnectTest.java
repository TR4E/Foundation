package me.trae.foundation.database.redis;

import io.lettuce.core.KillArgs;
import me.trae.foundation.database.api.storage.Storage;
import me.trae.foundation.database.redis.driver.RedisDriver;
import me.trae.foundation.database.redis.storage.RedisStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTimeout;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(20)
final class RedisReconnectTest {

    @Test
    void reconnectsAfterServerClosesClientAndPreservesStoredData() {
        try (final RedisDriver driver = RedisTestEnvironment.createDriver();
             final RedisDriver observer = RedisTestEnvironment.createDriver()) {
            driver.open();
            observer.open();

            final String namespace = "test:%s".formatted(UUID.randomUUID());
            final Storage<String, String> storage = new RedisStorage<>(driver, namespace);
            final long clientId = driver.getCommands().clientId();

            try {
                assertTrue(storage.saveIfAbsentOrEqual("owner", "first"));
                assertEquals(1L, observer.getCommands().clientKill(new KillArgs().id(clientId)));

                assertTimeout(Duration.ofSeconds(8L), () -> {
                    assertNotEquals(clientId, driver.getCommands().clientId());
                    assertEquals("first", storage.get("owner").orElseThrow());
                    assertFalse(storage.saveIfAbsentOrEqual("owner", "other"));
                    assertTrue(storage.deleteIfEqual("owner", "first"));
                });
            } finally {
                observer.getCommands().del(namespace);
            }
        }
    }
}