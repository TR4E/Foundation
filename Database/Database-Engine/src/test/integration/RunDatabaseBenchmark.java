package me.trae.foundation.database.engine.integration;

import com.zaxxer.hikari.HikariDataSource;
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
import org.jooq.impl.DataSourceConnectionProvider;

import java.lang.management.ManagementFactory;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

public final class RunDatabaseBenchmark {

    private static final Set<Tier> DISTRIBUTED_TIERS = Set.of(Tier.LOCAL, Tier.POSTGRES, Tier.REDIS);
    private static final int[] WORKER_COUNTS = {1, 10, 100, 1_000};
    private static final int DATASET_SIZE = 2_000;

    public static void main(final String[] arguments) throws InterruptedException {
        final int size = arguments.length == 0 ? DATASET_SIZE : Integer.parseInt(arguments[0]);
        final int[] workerCounts = arguments.length == 0 ? WORKER_COUNTS : new int[]{1};

        System.err.printf("Java %s, processors %d, JVM flags %s, %d entities per phase%n", Runtime.version(),
                Runtime.getRuntime().availableProcessors(), ManagementFactory.getRuntimeMXBean().getInputArguments(), size);

        warmUp(Math.min(128, size));

        BenchmarkPhase.printHeader();

        for (final int workers : workerCounts) {
            runLocal(workers, size);
            runPostgres(workers, size);
            runDistributed(workers, size);
        }
    }

    private static void runLocal(final int workers, final int size) throws InterruptedException {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final ItemHolder holder = environment.open("benchmark", Set.of(Tier.LOCAL)).holder(TenantScope.SHARED, CoherenceScope.STANDALONE);

            for (int index = 0; index < size; index++) {
                EngineIntegrationEnvironment.save(holder, item(index));
            }

            BenchmarkPhase.run("local-warm-id", workers, size * 64, List.of(), index -> checkId(holder, index % size));
        }
    }

    private static void runPostgres(final int workers, final int size) throws InterruptedException {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open("benchmark", Set.of(Tier.POSTGRES));
            final ItemHolder holder = node.holder(TenantScope.SHARED, CoherenceScope.STANDALONE);

            seed(node, environment.namespace, size);

            BenchmarkPhase.run("postgres-id", workers, size, List.of(pool(node)), index -> checkId(holder, index));
        }
    }

    private static void runDistributed(final int workers, final int size) throws InterruptedException {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node first = environment.open("benchmark", DISTRIBUTED_TIERS);
            final Node second = environment.open("benchmark", DISTRIBUTED_TIERS);
            final List<ItemHolder> holders = List.of(first.holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED), second.holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED));
            final List<HikariPoolMXBean> pools = List.of(pool(first), pool(second));

            seed(first, environment.namespace, size);

            BenchmarkPhase.run("distributed-cold-id", workers, size, pools, index -> checkId(holders.get(index % 2), index));

            for (int index = 0; index < size; index++) {
                checkId(holders.get(index % 2), index);
            }

            BenchmarkPhase.run("distributed-warm-id", workers, size * 2, pools, index -> checkId(holders.get(index % 2), index % size));
            BenchmarkPhase.run("distributed-redis-index", workers, size, pools, index -> {
                final Item found = holders.get(index % 2).findByProperty(Properties.CODE, "code-%d".formatted(index), Tier.REDIS).orElseThrow();

                assertEquals(new UUID(0L, index), found.getId());
            });

            final int updates = size / 2;
            final int failed = BenchmarkPhase.run("distributed-indexed-update", workers, updates, pools, index -> EngineIntegrationEnvironment.update(holders.get(index % 2), new Item(new UUID(0L, index)), entry -> {
                entry.setGroup("after");
                entry.setCount(entry.getCount() + 1);
            }));

            final int committed = first.postgres.getContext().fetchSingle("select sum(count) from %s".formatted(environment.namespace)).get(0, Integer.class);

            System.err.printf("workers=%d updates acknowledged=%d committed=%d%n", workers, updates - failed, committed);
        }
    }

    private static void warmUp(final int size) {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open("warmup", DISTRIBUTED_TIERS);
            final ItemHolder holder = node.holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);

            seed(node, environment.namespace, size);

            for (int index = 0; index < size; index++) {
                checkId(holder, index);
                checkId(holder, index);

                EngineIntegrationEnvironment.update(holder, new Item(new UUID(0L, index)), entry -> entry.setCount(1));
            }
        }
    }

    private static void checkId(final ItemHolder holder, final int index) {
        final UUID id = new UUID(0L, index);

        assertEquals(id, holder.findById(id).orElseThrow().getId());
    }

    private static void seed(final Node node, final String namespace, final int size) {
        final Map<UUID, Item> itemMap = new LinkedHashMap<>();
        final PropertyRegistry<Item> registry = new PropertyRegistry<>(Item.class, Properties.class);
        final Storage<UUID, Item> storage = node.engine.getStorageProvider(Tier.POSTGRES).createEntityStorage(Item.class, namespace, registry.getPropertyMap(), TenantScope.SHARED);

        for (int index = 0; index < size; index++) {
            final Item item = item(index);

            itemMap.put(item.getId(), item);
        }

        storage.saveAll(itemMap);
    }

    static Item item(final int index) {
        final Item item = new Item(new UUID(0L, index));

        item.setCode("code-%d".formatted(index));
        item.setGroup("before");
        item.setCount(0);

        return item;
    }

    static HikariPoolMXBean pool(final Node node) {
        final DataSourceConnectionProvider provider = DataSourceConnectionProvider.class.cast(node.postgres.getContext().configuration().connectionProvider());

        return HikariDataSource.class.cast(provider.dataSource()).getHikariPoolMXBean();
    }
}