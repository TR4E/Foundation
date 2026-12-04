package me.trae.foundation.database.engine.integration;

import me.trae.foundation.database.api.coherence.CoherenceScope;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Item;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.ItemHolder;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Node;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(40)
final class DistributedEngineTest {

    @Test
    void sharedTenantInvalidatesOtherEngineAndKeepsAllTiersConsistent() {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Set<Tier> tiers = Set.of(Tier.LOCAL, Tier.REDIS, Tier.POSTGRES);
            final ItemHolder first = environment.open("first", tiers).holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
            final ItemHolder second = environment.open("second", tiers).holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
            final Item item = new Item(UUID.randomUUID());

            item.setGroup("before");
            item.setCode("original");

            EngineIntegrationEnvironment.save(first, item);

            assertEquals("before", second.findById(item.getId()).orElseThrow().getGroup());

            EngineIntegrationEnvironment.update(first, item, updated -> updated.setGroup("after"));

            assertEquals("after", second.findById(item.getId()).orElseThrow().getGroup());
            assertTrue(second.findByProperty(Properties.GROUP, "before").isEmpty());
            assertEquals(item.getId(), second.findByProperty(Properties.GROUP, "after", Tier.REDIS).orElseThrow().getId());
            assertEquals("after", second.findById(item.getId(), Tier.POSTGRES).orElseThrow().getGroup());

            EngineIntegrationEnvironment.delete(first, item);

            assertTrue(second.findById(item.getId()).isEmpty());
            assertTrue(second.findByProperty(Properties.GROUP, "after").isEmpty());
        }
    }

    @Test
    void readsRefreshWhenWriterDoesNotPublishInvalidation() {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Set<Tier> tiers = Set.of(Tier.LOCAL, Tier.REDIS, Tier.POSTGRES);
            final ItemHolder writer = environment.open("tenant", tiers).holder(TenantScope.ISOLATED, CoherenceScope.STANDALONE);
            final ItemHolder reader = environment.open("tenant", tiers).holder(TenantScope.ISOLATED, CoherenceScope.DISTRIBUTED);
            final Item item = new Item(UUID.randomUUID());

            item.setGroup("before");
            item.setCode("code");

            EngineIntegrationEnvironment.save(writer, item);

            assertEquals("before", reader.findById(item.getId(), tiers).orElseThrow().getGroup());

            EngineIntegrationEnvironment.update(writer, item, updated -> updated.setGroup("after"));

            assertEquals("after", reader.findById(item.getId(), tiers).orElseThrow().getGroup());
            assertTrue(reader.findByProperty(Properties.GROUP, "before", Tier.LOCAL).isEmpty());
            assertEquals(item.getId(), reader.findByProperty(Properties.GROUP, "after").orElseThrow().getId());
        }
    }

    @Test
    void distributedTenantsCanReuseTheSameEntityAndUniqueValue() {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Set<Tier> tiers = Set.of(Tier.LOCAL, Tier.REDIS, Tier.POSTGRES);
            final ItemHolder first = environment.open("first", tiers).holder(TenantScope.ISOLATED, CoherenceScope.DISTRIBUTED);
            final ItemHolder second = environment.open("second", tiers).holder(TenantScope.ISOLATED, CoherenceScope.DISTRIBUTED);
            final Item item = new Item(UUID.randomUUID());

            item.setCode("same");
            item.setGroup("first");

            EngineIntegrationEnvironment.save(first, item);

            assertTrue(second.findById(item.getId()).isEmpty());

            item.setGroup("second");

            EngineIntegrationEnvironment.save(second, item);
            EngineIntegrationEnvironment.delete(first, item);

            assertTrue(first.findById(item.getId()).isEmpty());
            assertEquals("second", second.findByProperty(Properties.CODE, "same").orElseThrow().getGroup());
        }
    }

    @Test
    void concurrentEnginesDoNotLoseHotKeyIncrements() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment();
             final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final Set<Tier> tiers = Set.of(Tier.REDIS, Tier.POSTGRES);
            final List<ItemHolder> holders = List.of(
                    environment.open("first", tiers).holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED),
                    environment.open("second", tiers).holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED),
                    environment.open("third", tiers).holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED)
            );
            final Item item = new Item(UUID.randomUUID());
            final CountDownLatch start = new CountDownLatch(1);

            item.setCount(0);
            item.setCode("hot");

            EngineIntegrationEnvironment.save(holders.getFirst(), item);

            final List<Future<Integer>> futureList = IntStream.range(0, 48).mapToObj(index -> executor.submit(() -> {
                start.await();

                final ItemHolder holder = holders.get(index % holders.size());

                EngineIntegrationEnvironment.update(holder, item, updated -> updated.setCount(updated.getCount() + 1));

                return holder.findById(item.getId()).orElseThrow().getCount();
            })).toList();

            start.countDown();

            for (final Future<Integer> future : futureList) {
                assertTrue(future.get(15L, TimeUnit.SECONDS) > 0);
            }

            for (final ItemHolder holder : holders) {
                for (final Tier tier : tiers) {
                    assertEquals(48, holder.findById(item.getId(), tier).orElseThrow().getCount());
                }
            }
        }
    }

    @Test
    void rejectedPostgresUpdateReleasesNewUniqueReservation() {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Set<Tier> tiers = Set.of(Tier.REDIS, Tier.POSTGRES);
            final Node node = environment.open("tenant", tiers);
            final ItemHolder holder = node.holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
            final Item original = new Item(UUID.randomUUID());

            original.setCode("old");
            original.setCount(1);

            EngineIntegrationEnvironment.save(holder, original);

            node.postgres.getContext().execute("ALTER TABLE %s ADD CHECK (count >= 0)".formatted(environment.namespace));

            final AtomicReference<Throwable> failure = new AtomicReference<>();

            holder.update(original, item -> {
                item.setCode("available");
                item.setCount(-1);
            }, () -> fail("Constraint violation was accepted"), failure::set);

            assertNotNull(failure.get());
            assertEquals("old", holder.findById(original.getId(), Tier.POSTGRES).orElseThrow().getCode());

            final Item replacement = new Item(UUID.randomUUID());

            replacement.setCode("available");
            replacement.setCount(2);

            EngineIntegrationEnvironment.save(holder, replacement);

            assertEquals(replacement.getId(), holder.findByProperty(Properties.CODE, "available", Tier.REDIS).orElseThrow().getId());
        }
    }
}