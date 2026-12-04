package me.trae.foundation.database.engine.integration;

import me.trae.foundation.database.api.coherence.CoherenceScope;
import me.trae.foundation.database.api.storage.Storage;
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
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(30)
final class ReservationRecoveryConcurrencyTest {

    private static final Set<Tier> TIERS = Set.of(Tier.REDIS, Tier.POSTGRES);

    @Test
    void oppositeOwnerRecoveriesFinishAndPreserveDataWithOneCallbackEach() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment();
             final ExecutorService executor = Executors.newFixedThreadPool(2)) {
            final Node first = environment.open("first", TIERS);
            final Node second = environment.open("second", TIERS);
            final ItemHolder left = first.holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
            final ItemHolder right = second.holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
            final Item firstItem = item("first");
            final Item secondItem = item("second");

            EngineIntegrationEnvironment.save(left, firstItem);
            EngineIntegrationEnvironment.save(right, secondItem);

            final Storage<String, UUID> index = codeIndex(first, environment.namespace);

            index.save("code:claimed-left", secondItem.getId());
            index.save("code:claimed-right", firstItem.getId());

            final CyclicBarrier mutations = new CyclicBarrier(2);
            final AtomicInteger leftCallbacks = new AtomicInteger(0);
            final AtomicInteger rightCallbacks = new AtomicInteger(0);

            final Future<?> firstUpdate = executor.submit(() -> changeCode(left, firstItem, "claimed-left", mutations, leftCallbacks));
            final Future<?> secondUpdate = executor.submit(() -> changeCode(right, secondItem, "claimed-right", mutations, rightCallbacks));

            firstUpdate.get(15L, TimeUnit.SECONDS);
            secondUpdate.get(15L, TimeUnit.SECONDS);

            assertEquals(1, leftCallbacks.get());
            assertEquals(1, rightCallbacks.get());
            assertEquals(firstItem.getId(), index.get("code:claimed-left").orElseThrow());
            assertEquals(secondItem.getId(), index.get("code:claimed-right").orElseThrow());
            assertTrue(index.get("code:first").isEmpty());
            assertTrue(index.get("code:second").isEmpty());
            assertPreserved(right, firstItem, "claimed-left");
            assertPreserved(left, secondItem, "claimed-right");
        }
    }

    @Test
    void simultaneousClaimsReplaceStaleOwnerWithExactlyOneLiveOwner() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment();
             final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final Node first = environment.open("first", TIERS);
            final Node second = environment.open("second", TIERS);
            final ItemHolder left = first.holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
            final ItemHolder right = second.holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
            final Storage<String, UUID> index = codeIndex(first, environment.namespace);
            final UUID missing = UUID.randomUUID();
            final CountDownLatch ready = new CountDownLatch(12);
            final CountDownLatch start = new CountDownLatch(1);
            final AtomicInteger successes = new AtomicInteger(0);

            index.save("code:contested", missing);

            final List<Future<Void>> requests = IntStream.range(0, 12).mapToObj(position -> executor.<Void>submit(() -> {
                final Item contender = item("contested");
                final ItemHolder holder = position % 2 == 0 ? left : right;

                ready.countDown();
                assertTrue(start.await(5L, TimeUnit.SECONDS));

                holder.save(contender, successes::incrementAndGet, error -> assertInstanceOf(IllegalStateException.class, error));

                return null;
            })).toList();

            try {
                assertTrue(ready.await(5L, TimeUnit.SECONDS));
            } finally {
                start.countDown();
            }

            for (final Future<?> request : requests) {
                request.get(15L, TimeUnit.SECONDS);
            }

            assertEquals(1, successes.get());

            final UUID winner = index.get("code:contested").orElseThrow();

            assertNotEquals(missing, winner);
            assertEquals(winner, right.findByProperty(Properties.CODE, "contested", Tier.POSTGRES).orElseThrow().getId());
            assertEquals(winner, left.findByProperty(Properties.CODE, "contested", Tier.REDIS).orElseThrow().getId());
        }
    }

    static Storage<String, UUID> codeIndex(final Node node, final String namespace) {
        return node.engine.getStorageProvider(Tier.REDIS).create("%s:index:code".formatted(namespace), TenantScope.SHARED);
    }

    private static Item item(final String code) {
        final Item item = new Item(UUID.randomUUID());

        item.setCode(code);
        item.setCount(17);
        item.setMemory("memory-%s".formatted(code));
        item.setGroup("group-%s".formatted(code));

        return item;
    }

    private static void changeCode(final ItemHolder holder, final Item item, final String code, final CyclicBarrier mutations, final AtomicInteger callbacks) {
        EngineIntegrationEnvironment.update(holder, item, candidate -> {
            assertEquals(1, callbacks.incrementAndGet(), "Application update callback repeated");

            try {
                mutations.await(5L, TimeUnit.SECONDS);
            } catch (final InterruptedException exception) {
                Thread.currentThread().interrupt();

                throw new AssertionError(exception);
            } catch (final Exception exception) {
                throw new AssertionError(exception);
            }

            candidate.setCode(code);
        });
    }

    private static void assertPreserved(final ItemHolder holder, final Item initial, final String code) {
        final Item durable = holder.findById(initial.getId(), Tier.POSTGRES).orElseThrow();
        final Item cached = holder.findById(initial.getId(), Tier.REDIS).orElseThrow();

        assertEquals(code, durable.getCode());
        assertEquals(code, cached.getCode());
        assertEquals(initial.getCount(), durable.getCount());
        assertEquals(initial.getCount(), cached.getCount());
        assertEquals(initial.getGroup(), durable.getGroup());
        assertEquals(initial.getGroup(), cached.getGroup());
        assertEquals(initial.getMemory(), cached.getMemory());
    }
}