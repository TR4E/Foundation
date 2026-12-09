package me.trae.foundation.database.engine.integration;

import com.zaxxer.hikari.HikariPoolMXBean;
import me.trae.foundation.database.api.coherence.CoherenceScope;
import me.trae.foundation.database.api.storage.Storage;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Item;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.ItemHolder;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Node;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Properties;
import me.trae.foundation.database.engine.registry.PropertyRegistry;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

public final class RunMutationBenchmark {

    private static final Set<Tier> DISTRIBUTED_TIERS = Set.of(Tier.LOCAL, Tier.REDIS, Tier.POSTGRES);
    private static final int[] WORKER_COUNTS = {1, 10, 100, 1_000};
    private static final int OPERATIONS = 1_000;
    private static final int BATCH_SIZE = 8;

    public static void main(final String[] arguments) throws InterruptedException {
        final int operations = arguments.length == 0 ? OPERATIONS : Integer.parseInt(arguments[0]);
        final int[] workerCounts = arguments.length == 0 ? WORKER_COUNTS : new int[]{1};

        System.err.printf("Java %s, processors %d, JVM flags %s, %d operations per phase, %d rows per bulk call%n", Runtime.version(),
                Runtime.getRuntime().availableProcessors(), ManagementFactory.getRuntimeMXBean().getInputArguments(), operations, BATCH_SIZE);

        warmUp(Math.min(32, operations));

        BenchmarkPhase.printHeader();

        for (final int workers : workerCounts) {
            distributed(workers, operations);
            bulk(workers, operations, Tier.POSTGRES);
            bulk(workers, operations, Tier.REDIS);
        }
    }

    private static void distributed(final int workers, final int operations) throws InterruptedException {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node first = environment.open("first", DISTRIBUTED_TIERS);
            final Node second = environment.open("second", DISTRIBUTED_TIERS);
            final List<ItemHolder> holders = List.of(first.holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED), second.holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED));
            final List<HikariPoolMXBean> pools = List.of(RunDatabaseBenchmark.pool(first), RunDatabaseBenchmark.pool(second));
            final List<Item> items = new ArrayList<>(operations);

            for (int index = 0; index < operations; index++) {
                items.add(RunDatabaseBenchmark.item(index));
            }

            final int createErrors = BenchmarkPhase.run("distributed-create", workers, operations, pools, index -> EngineIntegrationEnvironment.save(holders.get(index % 2), items.get(index)));

            assertEquals(operations - createErrors, rowCount(first, environment.namespace));

            final int deleteErrors = BenchmarkPhase.run("distributed-delete", workers, operations, pools, index -> EngineIntegrationEnvironment.delete(holders.get(index % 2), items.get(index)));

            assertEquals(0, rowCount(first, environment.namespace));

            System.err.printf("workers=%d create errors=%d delete errors=%d persisted rows remaining=0%n", workers, createErrors, deleteErrors);
        }
    }

    private static void bulk(final int workers, final int operations, final Tier tier) throws InterruptedException {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node first = environment.open("first", Set.of(tier));
            final Node second = environment.open("second", Set.of(tier));
            final PropertyRegistry<Item> properties = new PropertyRegistry<>(Item.class, Properties.class);
            final List<Storage<UUID, Item>> storages = List.of(
                    first.engine.getStorageProvider(tier).createEntityStorage(Item.class, environment.namespace, properties.getPropertyMap(), TenantScope.SHARED),
                    second.engine.getStorageProvider(tier).createEntityStorage(Item.class, environment.namespace, properties.getPropertyMap(), TenantScope.SHARED)
            );
            final List<HikariPoolMXBean> pools = tier == Tier.POSTGRES ? List.of(RunDatabaseBenchmark.pool(first), RunDatabaseBenchmark.pool(second)) : List.of();
            final String name = tier == Tier.POSTGRES ? "postgres" : "redis";
            final List<Map<UUID, Item>> batches = new ArrayList<>(operations);

            for (int index = 0; index < operations; index++) {
                final LinkedHashMap<UUID, Item> batch = new LinkedHashMap<>();

                for (int row = 0; row < BATCH_SIZE; row++) {
                    final Item item = RunDatabaseBenchmark.item(index * BATCH_SIZE + row);

                    batch.put(item.getId(), item);
                }

                batches.add(batch);
            }

            final int errors = BenchmarkPhase.run("%s-bulk-insert".formatted(name), workers, operations, pools, index -> storages.get(index % 2).saveAll(batches.get(index)));

            assertEquals((operations - errors) * (long) BATCH_SIZE, storages.getFirst().size());

            BenchmarkPhase.run("%s-bulk-delete".formatted(name), workers, operations, pools, index -> storages.get(index % 2).deleteAll(batches.get(index).keySet()));

            assertEquals(0L, storages.getLast().size());
        }
    }

    private static int rowCount(final Node node, final String table) {
        return node.postgres.getContext().fetchSingle("select count(*) from %s".formatted(table)).get(0, Integer.class);
    }

    private static void warmUp(final int operations) {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final ItemHolder holder = environment.open("warmup", DISTRIBUTED_TIERS).holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);

            for (int index = 0; index < operations; index++) {
                final Item item = RunDatabaseBenchmark.item(index);

                EngineIntegrationEnvironment.save(holder, item);
                EngineIntegrationEnvironment.delete(holder, item);
            }
        }
    }
}