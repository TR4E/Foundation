package me.trae.foundation.database.postgres;

import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.Setter;
import me.trae.foundation.database.api.entity.Entity;
import me.trae.foundation.database.api.property.Property;
import me.trae.foundation.database.api.property.PropertyTag;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.postgres.driver.PostgresDriver;
import me.trae.foundation.database.postgres.schema.PostgresSchema;
import me.trae.foundation.database.postgres.storage.PostgresStorage;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class PostgresPropertyStorageTest {

    private static final Property<Item, List<String>> LABELS = Property.createList(Item.class, String.class, "labels", Item::getLabels, Item::setLabels, Collections.emptySet());
    private static final Property<Item, Set<Status>> STATUSES = Property.createSet(Item.class, Status.class, "statuses", Item::getStatuses, Item::setStatuses, Collections.emptySet());
    private static final Property<Item, Details> DETAILS = Property.create(Item.class, Details.class, "details", Item::getDetails, Item::setDetails, Collections.emptySet());
    private static final Property<Item, List<Details>> HISTORY = Property.createList(Item.class, Details.class, "history", Item::getHistory, Item::setHistory, Collections.emptySet());
    private static final Property<Item, Set<Details>> SNAPSHOTS = Property.createSet(Item.class, Details.class, "snapshots", Item::getSnapshots, Item::setSnapshots, Collections.emptySet());
    private static final Property<Item, Map<Details, BigDecimal>> AMOUNTS = Property.createMap(Item.class, Details.class, BigDecimal.class, "amounts", Item::getAmounts, Item::setAmounts, Collections.emptySet());
    private static final Property<Item, byte[]> BYTES = Property.create(Item.class, byte[].class, "bytes", Item::getBytes, Item::setBytes, Collections.emptySet());

    @Test
    void factoriesExposeDeclaredTypesAndAccessors() {
        final Set<PropertyTag> tags = new LinkedHashSet<>(Set.of(PropertyTag.MEMORY));
        final Property<Item, List<String>> property = Property.createList(Item.class, String.class, "labels", Item::getLabels, Item::setLabels, tags);
        final Item item = new Item(UUID.randomUUID());

        tags.clear();
        property.set(item, List.of("first", "second"));

        assertEquals(Set.of(PropertyTag.MEMORY), property.getTags());
        assertEquals(List.of("first", "second"), property.get(item));
        assertEquals(List.class, property.getStoredType());
        assertEquals(String.class, property.getElementType());
        assertEquals(Set.class, STATUSES.getStoredType());
        assertEquals(Status.class, STATUSES.getElementType());
        assertEquals(Map.class, AMOUNTS.getStoredType());
        assertEquals(Details.class, AMOUNTS.getKeyType());
        assertEquals(BigDecimal.class, AMOUNTS.getMapValueType());
        assertThrows(IllegalArgumentException.class, () -> Property.createList(Item.class, null, "invalid", _ -> Collections.emptyList(), (_, _) -> {}, Collections.emptySet()));
    }

    @Test
    void nativeArraysRoundTripThroughStorage() {
        try (final PostgresDriver driver = PostgresTestEnvironment.createDriver(1)) {
            driver.open();

            final Item item = new Item(UUID.randomUUID());
            final Map<String, Property<Item, ?>> properties = new HashMap<>(Map.of("labels", LABELS, "statuses", STATUSES));

            item.setLabels(Arrays.asList("a,b", null, "a,b", "{quoted}"));
            item.setStatuses(new LinkedHashSet<>(Arrays.asList(Status.READY, null)));
            this.addArray(properties, item, "booleans", Boolean.class, true);
            this.addArray(properties, item, "bytes", Byte.class, Byte.MIN_VALUE);
            this.addArray(properties, item, "shorts", Short.class, Short.MIN_VALUE);
            this.addArray(properties, item, "integers", Integer.class, Integer.MIN_VALUE);
            this.addArray(properties, item, "longs", Long.class, Long.MIN_VALUE);
            this.addArray(properties, item, "floats", Float.class, 1.25F);
            this.addArray(properties, item, "doubles", Double.class, 1.25D);
            this.addArray(properties, item, "decimals", BigDecimal.class, new BigDecimal("12345678901234567890.0002"));
            this.addArray(properties, item, "big_integers", BigInteger.class, new BigInteger("12345678901234567890"));
            this.addArray(properties, item, "uuids", UUID.class, UUID.randomUUID());
            this.addArray(properties, item, "instants", Instant.class, Instant.parse("2026-12-01T10:00:00.123456Z"));
            this.addArray(properties, item, "dates", LocalDate.class, LocalDate.parse("2026-12-01"));
            this.addArray(properties, item, "times", LocalTime.class, LocalTime.parse("10:00:00"));
            this.addArray(properties, item, "timestamps", LocalDateTime.class, LocalDateTime.parse("2026-12-01T10:00:00"));
            final OffsetDateTime offset = OffsetDateTime.parse("2026-12-01T10:00:00.123456-04:00");

            this.addArray(properties, item, "offsets", OffsetDateTime.class, offset);

            final PostgresSchema<Item> schema = this.createSchema(PostgresTestEnvironment.newTable(), properties);
            final PostgresStorage<Item> storage = new PostgresStorage<>(driver, schema, "");

            schema.initialize(driver);
            schema.initialize(driver);
            storage.save(item.getId(), item);

            final Item result = storage.get(item.getId()).orElseThrow();
            final List<?> offsets = result.getArrays().remove("offsets");

            assertEquals(item.getLabels(), result.getLabels());
            assertEquals(item.getStatuses(), result.getStatuses());
            assertEquals(offset.toInstant(), OffsetDateTime.class.cast(offsets.getFirst()).toInstant());
            assertNull(offsets.get(1));
            assertEquals(offset.toInstant(), OffsetDateTime.class.cast(offsets.getLast()).toInstant());

            item.getArrays().remove("offsets");

            assertEquals(item.getArrays(), result.getArrays());
            assertEquals("character varying[]", this.columnType(driver, schema, "labels"));
            assertEquals("integer[]", this.columnType(driver, schema, "integers"));
            assertEquals("uuid[]", this.columnType(driver, schema, "uuids"));
            assertTrue(storage.update(item.getId(), 1L, Map.of("labels", Collections.emptyList())));
            assertEquals(Collections.emptyList(), storage.get(item.getId()).orElseThrow().getLabels());
            assertTrue(storage.update(item.getId(), 2L, Collections.singletonMap("labels", null)));
            assertNull(storage.get(item.getId()).orElseThrow().getLabels());
        }
    }

    @Test
    void jsonbRoundTripsTypedObjectsCollectionsAndNulls() {
        try (final PostgresDriver driver = PostgresTestEnvironment.createDriver(1)) {
            driver.open();

            final PostgresSchema<Item> schema = this.createSchema(PostgresTestEnvironment.newTable(), Map.of("details", DETAILS, "history", HISTORY, "snapshots", SNAPSHOTS, "amounts", AMOUNTS));
            final PostgresStorage<Item> storage = new PostgresStorage<>(driver, schema, "");
            final Details details = new Details("first", OffsetDateTime.parse("2026-12-01T10:00:00.123456789+11:00"));
            final BigDecimal amount = new BigDecimal("1234567890.0000000000000000000123");
            final Item item = new Item(UUID.randomUUID());

            item.setDetails(details);
            item.setHistory(Arrays.asList(details, null, details));
            item.setSnapshots(new LinkedHashSet<>(Arrays.asList(details, null)));
            item.setAmounts(new LinkedHashMap<>());
            item.getAmounts().put(details, amount);
            item.getAmounts().put(null, null);

            schema.initialize(driver);
            storage.save(item.getId(), item);

            final Item result = storage.get(item.getId()).orElseThrow();

            assertEquals(details, result.getDetails());
            assertNotSame(details, result.getDetails());
            assertEquals(item.getHistory(), result.getHistory());
            assertEquals(item.getSnapshots(), result.getSnapshots());
            assertEquals(item.getAmounts(), result.getAmounts());
            assertEquals("jsonb", this.columnType(driver, schema, "details"));
            assertEquals("jsonb", this.columnType(driver, schema, "history"));
            assertEquals("jsonb", this.columnType(driver, schema, "snapshots"));
            assertEquals("jsonb", this.columnType(driver, schema, "amounts"));

            final Map<String, Object> changes = new HashMap<>(Map.of("history", Collections.emptyList(), "amounts", Collections.emptyMap()));

            changes.put("details", null);

            assertTrue(storage.update(item.getId(), 1L, changes));

            final Item updated = storage.get(item.getId()).orElseThrow();

            assertNull(updated.getDetails());
            assertEquals(Collections.emptyList(), updated.getHistory());
            assertEquals(Collections.emptyMap(), updated.getAmounts());
        }
    }

    @Test
    void legacyByteaRemainsReadableAfterTypeMismatch() {
        try (final PostgresDriver driver = PostgresTestEnvironment.createDriver(1)) {
            driver.open();

            final String table = PostgresTestEnvironment.newTable();
            final Item item = new Item(UUID.randomUUID());
            final PostgresSchema<Item> legacySchema = this.createSchema(table, Map.of("labels", this.legacyLabels(), "bytes", BYTES));
            final PostgresSchema<Item> typedSchema = this.createSchema(table, Map.of("labels", LABELS, "details", DETAILS, "bytes", BYTES));
            final PostgresStorage<Item> storage = new PostgresStorage<>(driver, legacySchema, "");

            item.setLabels(List.of("existing"));
            item.setBytes(new byte[]{1, 2, 3});

            legacySchema.initialize(driver);
            storage.save(item.getId(), item);

            final IllegalStateException mismatch = assertThrows(IllegalStateException.class, () -> typedSchema.initialize(driver));
            final Item restored = storage.get(item.getId()).orElseThrow();

            assertTrue(mismatch.getMessage().contains("bytea"));
            assertEquals("bytea", this.columnType(driver, legacySchema, "labels"));
            assertEquals("bytea", this.columnType(driver, legacySchema, "bytes"));
            assertEquals(item.getLabels(), restored.getLabels());
            assertArrayEquals(item.getBytes(), restored.getBytes());
            legacySchema.initialize(driver);
        }
    }

    private <Element> void addArray(final Map<String, Property<Item, ?>> properties, final Item item, final String name, final Class<Element> type, final Element value) {
        properties.put(name, Property.createList(Item.class, type, name, target -> {
            final List<?> elements = target.getArrays().get(name);
            if (elements == null) {
                return null;
            }

            final List<Element> result = new ArrayList<>(elements.size());

            elements.forEach(element -> result.add(type.cast(element)));

            return result;
        }, (target, elements) -> target.getArrays().put(name, elements), Collections.emptySet()));
        item.getArrays().put(name, Arrays.asList(value, null, value));
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private Property<Item, ?> legacyLabels() {
        return Property.create(Item.class, List.class, "labels", Item::getLabels, (item, labels) -> item.setLabels(labels), Collections.emptySet());
    }

    private PostgresSchema<Item> createSchema(final String table, final Map<String, Property<Item, ?>> properties) {
        return new PostgresSchema<>(Item.class, "public", table, TenantScope.SHARED, properties);
    }

    private String columnType(final PostgresDriver driver, final PostgresSchema<Item> schema, final String column) {
        return driver.getContext().fetchSingle("""
                SELECT pg_catalog.format_type(atttypid, NULL)
                FROM pg_catalog.pg_attribute
                WHERE attrelid = pg_catalog.to_regclass(?) AND attname = ?
                """, "public." + schema.getTableName(), column).get(0, String.class);
    }

    @RequiredArgsConstructor
    @Getter
    @Setter
    private static final class Item implements Entity {

        private final Map<String, List<?>> arrays = new HashMap<>();

        private final UUID id;

        private List<String> labels;
        private Set<Status> statuses;
        private Details details;
        private List<Details> history;
        private Set<Details> snapshots;
        private Map<Details, BigDecimal> amounts;
        private byte[] bytes;
    }

    private record Details(String name, OffsetDateTime at) {
    }

    private enum Status {

        READY;

        @Override
        public String toString() {
            return "ready";
        }
    }
}