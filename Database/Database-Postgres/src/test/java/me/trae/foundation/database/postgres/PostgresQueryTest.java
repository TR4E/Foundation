package me.trae.foundation.database.postgres;

import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.Setter;
import me.trae.foundation.database.api.entity.Entity;
import me.trae.foundation.database.api.property.Property;
import me.trae.foundation.database.api.query.Condition;
import me.trae.foundation.database.api.query.Query;
import me.trae.foundation.database.api.query.Sort;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.postgres.driver.PostgresDriver;
import me.trae.foundation.database.postgres.schema.PostgresSchema;
import me.trae.foundation.database.postgres.storage.PostgresStorage;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class PostgresQueryTest {

    private static final Property<Row, String> NAME = Property.create(Row.class, String.class, "name", Row::getName, Row::setName, Collections.emptySet());
    private static final Property<Row, Long> SCORE = Property.create(Row.class, Long.class, "score", Row::getScore, Row::setScore, Collections.emptySet());
    private static final Property<Row, Instant> RECORDED = Property.create(Row.class, Instant.class, "recorded", Row::getRecorded, Row::setRecorded, Collections.emptySet());
    private static final Property<Row, List<String>> ITEMS = Property.createList(Row.class, String.class, "items", Row::getItems, Row::setItems, Collections.emptySet());
    private static final Property<Row, Set<UUID>> FRIENDS = Property.createSet(Row.class, UUID.class, "friends", Row::getFriends, Row::setFriends, Collections.emptySet());
    private static final Property<Row, Set<Details>> HISTORY = Property.createSet(Row.class, Details.class, "history", Row::getHistory, Row::setHistory, Collections.emptySet());
    private static final Property<Row, Map<String, Long>> METRICS = Property.createMap(Row.class, String.class, Long.class, "metrics", Row::getMetrics, Row::setMetrics, Collections.emptySet());
    private static final Property<Row, Details> DETAILS = Property.create(Row.class, Details.class, "details", Row::getDetails, Row::setDetails, Collections.emptySet());

    @Test
    void scalarGroupingOrderingLimitsAndLiteralOperands() {
        try (final PostgresDriver driver = PostgresTestEnvironment.createDriver(1)) {
            driver.open();

            final PostgresSchema<Row> schema = this.schema(driver);
            final PostgresStorage<Row> storage = new PostgresStorage<>(driver, schema, "blue");
            final PostgresStorage<Row> other = new PostgresStorage<>(driver, schema, "red");
            final String literal = "%_' or true --";
            final Row first = this.row(1L, literal, 20L);
            final Row second = this.row(2L, "alpha", 20L);
            final Row third = this.row(3L, "Alpha", 10L);
            final Row fourth = this.row(4L, null, null);
            final Instant boundary = Instant.parse("2026-12-09T10:00:00.123456Z");

            first.setRecorded(boundary);
            second.setRecorded(boundary.plusSeconds(1L));
            third.setRecorded(boundary.minusSeconds(1L));

            storage.saveAll(Map.of(first.getId(), first, second.getId(), second, third.getId(), third, fourth.getId(), fourth));
            other.save(first.getId(), first);

            final Query<Row> query = Query.create(Row.class).where(SCORE, Condition.greaterThanOrEqualTo(20L))
                    .orWhere(Query.create(Row.class).where(SCORE, Condition.between(10L, 10L)).where(NAME, Condition.startsWith("A")))
                    .sort(SCORE, Sort.DESCENDING).sort(NAME, Sort.DESCENDING);

            assertEquals(List.of(2L, 1L, 3L), this.ids(storage, query));
            assertEquals(List.of(2L), this.ids(storage, query.limit(1)));
            assertEquals(0, query.getLimit());
            assertEquals(List.of(1L), this.ids(storage, Query.create(Row.class).where(NAME, Condition.contains("%_")).where(NAME, Condition.endsWith("--"))));
            assertEquals(List.of(1L), this.ids(storage, Query.create(Row.class).where(NAME, Condition.equalTo(literal))));
            assertEquals(List.of(2L, 3L), this.ids(storage, Query.create(Row.class).where(NAME, Condition.notEqualTo(literal))));
            assertEquals(List.of(3L), this.ids(storage, Query.create(Row.class).where(SCORE, Condition.lessThan(20L)).where(SCORE, Condition.greaterThan(0L))));
            assertEquals(List.of(1L, 2L, 3L), this.ids(storage, Query.create(Row.class).where(SCORE, Condition.lessThanOrEqualTo(20L))));
            assertEquals(List.of(3L), this.ids(storage, Query.create(Row.class).where(SCORE, Condition.in(List.of(10L, 11L)))));
            assertEquals(List.of(1L, 2L), this.ids(storage, Query.create(Row.class).where(SCORE, Condition.notIn(List.of(10L)))));
            assertEquals(Collections.emptyList(), this.ids(storage, Query.create(Row.class).where(SCORE, Condition.in(Collections.emptyList()))));
            assertEquals(List.of(1L, 2L, 3L), this.ids(storage, Query.create(Row.class).where(SCORE, Condition.notIn(Collections.emptyList()))));
            assertEquals(List.of(4L), this.ids(storage, Query.create(Row.class).where(NAME, Condition.isNull())));
            assertEquals(List.of(1L, 2L, 3L), this.ids(storage, Query.create(Row.class).where(NAME, Condition.isNotNull())));
            assertEquals(List.of(3L, 1L, 2L, 4L), this.ids(storage, Query.create(Row.class).sort(SCORE, Sort.ASCENDING)));
            assertEquals(List.of(1L, 2L), this.ids(storage, Query.create(Row.class).where(RECORDED, Condition.between(boundary, boundary.plusSeconds(1L)))));
            assertEquals(List.of(1L), this.ids(other, query));
        }
    }

    @Test
    void nativeArraysAndJsonCollectionsUseExactEquality() {
        try (final PostgresDriver driver = PostgresTestEnvironment.createDriver(1)) {
            driver.open();

            final PostgresStorage<Row> storage = new PostgresStorage<>(driver, this.schema(driver), "blue");
            final UUID one = new UUID(0L, 1L);
            final UUID two = new UUID(0L, 2L);
            final Details details = new Details("literal%_", Map.of("level", 8));
            final Details partial = new Details("literal%_", Collections.emptyMap());
            final Row first = this.row(1L, "one", 1L);
            final Row second = this.row(2L, "two", 2L);
            final Row third = this.row(3L, "three", 3L);
            final Row fourth = this.row(4L, "four", 4L);

            first.setItems(Arrays.asList("alpha", null, "alpha", "beta"));
            second.setItems(Arrays.asList("alpha", "beta", null));
            third.setItems(Collections.emptyList());
            first.setFriends(new LinkedHashSet<>(Arrays.asList(one, null, two)));
            second.setFriends(Set.of(one));
            first.setDetails(details);
            first.setHistory(new LinkedHashSet<>(Arrays.asList(details, null)));
            second.setHistory(Set.of(partial));
            first.setMetrics(new LinkedHashMap<>());
            first.getMetrics().put("kills", 4L);
            first.getMetrics().put("deaths", null);
            second.setMetrics(Map.of("kills", 3L, "deaths", 4L));
            third.setMetrics(Collections.emptyMap());

            storage.saveAll(Map.of(first.getId(), first, second.getId(), second, third.getId(), third, fourth.getId(), fourth));

            final List<String> operand = new ArrayList<>(first.getItems());
            final Query<Row> exact = Query.create(Row.class).where(ITEMS, Condition.equalTo(operand));
            final LinkedHashMap<String, Long> reversed = new LinkedHashMap<>(first.getMetrics());

            operand.clear();

            assertEquals(List.of(1L), this.ids(storage, exact));
            assertEquals(List.of(2L, 3L), this.ids(storage, Query.create(Row.class).where(ITEMS, Condition.notEqualTo(first.getItems()))));
            assertEquals(List.of(1L, 2L), this.ids(storage, Query.create(Row.class).where(ITEMS, Condition.containsElement(null))));
            assertEquals(List.of(1L, 2L), this.ids(storage, Query.create(Row.class).where(ITEMS, Condition.containsAll(Arrays.asList("beta", null)))));
            assertEquals(List.of(1L, 2L, 3L), this.ids(storage, Query.create(Row.class).where(ITEMS, Condition.containsAll(Collections.emptyList()))));
            assertEquals(List.of(1L, 2L), this.ids(storage, Query.create(Row.class).where(ITEMS, Condition.containsAny(Arrays.asList("absent", null)))));
            assertEquals(List.of(1L, 2L), this.ids(storage, Query.create(Row.class).where(ITEMS, Condition.containsAny(List.of("beta")))));
            assertEquals(Collections.emptyList(), this.ids(storage, Query.create(Row.class).where(ITEMS, Condition.containsAny(Collections.emptyList()))));
            assertEquals(List.of(3L), this.ids(storage, Query.create(Row.class).where(ITEMS, Condition.isEmpty())));
            assertEquals(List.of(1L, 2L), this.ids(storage, Query.create(Row.class).where(ITEMS, Condition.isNotEmpty())));
            assertEquals(List.of(1L), this.ids(storage, Query.create(Row.class).where(FRIENDS, Condition.equalTo(new LinkedHashSet<>(Arrays.asList(two, one, null))))));
            assertEquals(List.of(2L), this.ids(storage, Query.create(Row.class).where(FRIENDS, Condition.notEqualTo(first.getFriends()))));
            assertEquals(List.of(1L), this.ids(storage, Query.create(Row.class).where(FRIENDS, Condition.containsElement(two))));
            assertEquals(List.of(1L), this.ids(storage, Query.create(Row.class).where(HISTORY, Condition.equalTo(new LinkedHashSet<>(Arrays.asList(null, details))))));
            assertEquals(List.of(1L), this.ids(storage, Query.create(Row.class).where(HISTORY, Condition.containsElement(details))));
            assertEquals(List.of(2L), this.ids(storage, Query.create(Row.class).where(HISTORY, Condition.containsElement(partial))));
            assertEquals(List.of(1L, 2L), this.ids(storage, Query.create(Row.class).where(METRICS, Condition.containsKey("kills"))));
            assertEquals(List.of(1L, 2L), this.ids(storage, Query.create(Row.class).where(METRICS, Condition.containsValue(4L))));
            assertEquals(List.of(1L), this.ids(storage, Query.create(Row.class).where(METRICS, Condition.containsEntry("kills", 4L))));
            assertEquals(List.of(1L), this.ids(storage, Query.create(Row.class).where(METRICS, Condition.containsEntry("deaths", null))));
            assertEquals(List.of(1L), this.ids(storage, Query.create(Row.class).where(METRICS, Condition.equalTo(reversed.reversed()))));
            assertEquals(List.of(2L, 3L), this.ids(storage, Query.create(Row.class).where(METRICS, Condition.notEqualTo(first.getMetrics()))));
            assertEquals(List.of(3L), this.ids(storage, Query.create(Row.class).where(METRICS, Condition.isEmpty())));
        }
    }

    @Test
    void objectPathsSeparateMissingJsonNullAndSqlNull() {
        try (final PostgresDriver driver = PostgresTestEnvironment.createDriver(1)) {
            driver.open();

            final PostgresStorage<Row> storage = new PostgresStorage<>(driver, this.schema(driver), "blue");
            final Details populated = new Details("prefix%_", Map.of("level'} OR true --", 8));
            final Row first = this.row(1L, "one", 1L);
            final Row second = this.row(2L, "two", 2L);
            final Row third = this.row(3L, "three", 3L);
            final Row fourth = this.row(4L, "four", 4L);

            first.setDetails(populated);
            second.setDetails(new Details(null, Collections.emptyMap()));
            third.setDetails(new Details("other", Map.of("level'} OR true --", "8")));
            storage.saveAll(Map.of(first.getId(), first, second.getId(), second, third.getId(), third, fourth.getId(), fourth));

            assertEquals(List.of(1L), this.ids(storage, Query.create(Row.class).where(DETAILS, Condition.equalTo(populated))));
            assertEquals(List.of(2L, 3L), this.ids(storage, Query.create(Row.class).where(DETAILS, Condition.notEqualTo(populated))));
            assertEquals(List.of(1L), this.ids(storage, Query.create(Row.class).where(DETAILS, Condition.field(Integer.class, Condition.greaterThan(7), "attributes", "level'} OR true --"))));
            assertEquals(List.of(1L), this.ids(storage, Query.create(Row.class).where(DETAILS, Condition.field(int.class, Condition.equalTo(8), "attributes", "level'} OR true --"))));
            assertEquals(List.of(1L), this.ids(storage, Query.create(Row.class).where(DETAILS, Condition.field(String.class, Condition.contains("%_"), "name"))));
            assertEquals(List.of(2L), this.ids(storage, Query.create(Row.class).where(DETAILS, Condition.field(String.class, Condition.isNull(), "name"))));
            assertEquals(List.of(1L, 3L), this.ids(storage, Query.create(Row.class).where(DETAILS, Condition.field(String.class, Condition.isNotNull(), "name"))));
            assertEquals(Collections.emptyList(), this.ids(storage, Query.create(Row.class).where(DETAILS, Condition.field(String.class, Condition.isNull(), "absent"))));
            assertEquals(List.of(4L), this.ids(storage, Query.create(Row.class).where(DETAILS, Condition.isNull())));
            assertThrows(IllegalArgumentException.class, () -> storage.findBy("details", populated));
        }
    }

    @Test
    void structuredJsonPathsAgreeWithTheCachePredicate() {
        try (final PostgresDriver driver = PostgresTestEnvironment.createDriver(1)) {
            driver.open();

            final PostgresStorage<Row> storage = new PostgresStorage<>(driver, this.schema(driver), "blue");
            final Row row = new Row(new UUID(0L, 1L));
            final OffsetDateTime time = OffsetDateTime.parse("2026-01-01T10:00:00+10:00");
            final Map<String, Object> attributes = new LinkedHashMap<>();

            attributes.put("ordered", new LinkedHashSet<>(List.of("first", "last")));
            attributes.put("array", new int[]{2, 4});
            attributes.put("bytes", new byte[]{1, 2});
            attributes.put("characters", new char[]{'a', 'b'});
            attributes.put("nested", new Details("child", Collections.emptyMap()));
            attributes.put("nullValue", null);
            attributes.put("time", time);
            row.setDetails(new Details("parent", attributes));
            storage.save(row.getId(), row);

            final Query<Row> matches = Query.create(Row.class).where(DETAILS, Condition.field(String.class, Condition.equalTo("last"), "attributes", "ordered", "-1")).where(DETAILS, Condition.field(Long.class, Condition.between(3L, 5L), "attributes", "array", "1")).where(DETAILS, Condition.field(Long.class, Condition.in(List.of(4L)), "attributes", "array", "1")).where(DETAILS, Condition.field(String.class, Condition.equalTo("AQI="), "attributes", "bytes")).where(DETAILS, Condition.field(String.class, Condition.equalTo("ab"), "attributes", "characters")).where(DETAILS, Condition.field(String.class, Condition.equalTo("child"), "attributes", "nested", "name")).where(DETAILS, Condition.field(String.class, Condition.isNull(), "attributes", "nullValue")).where(DETAILS, Condition.field(OffsetDateTime.class, Condition.equalTo(time), "attributes", "time"));
            final Query<Row> missing = Query.create(Row.class).where(DETAILS, Condition.field(String.class, Condition.isNull(), "attributes", "missing")).orWhere(DETAILS, Condition.field(Integer.class, Condition.isNotNull(), "attributes", "bytes", "0")).orWhere(DETAILS, Condition.field(OffsetDateTime.class, Condition.equalTo(time.withOffsetSameInstant(ZoneOffset.UTC)), "attributes", "time"));

            assertTrue(matches.matches(row));
            assertEquals(List.of(1L), this.ids(storage, matches));
            assertFalse(missing.matches(row));
            assertEquals(Collections.emptyList(), this.ids(storage, missing));
        }
    }

    @Test
    void opaqueCollectionsAndConverterOrderingAreRejected() {
        try (final PostgresDriver driver = PostgresTestEnvironment.createDriver(1)) {
            driver.open();

            final PostgresStorage<PostgresTestEnvironment.Item> converted = PostgresTestEnvironment.createStorage(driver, PostgresTestEnvironment.newTable(), TenantScope.SHARED, "");
            final PostgresTestEnvironment.Item item = new PostgresTestEnvironment.Item("literal");

            converted.save(item.getId(), item);

            final Query<PostgresTestEnvironment.Item> exact = Query.create(PostgresTestEnvironment.Item.class).where(PostgresTestEnvironment.LABEL, Condition.equalTo(new StringBuilder("literal")));

            assertEquals(item.getId(), converted.findAllByQuery(exact).getFirst().getId());
            assertEquals(item.getId(), converted.findBy("label", new StringBuilder("literal")).orElseThrow().getId());
            assertThrows(IllegalArgumentException.class, () -> Query.create(PostgresTestEnvironment.Item.class).where(PostgresTestEnvironment.LABEL, Condition.greaterThan(new StringBuilder("a"))));

            final Property<Row, List<String>> legacy = this.legacyItems();
            final PostgresSchema<Row> schema = new PostgresSchema<>(Row.class, "public", PostgresTestEnvironment.newTable(), TenantScope.SHARED, Map.of("items", legacy));
            final PostgresStorage<Row> storage = new PostgresStorage<>(driver, schema, "");

            schema.initialize(driver);

            assertThrows(IllegalArgumentException.class, () -> this.ids(storage, Query.create(Row.class).where(legacy, Condition.equalTo(List.of("raw")))));
        }
    }

    private PostgresSchema<Row> schema(final PostgresDriver driver) {
        final PostgresSchema<Row> schema = new PostgresSchema<>(Row.class, "public", PostgresTestEnvironment.newTable(), TenantScope.ISOLATED, Map.of("name", NAME, "score", SCORE, "recorded", RECORDED, "items", ITEMS, "friends", FRIENDS, "history", HISTORY, "metrics", METRICS, "details", DETAILS));

        schema.initialize(driver);

        return schema;
    }

    private Row row(final long id, final String name, final Long score) {
        final Row row = new Row(new UUID(0L, id));

        row.setName(name);
        row.setScore(score);

        return row;
    }

    private List<Long> ids(final PostgresStorage<Row> storage, final Query<Row> query) {
        return storage.findAllByQuery(query).stream().map(row -> row.getId().getLeastSignificantBits()).toList();
    }

    @SuppressWarnings("unchecked")
    private Property<Row, List<String>> legacyItems() {
        final Class<List<String>> type = (Class<List<String>>) (Class<?>) List.class;

        return Property.create(Row.class, type, "items", Row::getItems, Row::setItems, Collections.emptySet());
    }

    @RequiredArgsConstructor
    @Getter
    @Setter
    private static final class Row implements Entity {

        private final UUID id;

        private String name;
        private Long score;
        private Instant recorded;
        private List<String> items;
        private Set<UUID> friends;
        private Set<Details> history;
        private Map<String, Long> metrics;
        private Details details;
    }

    private record Details(String name, Map<String, Object> attributes) {
    }
}