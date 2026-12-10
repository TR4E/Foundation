package me.trae.foundation.database.engine.integration;

import com.sun.management.OperatingSystemMXBean;
import com.sun.management.ThreadMXBean;
import jdk.jfr.Configuration;
import jdk.jfr.Recording;
import me.trae.foundation.database.api.coherence.CoherenceScope;
import me.trae.foundation.database.api.storage.Storage;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Item;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.ItemHolder;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Node;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Properties;
import me.trae.foundation.database.engine.registry.PropertyRegistry;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

public final class RoundFiveWarmReads {

    static final Set<Tier> TIERS = Set.of(Tier.LOCAL, Tier.REDIS, Tier.POSTGRES);

    private static final int DATASET_SIZE = 2_000;
    private static final int CALL_LIMIT = 750_000;
    private static final int WARMUP_LIMIT = 100_000;

    private static final ThreadMXBean ALLOCATION = ManagementFactory.getPlatformMXBean(ThreadMXBean.class);
    private static final OperatingSystemMXBean PROCESS = ManagementFactory.getPlatformMXBean(OperatingSystemMXBean.class);
    private static final List<GarbageCollectorMXBean> GC = ManagementFactory.getGarbageCollectorMXBeans();

    public static void main(final String[] arguments) throws Exception {
        final int requestedWorkers = Integer.parseInt(arguments[0]);
        final boolean shortened = arguments.length == 3 && arguments[2].equals("short");
        final int workers = shortened ? Math.min(requestedWorkers, 2) : requestedWorkers;
        final int size = shortened ? 8 : DATASET_SIZE;
        final Path profile = Path.of(arguments[1]);

        assertTrue(requestedWorkers == 1 || requestedWorkers == 1_000);

        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment();
             final Recording recording = new Recording(Configuration.getConfiguration("profile"))) {
            final Node first = environment.open("benchmark", TIERS);
            final Node second = environment.open("benchmark", TIERS);
            final List<ItemHolder> holders = List.of(first.holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED), second.holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED));

            seed(first, environment.namespace, size);

            for (int index = 0; index < size; index++) {
                check(holders, index);
            }

            recording.setMaxSize(24L * 1024L * 1024L);
            recording.disable("jdk.InitialEnvironmentVariable");
            recording.disable("jdk.InitialSystemProperty");
            recording.disable("jdk.JVMInformation");
            recording.enable("jdk.ThreadPark").withThreshold(Duration.ofMillis(10L));
            recording.enable("jdk.JavaMonitorEnter").withThreshold(Duration.ofMillis(5L));
            recording.enable("jdk.SocketRead").withThreshold(Duration.ofMillis(5L));
            recording.enable("jdk.SocketWrite").withThreshold(Duration.ofMillis(5L));

            System.out.println("classification,start_utc,end_utc,seconds,completed,successful,failed,ops_sec,mean_ms,p50_ms,p95_ms,p99_ms,max_ms,jvm_bytes_op,jvm_cpu_ns_op,gc_ms,gc_count,peak_heap_mib,peak_nonheap_mib,pg_peak_active,pg_peak_waiting,pg_total,redis_hget_delta,redis_connected_clients,system_cpu_percent,cap_reached");

            final int warmupErrors = measure("warm-up", workers, shortened ? 32 : WARMUP_LIMIT, shortened ? 1L : 2L, first, second, holders, size);

            assertEquals(0, warmupErrors);

            recording.start();

            final int measuredErrors = measure("measured", workers, shortened ? 64 : CALL_LIMIT, shortened ? 1L : 5L, first, second, holders, size);

            recording.stop();
            recording.dump(profile);

            assertEquals(0, measuredErrors);
        }
    }

    static void seed(final Node node, final String namespace, final int size) {
        final Map<UUID, Item> items = new LinkedHashMap<>();
        final PropertyRegistry<Item> registry = new PropertyRegistry<>(Item.class, Properties.class);
        final Storage<UUID, Item> storage = node.engine.getStorageProvider(Tier.POSTGRES).createEntityStorage(Item.class, namespace, registry.getPropertyMap(), TenantScope.SHARED);

        for (int index = 0; index < size; index++) {
            final Item item = RunDatabaseBenchmark.item(index);

            items.put(item.getId(), item);
        }

        storage.saveAll(items);
    }

    private static int measure(final String phase, final int workers, final int limit, final long seconds, final Node first, final Node second, final List<ItemHolder> holders, final int size) throws InterruptedException {
        final CountDownLatch ready = new CountDownLatch(workers);
        final CountDownLatch start = new CountDownLatch(1);
        final CountDownLatch done = new CountDownLatch(workers);
        final long[] latency = new long[limit];
        final long[] deadline = new long[1];
        final AtomicInteger errors = new AtomicInteger();
        final AtomicReference<Throwable> firstError = new AtomicReference<>();
        final BenchmarkMeasurements memory = new BenchmarkMeasurements(List.of(RunDatabaseBenchmark.pool(first), RunDatabaseBenchmark.pool(second)));

        try (final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor(); final ScheduledExecutorService sampler = Executors.newSingleThreadScheduledExecutor()) {
            for (int worker = 0; worker < workers; worker++) {
                final int offset = worker;

                executor.execute(() -> {
                    ready.countDown();

                    try {
                        start.await();

                        for (int index = offset; index < limit; index += workers) {
                            final long entered = System.nanoTime();

                            if (entered >= deadline[0] || Thread.currentThread().isInterrupted()) {
                                break;
                            }

                            try {
                                check(holders, index % size);
                            } catch (final RuntimeException | AssertionError failure) {
                                errors.incrementAndGet();
                                firstError.compareAndSet(null, failure);
                            } finally {
                                latency[index] = Math.max(1L, System.nanoTime() - entered);
                            }
                        }
                    } catch (final InterruptedException exception) {
                        Thread.currentThread().interrupt();
                    } finally {
                        done.countDown();
                    }
                });
            }

            try {
                assertTrue(ready.await(10L, TimeUnit.SECONDS), "Workers did not reach barrier");

                final long redisBefore = redisHgets(first);
                final long cpuBefore = PROCESS.getProcessCpuTime();
                final long bytesBefore = ALLOCATION.getTotalThreadAllocatedBytes();
                final long gcBefore = gcTime();
                final long collectionsBefore = gcCount();

                memory.start();
                sampler.scheduleAtFixedRate(memory::sample, 5L, 5L, TimeUnit.MILLISECONDS);

                final Instant startTime = Instant.now();
                final long started = System.nanoTime();

                deadline[0] = started + TimeUnit.SECONDS.toNanos(seconds);

                start.countDown();

                assertTrue(done.await(seconds + 12L, TimeUnit.SECONDS), "Workers did not drain");

                final double elapsed = (System.nanoTime() - started) / 1_000_000_000.0;
                final Instant endTime = Instant.now();
                final long cpuAfter = PROCESS.getProcessCpuTime();
                final long bytesAfter = ALLOCATION.getTotalThreadAllocatedBytes();
                final long gcMillis = gcTime() - gcBefore;
                final long collections = gcCount() - collectionsBefore;

                sampler.shutdown();

                assertTrue(sampler.awaitTermination(5L, TimeUnit.SECONDS));

                memory.finish();

                final long redisDelta = redisHgets(first) - redisBefore;
                final String clients = first.redis.getCommands().info("clients").lines().filter(line -> line.startsWith("connected_clients:")).findFirst().orElseThrow().split(":")[1];
                final long[] sorted = Arrays.stream(latency).filter(value -> value > 0L).sorted().toArray();
                final int completed = sorted.length;
                final int failed = errors.get();
                final int successful = completed - failed;

                assertTrue(completed > 0, "No operations completed");

                System.out.printf(Locale.ROOT, "%s,%s,%s,%.6f,%d,%d,%d,%.2f,%.6f,%.6f,%.6f,%.6f,%.6f,%.2f,%.2f,%d,%d,%.2f,%.2f,%d,%d,%d,%d,%s,%.2f,%b%n", phase, startTime, endTime, elapsed, completed, successful, failed, successful / elapsed, Arrays.stream(sorted).average().orElseThrow() / 1_000_000.0, percentile(sorted, 0.50), percentile(sorted, 0.95), percentile(sorted, 0.99), percentile(sorted, 1.0), bytesBefore < 0L || bytesAfter < 0L ? -1.0 : (double) (bytesAfter - bytesBefore) / completed, cpuBefore < 0L || cpuAfter < 0L ? -1.0 : (double) (cpuAfter - cpuBefore) / completed, gcMillis, collections, memory.getHeapPeak() / 1_048_576.0, memory.getNonHeapPeak() / 1_048_576.0, memory.getActivePeak(), memory.getPendingPeak(), memory.getAvailableConnections(), redisDelta, clients, PROCESS.getCpuLoad() * 100.0, completed == limit);

                if (firstError.get() != null) {
                    firstError.get().printStackTrace(System.err);
                }

                return failed;
            } finally {
                start.countDown();
                executor.shutdownNow();
            }
        }
    }

    private static void check(final List<ItemHolder> holders, final int index) {
        final UUID id = new UUID(0L, index);

        assertEquals(id, holders.get(index % 2).findById(id).orElseThrow().getId());
    }

    private static long redisHgets(final Node node) {
        return node.redis.getCommands().info("commandstats").lines()
                .filter(line -> line.startsWith("cmdstat_hget:calls="))
                .mapToLong(line -> Long.parseLong(line.split("[=,]")[1]))
                .findFirst().orElse(0L);
    }

    private static long gcTime() {
        return GC.stream().mapToLong(GarbageCollectorMXBean::getCollectionTime).sum();
    }

    private static long gcCount() {
        return GC.stream().mapToLong(GarbageCollectorMXBean::getCollectionCount).sum();
    }

    private static double percentile(final long[] latency, final double quantile) {
        return latency[(int) Math.ceil(latency.length * quantile) - 1] / 1_000_000.0;
    }
}