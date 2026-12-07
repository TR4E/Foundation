package me.trae.foundation.database.engine.integration;

import me.trae.foundation.database.api.coherence.CoherenceScope;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.engine.DatabaseEngine;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Item;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.ItemHolder;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Node;
import me.trae.foundation.database.redis.storage.RedisStorageProvider;

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryUsage;
import java.time.Instant;
import java.util.Set;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

public final class RoundSixLifecycle {

    private static final Set<Tier> TIERS = Set.of(Tier.LOCAL, Tier.REDIS, Tier.POSTGRES);

    public static void main(final String[] arguments) throws Exception {
        final int cycles = Integer.parseInt(arguments[0]);

        assertTrue(cycles > 0 && cycles <= 3_000);

        System.out.println("timestamp,cycle,checkpoint,redis_clients,postgres_sessions,renewal_queue,heap_used,heap_committed,nonheap,platform_threads");

        try (final EngineIntegrationEnvironment observerEnvironment = new EngineIntegrationEnvironment()) {
            final Node observer = observerEnvironment.open("observer", TIERS);
            try (final DatabaseEngine observerEngine = observer.engine) {
                final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8L);

                while (RunDatabaseBenchmark.pool(observer).getTotalConnections() < 4 && System.nanoTime() < deadline) {
                    Thread.sleep(100L);
                }

                assertEquals(4, RunDatabaseBenchmark.pool(observer).getTotalConnections());

                final int redis = clients(observer);
                final int postgres = sessions(observer);
                final Set<String> subscriptionBaseline = Set.copyOf(observer.redis.getCommands().pubsubChannels());
                final long schedulerBaseline = schedulerThreads("database-buffer");
                final long cacheSchedulerBaseline = schedulerThreads("database-cache");
                final ScheduledThreadPoolExecutor renewal = ScheduledThreadPoolExecutor.class.cast(RoundSixData.field(RedisStorageProvider.class, null, "RENEWER"));

                System.gc();

                checkpoint(0, "initial-gc", observer, renewal);

                for (int cycle = 1; cycle <= cycles; cycle++) {
                    try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
                        final Node node = environment.open("lifecycle", TIERS);
                        try (final DatabaseEngine engine = node.engine) {
                            final ItemHolder holder = node.holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
                            final Item item = RunDatabaseBenchmark.item(0);

                            EngineIntegrationEnvironment.save(holder, item);
                            EngineIntegrationEnvironment.update(holder, item, value -> value.setCount(1));
                            EngineIntegrationEnvironment.delete(holder, item);

                            assertEquals(0, RoundSixData.entries(holder, "keyLock", "lockMap"));
                            assertEquals(0, RoundSixData.entries(holder, "inFlight", "operationMap"));
                            assertEquals(0, RoundSixData.localIndexKeys(holder, "uniqueIndexMap"));
                            assertEquals(0, RoundSixData.localIndexKeys(holder, "groupIndexMap"));

                            for (final Tier tier : TIERS) {
                                assertEquals(0L, RoundSixData.store(holder, tier).size());
                            }
                        }
                    }

                    final long drained = System.nanoTime() + TimeUnit.SECONDS.toNanos(6L);

                    while ((clients(observer) != redis || sessions(observer) != postgres) && System.nanoTime() < drained) {
                        Thread.sleep(100L);
                    }

                    checkpoint(cycle, "closed", observer, renewal);

                    assertEquals(redis, clients(observer));
                    assertEquals(postgres, sessions(observer));
                    assertEquals(subscriptionBaseline, Set.copyOf(observer.redis.getCommands().pubsubChannels()), "Closed fixture retained a Redis subscription");
                    assertTrue(renewal.getQueue().isEmpty(), "Completed lease renewal remained queued");
                    assertEquals(schedulerBaseline, schedulerThreads("database-buffer"), "Closed fixture retained a buffered mutation scheduler");
                    assertEquals(cacheSchedulerBaseline, schedulerThreads("database-cache"), "Closed fixture retained a cache expiration scheduler");
                }

                System.gc();

                checkpoint(cycles, "final-gc", observer, renewal);
                System.err.printf("Buffered mutation schedulers: baseline=%d final=%d%n", schedulerBaseline, schedulerThreads("database-buffer"));
                System.err.printf("Cache expiration schedulers: baseline=%d final=%d%n", cacheSchedulerBaseline, schedulerThreads("database-cache"));
            }
        }
    }

    private static long schedulerThreads(final String name) {
        return Thread.getAllStackTraces().keySet().stream().filter(thread -> thread.getName().equals(name)).count();
    }

    private static void checkpoint(final int cycle, final String kind, final Node observer, final ScheduledThreadPoolExecutor renewal) {
        final java.lang.management.MemoryMXBean memory = ManagementFactory.getMemoryMXBean();
        final MemoryUsage heap = memory.getHeapMemoryUsage();

        System.out.printf("%s,%d,%s,%d,%d,%d,%d,%d,%d,%d%n", Instant.now(), cycle, kind, clients(observer), sessions(observer), renewal.getQueue().size(), heap.getUsed(), heap.getCommitted(), memory.getNonHeapMemoryUsage().getUsed(), ManagementFactory.getThreadMXBean().getThreadCount());
    }

    private static int clients(final Node observer) {
        return observer.redis.getCommands().info("clients").lines().filter(line -> line.startsWith("connected_clients:")).mapToInt(line -> Integer.parseInt(line.substring("connected_clients:".length()))).findFirst().orElseThrow();
    }

    private static int sessions(final Node observer) {
        return observer.postgres.getContext().fetchSingle("select count(*) from pg_stat_activity where usename = current_user and datname = current_database()").get(0, Integer.class);
    }
}