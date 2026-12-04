package me.trae.foundation.database.engine.integration;

import me.trae.foundation.database.api.coherence.CoherenceScope;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Item;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.ItemHolder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ConcurrentModificationException;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(20)
final class PostgresEngineConcurrencyTest {

    @Test
    void independentlyConnectedEnginesRejectOneConcurrentRevision() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment();
             final ExecutorService executor = Executors.newFixedThreadPool(2)) {
            final Set<Tier> tiers = Set.of(Tier.POSTGRES);
            final ItemHolder first = environment.open("first", tiers).holder(TenantScope.SHARED, CoherenceScope.STANDALONE);
            final ItemHolder second = environment.open("second", tiers).holder(TenantScope.SHARED, CoherenceScope.STANDALONE);
            final Item item = new Item(UUID.randomUUID());
            final CyclicBarrier snapshots = new CyclicBarrier(2);
            final AtomicInteger successes = new AtomicInteger(0);
            final AtomicReference<Throwable> failure = new AtomicReference<>();

            item.setCount(0);

            EngineIntegrationEnvironment.save(first, item);

            final Future<?> firstUpdate = executor.submit(() -> update(first, item, snapshots, successes, failure));
            final Future<?> secondUpdate = executor.submit(() -> update(second, item, snapshots, successes, failure));

            firstUpdate.get(8L, TimeUnit.SECONDS);
            secondUpdate.get(8L, TimeUnit.SECONDS);

            assertEquals(1, successes.get());
            assertInstanceOf(ConcurrentModificationException.class, failure.get());
            assertEquals(1, first.findById(item.getId()).orElseThrow().getCount());
            assertEquals(1, second.findById(item.getId()).orElseThrow().getCount());

            EngineIntegrationEnvironment.update(second, item, stored -> stored.setCount(stored.getCount() + 1));

            assertEquals(2, first.findById(item.getId()).orElseThrow().getCount());
        }
    }

    private static void update(final ItemHolder holder, final Item item, final CyclicBarrier snapshots, final AtomicInteger successes, final AtomicReference<Throwable> failure) {
        holder.update(item, stored -> {
            assertEquals(0, stored.getCount());

            try {
                snapshots.await(5L, TimeUnit.SECONDS);
            } catch (final InterruptedException exception) {
                Thread.currentThread().interrupt();

                throw new AssertionError(exception);
            } catch (final BrokenBarrierException | TimeoutException exception) {
                throw new AssertionError(exception);
            }

            stored.setCount(stored.getCount() + 1);
        }, successes::incrementAndGet, failure::set);
    }
}