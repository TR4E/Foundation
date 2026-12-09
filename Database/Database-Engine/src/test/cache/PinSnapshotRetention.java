package me.trae.foundation.database.engine.integration;

import me.trae.foundation.database.api.cache.LocalCachePolicy;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.engine.DatabaseEngine;
import me.trae.foundation.database.engine.integration.CacheFixture.Holder;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Item;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Node;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Properties;
import me.trae.foundation.database.engine.registry.PinSnapshotRegistry;

import java.lang.management.ManagementFactory;
import java.lang.ref.WeakReference;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

public final class PinSnapshotRetention {

    public static void main(final String[] arguments) throws Exception {
        final int size = Integer.parseInt(arguments[0]);
        final int workers = Integer.parseInt(arguments[1]);

        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open("snapshot-retention", CacheFixture.ALL);
            try (final DatabaseEngine engine = node.engine; final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
                final Holder holder = CacheFixture.open(environment, node, LocalCachePolicy.MANUAL, CacheFixture.LONG, CacheFixture.LONG);
                final PinSnapshotRegistry registry = CacheFixture.pins(holder);
                final Map<?, ?> reads = Map.class.cast(RoundSixData.field(PinSnapshotRegistry.class, registry, "readMap"));
                final Set<?> bulkReads = Set.class.cast(RoundSixData.field(PinSnapshotRegistry.class, registry, "bulkReadSet"));
                final Map<UUID, Item> entities = new HashMap<>();

                for (int index = 0; index < size; index++) {
                    final Item entity = CacheFixture.item("retention-%d".formatted(index));
                    entities.put(entity.getId(), entity);
                }
                CacheFixture.store(holder, Tier.POSTGRES).saveAll(entities);
                System.out.println("wave,group_size,workers,registry_keys_before_cleanup,registry_keys_after_cleanup,retained_heap_bytes");

                for (int wave = 1; wave <= 5; wave++) {
                    final List<Future<WeakReference<Item>>> work = IntStream.range(0, workers).mapToObj(_ -> executor.submit(() -> fetch(holder, registry, size))).toList();

                    for (final Future<WeakReference<Item>> future : work) {
                        future.get(25L, TimeUnit.SECONDS);
                    }
                    final int tracked;
                    synchronized (registry) {
                        tracked = reads.size();
                        assertTrue(tracked <= size);
                        assertTrue(bulkReads.isEmpty());
                    }
                    System.gc();
                    EngineIntegrationEnvironment.await(Duration.ofSeconds(20L), () -> {
                        synchronized (registry) {
                            return reads.isEmpty();
                        }
                    });
                    for (final Future<WeakReference<Item>> future : work) {
                        assertTrue(future.get().refersTo(null));
                    }
                    assertEquals(0L, CacheFixture.store(holder, Tier.LOCAL).size());
                    assertEquals(0L, CacheFixture.store(holder, Tier.REDIS).size());
                    assertEquals(size, CacheFixture.store(holder, Tier.POSTGRES).size());
                    assertEquals(0, RoundSixData.entries(holder, "keyLock", "lockMap"));
                    assertEquals(0, RoundSixData.entries(holder, "inFlight", "operationMap"));
                    System.out.printf("%d,%d,%d,%d,0,%d%n", wave, size, workers, tracked, ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed());
                }
            }
        }
    }

    private static WeakReference<Item> fetch(final Holder holder, final PinSnapshotRegistry registry, final int size) {
        final Set<Item> items = holder.findAllByProperty(Properties.GROUP, "group");
        assertEquals(size, items.size());
        final Item sample = items.iterator().next();
        assertTrue(registry.contains(sample));

        return new WeakReference<>(sample);
    }
}