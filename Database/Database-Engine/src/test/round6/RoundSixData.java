package me.trae.foundation.database.engine.integration;

import lombok.experimental.UtilityClass;
import me.trae.foundation.database.api.storage.Storage;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.engine.holder.EntityHolder;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Item;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.ItemHolder;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Node;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.impl.DSL;

import java.lang.reflect.Field;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@UtilityClass
final class RoundSixData {

    static Storage<UUID, Item> store(final ItemHolder holder, final Tier tier) throws ReflectiveOperationException {
        return storageMap(holder).get(tier);
    }

    static void check(final Node node, final ItemHolder holder, final String table, final UUID id, final Item expected) throws ReflectiveOperationException {
        if (node.tiers.contains(Tier.POSTGRES)) {
            final DSLContext sql = node.postgres.getContext();
            final Record row = sql.fetchOne("select code, category, count from {0} where id = {1}", DSL.name("public", table), DSL.val(id));

            if (expected == null) {
                assertNull(row, "Deleted UUID remains in PostgreSQL");
            } else {
                assertNotNull(row);
                assertEquals(expected.getCode() == null ? null : "code:" + expected.getCode(), row.get("code", String.class));
                assertEquals(expected.getGroup(), row.get("category", String.class));
                assertEquals(expected.getCount(), row.get("count", Integer.class));
            }
        }

        for (final Tier tier : node.tiers) {
            if (tier == Tier.POSTGRES) {
                continue;
            }

            final Optional<Item> stored = store(holder, tier).get(id);
            if (expected == null) {
                assertTrue(stored.isEmpty(), "Deleted UUID remains in " + tier);
                continue;
            }

            final Item item = stored.orElseThrow();

            assertEquals(expected.getCode(), item.getCode(), tier.name());
            assertEquals(expected.getGroup(), item.getGroup(), tier.name());
            assertEquals(expected.getCount(), item.getCount(), tier.name());
            assertEquals(expected.getMemory(), item.getMemory(), tier.name());
        }
    }

    static int entries(final EntityHolder<?> holder, final String componentName, final String mapName) throws ReflectiveOperationException {
        final Object component = field(EntityHolder.class, holder, componentName);

        return Map.class.cast(field(component.getClass(), component, mapName)).size();
    }

    static int localIndexKeys(final EntityHolder<?> holder, final String mapName) throws ReflectiveOperationException {
        final Object registry = field(EntityHolder.class, holder, "indexRegistry");
        final Object stores = Map.class.cast(field(registry.getClass(), registry, mapName)).get(Tier.LOCAL);

        int keys = 0;

        if (stores instanceof final Map<?, ?> map) {
            for (final Object store : map.values()) {
                keys += Map.class.cast(field(store.getClass(), store, "map")).size();
            }
        }

        return keys;
    }

    static Object field(final Class<?> owner, final Object target, final String name) throws ReflectiveOperationException {
        final Field field = owner.getDeclaredField(name);

        field.setAccessible(true);

        return field.get(target);
    }

    @SuppressWarnings("unchecked")
    private static Map<Tier, Storage<UUID, Item>> storageMap(final ItemHolder holder) throws ReflectiveOperationException {
        return (Map<Tier, Storage<UUID, Item>>) field(EntityHolder.class, holder, "storages");
    }
}