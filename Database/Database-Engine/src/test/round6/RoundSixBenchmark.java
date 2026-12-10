package me.trae.foundation.database.engine.integration;

import com.zaxxer.hikari.HikariPoolMXBean;
import io.lettuce.core.MapScanCursor;
import io.lettuce.core.ScanArgs;
import io.lettuce.core.ScanCursor;
import jdk.jfr.Configuration;
import jdk.jfr.Recording;
import me.trae.foundation.database.api.coherence.CoherenceScope;
import me.trae.foundation.database.api.storage.ExpiringStorage;
import me.trae.foundation.database.api.storage.Storage;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Item;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.ItemHolder;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Node;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Properties;
import me.trae.foundation.database.redis.codec.RedisCodec;
import me.trae.foundation.database.redis.storage.RedisStorageProvider;
import org.jooq.impl.DSL;

import java.io.PrintWriter;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.BitSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;

import static org.junit.jupiter.api.Assertions.*;

public final class RoundSixBenchmark {

    private static final int MAX_SECONDS = 86_400;
    private static final long MAX_CALLS = 1_000_000_000L;

    public static void main(final String[] arguments) throws Exception {
        final String workload = arguments[0];
        final String setup = arguments[1];
        final int size = Integer.parseInt(arguments[2]);
        final int workers = Integer.parseInt(arguments[3]);
        final int seconds = Integer.parseInt(arguments[4]);
        final long budget = Long.parseLong(arguments[5]);
        final int rate = Integer.parseInt(arguments[6]);
        final Path evidence = Path.of(arguments[7]);
        final boolean profile = Boolean.parseBoolean(arguments[8]);
        final int jvmIndex = Integer.parseInt(arguments[9]);
        final int jvms = Integer.parseInt(arguments[10]);

        assertTrue(size >= 2 && size <= 10_000_000 && workers > 0 && workers <= 100_000);
        assertTrue(seconds > 0 && seconds <= MAX_SECONDS && budget > 0L && budget <= MAX_CALLS);
        assertTrue(jvmIndex >= 0 && jvmIndex < jvms && jvms <= 100 && rate > 0 && Path.of(arguments[7]).getParent() != null);
        assertTrue(Set.of("read", "hot", "mixed", "cold", "missing", "unique", "group", "indexed", "count").contains(workload));

        final Set<Tier> tiers = switch (setup) {
            case "local" -> Set.of(Tier.LOCAL);
            case "redis" -> Set.of(Tier.REDIS);
            case "postgres" -> Set.of(Tier.POSTGRES);
            case "distributed" -> Set.of(Tier.LOCAL, Tier.REDIS, Tier.POSTGRES);
            default -> throw new IllegalArgumentException(setup);
        };

        assertTrue(!workload.equals("cold") || setup.equals("distributed"));

        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment();
             final PrintWriter resources = new PrintWriter(Files.newBufferedWriter(Path.of(evidence + "-memory.csv")), true)) {
            final Node node = environment.open("load", tiers);
            final CoherenceScope coherence = setup.equals("distributed") ? CoherenceScope.DISTRIBUTED : CoherenceScope.STANDALONE;
            final ItemHolder writer = node.holder(TenantScope.SHARED, coherence);
            final Node readNode = setup.equals("distributed") ? environment.open("load", tiers) : node;
            final ItemHolder reader = setup.equals("distributed") ? readNode.holder(TenantScope.SHARED, coherence) : writer;

            seed(environment, node, writer, reader, size, workload.equals("cold"));

            resources.println("time,checkpoint,completed,heap_used,heap_committed,non_heap,native_rss_kib,platform_threads,writer_locks,writer_inflight,reader_locks,reader_inflight,renewal_queue,local_entries,local_unique_keys,local_group_keys,pg_active,pg_waiting,pg_total,redis_clients,redis_used_memory,redis_aof_bytes,redis_commands,allocated_bytes,gc_count,gc_ms");

            final long warmStarted = System.nanoTime();
            final long warmup = workload.equals("cold") ? 0L : warm(reader, size);
            final boolean expireSentinel = "1".equals(System.getenv("FOUNDATION_R6_EXPIRE_SENTINEL"));

            System.err.printf(Locale.ROOT, "setup=%s dataset=%d workers=%d jvm=%d/%d warmup_calls=%d warmup_seconds=%.6f pool_per_engine=%d engines=%d%n", setup, size, workers, jvmIndex + 1, jvms, warmup, (System.nanoTime() - warmStarted) / 1_000_000_000.0, node.postgres == null ? 0 : 4, node == readNode ? 1 : 2);

            final boolean checkpoints = "1".equals(System.getenv("FOUNDATION_R6_CHECKPOINTS"));

            final long callBudget = workload.equals("cold") ? Math.min(size, budget) : budget;
            final RoundSixMetrics metrics = new RoundSixMetrics();
            final LongAdder updates = new LongAdder();
            final AtomicIntegerArray expectedCounts = new AtomicIntegerArray(size);
            final AtomicReference<Throwable> failure = new AtomicReference<>();
            final String prefix = "%s,%s,%d,%d,%d,%d,".formatted(workload, setup, size, workers, jvmIndex + 1, jvms);

            if (checkpoints) {
                System.gc();

                sample(resources, "initial-gc", metrics, node, readNode, writer, reader);
            }

            awaitPeers(jvmIndex);

            try (final Recording recording = profile ? recording() : null) {
                if (recording != null) {
                    recording.start();
                }

                if (expireSentinel) {
                    assertEquals("mixed", workload);
                    assertEquals("distributed", setup);
                    final ExpiringStorage<UUID, Item> redis = (ExpiringStorage<UUID, Item>) RoundSixData.store(writer, Tier.REDIS);
                    assertEquals(0, redis.getAndRefresh(new UUID(0L, 0L), 1_500L).orElseThrow().getCount());
                }

                System.out.println(RoundSixMetrics.HEADER);

                final double elapsed = measure(workload, size, workers, seconds, callBudget, rate, writer, reader, metrics, updates, expectedCounts, failure, resources, node, readNode, environment.namespace);
                final String stop = metrics.errors() > 0L || failure.get() != null ? "error" : metrics.completed() >= callBudget ? "budget" : "duration";
                final String row = metrics.finish(elapsed, stop);

                System.out.println(prefix + row.replaceFirst(",", "," + warmup + "," + callBudget + ","));

                if (recording != null) {
                    recording.stop();
                    recording.dump(Path.of(evidence + ".jfr"));
                }
            }

            if (failure.get() != null) {
                throw new IllegalStateException("First workload failure", failure.get());
            }

            assertEquals(0L, metrics.errors());
            assertEquals(0, RoundSixData.entries(writer, "inFlight", "operationMap"));
            assertEquals(0, RoundSixData.entries(writer, "keyLock", "lockMap"));
            assertEquals(0, RoundSixData.entries(reader, "inFlight", "operationMap"));
            assertEquals(0, RoundSixData.entries(reader, "keyLock", "lockMap"));
            final Tier authority = node.postgres != null ? Tier.POSTGRES : node.redis != null ? Tier.REDIS : Tier.LOCAL;
            final boolean indexed = workload.equals("mixed") || workload.equals("indexed");

            verifyCounts(RoundSixData.store(writer, authority), expectedCounts, updates.sum(), indexed);
            verifySentinel(environment.namespace, node, writer);
            System.out.printf("authority_reconciled,%s,%d,%d,%d%n", authority, size, updates.sum(), metrics.completed());

            if (authority == Tier.POSTGRES && node.redis != null) {
                final ExpiringStorage<UUID, Item> redis = (ExpiringStorage<UUID, Item>) RoundSixData.store(writer, Tier.REDIS);
                final int live = verifyCache(node, redis, expectedCounts, indexed, workers);

                if (expireSentinel) {
                    assertTrue(redis.getAllUnexpired(List.of(new UUID(0L, 0L))).isEmpty(), "Isolated soak did not expire the Redis sentinel");
                    System.out.println("redis_sentinel_expired,true");
                }

                System.out.printf("redis_cache_reconciled,%d,%d%n", live, size);
            }

            if (checkpoints) {
                System.gc();

                sample(resources, "final-gc", metrics, node, readNode, writer, reader);
            }

            System.err.printf(Locale.ROOT, "Authority reconciliation passed: %d durable entities and %d committed increments%n", size, updates.sum());
        }
    }

    private static double measure(final String workload, final int size, final int workers, final int seconds, final long budget, final int rate, final ItemHolder writer, final ItemHolder reader, final RoundSixMetrics metrics, final LongAdder updates, final AtomicIntegerArray expectedCounts, final AtomicReference<Throwable> failure, final PrintWriter resources, final Node node, final Node peer, final String table) throws Exception {
        final AtomicLong issued = new AtomicLong();
        final CountDownLatch ready = new CountDownLatch(workers);
        final CountDownLatch start = new CountDownLatch(1);
        final long[] began = new long[1];
        final List<Future<?>> jobs = new ArrayList<>(workers);

        try (final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                for (int worker = 0; worker < workers; worker++) {
                    final int slot = worker;

                    jobs.add(executor.submit(() -> {
                        ready.countDown();
                        start.await();

                        operate(workload, size, budget, rate, seconds, slot, began[0], issued, writer, reader, metrics, updates, expectedCounts, failure);

                        return null;
                    }));
                }

                assertTrue(ready.await(15L, TimeUnit.SECONDS), "Workers failed to reach the start barrier");

                final long started = System.nanoTime();

                began[0] = started;
                metrics.start();
                start.countDown();

                long nextSample = started;
                long nextVerification = started + TimeUnit.SECONDS.toNanos(30L);

                while (jobs.stream().anyMatch(job -> !job.isDone())) {
                    final long now = System.nanoTime();

                    if (now - started > TimeUnit.SECONDS.toNanos(seconds + 30L)) {
                        throw new IllegalStateException("Workers failed to drain before the workload deadline");
                    }

                    if (now >= nextSample) {
                        metrics.sample();
                        sample(resources, "active", metrics, node, peer, writer, reader);

                        nextSample = now + TimeUnit.SECONDS.toNanos(5L);
                    }

                    if (now >= nextVerification) {
                        verifySentinel(table, node, writer);

                        nextVerification = now + TimeUnit.SECONDS.toNanos(30L);
                    }

                    Thread.sleep(50L);
                }

                if (metrics.completed() < budget && failure.get() == null) {
                    TimeUnit.NANOSECONDS.sleep(Math.max(0L, started + TimeUnit.SECONDS.toNanos(seconds) - System.nanoTime()));
                }

                final double elapsed = (System.nanoTime() - started) / 1_000_000_000.0;

                for (final Future<?> job : jobs) {
                    job.get(1L, TimeUnit.SECONDS);
                }

                sample(resources, "drained", metrics, node, peer, writer, reader);

                return elapsed;
            } finally {
                start.countDown();

                executor.shutdownNow();
            }
        }
    }

    private static void operate(final String workload, final int size, final long budget, final int rate, final int seconds, final int slot, final long started, final AtomicLong issued, final ItemHolder writer, final ItemHolder reader, final RoundSixMetrics metrics, final LongAdder updates, final AtomicIntegerArray expectedCounts, final AtomicReference<Throwable> failure) {
        final SplittableRandom random = new SplittableRandom(0x61daba5eL + slot);
        final long deadline = started + TimeUnit.SECONDS.toNanos(seconds);
        final Item transientItem = new Item(new UUID(1L, slot));
        boolean present = false;

        try {
            while (!Thread.currentThread().isInterrupted() && failure.get() == null) {
                final long ticket = issued.getAndIncrement();
                final long scheduled = started + ticket * 1_000_000_000L / rate;

                if (ticket >= budget || scheduled >= deadline || System.nanoTime() >= deadline) {
                    break;
                }

                while (!Thread.currentThread().isInterrupted() && System.nanoTime() < scheduled) {
                    LockSupport.parkNanos(scheduled - System.nanoTime());
                }

                if (Thread.currentThread().isInterrupted() || System.nanoTime() >= deadline) {
                    break;
                }

                final int key = workload.equals("cold") ? (int) ticket : workload.equals("hot") ? 1 : random.nextInt(1, size);
                final UUID id = new UUID(0L, key);
                final long began = System.nanoTime();

                try {
                    if (workload.equals("mixed") && ticket % 5L == 0L) {
                        if (present) {
                            EngineIntegrationEnvironment.delete(writer, transientItem);
                        } else {
                            transientItem.setCode("churn-" + slot);
                            transientItem.setCount(0);

                            EngineIntegrationEnvironment.save(writer, transientItem);
                        }

                        present = !present;
                    } else {
                        perform(workload, ticket, id, writer, reader, updates, expectedCounts);
                    }

                    metrics.record(System.nanoTime() - began, true);
                } catch (final Exception | AssertionError error) {
                    metrics.record(System.nanoTime() - began, false);
                    failure.compareAndSet(null, error);

                    break;
                }
            }
        } finally {
            if (present && !Thread.currentThread().isInterrupted()) {
                EngineIntegrationEnvironment.delete(writer, transientItem);
            }
        }
    }

    private static void perform(final String workload, final long ticket, final UUID id, final ItemHolder writer, final ItemHolder reader, final LongAdder updates, final AtomicIntegerArray expectedCounts) {
        switch (workload) {
            case "missing" -> assertTrue(reader.findById(new UUID(-1L, ticket)).isEmpty());
            case "unique" -> assertEquals(id, reader.findByProperty(Properties.CODE, "code-" + id.getLeastSignificantBits()).orElseThrow().getId());
            case "group" -> assertFalse(reader.findAllByProperty(Properties.GROUP, "before").isEmpty());
            case "indexed", "count" -> increment(writer, id, workload.equals("indexed"), updates, expectedCounts);
            case "hot", "mixed" -> {
                if (ticket % 4L == 0L) {
                    increment(writer, id, workload.equals("mixed"), updates, expectedCounts);
                } else {
                    assertEquals(id, reader.findById(id).orElseThrow().getId());
                }
            }
            default -> assertEquals(id, reader.findById(id).orElseThrow().getId());
        }
    }

    private static void increment(final ItemHolder writer, final UUID id, final boolean indexed, final LongAdder updates, final AtomicIntegerArray expectedCounts) {
        EngineIntegrationEnvironment.update(writer, new Item(id), entry -> {
            entry.setCount(entry.getCount() + 1);

            if (indexed) {
                entry.setGroup(entry.getCount() % 2 == 0 ? "before" : "after");
            }
        });

        expectedCounts.incrementAndGet(Math.toIntExact(id.getLeastSignificantBits()));
        updates.increment();
    }

    private static void seed(final EngineIntegrationEnvironment environment, final Node node, final ItemHolder writer, final ItemHolder reader, final int size, final boolean cold) throws ReflectiveOperationException {
        if (node.postgres != null && cold) {
            final Storage<UUID, Item> storage = RoundSixData.store(writer, Tier.POSTGRES);

            for (int index = 0; index < size; index++) {
                final Item item = RunDatabaseBenchmark.item(index);

                storage.save(item.getId(), item);
            }

            return;
        }

        final int payloadBytes = Integer.parseInt(System.getenv().getOrDefault("FOUNDATION_R6_PAYLOAD_BYTES", "0"));

        assertTrue(payloadBytes >= 0 && payloadBytes <= 4096);

        final String payload = payloadBytes == 0 ? null : "x".repeat(payloadBytes);

        for (int index = 0; index < size; index++) {
            final Item item = RunDatabaseBenchmark.item(index);

            item.setMemory(payload);

            EngineIntegrationEnvironment.save(writer, item);

            if (reader != writer) {
                assertEquals(item.getId(), reader.findById(item.getId()).orElseThrow().getId());
            }
        }
    }

    private static long warm(final ItemHolder holder, final int size) {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2L);
        long calls = 0L;

        while (calls < 2_000L && System.nanoTime() < deadline) {
            assertTrue(holder.findById(new UUID(0L, calls % size)).isPresent());

            calls++;
        }

        return calls;
    }

    private static void verifySentinel(final String table, final Node node, final ItemHolder writer) throws ReflectiveOperationException {
        final UUID sentinel = new UUID(0L, 0L);

        if (node.postgres != null) {
            assertEquals(0, node.postgres.getContext().fetchSingle("select count from {0} where id = {1}", DSL.name(table), DSL.val(sentinel)).get(0, Integer.class));
        } else {
            final Tier tier = node.redis == null ? Tier.LOCAL : Tier.REDIS;

            assertEquals(0, RoundSixData.store(writer, tier).get(sentinel).orElseThrow().getCount());
        }
    }

    private static void verifyCounts(final Storage<UUID, Item> storage, final AtomicIntegerArray expectedCounts, final long updates, final boolean indexed) {
        final int size = expectedCounts.length();

        assertEquals(size, storage.size(), "Authoritative entity count");

        long sum = 0L;

        for (int offset = 0; offset < size; offset += 256) {
            final List<UUID> keys = new ArrayList<>(256);

            for (int index = offset; index < Math.min(size, offset + 256); index++) {
                keys.add(new UUID(0L, index));
            }

            final Map<UUID, Item> entityMap = storage.getAll(keys);

            for (final UUID id : keys) {
                final Item item = entityMap.get(id);
                assertNotNull(item, () -> "Missing authoritative entity %s".formatted(id));
                assertEquals(id, item.getId());

                verifyItem(item, expectedCounts, indexed);

                sum += item.getCount();
            }
        }

        assertEquals(updates, sum, "Authoritative committed increments");
    }

    private static int verifyCache(final Node node, final ExpiringStorage<UUID, Item> storage, final AtomicIntegerArray expectedCounts, final boolean indexed, final int workers) {
        for (int slot = 0; slot < workers; slot++) {
            assertFalse(storage.contains(new UUID(1L, slot)), "Transient entity remains in Redis");
        }

        final BitSet live = new BitSet(expectedCounts.length());
        final ScanArgs scan = ScanArgs.Builder.limit(256L);

        ScanCursor cursor = ScanCursor.INITIAL;

        do {
            final MapScanCursor<String, byte[]> page = node.redis.getCommands().hscan(storage.getNamespace(), cursor, scan);
            final List<UUID> keys = new ArrayList<>(256);

            for (final String field : page.getMap().keySet()) {
                keys.add(RedisCodec.decode(Base64.getUrlDecoder().decode(field)));

                if (keys.size() == 256) {
                    verifyLiveCache(storage, expectedCounts, indexed, live, keys);
                    keys.clear();
                }
            }

            verifyLiveCache(storage, expectedCounts, indexed, live, keys);
            cursor = page;
        } while (!cursor.isFinished());

        return live.cardinality();
    }

    private static void verifyLiveCache(final ExpiringStorage<UUID, Item> storage, final AtomicIntegerArray expectedCounts, final boolean indexed, final BitSet live, final List<UUID> keys) {
        storage.getAllUnexpired(keys).forEach((id, item) -> {
            assertEquals(id, item.getId(), "Redis hash field does not match its entity");
            verifyItem(item, expectedCounts, indexed);

            live.set(Math.toIntExact(id.getLeastSignificantBits()));
        });
    }

    private static void verifyItem(final Item item, final AtomicIntegerArray expectedCounts, final boolean indexed) {
        final UUID id = item.getId();
        final long key = id.getLeastSignificantBits();

        assertTrue(id.getMostSignificantBits() == 0L && key >= 0L && key < expectedCounts.length(), () -> "Unexpected entity %s".formatted(id));

        final int expected = expectedCounts.get((int) key);

        assertEquals(expected, item.getCount(), () -> "Incorrect count for %s".formatted(id));
        assertEquals("code-%d".formatted(key), item.getCode());
        assertEquals(indexed && expected % 2 != 0 ? "after" : "before", item.getGroup());
    }

    private static void sample(final PrintWriter output, final String checkpoint, final RoundSixMetrics metrics, final Node node, final Node peer, final ItemHolder writer, final ItemHolder reader) throws ReflectiveOperationException {
        final java.lang.management.MemoryMXBean memory = ManagementFactory.getMemoryMXBean();
        final HikariPoolMXBean first = node.postgres == null ? null : RunDatabaseBenchmark.pool(node);
        final HikariPoolMXBean second = node == peer || peer.postgres == null ? null : RunDatabaseBenchmark.pool(peer);
        final ScheduledThreadPoolExecutor renewal = ScheduledThreadPoolExecutor.class.cast(RoundSixData.field(RedisStorageProvider.class, null, "RENEWER"));
        final int active = (first == null ? 0 : first.getActiveConnections()) + (second == null ? 0 : second.getActiveConnections());
        final int pending = (first == null ? 0 : first.getThreadsAwaitingConnection()) + (second == null ? 0 : second.getThreadsAwaitingConnection());
        final int total = (first == null ? 0 : first.getTotalConnections()) + (second == null ? 0 : second.getTotalConnections());
        final String redisInfo = node.redis == null ? "" : node.redis.getCommands().info();
        final long local = node.tiers.contains(Tier.LOCAL) ? RoundSixData.store(writer, Tier.LOCAL).size() : -1L;
        final com.sun.management.ThreadMXBean allocation = ManagementFactory.getPlatformMXBean(com.sun.management.ThreadMXBean.class);
        final List<java.lang.management.GarbageCollectorMXBean> gc = ManagementFactory.getGarbageCollectorMXBeans();

        output.printf(Locale.ROOT, "%s,%s,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d%n", Instant.now(), checkpoint, metrics.completed(), memory.getHeapMemoryUsage().getUsed(), memory.getHeapMemoryUsage().getCommitted(), memory.getNonHeapMemoryUsage().getUsed(), nativeRss(), ManagementFactory.getThreadMXBean().getThreadCount(), RoundSixData.entries(writer, "keyLock", "lockMap"), RoundSixData.entries(writer, "inFlight", "operationMap"), RoundSixData.entries(reader, "keyLock", "lockMap"), RoundSixData.entries(reader, "inFlight", "operationMap"), renewal.getQueue().size(), local, RoundSixData.localIndexKeys(writer, "uniqueIndexMap"), RoundSixData.localIndexKeys(writer, "groupIndexMap"), active, pending, total, redisMetric(redisInfo, "connected_clients"), redisMetric(redisInfo, "used_memory"), redisMetric(redisInfo, "aof_current_size"), redisMetric(redisInfo, "total_commands_processed"), allocation.getTotalThreadAllocatedBytes(), gc.stream().mapToLong(java.lang.management.GarbageCollectorMXBean::getCollectionCount).sum(), gc.stream().mapToLong(java.lang.management.GarbageCollectorMXBean::getCollectionTime).sum());
    }

    private static long nativeRss() {
        final Path status = Path.of("/proc/self/status");

        try (final java.util.stream.Stream<String> lines = Files.lines(status)) {
            return lines.filter(line -> line.startsWith("VmRSS:")).mapToLong(line -> Long.parseLong(line.split("\\s+")[1])).findFirst().orElse(-1L);
        } catch (final java.io.IOException unavailable) {
            return -1L;
        }
    }

    private static long redisMetric(final String info, final String key) {
        final String prefix = key + ":";

        return info.lines().filter(line -> line.startsWith(prefix)).mapToLong(line -> Long.parseLong(line.substring(prefix.length()))).findFirst().orElse(-1L);
    }

    private static Recording recording() throws Exception {
        final Recording recording = new Recording(Configuration.getConfiguration("profile"));

        recording.setMaxAge(Duration.ofMinutes(10L));
        recording.setMaxSize(24L * 1024L * 1024L);
        recording.disable("jdk.InitialEnvironmentVariable");
        recording.disable("jdk.InitialSystemProperty");
        recording.disable("jdk.JVMInformation");
        recording.enable("jdk.VirtualThreadPinned").withThreshold(Duration.ofMillis(20L));
        recording.enable("jdk.SocketRead").withThreshold(Duration.ofMillis(10L));
        recording.enable("jdk.SocketWrite").withThreshold(Duration.ofMillis(10L));

        return recording;
    }

    private static void awaitPeers(final int index) throws Exception {
        final String directory = System.getenv("FOUNDATION_R6_BARRIER");
        if (directory == null) {
            return;
        }

        final Path barrier = Path.of(directory);

        Files.createFile(barrier.resolve(index + ".ready"));

        final long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(30L);

        while (!Files.exists(barrier.resolve("start")) && System.nanoTime() < deadline) {
            Thread.sleep(25L);
        }

        assertTrue(Files.exists(barrier.resolve("start")), "Parallel JVM start barrier expired");
    }
}