package me.trae.foundation.database.engine.integration;

import io.lettuce.core.KillArgs;
import me.trae.foundation.database.api.cache.LocalCachePolicy;
import me.trae.foundation.database.api.coherence.CoherenceScope;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.engine.DatabaseEngine;
import me.trae.foundation.database.engine.integration.CacheFixture.Holder;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Item;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Node;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Properties;
import me.trae.foundation.database.redis.coherence.RedisCoherenceChannel;
import org.junit.jupiter.api.Test;

import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.when;

final class TargetedInterestTest {

    @Test
    void warmInterestIsReusedAndPrunedAfterRelease() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open("manual", CacheFixture.ALL);
            try (final DatabaseEngine engine = node.engine) {
                final Holder holder = CacheFixture.open(environment, node, LocalCachePolicy.MANUAL, CacheFixture.LONG, CacheFixture.LONG);
                final Item item = CacheFixture.item("manual");
                final String channel = "%s:coherence:0:%s".formatted(environment.namespace, item.getId());
                EngineIntegrationEnvironment.save(holder, item);
                EngineIntegrationEnvironment.update(holder, item, entity -> entity.setCount(55));
                assertFalse(CacheFixture.store(holder, Tier.LOCAL).contains(item.getId()));
                assertEquals(0L, TargetedRoutingTest.subscribers(node, channel));

                final long subscribes = commands(node, "subscribe");
                final long cpu = ProcessHandle.current().info().totalCpuDuration().orElseThrow().toNanos();
                final long heap = heapBytes();
                final long coldStart = System.nanoTime();
                final Item snapshot = holder.findById(item.getId(), Tier.REDIS).orElseThrow();
                final long cold = System.nanoTime() - coldStart;
                assertEquals(1L, commands(node, "subscribe") - subscribes);
                assertEquals(1L, TargetedRoutingTest.subscribers(node, channel));

                final long warmStart = System.nanoTime();
                for (int read = 0; read < 20; read++) {
                    assertEquals(55, holder.findById(item.getId(), Tier.REDIS).orElseThrow().getCount());
                }
                final long warm = System.nanoTime() - warmStart;
                assertEquals(1L, commands(node, "subscribe") - subscribes);
                assertFalse(CacheFixture.store(holder, Tier.LOCAL).contains(item.getId()));
                holder.expireLocal();
                assertTrue(CacheFixture.pins(holder).contains(snapshot));
                assertEquals(1L, TargetedRoutingTest.subscribers(node, channel));
                holder.pin(snapshot);
                holder.expireLocal();
                assertEquals(1L, TargetedRoutingTest.subscribers(node, channel));

                final UUID missing = UUID.randomUUID();
                assertTrue(holder.findById(missing).isEmpty());
                final String unused = "%s:coherence:0:%s".formatted(environment.namespace, missing);
                final long unsubscribes = commands(node, "unsubscribe");
                final long cleanupStart = System.nanoTime();
                holder.expireLocal();
                final long cleanup = System.nanoTime() - cleanupStart;
                assertEquals(0L, TargetedRoutingTest.subscribers(node, unused));
                assertEquals(1L, commands(node, "unsubscribe") - unsubscribes);
                System.out.printf("interest_ns,cold=%d,warm_mean=%d,prune=%d,jvm_cpu=%d,heap_before=%d,heap_after=%d%n", cold, warm / 20L, cleanup, ProcessHandle.current().info().totalCpuDuration().orElseThrow().toNanos() - cpu, heap, heapBytes());

                final UUID schedulerProbe = UUID.randomUUID();
                final String schedulerChannel = "%s:coherence:0:%s".formatted(environment.namespace, schedulerProbe);
                assertTrue(holder.findById(schedulerProbe).isEmpty());
                EngineIntegrationEnvironment.await(Duration.ofSeconds(12L), () -> TargetedRoutingTest.subscribers(node, schedulerChannel) == 0L);
                assertEquals(1L, TargetedRoutingTest.subscribers(node, channel));

                CacheFixture.scheduler(engine, "bufferedMutationScheduler").shutdown();
                holder.incrementBuffered(snapshot, Properties.COUNT, 1);
                assertTrue(holder.hasBufferedMutations());
                engine.close();
                assertFalse(holder.hasBufferedMutations());
                assertEquals(56, CacheFixture.value(node, environment.namespace, item.getId()));
                assertEquals(0L, TargetedRoutingTest.subscribers(node, channel));
                final Object coherence = RoundSixData.field(holder.getClass().getSuperclass(), holder, "coherenceChannel");
                assertTrue(Map.class.cast(RoundSixData.field(coherence.getClass(), coherence, "interestMap")).isEmpty());
            }
        }
    }

    @Test
    void namespaceTenantAndRedisDatabaseInterestsStayIsolated() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node first = environment.open("alpha", CacheFixture.ALL);
            final Node second = environment.open("beta", CacheFixture.ALL);
            final Node otherDatabase = environment.open("other-db", Set.of(Tier.REDIS), driver -> {
                when(driver.getSettings().getDatabase()).thenReturn(1);
                return driver;
            });
            try (final DatabaseEngine firstEngine = first.engine; final DatabaseEngine secondEngine = second.engine; final DatabaseEngine thirdEngine = otherDatabase.engine) {
                final Holder alpha = new Holder(first, environment.namespace, TenantScope.ISOLATED, CoherenceScope.DISTRIBUTED, LocalCachePolicy.MANUAL, CacheFixture.LONG, CacheFixture.LONG, CacheFixture.Fields.class);
                final Holder beta = new Holder(second, environment.namespace, TenantScope.ISOLATED, CoherenceScope.DISTRIBUTED, LocalCachePolicy.MANUAL, CacheFixture.LONG, CacheFixture.LONG, CacheFixture.Fields.class);
                firstEngine.registerHolder(alpha);
                secondEngine.registerHolder(beta);
                final Item item = CacheFixture.item("tenant");
                EngineIntegrationEnvironment.save(alpha, item);
                assertTrue(beta.findById(item.getId()).isEmpty());
                assertEquals(1L, TargetedRoutingTest.subscribers(first, "%s:coherence:0:%s".formatted(CacheFixture.redis(alpha).getNamespace(), alpha.findById(item.getId()).orElseThrow().getId())));
                assertEquals(1L, TargetedRoutingTest.subscribers(first, "%s:coherence:0:%s".formatted(CacheFixture.redis(beta).getNamespace(), item.getId())));

                final String probe = environment.namespace + "-probe";
                final AtomicInteger received = new AtomicInteger(0);
                final RedisCoherenceChannel remote = new RedisCoherenceChannel(otherDatabase.redis, probe, _ -> received.incrementAndGet(), _ -> fail("Unexpected delete"), _ -> fail("Unexpected bulk notification"));
                final RedisCoherenceChannel publisher = new RedisCoherenceChannel(first.redis, probe, _ -> fail("Unexpected self notification"), _ -> fail("Unexpected delete"), _ -> fail("Unexpected bulk notification"));
                try {
                    remote.retain(Set.of(item.getId()));
                    assertEquals(0L, TargetedRoutingTest.subscribers(first, "%s:coherence:0:%s".formatted(probe, item.getId())));
                    assertEquals(0L, TargetedRoutingTest.subscribers(first, "%s:coherence:1:%s".formatted(probe + "-other", item.getId())));
                    publisher.publish(item.getId(), false);
                    remote.publish(item.getId(), false);
                    assertEquals(1L, TargetedRoutingTest.subscribers(first, "%s:coherence:1:%s".formatted(probe, item.getId())));
                    assertEquals(0, received.get());
                } finally {
                    publisher.close();
                    remote.close();
                }
            }
        }
    }

    @Test
    void bulkInterestBatchesSubscriptionsAndUsesOneCheckout() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open("bulk", CacheFixture.ALL);
            try (final DatabaseEngine engine = node.engine) {
                final Holder holder = CacheFixture.open(environment, node, LocalCachePolicy.MANUAL, CacheFixture.LONG, CacheFixture.LONG);
                for (int index = 0; index < 12; index++) {
                    EngineIntegrationEnvironment.save(holder, CacheFixture.item("item-%d".formatted(index)));
                }
                final RoundSixPostgresRetryChecks.Borrows borrows = RoundSixPostgresRetryChecks.track(node);
                final long subscribes = commands(node, "subscribe");
                final long unsubscribes = commands(node, "unsubscribe");
                final long start = System.nanoTime();
                final Set<Item> items = holder.findAllByProperty(Properties.GROUP, "group");
                final long duration = System.nanoTime() - start;
                assertEquals(12, items.size());
                assertEquals(1, borrows.count());
                assertEquals(2L, commands(node, "subscribe") - subscribes);
                assertEquals(1L, commands(node, "unsubscribe") - unsubscribes);
                final String namespace = environment.namespace + ":coherence:0";
                assertEquals(0L, TargetedRoutingTest.subscribers(node, namespace));
                for (final Item item : items) {
                    assertTrue(CacheFixture.pins(holder).contains(item));
                    assertEquals(1L, TargetedRoutingTest.subscribers(node, "%s:%s".formatted(namespace, item.getId())));
                }
                assertEquals(0L, CacheFixture.store(holder, Tier.LOCAL).size());
                System.out.printf("bulk_interest_ns,entities=12,elapsed=%d,subscribe=2,unsubscribe=1,pg_checkouts=1%n", duration);

                final String client = node.redis.getCommands().clientList().lines()
                        .filter(line -> line.contains(" sub=12 "))
                        .findFirst()
                        .orElseThrow().split(" ")[0].substring(3);
                assertEquals(1L, node.redis.getCommands().clientKill(new KillArgs().id(Long.parseLong(client))));
                final Item snapshot = items.iterator().next();
                EngineIntegrationEnvironment.await(Duration.ofSeconds(8L), () -> TargetedRoutingTest.subscribers(node, "%s:%s".formatted(namespace, snapshot.getId())) == 1L);
                for (final Item item : items) {
                    assertEquals(1L, TargetedRoutingTest.subscribers(node, "%s:%s".formatted(namespace, item.getId())));
                }
                assertEquals(0L, TargetedRoutingTest.subscribers(node, namespace));
            }
        }
    }

    private static long commands(final Node node, final String command) {
        final String prefix = "cmdstat_%s:calls=".formatted(command);
        return node.redis.getCommands().info("commandstats").lines()
                .filter(line -> line.startsWith(prefix))
                .mapToLong(line -> Long.parseLong(line.substring(prefix.length(), line.indexOf(','))))
                .findFirst()
                .orElse(0L);
    }

    private static long heapBytes() {
        return ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
    }
}