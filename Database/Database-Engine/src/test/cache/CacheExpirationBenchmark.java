package me.trae.foundation.database.engine.integration;

import com.sun.management.OperatingSystemMXBean;
import me.trae.foundation.database.api.cache.LocalCachePolicy;
import me.trae.foundation.database.api.storage.ExpiringStorage;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.engine.DatabaseEngine;
import me.trae.foundation.database.engine.integration.CacheFixture.Holder;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Item;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Node;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Properties;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

public final class CacheExpirationBenchmark {

    public static void main(final String[] arguments) throws Exception {
        final int workers = Integer.parseInt(arguments[0]);
        final int size = Integer.parseInt(arguments[1]);
        final int operations = Integer.parseInt(arguments[2]);

        BenchmarkPhase.printHeader();
        standalone(workers, size, operations);
        for (final LocalCachePolicy policy : LocalCachePolicy.values()) {
            snapshotReads(workers, size, operations, policy);
        }

        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open("measurement", CacheFixture.ALL);
            try (final DatabaseEngine engine = node.engine) {
                final Holder holder = CacheFixture.open(environment, node, LocalCachePolicy.HYBRID, CacheFixture.LONG, CacheFixture.LONG);
                final List<Item> items = new ArrayList<>();

                for (int index = 0; index < size; index++) {
                    final Item item = CacheFixture.item("bench-%d".formatted(index));
                    EngineIntegrationEnvironment.save(holder, item);
                    items.add(holder.findById(item.getId()).orElseThrow());
                }
                final OperatingSystemMXBean os = OperatingSystemMXBean.class.cast(ManagementFactory.getOperatingSystemMXBean());
                final ExpiringStorage<UUID, Item> redis = CacheFixture.redis(holder);
                final long cpu = os.getProcessCpuTime();
                final long gcMillis = gcTime();
                final long commands = redisCommands(node);
                int errors = BenchmarkPhase.run("cache-warm-distributed-id", workers, operations, List.of(RunDatabaseBenchmark.pool(node)), index -> holder.findById(items.get(index % size).getId()).orElseThrow());
                errors += BenchmarkPhase.run("cache-warm-redis-refresh", workers, operations, List.of(RunDatabaseBenchmark.pool(node)), index -> holder.findById(items.get(index % size).getId(), Tier.REDIS).orElseThrow());
                errors += BenchmarkPhase.run("cache-indexed-local-candidate", workers, operations, List.of(RunDatabaseBenchmark.pool(node)), index -> holder.findByProperty(Properties.CODE, items.get(index % size).getCode(), Tier.LOCAL).orElseThrow());
                errors += BenchmarkPhase.run("cache-direct-redis-get", workers, operations, List.of(), index -> redis.get(items.get(index % size).getId()).orElseThrow());
                errors += BenchmarkPhase.run("cache-direct-redis-refresh", workers, operations, List.of(), index -> redis.getAndRefresh(items.get(index % size).getId(), CacheFixture.LONG.toMillis()).orElseThrow());
                errors += BenchmarkPhase.run("cache-pin-unpin", workers, operations, List.of(), index -> {
                    final Item item = items.get(index % size);
                    holder.pin(item);
                    holder.unpin(item);
                });
                System.out.printf("cache_workload_resources,cpu_ns,gc_ms,redis_commands%nCACHE_DISTRIBUTED,%d,%d,%d%n", os.getProcessCpuTime() - cpu, gcTime() - gcMillis, redisCommands(node) - commands - 1L);
                assertEquals(0, errors);
                assertEquals(size, CacheFixture.store(holder, Tier.POSTGRES).size());
            }
        }
    }

    private static void standalone(final int workers, final int size, final int operations) throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open("local-benchmark", Set.of(Tier.LOCAL, Tier.POSTGRES));
            try (final DatabaseEngine engine = node.engine) {
                final Holder holder = CacheFixture.open(environment, node, LocalCachePolicy.HYBRID, CacheFixture.SHORT, CacheFixture.LONG);
                final List<Item> items = new ArrayList<>();

                for (int index = 0; index < size; index++) {
                    final Item item = CacheFixture.item("local-%d".formatted(index));
                    EngineIntegrationEnvironment.save(holder, item);
                    holder.pin(holder.findById(item.getId()).orElseThrow());
                    items.add(item);
                }
                int errors = BenchmarkPhase.run("cache-local-id-pinned", workers, operations, List.of(), index -> holder.findById(items.get(index % size).getId(), Tier.LOCAL).orElseThrow());
                errors += BenchmarkPhase.run("cache-local-index-pinned", workers, operations, List.of(RunDatabaseBenchmark.pool(node)), index -> holder.findByProperty(Properties.CODE, items.get(index % size).getCode(), Tier.LOCAL).orElseThrow());
                items.forEach(holder::unpin);
                Thread.sleep(CacheFixture.SHORT.toMillis() + 10L);
                holder.expireLocal();
                assertEquals(0L, CacheFixture.store(holder, Tier.LOCAL).size());
                errors += BenchmarkPhase.run("cache-cold-postgres-admission", workers, size, List.of(RunDatabaseBenchmark.pool(node)), index -> holder.findById(items.get(index).getId()).orElseThrow());
                assertEquals(0, errors);
                assertEquals(size, CacheFixture.store(holder, Tier.POSTGRES).size());
            }
        }
    }

    private static void snapshotReads(final int workers, final int size, final int operations, final LocalCachePolicy policy) throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open("snapshot-benchmark", Set.of(Tier.LOCAL, Tier.POSTGRES));
            try (final DatabaseEngine engine = node.engine) {
                final Holder holder = CacheFixture.open(environment, node, policy, CacheFixture.LONG, CacheFixture.LONG);
                final List<UUID> ids = new ArrayList<>();

                for (int index = 0; index < size; index++) {
                    final Item item = CacheFixture.item("snapshot-%d".formatted(index));
                    EngineIntegrationEnvironment.save(holder, item);
                    final Item snapshot = holder.findById(item.getId()).orElseThrow();

                    if (policy != LocalCachePolicy.AUTOMATIC) {
                        holder.pin(snapshot);
                    }
                    ids.add(item.getId());
                }
                assertEquals(size, CacheFixture.store(holder, Tier.LOCAL).size());
                final String name = "cache-snapshot-%s".formatted(policy.name().toLowerCase(Locale.ROOT));
                assertEquals(0, BenchmarkPhase.run(name, workers, operations, List.of(RunDatabaseBenchmark.pool(node)), index -> holder.findById(ids.get(index % size), Tier.LOCAL).orElseThrow()));
            }
        }
    }

    private static long gcTime() {
        return ManagementFactory.getGarbageCollectorMXBeans().stream().mapToLong(GarbageCollectorMXBean::getCollectionTime).sum();
    }

    private static long redisCommands(final Node node) {
        return node.redis.getCommands().info("stats").lines().filter(line -> line.startsWith("total_commands_processed:")).mapToLong(line -> Long.parseLong(line.substring("total_commands_processed:".length()))).findFirst().orElseThrow();
    }
}