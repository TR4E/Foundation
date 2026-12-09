package me.trae.foundation.database.engine.integration;

import me.trae.foundation.database.api.cache.LocalCachePolicy;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.api.storage.Storage;
import me.trae.foundation.database.engine.DatabaseEngine;
import me.trae.foundation.database.engine.integration.CacheFixture.Holder;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Item;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Node;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Properties;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

final class LocalCacheTest {

    @Test
    void automaticSlidesEvictsIndexesAndRepopulates() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open("automatic", Set.of(Tier.LOCAL, Tier.POSTGRES));
            try (final DatabaseEngine engine = node.engine) {
                final Duration ttl = Duration.ofSeconds(2L);
                final Holder holder = CacheFixture.open(environment, node, LocalCachePolicy.AUTOMATIC, ttl, CacheFixture.LONG);
                final Storage<UUID, Item> local = CacheFixture.store(holder, Tier.LOCAL);
                final Item item = CacheFixture.item("automatic");

                EngineIntegrationEnvironment.save(holder, item);
                assertTrue(local.contains(item.getId()));
                assertEquals(ttl, holder.getLocalCacheTTL());
                assertThrows(IllegalStateException.class, () -> holder.pin(item));
                final long admitted = System.nanoTime();
                Thread.sleep(1100L);
                holder.findById(item.getId(), Tier.LOCAL).orElseThrow().setCount(99);
                EngineIntegrationEnvironment.await(Duration.ofSeconds(3L), () -> System.nanoTime() - admitted >= ttl.toNanos());
                holder.expireLocal();
                assertEquals(10, local.get(item.getId()).orElseThrow().getCount());

                EngineIntegrationEnvironment.await(Duration.ofSeconds(4L), () -> {
                    holder.expireLocal();
                    return !local.contains(item.getId());
                });
                assertEquals(0, RoundSixData.localIndexKeys(holder, "uniqueIndexMap"));
                assertEquals(0, RoundSixData.localIndexKeys(holder, "groupIndexMap"));
                assertEquals(10, holder.findByProperty(Properties.CODE, item.getCode()).orElseThrow().getCount());
                assertTrue(local.contains(item.getId()));
                assertEquals(1L, CacheFixture.rows(node, environment.namespace, item.getId()));
            }
        }
    }

    @Test
    void manualAdmissionPinCopyAndUnpinAreLocal() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open("manual", Set.of(Tier.LOCAL, Tier.POSTGRES));
            try (final DatabaseEngine engine = node.engine) {
                final Holder holder = CacheFixture.open(environment, node, LocalCachePolicy.MANUAL, CacheFixture.SHORT, CacheFixture.LONG);
                final Storage<UUID, Item> local = CacheFixture.store(holder, Tier.LOCAL);
                final Item item = CacheFixture.item("manual");

                EngineIntegrationEnvironment.save(holder, item);
                final Item snapshot = holder.findById(item.getId()).orElseThrow();
                assertEquals(1, holder.findAllByProperty(Properties.GROUP, item.getGroup()).size());
                assertEquals(0L, local.size());
                assertEquals(0, RoundSixData.localIndexKeys(holder, "uniqueIndexMap"));
                assertEquals(0, RoundSixData.localIndexKeys(holder, "groupIndexMap"));

                final RoundSixPostgresRetryChecks.Borrows borrows = RoundSixPostgresRetryChecks.track(node);
                holder.pin(snapshot);
                holder.pin(snapshot);
                assertEquals(0, borrows.count());
                snapshot.setCount(99);
                Thread.sleep(CacheFixture.SHORT.toMillis() * 2L);
                holder.expireLocal();
                assertEquals(10, local.get(item.getId()).orElseThrow().getCount());
                assertTrue(holder.isPinnedById(item.getId()));
                assertEquals(1, RoundSixData.localIndexKeys(holder, "uniqueIndexMap"));

                try (final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
                    final CountDownLatch start = new CountDownLatch(1);
                    final Future<?> retrieval = executor.submit(() -> {
                        start.await();
                        holder.findById(item.getId()).orElseThrow();
                        return null;
                    });
                    start.countDown();
                    holder.unpin(item);
                    holder.unpin(item);
                    retrieval.get(10L, TimeUnit.SECONDS);
                }
                assertFalse(holder.isPinnedById(item.getId()));
                assertEquals(0L, local.size());
                assertEquals(0, RoundSixData.localIndexKeys(holder, "uniqueIndexMap"));
                assertEquals(0, RoundSixData.localIndexKeys(holder, "groupIndexMap"));
            }
        }
    }

    @Test
    void hybridUnpinRestartsTheFullExpirationWindow() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open("hybrid", Set.of(Tier.LOCAL, Tier.POSTGRES));
            try (final DatabaseEngine engine = node.engine) {
                final Holder holder = CacheFixture.open(environment, node, LocalCachePolicy.HYBRID, CacheFixture.SHORT, CacheFixture.LONG);
                final Storage<UUID, Item> local = CacheFixture.store(holder, Tier.LOCAL);
                final Item item = CacheFixture.item("hybrid");

                EngineIntegrationEnvironment.save(holder, item);
                holder.pin(holder.findById(item.getId()).orElseThrow());
                holder.pin(item);
                item.setCount(99);
                Thread.sleep(CacheFixture.SHORT.toMillis() * 2L);
                holder.expireLocal();
                assertEquals(10, local.get(item.getId()).orElseThrow().getCount());

                holder.unpin(item);
                holder.unpin(item);
                holder.expireLocal();
                assertTrue(local.contains(item.getId()));
                Thread.sleep(CacheFixture.SHORT.toMillis() + 10L);

                try (final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
                    final CountDownLatch start = new CountDownLatch(1);
                    final Future<?> expiration = executor.submit(() -> {
                        start.await();
                        holder.expireLocal();
                        return null;
                    });
                    start.countDown();
                    holder.pin(holder.findById(item.getId()).orElseThrow());
                    expiration.get(10L, TimeUnit.SECONDS);
                }
                assertTrue(holder.isPinnedById(item.getId()));
                assertEquals(10, local.get(item.getId()).orElseThrow().getCount());
                holder.unpin(item);
                EngineIntegrationEnvironment.await(Duration.ofSeconds(3L), () -> {
                    holder.expireLocal();
                    return !local.contains(item.getId());
                });
                assertEquals(10, holder.findById(item.getId()).orElseThrow().getCount());
                assertTrue(local.contains(item.getId()));
            }
        }
    }
}