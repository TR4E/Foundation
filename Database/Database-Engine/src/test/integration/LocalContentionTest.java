package me.trae.foundation.database.engine.integration;

import me.trae.foundation.database.api.coherence.CoherenceScope;
import me.trae.foundation.database.api.entity.Entity;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Item;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.ItemHolder;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(20)
final class LocalContentionTest {

    @Test
    void concurrentSavesByDistinctIdsReserveOneUniqueOwner() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment();
             final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final ItemHolder holder = environment.open("tenant", Set.of(Tier.LOCAL)).holder(TenantScope.SHARED, CoherenceScope.STANDALONE);
            final CountDownLatch start = new CountDownLatch(1);
            final AtomicInteger saves = new AtomicInteger(0);

            final List<Future<UUID>> futureList = IntStream.range(0, 64).mapToObj(index -> executor.submit(() -> {
                final Item item = new Item(new UUID(0L, index));

                item.setCode("contested");
                item.setGroup("candidates");

                start.await();

                holder.save(item, saves::incrementAndGet, error -> assertInstanceOf(IllegalStateException.class, error));

                return item.getId();
            })).toList();

            start.countDown();

            final List<UUID> idList = new ArrayList<>();

            for (final Future<UUID> future : futureList) {
                idList.add(future.get(5L, TimeUnit.SECONDS));
            }

            final UUID indexed = holder.findByProperty(Properties.CODE, "contested").orElseThrow().getId();

            for (final UUID id : idList) {
                assertEquals(id.equals(indexed), holder.findById(id).isPresent());
            }

            assertEquals(1, saves.get());
            assertEquals(List.of(indexed), holder.findAllByProperty(Properties.GROUP, "candidates").stream().map(Entity::getId).toList());
        }
    }

    @Test
    void sameKeyConcurrentUpdatesDoNotLoseIncrements() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment();
             final ExecutorService executor = Executors.newFixedThreadPool(8)) {
            final ItemHolder holder = environment.open("tenant", Set.of(Tier.LOCAL)).holder(TenantScope.ISOLATED, CoherenceScope.STANDALONE);
            final Item item = new Item(UUID.randomUUID());
            final CountDownLatch start = new CountDownLatch(1);

            item.setCount(0);

            EngineIntegrationEnvironment.save(holder, item);

            final List<Future<Void>> futureList = IntStream.range(0, 8).mapToObj(_ -> executor.<Void>submit(() -> {
                start.await();

                for (int operation = 0; operation < 100; operation++) {
                    EngineIntegrationEnvironment.update(holder, item, entry -> entry.setCount(entry.getCount() + 1));
                }

                return null;
            })).toList();

            start.countDown();

            for (final Future<Void> future : futureList) {
                future.get(5L, TimeUnit.SECONDS);
            }

            assertEquals(800, holder.findById(item.getId()).orElseThrow().getCount());
        }
    }
}