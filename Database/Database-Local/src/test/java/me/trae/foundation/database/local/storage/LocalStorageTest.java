package me.trae.foundation.database.local.storage;

import me.trae.foundation.database.api.storage.IndexStorage;
import me.trae.foundation.database.api.storage.Storage;
import me.trae.foundation.database.api.storage.StorageProvider;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(15)
final class LocalStorageTest {

    @Test
    void bulkOperationsHandleMissingAndRepeatedKeysAndPreserveSnapshot() {
        final LocalStorage<Integer, String> storage = new LocalStorage<>("bulk");

        storage.saveAll(Map.of(1, "first", 2, "second", 3, "third"));

        final Map<Integer, String> snapshot = storage.getAll();

        storage.save(2, "updated");
        storage.deleteAll(List.of(1, 1, 8));

        assertEquals(Map.of(1, "first", 2, "second", 3, "third"), snapshot);
        assertThrows(UnsupportedOperationException.class, snapshot::clear);
        assertEquals(Map.of(2, "updated", 3, "third"), storage.getAll(List.of(2, 2, 3, 8)));
        assertEquals(2L, storage.size());
        assertFalse(storage.contains(1));

        storage.delete(3);

        assertTrue(storage.get(3).isEmpty());
        assertEquals(1L, storage.size());
    }

    @Test
    void concurrentConditionalSavesHaveOneOwner() throws Exception {
        final LocalStorage<String, Integer> storage = new LocalStorage<>("reservation");
        final CountDownLatch start = new CountDownLatch(1);

        try (final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final List<Future<Boolean>> futureList = IntStream.range(0, 64)
                    .mapToObj(owner -> executor.submit(() -> {
                        start.await();

                        return storage.saveIfAbsentOrEqual("key", owner);
                    }))
                    .toList();

            start.countDown();

            final int owner = storageOwner(futureList);

            assertEquals(owner, storage.get("key").orElseThrow());
            assertTrue(storage.saveIfAbsentOrEqual("key", owner));
            assertFalse(storage.deleteIfEqual("key", -1));
            assertTrue(storage.deleteIfEqual("key", owner));
            assertEquals(0L, storage.size());
        }
    }

    @Test
    void groupMembersAreIdempotentAndSnapshotsAreIsolated() {
        final IndexStorage index = new LocalIndexStorage();
        final UUID first = UUID.randomUUID();
        final UUID second = UUID.randomUUID();

        index.add("team", first);
        index.add("team", first);
        index.add("team", second);

        final Set<UUID> snapshot = index.get("team");

        index.remove("team", first);
        index.remove("other", second);

        assertEquals(Set.of(first, second), snapshot);
        assertEquals(Set.of(second), index.get("team"));

        index.remove("team", second);

        assertTrue(index.get("team").isEmpty());
    }

    @Test
    void discoversProviderAndCreatesIndependentStores() {
        final StorageProvider provider = ServiceLoader.load(StorageProvider.class).stream()
                .map(ServiceLoader.Provider::get)
                .filter(candidate -> candidate.getTier() == Tier.LOCAL)
                .findFirst()
                .orElseThrow();

        final Storage<String, String> first = provider.create("items", TenantScope.SHARED);
        final Storage<String, String> second = provider.create("items", TenantScope.ISOLATED);

        first.save("key", "value");

        assertEquals("items", first.getNamespace());
        assertTrue(second.get("key").isEmpty());
        assertInstanceOf(LocalIndexStorage.class, provider.createIndex("items", TenantScope.SHARED));
    }

    private static int storageOwner(final List<Future<Boolean>> futureList) throws Exception {
        int owner = -1;

        for (int index = 0; index < futureList.size(); index++) {
            if (futureList.get(index).get()) {
                assertEquals(-1, owner);
                owner = index;
            }
        }

        assertTrue(owner >= 0);

        return owner;
    }
}