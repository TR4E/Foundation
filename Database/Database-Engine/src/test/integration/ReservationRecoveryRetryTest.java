package me.trae.foundation.database.engine.integration;

import me.trae.foundation.database.api.Database;
import me.trae.foundation.database.api.coherence.CoherenceScope;
import me.trae.foundation.database.api.storage.DistributedStorageProvider;
import me.trae.foundation.database.api.storage.Storage;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.engine.holder.EntityHolder;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Item;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Node;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ConcurrentModificationException;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.*;

@Timeout(25)
final class ReservationRecoveryRetryTest {

    private static final Set<Tier> TIERS = Set.of(Tier.POSTGRES, Tier.REDIS);

    @Test
    void recurringStaleReservationStopsRetryingWithoutReplayingUserCallback() {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node first = environment.open("first", TIERS);
            final Node second = environment.open("second", TIERS);
            final UUID missing = UUID.randomUUID();
            final Storage<String, UUID> otherIndex = ReservationRecoveryConcurrencyTest.codeIndex(second, environment.namespace);
            final Storage<String, UUID> interceptedIndex = spy(ReservationRecoveryConcurrencyTest.codeIndex(first, environment.namespace));
            final AtomicInteger discarded = new AtomicInteger(0);
            final AtomicInteger callbacks = new AtomicInteger(0);
            final AtomicInteger failures = new AtomicInteger(0);

            doAnswer(invocation -> {
                final boolean removed = Boolean.TRUE.equals(invocation.callRealMethod());

                if (removed) {
                    discarded.incrementAndGet();

                    otherIndex.save("code:reserved", missing);
                }

                return removed;
            }).when(interceptedIndex).deleteIfEqual("code:reserved", missing);

            final EntityHolder<Item> holder = holder(first, environment.namespace, interceptedIndex);
            final Item original = original();

            EngineIntegrationEnvironment.save(holder, original);

            otherIndex.save("code:reserved", missing);

            holder.update(original, changed -> {
                assertEquals(1, callbacks.incrementAndGet());

                changed.setCode("reserved");
                changed.setCount(2);
            }, () -> fail("The conflicting update reported success"), error -> {
                assertInstanceOf(IllegalStateException.class, error);
                failures.incrementAndGet();
            });

            assertEquals(1, callbacks.get());
            assertEquals(1, failures.get());
            assertTrue(discarded.get() > 0 && discarded.get() <= 3, "Recovery exceeded the three indexed properties");
            assertEquals(original.getId(), otherIndex.get("code:original").orElseThrow());
            assertEquals("original", holder.findById(original.getId(), Tier.POSTGRES).orElseThrow().getCode());
            assertEquals(1, holder.findById(original.getId(), Tier.POSTGRES).orElseThrow().getCount());
            assertEquals("memory", holder.findById(original.getId(), Tier.REDIS).orElseThrow().getMemory());
        }
    }

    @Test
    void concurrentRevisionDuringRecoveryWinsAndApplicationCallbackRunsOnce() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment();
             final ExecutorService executor = Executors.newSingleThreadExecutor()) {
            final Node first = environment.open("first", TIERS);
            final Node second = environment.open("second", TIERS);
            final UUID missing = UUID.randomUUID();
            final Storage<String, UUID> otherIndex = ReservationRecoveryConcurrencyTest.codeIndex(second, environment.namespace);
            final Storage<String, UUID> interceptedIndex = spy(ReservationRecoveryConcurrencyTest.codeIndex(first, environment.namespace));
            final CountDownLatch repairing = new CountDownLatch(1);
            final CountDownLatch competingUpdate = new CountDownLatch(1);
            final AtomicInteger callbacks = new AtomicInteger(0);
            final AtomicReference<Throwable> failure = new AtomicReference<>();

            doAnswer(invocation -> {
                repairing.countDown();

                assertTrue(competingUpdate.await(7L, TimeUnit.SECONDS));

                return invocation.callRealMethod();
            }).when(interceptedIndex).deleteIfEqual("code:reserved", missing);

            final EntityHolder<Item> holder = holder(first, environment.namespace, interceptedIndex);
            final EntityHolder<Item> competitor = second.holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
            final Item target = original();

            EngineIntegrationEnvironment.save(holder, target);

            otherIndex.save("code:reserved", missing);

            final Future<?> pending = executor.submit(() -> holder.update(target, changed -> {
                assertEquals(1, callbacks.incrementAndGet());

                changed.setCode("reserved");
                changed.setCount(2);
            }, () -> fail("A prepared update overwrote a newer revision"), failure::set));

            try {
                assertTrue(repairing.await(7L, TimeUnit.SECONDS));

                EngineIntegrationEnvironment.update(competitor, target, changed -> {
                    changed.setCount(3);
                    changed.setMemory("newer-memory");
                });
            } finally {
                competingUpdate.countDown();
            }

            pending.get(10L, TimeUnit.SECONDS);

            assertEquals(1, callbacks.get());
            assertInstanceOf(ConcurrentModificationException.class, failure.get());
            assertEquals(3, holder.findById(target.getId(), Tier.POSTGRES).orElseThrow().getCount());
            assertEquals("newer-memory", holder.findById(target.getId(), Tier.REDIS).orElseThrow().getMemory());
            assertEquals(target.getId(), otherIndex.get("code:original").orElseThrow());
            assertTrue(otherIndex.get("code:reserved").isEmpty());
        }
    }

    private static Item original() {
        final Item target = new Item(UUID.randomUUID());

        target.setCode("original");
        target.setCount(1);
        target.setMemory("memory");

        return target;
    }

    private static EntityHolder<Item> holder(final Node node, final String namespace, final Storage<String, UUID> interceptedIndex) {
        final DistributedStorageProvider provider = DistributedStorageProvider.class.cast(node.engine.getStorageProvider(Tier.REDIS));
        final DistributedStorageProvider intercepted = mock(DistributedStorageProvider.class, delegatesTo(provider));

        doReturn(interceptedIndex).when(intercepted).create(eq("%s:index:code".formatted(namespace)), eq(TenantScope.SHARED));

        final Database database = mock(Database.class, delegatesTo(node.engine));

        doReturn(intercepted).when(database).getStorageProvider(Tier.REDIS);

        return new EntityHolder<>(database, Item.class, Properties.class, namespace, namespace, TIERS, TenantScope.SHARED, CoherenceScope.DISTRIBUTED) {};
    }
}