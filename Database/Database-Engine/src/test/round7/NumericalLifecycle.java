package me.trae.foundation.database.engine.integration;

import me.trae.foundation.database.api.coherence.CoherenceScope;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.engine.DatabaseEngine;
import me.trae.foundation.database.engine.holder.EntityHolder;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Node;
import me.trae.foundation.database.engine.integration.NumericalFixture.Counter;
import me.trae.foundation.database.engine.integration.NumericalFixture.Counters;
import me.trae.foundation.database.engine.integration.NumericalFixture.Properties;
import me.trae.foundation.database.redis.storage.RedisStorageProvider;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static me.trae.foundation.database.engine.integration.NumericalFixture.*;
import static org.junit.jupiter.api.Assertions.*;

public final class NumericalLifecycle {

    public static void main(final String[] arguments) throws Exception {
        final int local = Integer.parseInt(arguments[0]);
        final int remote = Integer.parseInt(arguments[1]);

        if (local < 1 || local > 1000 || remote < 1 || remote > 100) {
            throw new IllegalArgumentException("Lifecycle limits exceeded");
        }

        System.out.println("cycles,checkpoint,heap_used,heap_committed,nonheap,platform_threads,active_schedulers,redis_clients,postgres_sessions,renewal_queue");
        unresolvedCloseCanBeRetriedAfterExplicitResolution();

        try (final EngineIntegrationEnvironment observers = new EngineIntegrationEnvironment()) {
            final Node observer = observers.open(TENANT, DISTRIBUTED);

            try {
                final long redisBaseline = redisClients(observer);
                final long pgBaseline = postgresSessions(observer);
                checkpoint(0, "baseline", observer, true);

                for (int cycle = 1; cycle <= local; cycle++) {
                    final DatabaseEngine engine = new DatabaseEngine(TENANT);
                    closeWithPending(engine, "r7_lifecycle", Set.of(Tier.LOCAL), CoherenceScope.STANDALONE);
                    if (cycle % 20 == 0) {
                        checkpoint(cycle, "local", observer, cycle % 50 == 0);
                    }
                }

                for (int cycle = 1; cycle <= remote; cycle++) {
                    try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
                        final Node node = environment.open(TENANT, DISTRIBUTED);
                        closeWithPending(node.engine, environment.namespace, DISTRIBUTED, CoherenceScope.DISTRIBUTED);
                    }

                    awaitResources(observer, redisBaseline, pgBaseline);
                    checkpoint(local + cycle, "distributed", observer, false);
                }

                awaitResources(observer, redisBaseline, pgBaseline);
                checkpoint(local + remote, "final", observer, true);
                churn(observer, observers.namespace);
            } finally {
                observer.engine.close();
            }
        }
    }

    private static void churn(final Node node, final String namespace) throws Exception {
        final Counters holder = new Counters(node, namespace, TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
        final Object lock = field(EntityHolder.class, "keyLock").get(holder);
        final Object inFlight = field(EntityHolder.class, "inFlight").get(holder);
        System.out.println("churn_header,cycle,entities,lock_entries,inflight_entries,pending_or_failed,renewal_queue");

        for (int cycle = 1; cycle <= 20; cycle++) {
            final List<Counter> items = new ArrayList<>();

            for (int index = 0; index < 8; index++) {
                final Counter item = item();
                item.setEncoded(100L + index);
                save(holder, item);
                holder.incrementBuffered(item, Properties.COUNT, 4);
                items.add(item);
            }

            holder.flushBufferedMutations();
            for (final Counter item : items) {
                assertEquals(14L, count(node, holder, item));
                complete((ok, error) -> holder.delete(item, ok, error));
                assertTrue(cached(holder, Tier.REDIS, item).isEmpty());
                assertTrue(holder.findByProperty(Properties.ENCODED, item.getEncoded(), Tier.REDIS).isEmpty());
            }

            final long entities = node.postgres.getContext().fetchSingle("select count(*) from {0}", table(holder)).get(0, Long.class);
            final int locks = Map.class.cast(field(lock.getClass(), "lockMap").get(lock)).size();
            final int inFlights = Map.class.cast(field(inFlight.getClass(), "operationMap").get(inFlight)).size();
            final int renewals = renewalQueue();

            assertEquals(0L, entities);
            assertEquals(0, locks);
            assertEquals(0, inFlights);
            assertEquals(0, renewals);
            assertFalse(holder.hasBufferedMutations());
            assertTrue(holder.findAllByProperty(Properties.COUNT, 14, Tier.REDIS).isEmpty());
            System.out.printf("churn,%d,%d,%d,%d,%b,%d%n", cycle, entities, locks, inFlights, holder.hasBufferedMutations(), renewals);
        }
    }

    private static void closeWithPending(final DatabaseEngine engine, final String namespace, final Set<Tier> tiers, final CoherenceScope coherence) throws Exception {
        final Counters holder = new Counters(engine, namespace, tiers, TenantScope.SHARED, coherence);

        try {
            final Counter item = item();
            save(holder, item);
            holder.incrementBuffered(item, Properties.COUNT, 4);
            engine.close();

            assertTrue(scheduler(engine).isTerminated());
            assertTrue(cacheScheduler(engine).isTerminated());
            assertFalse(holder.hasBufferedMutations());
            assertTrue(Map.class.cast(field(DatabaseEngine.class, "bufferedMutationMap").get(engine)).isEmpty());
            assertEquals(14, direct(holder, tiers.contains(Tier.REDIS) ? Tier.REDIS : Tier.LOCAL, item).getCount());
        } finally {
            engine.close();
        }
    }

    private static void unresolvedCloseCanBeRetriedAfterExplicitResolution() throws Exception {
        final DatabaseEngine engine = new DatabaseEngine(TENANT);
        final Counters holder = new Counters(engine, "r7_unresolved", Set.of(Tier.LOCAL), TenantScope.SHARED, CoherenceScope.STANDALONE);
        final Counter item = item();

        item.setCount(null);
        save(holder, item);
        holder.incrementBuffered(item, Properties.COUNT, 4);

        try {
            assertThrows(IllegalStateException.class, engine::close);
            assertTrue(scheduler(engine).isTerminated());
            assertTrue(cacheScheduler(engine).isTerminated());
            assertTrue(holder.getFailedBufferedMutations().containsKey(item.getId()));
            assertNull(direct(holder, Tier.LOCAL, item).getCount());

            complete((ok, error) -> holder.update(item, entity -> entity.setCount(10), ok, error));
            holder.resolveBufferedMutationFailure(item.getId(), false);
            engine.close();

            assertFalse(holder.hasBufferedMutations());
            assertEquals(14, direct(holder, Tier.LOCAL, item).getCount());
        } finally {
            engine.close();
        }
    }

    private static ScheduledExecutorService cacheScheduler(final DatabaseEngine engine) throws ReflectiveOperationException {
        return ScheduledExecutorService.class.cast(field(DatabaseEngine.class, "cacheExpirationScheduler").get(engine));
    }

    private static void checkpoint(final int cycles, final String status, final Node observer, final boolean gc) throws Exception {
        if (gc) {
            System.gc();
        }

        final long schedulers = Thread.getAllStackTraces().keySet().stream().filter(thread -> thread.getName().equals("database-buffer")).count();
        final java.lang.management.MemoryMXBean memory = ManagementFactory.getMemoryMXBean();
        System.out.printf("%d,%s,%d,%d,%d,%d,%d,%d,%d,%d%n", cycles, status, memory.getHeapMemoryUsage().getUsed(), memory.getHeapMemoryUsage().getCommitted(), memory.getNonHeapMemoryUsage().getUsed(), ManagementFactory.getThreadMXBean().getThreadCount(), schedulers, redisClients(observer), postgresSessions(observer), renewalQueue());
    }

    private static void awaitResources(final Node observer, final long redis, final long postgres) throws Exception {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8L);
        while (System.nanoTime() < deadline) {
            if (redisClients(observer) == redis && postgresSessions(observer) == postgres && renewalQueue() == 0) {
                return;
            }

            Thread.sleep(100L);
        }

        assertEquals(redis, redisClients(observer));
        assertEquals(postgres, postgresSessions(observer));
        assertEquals(0, renewalQueue());
    }

    private static long redisClients(final Node observer) {
        return observer.redis.getCommands().info("clients").lines().filter(line -> line.startsWith("connected_clients:")).mapToLong(line -> Long.parseLong(line.split(":")[1].trim())).findFirst().orElseThrow();
    }

    private static long postgresSessions(final Node observer) {
        return observer.postgres.getContext().fetchSingle("select count(*) from pg_stat_activity where datname = current_database() and backend_type = 'client backend'").get(0, Long.class);
    }

    private static int renewalQueue() throws ReflectiveOperationException {
        return ScheduledThreadPoolExecutor.class.cast(field(RedisStorageProvider.class, "RENEWER").get(null)).getQueue().size();
    }
}