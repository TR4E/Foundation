package me.trae.foundation.database.postgres;

import me.trae.foundation.database.api.storage.PersistentStorage;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.postgres.PostgresTestEnvironment.Item;
import me.trae.foundation.database.postgres.driver.PostgresDriver;
import me.trae.foundation.database.postgres.storage.PostgresStorage;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(20)
final class PostgresStorageTest {

    @Test
    void bulkInsertAndDeleteRoundTripConvertedAndNullValues() {
        try (final PostgresDriver driver = PostgresTestEnvironment.createDriver(2)) {
            driver.open();

            final String table = PostgresTestEnvironment.newTable();

            try {
                final PostgresStorage<Item> storage = PostgresTestEnvironment.createStorage(driver, table, TenantScope.SHARED, "first");
                final Item first = new Item("converted");
                final Item second = new Item(UUID.randomUUID());

                first.setMemory("cache only");
                storage.saveAll(Map.of(first.getId(), first, second.getId(), second));

                final Map<UUID, Item> fetched = storage.getAll(List.of(first.getId(), first.getId(), second.getId(), UUID.randomUUID()));

                assertEquals(Set.of(first.getId(), second.getId()), fetched.keySet());
                assertEquals("converted", fetched.get(first.getId()).getLabel().toString());
                assertNull(fetched.get(first.getId()).getMemory());
                assertNull(fetched.get(second.getId()).getLabel());
                assertEquals(second.getId(), storage.findBy("label", null).orElseThrow().getId());
                assertEquals(first.getId(), storage.findBy("label", new StringBuilder("converted")).orElseThrow().getId());
                assertThrows(IllegalArgumentException.class, () -> storage.findBy("memory", "cache only"));

                final Item duplicate = new Item("converted");
                final Item fresh = new Item("fresh");

                final LinkedHashMap<UUID, Item> batch = new LinkedHashMap<>();

                batch.put(fresh.getId(), fresh);
                batch.put(duplicate.getId(), duplicate);

                assertThrows(DataAccessException.class, () -> storage.saveAll(batch));
                assertFalse(storage.contains(fresh.getId()));
                assertEquals(2L, storage.size());

                storage.deleteAll(List.of(first.getId(), second.getId(), UUID.randomUUID()));

                assertEquals(0L, storage.size());
            } finally {
                driver.getContext().dropTableIfExists(DSL.name("public", table)).execute();
            }
        }
    }

    @Test
    void optimisticRevisionAllowsOnlyOneWriterFromTheSameSnapshot() {
        try (final PostgresDriver driver = PostgresTestEnvironment.createDriver(2)) {
            driver.open();

            final String table = PostgresTestEnvironment.newTable();

            try {
                final PostgresStorage<Item> first = PostgresTestEnvironment.createStorage(driver, table, TenantScope.SHARED, "first");
                final PostgresStorage<Item> second = PostgresTestEnvironment.createStorage(driver, table, TenantScope.SHARED, "second");
                final Item item = new Item("original");
                final UUID id = item.getId();

                first.save(id, item);

                final PersistentStorage.Snapshot<Item> firstRead = first.getSnapshot(id).orElseThrow();
                final PersistentStorage.Snapshot<Item> secondRead = second.getSnapshot(id).orElseThrow();

                assertEquals(1L, firstRead.revision());
                assertEquals(firstRead.revision(), secondRead.revision());
                assertTrue(first.update(id, firstRead.revision(), Map.of("label", new StringBuilder("winner"))));
                assertFalse(second.update(id, secondRead.revision(), Map.of("label", new StringBuilder("stale"))));
                assertFalse(second.delete(id, secondRead.revision()));
                assertEquals("winner", second.get(id).orElseThrow().getLabel().toString());
                assertTrue(second.delete(id, secondRead.revision() + 1L));
                assertTrue(first.get(id).isEmpty());
            } finally {
                driver.getContext().dropTableIfExists(DSL.name("public", table)).execute();
            }
        }
    }

    @Test
    void isolatedTenantsCanReuseIdsAndUniqueValues() {
        try (final PostgresDriver driver = PostgresTestEnvironment.createDriver(2)) {
            driver.open();

            final String table = PostgresTestEnvironment.newTable();

            try {
                final PostgresStorage<Item> first = PostgresTestEnvironment.createStorage(driver, table, TenantScope.ISOLATED, "first");
                final PostgresStorage<Item> second = PostgresTestEnvironment.createStorage(driver, table, TenantScope.ISOLATED, "second");
                final Item item = new Item("common");

                first.save(item.getId(), item);

                assertTrue(second.findAllBy("label", item.getLabel()).isEmpty());

                second.save(item.getId(), item);
                first.delete(item.getId());

                assertTrue(first.get(item.getId()).isEmpty());
                assertEquals(item.getId(), second.findBy("label", item.getLabel()).orElseThrow().getId());
                assertThrows(IllegalStateException.class, () -> PostgresTestEnvironment.createStorage(driver, table, TenantScope.SHARED, "first"));
            } finally {
                driver.getContext().dropTableIfExists(DSL.name("public", table)).execute();
            }
        }
    }
}