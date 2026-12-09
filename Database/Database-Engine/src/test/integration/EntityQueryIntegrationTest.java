package me.trae.foundation.database.engine.integration;

import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.Setter;
import me.trae.foundation.database.api.cache.LocalCachePolicy;
import me.trae.foundation.database.api.coherence.CoherenceScope;
import me.trae.foundation.database.api.entity.Entity;
import me.trae.foundation.database.api.property.Property;
import me.trae.foundation.database.api.property.PropertyTag;
import me.trae.foundation.database.api.query.Condition;
import me.trae.foundation.database.api.query.Query;
import me.trae.foundation.database.api.query.Sort;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.engine.DatabaseEngine;
import me.trae.foundation.database.engine.holder.EntityHolder;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Item;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Node;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Properties;
import me.trae.foundation.database.postgres.schema.PostgresSchema;
import me.trae.foundation.database.postgres.storage.PostgresStorage;
import org.jooq.Configuration;
import org.jooq.ConnectionProvider;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.sql.Connection;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

final class EntityQueryIntegrationTest {

    private static final Property<JsonItem, String> UNREGISTERED = Property.create(JsonItem.class, String.class, "wrong", _ -> null, (_, _) -> {}, Collections.emptySet());

    @Test
    void decimalMapEqualityMatchesEntriesOneToOneInLocalAndPostgres() {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node postgres = environment.open("postgres", Set.of(Tier.POSTGRES));
            final Node local = environment.open("local", Set.of(Tier.LOCAL));

            try (final DatabaseEngine postgresEngine = postgres.engine; final DatabaseEngine localEngine = local.engine) {
                final Map<BigDecimal, String> first = this.decimalMap("1.0", "a", "1.00", "a", "1.000", "b");
                final Map<BigDecimal, String> second = this.decimalMap("1.0", "a", "1.00", "b", "1.000", "b");
                final Map<BigDecimal, String> reordered = this.decimalMap("1.0000", "b", "1.00000", "a", "1.000000", "a");
                final Map<BigDecimal, String> repeated = Map.of(new BigDecimal("2.0"), "a", new BigDecimal("2.00"), "a");
                final Map<BigDecimal, String> distinct = Map.of(new BigDecimal("2.0"), "a", new BigDecimal("2.00"), "b");
                final AtomicInteger borrows = this.trackBorrows(postgres);

                for (final Node node : List.of(local, postgres)) {
                    final EntityHolder<JsonItem> holder = new EntityHolder<>(node.engine, JsonItem.class, DecimalFields.class, environment.namespace, environment.namespace, node.tiers, TenantScope.SHARED, CoherenceScope.STANDALONE) {};
                    final List<Map<BigDecimal, String>> values = Arrays.asList(first, second, reordered, null, repeated, distinct);

                    for (int index = 0; index < values.size(); index++) {
                        final JsonItem item = new JsonItem(new UUID(0L, index + 1L));

                        item.setDecimals(values.get(index));
                        holder.save(item, () -> {}, error -> fail("Save failed", error));
                    }

                    borrows.set(0);

                    assertEquals(List.of(1L, 3L), this.ids(holder.findAllByCondition(DecimalFields.DECIMALS, Condition.equalTo(first))));

                    if (node == postgres) {
                        assertEquals(1, borrows.get());
                    }

                    assertEquals(List.of(2L, 5L, 6L), this.ids(holder.findAllByCondition(DecimalFields.DECIMALS, Condition.notEqualTo(first))));
                    assertEquals(List.of(2L), this.ids(holder.findAllByCondition(DecimalFields.DECIMALS, Condition.equalTo(second))));
                    assertEquals(List.of(5L), this.ids(holder.findAllByCondition(DecimalFields.DECIMALS, Condition.equalTo(repeated))));
                    assertEquals(List.of(6L), this.ids(holder.findAllByCondition(DecimalFields.DECIMALS, Condition.equalTo(distinct))));
                }
            }
        }
    }

    @Test
    void recordAndSerializableOperandsRemainDetached() {
        final List<Integer> levels = new ArrayList<>(List.of(8));
        final StringBuilder text = new StringBuilder("original");
        final Condition record = Condition.equalTo(new Details(levels));
        final Condition serializable = Condition.equalTo(text);

        levels.clear();
        text.setLength(0);
        Details.class.cast(record.getOperands().getFirst()).levels().clear();
        StringBuilder.class.cast(serializable.getOperands().getFirst()).setLength(0);

        assertEquals(List.of(8), Details.class.cast(record.getOperands().getFirst()).levels());
        assertEquals("original", serializable.getOperands().getFirst().toString());
        assertThrows(IllegalArgumentException.class, () -> Condition.equalTo(new Object()));
        assertThrows(IllegalArgumentException.class, () -> Condition.containsElement(42).validate(InvalidFields.LIST));
    }

    @Test
    void localConditionsAndExactIndexesPreserveOrderingAndIsolation() {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open("local", Set.of(Tier.LOCAL));

            try (final DatabaseEngine engine = node.engine) {
                final EntityHolder<Item> holder = node.holder(TenantScope.SHARED, CoherenceScope.STANDALONE);
                final Item first = this.item(1L, "Beta", 1);
                final Item second = this.item(2L, "alpha%_", 5);
                final Item third = this.item(3L, "beta", 5);
                final Item fourth = this.item(4L, "Gamma", null);

                EngineIntegrationEnvironment.save(holder, first);
                EngineIntegrationEnvironment.save(holder, second);
                EngineIntegrationEnvironment.save(holder, third);
                EngineIntegrationEnvironment.save(holder, fourth);

                final List<Integer> operand = new ArrayList<>(List.of(1, 5));
                final Query<Item> query = Query.<Item>create().where(Properties.COUNT, Condition.in(operand)).sort(Properties.COUNT, Sort.DESCENDING).sort(Properties.GROUP, Sort.ASCENDING);

                operand.clear();

                assertEquals(List.of(2L, 3L, 1L), this.ids(holder.findAllByQuery(query, Tier.LOCAL)));
                assertEquals(2L, holder.findByQuery(query).orElseThrow().getId().getLeastSignificantBits());
                assertNull(query.getLimit());
                assertEquals(3, holder.findAllByQuery(query).size());
                assertEquals(List.of(2L), this.ids(holder.findAllByCondition(Properties.GROUP, Condition.contains("%_"))));
                assertEquals(List.of(3L), this.ids(holder.findAllByCondition(Properties.GROUP, Condition.equalTo("beta"))));
                assertEquals(third.getId(), holder.findByProperty(Properties.GROUP, "beta").orElseThrow().getId());
                assertEquals(Set.of(third.getId()), Set.copyOf(holder.findAllByProperty(Properties.GROUP, "beta").stream().map(Item::getId).toList()));
                assertEquals(List.of(4L), this.ids(holder.findAllByCondition(Properties.COUNT, Condition.isNull())));
                assertEquals(List.of(1L, 2L, 3L), this.ids(holder.findAllByCondition(Properties.COUNT, Condition.notIn(Collections.emptyList()))));
                assertEquals(List.of(2L, 3L), this.ids(holder.findAllByQuery(Query.<Item>create().where(Properties.COUNT, Condition.equalTo(5)).orWhere(Properties.COUNT, Condition.isNull()).where(Properties.GROUP, Condition.startsWith("Z")))));
                assertTrue(holder.findByQuery(Query.<Item>create().where(Properties.COUNT, Condition.equalTo(99))).isEmpty());
                assertThrows(IllegalArgumentException.class, () -> holder.findAllByQuery(query, Tier.REDIS));
                assertThrows(IllegalArgumentException.class, () -> Query.<Item>create().limit(0));
                assertThrows(IllegalArgumentException.class, () -> Condition.contains("invalid").validate(Properties.COUNT));
                assertThrows(IllegalArgumentException.class, () -> Query.<Item>create().where(Properties.COUNT, Condition.in(Arrays.asList(1, null))));
                assertThrows(IllegalArgumentException.class, () -> Condition.between(5, 1));
                assertThrows(IllegalArgumentException.class, () -> new EntityHolder<>(engine, Item.class, InvalidFields.class, "invalid", "invalid", Set.of(Tier.LOCAL), TenantScope.SHARED, CoherenceScope.STANDALONE) {});

                final Item detached = holder.findByQuery(query).orElseThrow();

                detached.setGroup("mutated");

                assertEquals("alpha%_", holder.findById(second.getId()).orElseThrow().getGroup());
            }
        }
    }

    @Test
    void redisUsesItsIndexAndBatchesEntityReads() {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open("redis", Set.of(Tier.REDIS));

            try (final DatabaseEngine engine = node.engine) {
                final EntityHolder<Item> holder = node.holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
                final Item first = this.item(1L, "group", 1);
                final Item second = this.item(2L, "other", 2);
                final Item third = this.item(3L, "group", 3);

                EngineIntegrationEnvironment.save(holder, first);
                EngineIntegrationEnvironment.save(holder, second);
                EngineIntegrationEnvironment.save(holder, third);

                assertEquals(first.getId(), holder.findByProperty(Properties.CODE, first.getCode(), Tier.REDIS).orElseThrow().getId());

                final long batches = this.calls(node, "hmget");
                final long points = this.calls(node, "hget");

                assertEquals(List.of(1L, 3L), this.ids(holder.findAllByCondition(Properties.GROUP, Condition.equalTo("group"), Tier.REDIS)));
                assertEquals(1L, this.calls(node, "hmget") - batches);
                assertEquals(0L, this.calls(node, "hget") - points);
                assertEquals(1L, holder.findByCondition(Properties.GROUP, Condition.equalTo("group"), Tier.REDIS).orElseThrow().getId().getLeastSignificantBits());
                assertThrows(IllegalArgumentException.class, () -> holder.findAllByCondition(Properties.COUNT, Condition.greaterThan(0), Tier.REDIS));
                assertThrows(IllegalArgumentException.class, () -> holder.findAllByQuery(Query.<Item>create().where(Properties.GROUP, Condition.equalTo("group")).sort(Properties.COUNT, Sort.ASCENDING)));
            }
        }
    }

    @Test
    void postgresIsAuthoritativeAndReconstructsMemoryInOneBatch() {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open("postgres", Set.of(Tier.LOCAL, Tier.REDIS, Tier.POSTGRES));

            try (final DatabaseEngine engine = node.engine) {
                final EntityHolder<Item> holder = new EntityHolder<>(engine, Item.class, Properties.class, environment.namespace, environment.namespace, node.tiers, TenantScope.SHARED, CoherenceScope.DISTRIBUTED, LocalCachePolicy.MANUAL, Duration.ofMinutes(2L), Duration.ofMinutes(2L)) {};
                engine.registerHolder(holder);

                final Item first = this.item(1L, "group", 1);
                final Item second = this.item(2L, "group", 2);
                final Item third = this.item(3L, "group", 3);
                final PostgresSchema<Item> schema = new PostgresSchema<>(Item.class, "public", environment.namespace, TenantScope.SHARED, Map.of("code", Properties.CODE, "category", Properties.GROUP, "memory", Properties.MEMORY, "count", Properties.COUNT));

                EngineIntegrationEnvironment.save(holder, first);
                EngineIntegrationEnvironment.save(holder, second);

                new PostgresStorage<>(node.postgres, schema, "").save(third.getId(), third);

                final AtomicInteger borrows = this.trackBorrows(node);
                final long batches = this.calls(node, "hmget");
                final long points = this.calls(node, "hget");
                final Query<Item> query = Query.<Item>create().where(Properties.GROUP, Condition.equalTo("group")).where(Properties.COUNT, Condition.greaterThan(0)).sort(Properties.COUNT, Sort.DESCENDING);
                final List<Item> items = holder.findAllByQuery(query);

                assertEquals(1, borrows.get());
                assertEquals(1L, this.calls(node, "hmget") - batches);
                assertEquals(0L, this.calls(node, "hget") - points);
                assertEquals(List.of(3L, 2L, 1L), this.ids(items));
                assertNull(items.getFirst().getMemory());
                assertEquals(second.getMemory(), items.get(1).getMemory());
                assertFalse(holder.isPinnedById(second.getId()));

                holder.pin(items.get(1));

                assertTrue(holder.isPinnedById(second.getId()));
                assertThrows(IllegalArgumentException.class, () -> holder.findAllByQuery(query, Tier.REDIS));
                assertThrows(IllegalArgumentException.class, () -> holder.findAllByQuery(query, Tier.LOCAL));
                assertThrows(IllegalArgumentException.class, () -> holder.findAllByCondition(Properties.MEMORY, Condition.equalTo("note-1")));

                borrows.set(0);

                assertEquals(third.getId(), holder.findByQuery(query).orElseThrow().getId());
                assertEquals(1, borrows.get());
                assertNull(query.getLimit());
            }
        }
    }

    @Test
    void postgresHolderReturnsDetachedJsonObjects() {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open("json", Set.of(Tier.POSTGRES));

            try (final DatabaseEngine engine = node.engine) {
                final EntityHolder<JsonItem> holder = new EntityHolder<>(engine, JsonItem.class, JsonFields.class, environment.namespace, environment.namespace, node.tiers, TenantScope.SHARED, CoherenceScope.STANDALONE) {};
                final PostgresSchema<JsonItem> schema = new PostgresSchema<>(JsonItem.class, "public", environment.namespace, TenantScope.SHARED, Map.of("details", JsonFields.DETAILS));
                final JsonItem row = new JsonItem(UUID.randomUUID());

                row.setDetails(new Details(new ArrayList<>(List.of(8))));

                new PostgresStorage<>(node.postgres, schema, "").save(row.getId(), row);

                final Query<JsonItem> query = Query.<JsonItem>create().where(JsonFields.DETAILS, Condition.field(Integer.class, Condition.greaterThan(7), "levels", "0"));
                final JsonItem first = holder.findByQuery(query).orElseThrow();

                first.getDetails().levels().clear();

                assertEquals(List.of(8), holder.findByQuery(query, Tier.POSTGRES).orElseThrow().getDetails().levels());
                assertThrows(IllegalArgumentException.class, () -> holder.findAllByQuery(Query.<JsonItem>create().where(UNREGISTERED, Condition.isNull())));
            }
        }
    }

    private Item item(final long id, final String group, final Integer count) {
        final Item item = new Item(new UUID(0L, id));

        item.setCode("code-%d".formatted(id));
        item.setGroup(group);
        item.setCount(count);
        item.setMemory("note-%d".formatted(id));

        return item;
    }

    private List<Long> ids(final List<? extends Entity> items) {
        return items.stream().map(item -> item.getId().getLeastSignificantBits()).toList();
    }

    private Map<BigDecimal, String> decimalMap(final String firstKey, final String firstValue, final String secondKey, final String secondValue, final String thirdKey, final String thirdValue) {
        final LinkedHashMap<BigDecimal, String> map = new LinkedHashMap<>();

        map.put(new BigDecimal(firstKey), firstValue);
        map.put(new BigDecimal(secondKey), secondValue);
        map.put(new BigDecimal(thirdKey), thirdValue);

        return map;
    }

    private long calls(final Node node, final String command) {
        final String prefix = "cmdstat_%s:calls=".formatted(command);

        return node.redis.getCommands().info("commandstats").lines().filter(line -> line.startsWith(prefix)).mapToLong(line -> Long.parseLong(line.substring(prefix.length(), line.indexOf(',')))).findFirst().orElse(0L);
    }

    private AtomicInteger trackBorrows(final Node node) {
        final Configuration configuration = node.postgres.getContext().configuration();
        final ConnectionProvider delegate = configuration.connectionProvider();
        final AtomicInteger count = new AtomicInteger();

        configuration.set(new ConnectionProvider() {

            @Override
            public Connection acquire() {
                count.incrementAndGet();

                return delegate.acquire();
            }

            @Override
            public void release(final Connection connection) {
                delegate.release(connection);
            }
        });

        return count;
    }

    public static final class InvalidFields {

        public static final Property<Item, List<String>> LIST = Property.createList(Item.class, String.class, "list", _ -> Collections.emptyList(), (_, _) -> {}, Set.of(PropertyTag.INDEX_GROUP));
    }

    public static final class JsonFields {

        public static final Property<JsonItem, Details> DETAILS = Property.create(JsonItem.class, Details.class, "details", JsonItem::getDetails, JsonItem::setDetails, Collections.emptySet());
    }

    public static final class DecimalFields {

        public static final Property<JsonItem, Map<BigDecimal, String>> DECIMALS = Property.createMap(JsonItem.class, BigDecimal.class, String.class, "decimals", JsonItem::getDecimals, JsonItem::setDecimals, Collections.emptySet());
    }

    @RequiredArgsConstructor
    @Getter
    @Setter
    public static final class JsonItem implements Entity {

        private final UUID id;

        private Details details;
        private Map<BigDecimal, String> decimals;
    }

    public record Details(List<Integer> levels) {
    }
}