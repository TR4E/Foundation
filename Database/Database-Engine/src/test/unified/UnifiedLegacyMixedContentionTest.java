package me.trae.foundation.database.engine.integration;

import me.trae.foundation.database.api.coherence.CoherenceScope;
import me.trae.foundation.database.api.storage.IndexStorage;
import me.trae.foundation.database.api.storage.Storage;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Item;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.ItemHolder;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Node;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Properties;
import me.trae.foundation.database.engine.registry.PropertyRegistry;
import org.jooq.Record;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import static me.trae.foundation.database.engine.integration.RunDatabaseBenchmark.pool;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(120)
final class UnifiedLegacyMixedContentionTest {

    private static final Set<Tier> TIERS = Set.of(Tier.LOCAL, Tier.REDIS, Tier.POSTGRES);
    private static final int DISJOINT_KEYS = 24;
    private static final int CALLS = 960;

    @Test
    void mixedHotAndDisjointWorkReconcilesAuthoritativeRowsAndRedisIndexes() throws InterruptedException {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node first = environment.open("first", TIERS);
            final Node second = environment.open("second", TIERS);

            try (first.engine; second.engine) {
                final List<ItemHolder> holderList = List.of(first.holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED), second.holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED));

                for (int index = 0; index <= DISJOINT_KEYS; index++) {
                    EngineIntegrationEnvironment.save(holderList.getFirst(), item(index, "base"));
                    assertTrue(holderList.getLast().findById(id(index)).isPresent());
                }

                BenchmarkPhase.printHeader();
                assertEquals(0, BenchmarkPhase.run("reconstructed-mixed", 16, CALLS, List.of(pool(first), pool(second)), index -> act(holderList.get((index / 4) % 2), index)));

                final PropertyRegistry<Item> registry = new PropertyRegistry<>(Item.class, Properties.class);
                final Storage<UUID, Item> redis = second.engine.getStorageProvider(Tier.REDIS).createEntityStorage(Item.class, environment.namespace, registry.getPropertyMap(), TenantScope.SHARED);
                final IndexStorage index = second.engine.getStorageProvider(Tier.REDIS).createIndex(environment.namespace + ":index:category", TenantScope.SHARED);
                final Storage<String, UUID> unique = second.engine.getStorageProvider(Tier.REDIS).create(environment.namespace + ":index:code", TenantScope.SHARED);
                final int hot = CALLS / 4;

                for (int key = 0; key <= DISJOINT_KEYS; key++) {
                    final int expected = key == 0 ? hot : hot / DISJOINT_KEYS;
                    final String group = key == 0 ? "base" : "updated";
                    final Record row = first.postgres.getContext().fetchSingle("select count, category from {0} where id = {1}", DSL.name("public", environment.namespace), DSL.val(id(key)));
                    final Item cached = redis.get(id(key)).orElseThrow();

                    assertEquals(expected, row.get("count", Integer.class));
                    assertEquals(group, row.get("category", String.class));
                    assertEquals(expected, cached.getCount());
                    assertEquals(group, cached.getGroup());
                    assertTrue(index.get(group).contains(id(key)));
                }

                assertEquals(DISJOINT_KEYS + 1L, redis.size());
                assertEquals(DISJOINT_KEYS + 1L, first.postgres.getContext().fetchSingle("select count(*) from {0}", DSL.name("public", environment.namespace)).get(0, Long.class));
                assertEquals(DISJOINT_KEYS + 1L, unique.size());
                assertEquals(Set.of(id(0)), index.get("base"));
                assertEquals(DISJOINT_KEYS, index.get("updated").size());
                assertTrue(index.get("temporary").isEmpty());

                System.out.printf("reconstructed_oracle,%d,%d,%d,%d%n", hot, hot, hot, DISJOINT_KEYS + 1);
            }
        }
    }

    private static void act(final ItemHolder holder, final int index) {
        final Item disjoint = new Item(id(1 + (index / 4) % DISJOINT_KEYS));

        switch (index % 4) {
            case 0 -> EngineIntegrationEnvironment.update(holder, new Item(id(0)), item -> item.setCount(item.getCount() + 1));
            case 1 -> EngineIntegrationEnvironment.update(holder, disjoint, item -> {
                item.setCount(item.getCount() + 1);
                item.setGroup("updated");
            });

            case 2 -> {
                final Item observed = holder.findById(disjoint.getId()).orElseThrow();
                assertEquals(disjoint.getId(), observed.getId());
                assertTrue(observed.getCount() >= 0 && observed.getCount() <= CALLS / 4 / DISJOINT_KEYS);
                assertTrue(Set.of("base", "updated").contains(observed.getGroup()));
            }

            case 3 -> {
                final Item temporary = item(1_000 + index, "temporary");
                EngineIntegrationEnvironment.save(holder, temporary);
                assertEquals(temporary.getId(), holder.findByProperty(Properties.CODE, temporary.getCode()).orElseThrow().getId());
                EngineIntegrationEnvironment.delete(holder, temporary);
            }
        }
    }

    private static Item item(final int key, final String group) {
        final Item item = new Item(id(key));

        item.setCode("item-%d".formatted(key));
        item.setGroup(group);
        item.setCount(0);

        return item;
    }

    private static UUID id(final int key) {
        return new UUID(0L, key);
    }
}
