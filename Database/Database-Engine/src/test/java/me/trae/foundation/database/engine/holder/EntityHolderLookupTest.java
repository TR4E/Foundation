package me.trae.foundation.database.engine.holder;

import me.trae.foundation.database.api.Database;
import me.trae.foundation.database.api.coherence.CoherenceScope;
import me.trae.foundation.database.api.storage.PersistentStorage;
import me.trae.foundation.database.api.storage.StorageProvider;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.engine.registry.PropertyRegistryTest.Item;
import me.trae.foundation.database.engine.registry.PropertyRegistryTest.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.anyMap;
import static org.mockito.Mockito.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@Timeout(15)
final class EntityHolderLookupTest {

    @Test
    @SuppressWarnings("unchecked")
    void overlappingCacheMissesLoadOnceAndEachCallerGetsACopy() throws Exception {
        final Database database = mock(Database.class);
        final StorageProvider provider = mock(StorageProvider.class);
        final PersistentStorage<Item> storage = mock(PersistentStorage.class);
        final UUID id = UUID.randomUUID();
        final Item stored = new Item(id);
        final CountDownLatch reading = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicReference<Thread> followerThread = new AtomicReference<>();

        stored.setPayload(Map.of("bytes", new byte[]{1, 2}));

        when(database.getStorageProvider(Tier.POSTGRES)).thenReturn(provider);
        when(provider.createEntityStorage(eq(Item.class), eq("items"), anyMap(), eq(TenantScope.SHARED))).thenReturn(storage);
        when(storage.get(id)).thenAnswer(_ -> {
            reading.countDown();

            assertTrue(release.await(5L, TimeUnit.SECONDS));

            return Optional.of(stored);
        });

        final EntityHolder<Item> holder = new EntityHolder<>(database, Item.class, Properties.class, "items", "items", Set.of(Tier.POSTGRES), TenantScope.SHARED, CoherenceScope.STANDALONE) {};

        try (final ExecutorService executor = Executors.newFixedThreadPool(2)) {
            final Future<Item> leader = executor.submit(() -> holder.findById(id).orElseThrow());

            try {
                assertTrue(reading.await(5L, TimeUnit.SECONDS));

                final Future<Item> follower = executor.submit(() -> {
                    followerThread.set(Thread.currentThread());

                    return holder.findById(id).orElseThrow();
                });

                final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3L);

                while (System.nanoTime() < deadline && !isWaiting(followerThread.get())) {
                    Thread.yield();
                }

                assertTrue(isWaiting(followerThread.get()));

                release.countDown();

                final Item first = leader.get(5L, TimeUnit.SECONDS);
                final Item second = follower.get(5L, TimeUnit.SECONDS);

                byte[].class.cast(first.getPayload().get("bytes"))[0] = 9;

                assertEquals(id, second.getId());
                assertArrayEquals(new byte[]{1, 2}, byte[].class.cast(second.getPayload().get("bytes")));
                verify(storage, times(1)).get(id);

                assertEquals(id, holder.findById(id).orElseThrow().getId());
                verify(storage, times(2)).get(id);
            } finally {
                release.countDown();
            }
        }
    }

    private static boolean isWaiting(final Thread thread) {
        return thread != null && thread.getState() == Thread.State.TIMED_WAITING;
    }
}