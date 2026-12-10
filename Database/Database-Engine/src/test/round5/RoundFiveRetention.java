package me.trae.foundation.database.engine.integration;

import com.sun.management.ThreadMXBean;
import com.zaxxer.hikari.HikariPoolMXBean;
import me.trae.foundation.database.api.coherence.CoherenceScope;
import me.trae.foundation.database.api.storage.Storage;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.engine.holder.EntityHolder;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Item;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.ItemHolder;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Node;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Properties;
import me.trae.foundation.database.redis.storage.RedisStorageProvider;

import java.io.PrintWriter;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

public final class RoundFiveRetention {

    private static final int DATASET_SIZE = 2_000;
    private static final int WORKERS = 10;
    private static final int SECONDS = 180;
    private static final int CALLS_PER_WORKER = 9_000;
    private static final int CYCLE_SIZE = 100;
    private static final int CYCLES = 20;
    private static final int LIFECYCLES = 10;

    private static final ThreadMXBean ALLOCATION = ManagementFactory.getPlatformMXBean(ThreadMXBean.class);

    public static void main(final String[] arguments) throws Exception {
        final Path evidence = Path.of(arguments[0]);
        final boolean shortened = arguments.length == 2 && arguments[1].equals("short");
        final int size = shortened ? 8 : DATASET_SIZE;

        try (final PrintWriter output = new PrintWriter(Files.newBufferedWriter(evidence.resolve("memory-retention.csv"), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE), true);
             final PrintWriter lifecycle = new PrintWriter(Files.newBufferedWriter(evidence.resolve("lifecycle-retention.csv"), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE), true)) {
            output.println("checkpoint,index,timestamp,operations,heap_used_bytes,heap_committed_bytes,last_gc_pool_sum_bytes,nonheap_bytes,jvm_total_allocated_bytes,gc_count,gc_ms,platform_threads,lease_queue,pg_pool_active,pg_pool_waiters,pg_pool_total,redis_clients,local_entities,local_unique_keys,local_group_keys,key_lock_entries,in_flight_entries");
            lifecycle.println("checkpoint,cycle,timestamp,redis_clients,pg_sessions,lease_queue,renewer_threads,platform_threads");

            try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
                final Node first = environment.open("retention", RoundFiveWarmReads.TIERS);
                final Node second = environment.open("retention", RoundFiveWarmReads.TIERS);
                final ItemHolder writer = first.holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
                final ItemHolder reader = second.holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);

                RoundFiveWarmReads.seed(first, environment.namespace, size);

                for (int index = 0; index < size; index++) {
                    assertTrue(reader.findById(new UUID(0L, index)).isPresent());
                }

                final long writes = steady(output, first, second, writer, reader, size, shortened ? 2 : WORKERS, shortened ? 5 : SECONDS);
                final Integer total = first.postgres.getContext().fetchSingle("select count(*) from %s".formatted(environment.namespace)).get(0, Integer.class);
                final Long changes = first.postgres.getContext().fetchSingle("select sum(count) from %s".formatted(environment.namespace)).get(0, Long.class);

                assertEquals(size, total);
                assertEquals(writes, changes);

                System.out.printf(Locale.ROOT, "Verified %d persistent entities and %d committed increments%n", total, changes);
            }

            churn(output, shortened ? 4 : CYCLE_SIZE, shortened ? 2 : CYCLES);
            lifecycle(lifecycle, shortened ? 1 : LIFECYCLES);
        }
    }

    private static long steady(final PrintWriter output, final Node first, final Node second, final ItemHolder writer, final ItemHolder reader, final int size, final int workers, final int seconds) throws Exception {
        final LongAdder reads = new LongAdder();
        final LongAdder writes = new LongAdder();
        final CountDownLatch start = new CountDownLatch(1);
        final long[] deadline = new long[1];
        final List<Future<?>> futures = new ArrayList<>();

        System.gc();

        sample(output, "steady-initial-forced-gc", 0, 0L, first, second, reader);

        try (final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int worker = 0; worker < workers; worker++) {
                final int offset = worker;

                futures.add(executor.submit(() -> {
                    start.await();

                    long due = System.nanoTime();

                    for (int operation = 0; operation < CALLS_PER_WORKER && !Thread.currentThread().isInterrupted(); operation++) {
                        final long now = System.nanoTime();

                        if (now >= deadline[0]) {
                            break;
                        }

                        final int index = (operation * workers + offset) % size;
                        final UUID id = new UUID(0L, index);

                        if ((operation + offset) % 64 == 0) {
                            EngineIntegrationEnvironment.update(writer, new Item(id), item -> item.setCount(item.getCount() + 1));
                            writes.increment();
                        } else {
                            assertEquals(id, reader.findById(id).orElseThrow().getId());
                            reads.increment();
                        }

                        due = Math.max(due + TimeUnit.MILLISECONDS.toNanos(20L), now);

                        final long remaining = Math.min(due, deadline[0]) - System.nanoTime();

                        if (remaining > 0L) {
                            LockSupport.parkNanos(remaining);
                        }
                    }

                    return null;
                }));
            }

            try {
                final long began = System.nanoTime();

                deadline[0] = began + TimeUnit.SECONDS.toNanos(seconds);

                start.countDown();

                long previousGc = gcTime();

                for (int interval = 5; interval <= seconds; interval += 5) {
                    TimeUnit.NANOSECONDS.sleep(Math.max(0L, began + TimeUnit.SECONDS.toNanos(interval) - System.nanoTime()));

                    sample(output, "steady-active", interval, reads.sum() + writes.sum(), first, second, reader);

                    final long gc = gcTime();

                    assertTrue(gc - previousGc < 2_500L, "GC consumed at least half a sampling interval");

                    previousGc = gc;

                    for (final Future<?> future : futures) {
                        if (future.isDone()) {
                            future.get(1L, TimeUnit.SECONDS);
                        }
                    }
                }

                for (final Future<?> future : futures) {
                    future.get(15L, TimeUnit.SECONDS);
                }
            } finally {
                start.countDown();
                executor.shutdownNow();
            }
        }

        sample(output, "steady-end", seconds, reads.sum() + writes.sum(), first, second, reader);

        System.gc();

        sample(output, "steady-end-forced-gc", seconds, reads.sum() + writes.sum(), first, second, reader);

        System.out.printf(Locale.ROOT, "Steady-state workload: %d reads, %d acknowledged updates%n", reads.sum(), writes.sum());

        return writes.sum();
    }

    private static void churn(final PrintWriter output, final int size, final int cycles) throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open("churn", RoundFiveWarmReads.TIERS);
            final ItemHolder holder = node.holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
            final long redisBaseline = node.redis.getCommands().dbsize();

            System.gc();

            sample(output, "cycle-initial-forced-gc", 0, 0L, node, null, holder);

            for (int cycle = 1; cycle <= cycles; cycle++) {
                for (int index = 0; index < size; index++) {
                    final Item item = RunDatabaseBenchmark.item(index);

                    item.setMemory("session");

                    EngineIntegrationEnvironment.save(holder, item);
                }

                for (int index = 0; index < size; index++) {
                    final UUID id = new UUID(0L, index);
                    final Item found = holder.findById(id).orElseThrow();

                    assertEquals(id, found.getId());

                    EngineIntegrationEnvironment.update(holder, found, item -> {
                        item.setCode("updated-%d".formatted(id.getLeastSignificantBits()));
                        item.setGroup("after");
                        item.setCount(1);
                    });
                }

                for (final Tier tier : RoundFiveWarmReads.TIERS) {
                    assertEquals(size, holder.findAllByProperty(Properties.GROUP, "after", tier).size());
                    assertEquals(new UUID(0L, 0L), holder.findByProperty(Properties.CODE, "updated-0", tier).orElseThrow().getId());
                }

                for (int index = 0; index < size; index++) {
                    EngineIntegrationEnvironment.delete(holder, new Item(new UUID(0L, index)));
                }

                for (final Tier tier : RoundFiveWarmReads.TIERS) {
                    assertTrue(holder.findAllByProperty(Properties.GROUP, "after", tier).isEmpty());
                    assertTrue(holder.findByProperty(Properties.CODE, "updated-0", tier).isEmpty());
                }

                assertTrue(holder.findAllByProperty(Properties.MEMORY, "session", Tier.REDIS).isEmpty());

                for (final Object candidate : map(EntityHolder.class, holder, "storages").values()) {
                    assertEquals(0L, Storage.class.cast(candidate).size());
                }

                assertEquals(0, localKeys(holder, "uniqueIndexMap"));
                assertEquals(0, localKeys(holder, "groupIndexMap"));
                assertEquals(0, nestedSize(holder, "inFlight", "operationMap"));
                assertEquals(0, nestedSize(holder, "keyLock", "lockMap"));
                assertEquals(redisBaseline, node.redis.getCommands().dbsize(), "Redis keys did not return to the dedicated database baseline");

                sample(output, "cycle-cleanup", cycle, (long) cycle * size * 4L, node, null, holder);

                if (cycle % 5 == 0 || cycle == cycles) {
                    System.gc();

                    sample(output, "cycle-cleanup-forced-gc", cycle, (long) cycle * size * 4L, node, null, holder);
                }
            }
        }
    }

    private static void lifecycle(final PrintWriter output, final int cycles) throws Exception {
        try (final EngineIntegrationEnvironment observerEnvironment = new EngineIntegrationEnvironment()) {
            final Node observer = observerEnvironment.open("observer", RoundFiveWarmReads.TIERS);
            final long ready = System.nanoTime() + TimeUnit.SECONDS.toNanos(6L);

            while (System.nanoTime() < ready && RunDatabaseBenchmark.pool(observer).getTotalConnections() < 4) {
                Thread.sleep(50L);
            }

            assertEquals(4, RunDatabaseBenchmark.pool(observer).getTotalConnections(), "Observer pool did not settle");

            final int redisBaseline = redisClients(observer);
            final int postgresBaseline = pgSessions(observer);

            lifecycleSample(output, "initial", 0, observer);

            for (int cycle = 1; cycle <= cycles; cycle++) {
                try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
                    final Node node = environment.open("lifecycle", RoundFiveWarmReads.TIERS);
                    final ItemHolder holder = node.holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
                    final Item item = RunDatabaseBenchmark.item(0);

                    EngineIntegrationEnvironment.save(holder, item);

                    assertEquals(item.getId(), holder.findById(item.getId()).orElseThrow().getId());

                    lifecycleSample(output, "open", cycle, observer);
                }

                final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(7L);

                while (System.nanoTime() < deadline && (redisClients(observer) != redisBaseline || pgSessions(observer) != postgresBaseline)) {
                    Thread.sleep(100L);
                }

                lifecycleSample(output, "closed", cycle, observer);

                assertEquals(redisBaseline, redisClients(observer));
                assertEquals(postgresBaseline, pgSessions(observer));
            }

            final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(25L);

            while (System.nanoTime() < deadline && renewal().getQueue().size() != 0) {
                Thread.sleep(250L);
            }

            lifecycleSample(output, "after-renewal-drain", cycles, observer);

            assertTrue(renewal().getQueue().isEmpty());
            assertTrue(renewal().getPoolSize() <= 4);
        }
    }

    private static void sample(final PrintWriter output, final String phase, final int index, final long operations, final Node first, final Node second, final ItemHolder holder) throws Exception {
        final HikariPoolMXBean pool = RunDatabaseBenchmark.pool(first);
        final HikariPoolMXBean peer = second == null ? null : RunDatabaseBenchmark.pool(second);
        final int active = pool.getActiveConnections() + (peer == null ? 0 : peer.getActiveConnections());
        final int waiting = pool.getThreadsAwaitingConnection() + (peer == null ? 0 : peer.getThreadsAwaitingConnection());
        final int total = pool.getTotalConnections() + (peer == null ? 0 : peer.getTotalConnections());
        final long postGc = ManagementFactory.getMemoryPoolMXBeans().stream()
                .filter(bean -> bean.getType() == MemoryType.HEAP)
                .map(MemoryPoolMXBean::getCollectionUsage)
                .filter(usage -> usage != null)
                .mapToLong(usage -> usage.getUsed()).sum();

        output.printf(Locale.ROOT, "%s,%d,%s,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d%n", phase, index, Instant.now(), operations, ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed(), ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getCommitted(), postGc, ManagementFactory.getMemoryMXBean().getNonHeapMemoryUsage().getUsed(), ALLOCATION.getTotalThreadAllocatedBytes(), ManagementFactory.getGarbageCollectorMXBeans().stream().mapToLong(GarbageCollectorMXBean::getCollectionCount).sum(), gcTime(), ManagementFactory.getThreadMXBean().getThreadCount(), renewal().getQueue().size(), active, waiting, total, redisClients(first), Storage.class.cast(map(EntityHolder.class, holder, "storages").get(Tier.LOCAL)).size(), localKeys(holder, "uniqueIndexMap"), localKeys(holder, "groupIndexMap"), nestedSize(holder, "keyLock", "lockMap"), nestedSize(holder, "inFlight", "operationMap"));
        output.flush();
    }

    private static void lifecycleSample(final PrintWriter output, final String phase, final int cycle, final Node observer) throws Exception {
        output.printf(Locale.ROOT, "%s,%d,%s,%d,%d,%d,%d,%d%n", phase, cycle, Instant.now(), redisClients(observer), pgSessions(observer), renewal().getQueue().size(), renewal().getPoolSize(), ManagementFactory.getThreadMXBean().getThreadCount());
        output.flush();
    }

    private static int redisClients(final Node node) {
        return node.redis.getCommands().info("clients").lines().filter(line -> line.startsWith("connected_clients:")).mapToInt(line -> Integer.parseInt(line.split(":")[1])).findFirst().orElseThrow();
    }

    private static int pgSessions(final Node node) {
        return node.postgres.getContext().fetchSingle("select count(*) from pg_stat_activity where usename = current_user and datname = current_database()").get(0, Integer.class);
    }

    private static long gcTime() {
        return ManagementFactory.getGarbageCollectorMXBeans().stream().mapToLong(GarbageCollectorMXBean::getCollectionTime).sum();
    }

    private static ScheduledThreadPoolExecutor renewal() throws ReflectiveOperationException {
        return ScheduledThreadPoolExecutor.class.cast(field(RedisStorageProvider.class, null, "RENEWER"));
    }

    private static int localKeys(final ItemHolder holder, final String indexes) throws ReflectiveOperationException {
        final Object registry = field(EntityHolder.class, holder, "indexRegistry");
        final Object stores = map(registry.getClass(), registry, indexes).get(Tier.LOCAL);

        int keys = 0;

        for (final Object store : Map.class.cast(stores).values()) {
            keys += map(store.getClass(), store, "map").size();
        }

        return keys;
    }

    private static int nestedSize(final ItemHolder holder, final String fieldName, final String mapName) throws ReflectiveOperationException {
        final Object outer = field(EntityHolder.class, holder, fieldName);

        return map(outer.getClass(), outer, mapName).size();
    }

    private static Map<?, ?> map(final Class<?> owner, final Object object, final String name) throws ReflectiveOperationException {
        return Map.class.cast(field(owner, object, name));
    }

    private static Object field(final Class<?> owner, final Object object, final String name) throws ReflectiveOperationException {
        final Field field = owner.getDeclaredField(name);

        field.setAccessible(true);

        return field.get(object);
    }
}
