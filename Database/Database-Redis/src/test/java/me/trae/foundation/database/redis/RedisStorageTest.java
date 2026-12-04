package me.trae.foundation.database.redis;

import me.trae.foundation.database.api.Database;
import me.trae.foundation.database.api.storage.IndexStorage;
import me.trae.foundation.database.api.storage.Storage;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.redis.driver.RedisDriver;
import me.trae.foundation.database.redis.storage.RedisStorage;
import me.trae.foundation.database.redis.storage.RedisStorageProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@Timeout(20)
final class RedisStorageTest {

    @Test
    void bulkAndConditionalOperationsPreserveDataAndKeyTypes() {
        try (final RedisDriver driver = RedisTestEnvironment.createDriver()) {
            driver.open();

            final Storage<Object, String> storage = new RedisStorage<>(driver, "test:%s".formatted(UUID.randomUUID()));

            try {
                storage.saveAll(Collections.emptyMap());
                storage.saveAll(Map.of(1, "integer", "1", "string", 2, "second"));

                assertEquals(Map.of(1, "integer", "1", "string"), storage.getAll(List.of(1, 1, "1", 8)));
                assertFalse(storage.saveIfAbsentOrEqual(1, "wrong"));
                assertTrue(storage.saveIfAbsentOrEqual(1, "integer"));
                assertFalse(storage.deleteIfEqual(1, "wrong"));
                assertTrue(storage.deleteIfEqual(1, "integer"));

                storage.deleteAll(List.of("1", "1", 8));

                assertFalse(storage.contains("1"));
                assertEquals(1L, storage.size());
                assertEquals("second", storage.get(2).orElseThrow());
            } finally {
                driver.getCommands().del(storage.getNamespace());
            }
        }
    }

    @Test
    void isolatedTenantsUseSeparateNamespacesAndSharedTenantsSeeSameData() {
        try (final RedisDriver driver = RedisTestEnvironment.createDriver()) {
            driver.open();

            final RedisStorageProvider first = createProvider(driver, "first");
            final RedisStorageProvider second = createProvider(driver, "second");
            final String namespace = "test:%s".formatted(UUID.randomUUID());

            final Storage<String, String> isolated = first.create(namespace, TenantScope.ISOLATED);
            final Storage<String, String> shared = first.create(namespace, TenantScope.SHARED);

            try {
                isolated.save("key", "private");
                shared.save("key", "public");

                assertTrue(second.<String, String>create(namespace, TenantScope.ISOLATED).get("key").isEmpty());
                assertEquals("private", isolated.get("key").orElseThrow());
                assertEquals("public", second.<String, String>create(namespace, TenantScope.SHARED).get("key").orElseThrow());
                assertThrows(IllegalArgumentException.class, () -> second.create("tenant:reserved", TenantScope.SHARED));
                assertThrows(IllegalStateException.class, () -> first.initialize(mock(Database.class), driver));
            } finally {
                driver.getCommands().del(isolated.getNamespace(), shared.getNamespace());
            }
        }
    }

    @Test
    void pubSubDeliversToOtherSubscribersAndGroupIndexTracksMembership() throws Exception {
        try (final RedisDriver driver = RedisTestEnvironment.createDriver()) {
            driver.open();

            final RedisStorageProvider provider = createProvider(driver, "test");
            final String namespace = "test:%s".formatted(UUID.randomUUID());
            final UUID id = UUID.randomUUID();
            final UUID second = UUID.randomUUID();
            final CountDownLatch delivered = new CountDownLatch(1);
            final AtomicReference<UUID> received = new AtomicReference<>();
            final CountDownLatch acknowledged = new CountDownLatch(1);
            final CopyOnWriteArrayList<UUID> localMessageList = new CopyOnWriteArrayList<>();
            final Consumer<UUID> publish = provider.openChannel(namespace, message -> {
                localMessageList.add(message);

                if (second.equals(message)) {
                    acknowledged.countDown();
                }
            });

            final Consumer<UUID> reply = provider.openChannel(namespace, message -> {
                received.set(message);
                delivered.countDown();
            });

            final IndexStorage index = provider.createIndex(namespace, TenantScope.SHARED);

            try {
                provider.execute(namespace, id, () -> {
                    index.add("team", id);
                    index.add("team", id);
                    index.add("team", second);
                    publish.accept(id);

                    return null;
                });

                assertTrue(delivered.await(5L, TimeUnit.SECONDS));
                assertEquals(id, received.get());
                reply.accept(second);

                assertTrue(acknowledged.await(5L, TimeUnit.SECONDS));
                assertEquals(List.of(second), localMessageList);
                assertEquals(Set.of(id, second), index.get("team"));

                index.remove("team", id);

                assertEquals(Set.of(second), index.get("team"));
            } finally {
                index.remove("team", id);
                index.remove("team", second);
            }
        }
    }

    static RedisStorageProvider createProvider(final RedisDriver driver, final String tenant) {
        final Database database = mock(Database.class);

        when(database.getTenant()).thenReturn(tenant);

        final RedisStorageProvider provider = new RedisStorageProvider();

        provider.initialize(database, driver);

        return provider;
    }
}