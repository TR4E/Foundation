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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(30)
final class DistributedContentionTest {

    @Test
    void distinctEnginesReserveExactlyOneSharedUniqueOwner() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment();
             final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final Set<Tier> tiers = Set.of(Tier.REDIS, Tier.POSTGRES);
            final ItemHolder first = environment.open("first", tiers).holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
            final ItemHolder second = environment.open("second", tiers).holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
            final CountDownLatch start = new CountDownLatch(1);
            final AtomicInteger successes = new AtomicInteger(0);

            final List<Future<UUID>> futures = IntStream.range(0, 24).mapToObj(index -> executor.submit(() -> {
                final Item item = new Item(new UUID(0L, index));
                final ItemHolder holder = index % 2 == 0 ? first : second;

                item.setCode("contested");
                item.setGroup("candidate");

                assertTrue(start.await(5L, TimeUnit.SECONDS));

                holder.save(item, successes::incrementAndGet, error -> assertInstanceOf(IllegalStateException.class, error));

                return item.getId();
            })).toList();

            start.countDown();

            for (final Future<UUID> future : futures) {
                future.get(15L, TimeUnit.SECONDS);
            }

            assertEquals(1, successes.get());

            final UUID owner = first.findByProperty(Properties.CODE, "contested", Tier.POSTGRES).orElseThrow().getId();

            for (final Tier tier : tiers) {
                assertEquals(owner, second.findByProperty(Properties.CODE, "contested", tier).orElseThrow().getId());
                assertEquals(List.of(owner), second.findAllByProperty(Properties.GROUP, "candidate", tier).stream().map(Item::getId).toList());
            }
        }
    }

    @Test
    void losingLeaseDuringUserMutationDoesNotCommitTheUpdate() {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Set<Tier> tiers = Set.of(Tier.POSTGRES, Tier.REDIS);
            final Node writer = environment.open("tenant", tiers);
            final Node observer = environment.open("tenant", tiers);
            final ItemHolder holder = writer.holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
            final Item item = new Item(UUID.randomUUID());
            final AtomicReference<Throwable> failure = new AtomicReference<>();

            item.setCode("before");

            EngineIntegrationEnvironment.save(holder, item);

            final String lock = "%s:lock:%s".formatted(environment.namespace, item.getId());

            holder.update(item, changed -> {
                assertTrue(observer.redis.getCommands().pexpireat(lock, 1L));

                changed.setCode("after");
            }, () -> fail("Expired owner reported success"), failure::set);

            final IllegalStateException leaseLost = assertInstanceOf(IllegalStateException.class, failure.get());

            assertTrue(leaseLost.getMessage().contains("lease lost"));
            assertEquals("before", holder.findById(item.getId(), Tier.POSTGRES).orElseThrow().getCode());
            assertEquals("before", holder.findById(item.getId(), Tier.REDIS).orElseThrow().getCode());
            assertTrue(holder.findByProperty(Properties.CODE, "after", Tier.REDIS).isEmpty());
            assertNull(writer.redis.getLockContext());

            EngineIntegrationEnvironment.update(holder, item, changed -> changed.setCode("after"));

            assertEquals(item.getId(), holder.findByProperty(Properties.CODE, "after", Tier.REDIS).orElseThrow().getId());
        }
    }
}