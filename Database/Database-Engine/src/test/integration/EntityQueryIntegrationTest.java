package me.trae.foundation.database.engine.integration;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.Setter;
import me.trae.foundation.database.api.cache.LocalCachePolicy;
import me.trae.foundation.database.api.coherence.CoherenceScope;
import me.trae.foundation.database.api.converter.ValueConverter;
import me.trae.foundation.database.api.entity.Entity;
import me.trae.foundation.database.api.property.Property;
import me.trae.foundation.database.api.property.PropertyTag;
import me.trae.foundation.database.api.query.Condition;
import me.trae.foundation.database.api.query.Query;
import me.trae.foundation.database.api.query.Sort;
import me.trae.foundation.database.api.storage.ExpiringStorage;
import me.trae.foundation.database.api.storage.Storage;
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
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.JsonGenerator;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.ValueSerializer;
import tools.jackson.databind.annotation.JsonDeserialize;
import tools.jackson.databind.annotation.JsonSerialize;

import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.ConcurrentModificationException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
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
    void queryRequiresAnEntityTypeAndRejectsAnIncompatibleGroup() {
        assertThrows(IllegalArgumentException.class, () -> Query.create(null));

        final Query<Item> query = Query.create(Item.class);
        final Query<JsonItem> wrong = Query.create(JsonItem.class).where(JsonFields.DETAILS, Condition.isNull());

        assertEquals(Item.class, query.getEntityType());
        assertEquals(0, query.getLimit());
        assertEquals(2, query.limit(2).getLimit());
        assertEquals(0, query.getLimit());

        final InvocationTargetException failure = assertThrows(InvocationTargetException.class, () -> Query.class.getMethod("where", Query.class).invoke(query, wrong));

        assertInstanceOf(IllegalArgumentException.class, failure.getCause());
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
                final Query<Item> query = Query.create(Item.class).where(Properties.COUNT, Condition.in(operand)).sort(Properties.COUNT, Sort.DESCENDING).sort(Properties.GROUP, Sort.ASCENDING);

                operand.clear();

                assertEquals(List.of(2L, 3L, 1L), this.ids(holder.findAllByQuery(query, Tier.LOCAL)));
                assertEquals(2L, holder.findByQuery(query).orElseThrow().getId().getLeastSignificantBits());
                assertEquals(0, query.getLimit());
                assertEquals(3, holder.findAllByQuery(query).size());
                assertEquals(List.of(2L), this.ids(holder.findAllByCondition(Properties.GROUP, Condition.contains("%_"))));
                assertEquals(List.of(3L), this.ids(holder.findAllByCondition(Properties.GROUP, Condition.equalTo("beta"))));
                assertEquals(third.getId(), holder.findByProperty(Properties.GROUP, "beta").orElseThrow().getId());
                assertEquals(Set.of(third.getId()), Set.copyOf(holder.findAllByProperty(Properties.GROUP, "beta").stream().map(Item::getId).toList()));
                assertEquals(List.of(4L), this.ids(holder.findAllByCondition(Properties.COUNT, Condition.isNull())));
                assertEquals(fourth.getId(), holder.findByProperty(Properties.COUNT, null, Tier.LOCAL).orElseThrow().getId());
                assertEquals(List.of(4L), this.ids(holder.findAllByProperty(Properties.COUNT, null, Tier.LOCAL).stream().toList()));
                assertEquals(first.getId(), holder.findByCondition(Properties.COUNT, Condition.equalTo(1), Tier.LOCAL).orElseThrow().getId());
                assertEquals(List.of(1L, 2L, 3L), this.ids(holder.findAllByCondition(Properties.COUNT, Condition.notIn(Collections.emptyList()))));
                assertEquals(List.of(2L, 3L), this.ids(holder.findAllByQuery(Query.create(Item.class).where(Properties.COUNT, Condition.equalTo(5)).orWhere(Properties.COUNT, Condition.isNull()).where(Properties.GROUP, Condition.startsWith("Z")))));
                assertTrue(holder.findByQuery(Query.create(Item.class).where(Properties.COUNT, Condition.equalTo(99))).isEmpty());
                assertThrows(IllegalArgumentException.class, () -> holder.findAllByQuery(query, Tier.REDIS));
                assertThrows(IllegalArgumentException.class, () -> Query.create(Item.class).limit(0));
                assertThrows(IllegalArgumentException.class, () -> Condition.contains("invalid").validate(Properties.COUNT));
                assertThrows(IllegalArgumentException.class, () -> Query.create(Item.class).where(Properties.COUNT, Condition.in(Arrays.asList(1, null))));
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
                assertEquals(List.of(1L, 2L, 3L), this.ids(holder.findAllByCondition(Properties.COUNT, Condition.greaterThan(0), Tier.REDIS)));
                assertEquals(List.of(1L, 3L), this.ids(holder.findAllByQuery(Query.create(Item.class).where(Properties.GROUP, Condition.equalTo("group")).sort(Properties.COUNT, Sort.ASCENDING))));

                final long indexedScans = this.calls(node, "hscan");
                final Query<Item> indexedAlternatives = Query.create(Item.class).where(Properties.GROUP, Condition.equalTo("group")).orWhere(Query.create(Item.class).where(Properties.CODE, Condition.equalTo(first.getCode())));

                assertEquals(List.of(1L, 3L), this.ids(holder.findAllByQuery(indexedAlternatives, Tier.REDIS)));
                assertEquals(indexedScans, this.calls(node, "hscan"));

                node.redis.getCommands().configSet("hash-max-listpack-entries", "1");

                final Storage<UUID, Item> storage = engine.getStorageProvider(Tier.REDIS).createEntityStorage(Item.class, environment.namespace, Map.of("code", Properties.CODE, "category", Properties.GROUP, "memory", Properties.MEMORY, "count", Properties.COUNT), TenantScope.SHARED);
                final Map<UUID, Item> rows = new LinkedHashMap<>();

                for (int index = 100; index < 260; index++) {
                    final Item row = this.item(index, "scan", index == 100 ? null : index);

                    rows.put(row.getId(), row);
                }

                storage.saveAll(rows);

                final long scans = this.calls(node, "hscan");
                final Query<Item> query = Query.create(Item.class).where(Query.create(Item.class).where(Properties.COUNT, Condition.greaterThanOrEqualTo(101)).orWhere(Properties.COUNT, Condition.isNull())).sort(Properties.COUNT, Sort.DESCENDING);

                assertEquals(160, holder.findAllByQuery(query, Tier.REDIS).size());
                assertTrue(this.calls(node, "hscan") - scans > 1);
                assertEquals(List.of(259L, 258L), this.ids(holder.findAllByQuery(query.limit(2), Tier.REDIS)));
                assertEquals(new UUID(0L, 259L), holder.findByQuery(query, Tier.REDIS).orElseThrow().getId());
                assertEquals(new UUID(0L, 100L), holder.findByProperty(Properties.COUNT, null, Tier.REDIS).orElseThrow().getId());
                assertEquals(List.of(100L), this.ids(holder.findAllByProperty(Properties.COUNT, null, Tier.REDIS).stream().toList()));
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
                final Query<Item> query = Query.create(Item.class).where(Properties.GROUP, Condition.equalTo("group")).where(Properties.COUNT, Condition.greaterThan(0)).sort(Properties.COUNT, Sort.DESCENDING);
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
                assertEquals(List.of(2L, 1L), this.ids(holder.findAllByQuery(query, Tier.REDIS)));
                assertEquals(List.of(2L), this.ids(holder.findAllByQuery(query, Tier.LOCAL)));
                assertEquals(List.of(2L, 1L), this.ids(holder.findAllByQuery(query, Set.of(Tier.LOCAL, Tier.REDIS))));
                assertEquals(List.of(1L), this.ids(holder.findAllByCondition(Properties.MEMORY, Condition.equalTo("note-1"))));
                assertThrows(IllegalArgumentException.class, () -> holder.findAllByCondition(Properties.MEMORY, Condition.equalTo("note-1"), Tier.POSTGRES));
                assertEquals(second.getId(), holder.findByProperty(Properties.COUNT, 2, Tier.LOCAL).orElseThrow().getId());
                assertEquals(second.getId(), holder.findByProperty(Properties.COUNT, 2, Tier.REDIS).orElseThrow().getId());
                assertEquals(third.getId(), holder.findByProperty(Properties.COUNT, 3, Tier.POSTGRES).orElseThrow().getId());
                assertEquals(List.of(3L), this.ids(holder.findAllByProperty(Properties.COUNT, 3, Tier.POSTGRES).stream().toList()));
                assertEquals(List.of(3L), this.ids(holder.findAllByCondition(Properties.COUNT, Condition.equalTo(3), Tier.POSTGRES)));
                assertEquals(third.getId(), holder.findByCondition(Properties.COUNT, Condition.equalTo(3), Tier.POSTGRES).orElseThrow().getId());

                borrows.set(0);

                assertEquals(third.getId(), holder.findByQuery(query).orElseThrow().getId());
                assertEquals(1, borrows.get());
                assertEquals(0, query.getLimit());

                final Storage<UUID, Item> redis = engine.getStorageProvider(Tier.REDIS).createEntityStorage(Item.class, environment.namespace, Map.of("code", Properties.CODE, "category", Properties.GROUP, "memory", Properties.MEMORY, "count", Properties.COUNT), TenantScope.SHARED);

                second.setGroup("new-cache-version");
                redis.save(second.getId(), second);

                assertEquals(List.of(2L), this.ids(holder.findAllByQuery(query, Tier.LOCAL)));
                assertEquals(List.of(1L), this.ids(holder.findAllByQuery(query, Set.of(Tier.LOCAL, Tier.REDIS))));
                assertEquals(List.of(3L, 2L, 1L), this.ids(holder.findAllByQuery(query)));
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

                final Query<JsonItem> query = Query.create(JsonItem.class).where(JsonFields.DETAILS, Condition.field(Integer.class, Condition.greaterThan(7), "levels", "0"));
                final JsonItem first = holder.findByQuery(query).orElseThrow();

                first.getDetails().levels().clear();

                assertEquals(List.of(8), holder.findByQuery(query, Tier.POSTGRES).orElseThrow().getDetails().levels());
                assertThrows(IllegalArgumentException.class, () -> holder.findAllByQuery(Query.create(JsonItem.class).where(UNREGISTERED, Condition.isNull())));
            }
        }
    }

    @Test
    void jacksonPathsAndBeanCopiesAgreeAcrossTiers() {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open("shared-json", Set.of(Tier.LOCAL, Tier.REDIS, Tier.POSTGRES));

            try (final DatabaseEngine engine = node.engine) {
                final EntityHolder<JsonItem> holder = new EntityHolder<>(engine, JsonItem.class, BeanFields.class, environment.namespace, environment.namespace, node.tiers, TenantScope.SHARED, CoherenceScope.STANDALONE) {};
                final JsonItem row = new JsonItem(UUID.randomUUID());
                final Profile profile = new Profile();

                profile.setLevels(new ArrayList<>(List.of(8, 9)));
                profile.setRank("gold");
                row.setProfile(profile);
                row.setAlias("cache");
                row.setProfiles(new LinkedHashMap<>(Map.of(42, profile)));

                final Query<JsonItem> profileGroup = Query.create(JsonItem.class).where(BeanFields.PROFILE, Condition.field(String.class, Condition.equalTo("GOLD"), "rank")).where(BeanFields.PROFILE, Condition.field(String.class, Condition.isNull(), "note"));
                final Query<JsonItem> query = Query.create(JsonItem.class).where(BeanFields.PROFILE, Condition.field(Integer.class, Condition.equalTo(9), "scores", "-1")).where(profileGroup).where(BeanFields.ALIAS, Condition.field(String.class, Condition.equalTo("cache"), "stored_name")).where(BeanFields.PROFILES, Condition.field(Integer.class, Condition.equalTo(8), "0", "1", "scores", " +00000000000000"));

                ProfileRankSerializer.calls.set(0);

                assertTrue(Query.create(JsonItem.class).where(BeanFields.PROFILE, Condition.isNotNull()).matches(row));
                assertEquals(0, ProfileRankSerializer.calls.get());
                assertTrue(query.matches(row));
                assertEquals(2, ProfileRankSerializer.calls.get());

                engine.registerHolder(holder);
                holder.save(row, () -> {}, error -> fail("Save failed", error));
                profile.getLevels().clear();

                for (final Tier tier : node.tiers) {
                    final JsonItem first = holder.findByQuery(query, tier).orElseThrow();

                    assertEquals(row.getId(), first.getId());
                    assertEquals(List.of(8, 9), first.getProfile().getLevels());
                    assertEquals("gold", first.getProfile().getRank());
                    first.getProfile().getLevels().clear();
                    first.getProfiles().get(42).getLevels().clear();

                    assertEquals(List.of(row.getId()), holder.findAllByQuery(query, tier).stream().map(JsonItem::getId).toList());
                    assertTrue(holder.findByCondition(BeanFields.PROFILE, Condition.field(String.class, Condition.isNull(), "ignored"), tier).isEmpty());
                    assertTrue(holder.findByCondition(BeanFields.PROFILE, Condition.field(Integer.class, Condition.isNotNull(), "levels", "0"), tier).isEmpty());
                    assertTrue(holder.findByCondition(BeanFields.PROFILE, Condition.field(Integer.class, Condition.isNotNull(), "scores", "2147483648"), tier).isEmpty());
                }
            }
        }
    }

    @Test
    void typedConditionsAndLegacyNullLookupsCompile(@TempDir final Path directory) throws IOException {
        final Path file = directory.resolve("TypedLookups.java");
        final String source = """
                package me.trae.foundation.database.engine.integration;
                
                import java.util.List;
                import java.util.Set;
                import me.trae.foundation.database.api.holder.Holder;
                import me.trae.foundation.database.api.property.Property;
                import me.trae.foundation.database.api.query.Condition;
                import me.trae.foundation.database.api.query.Query;
                import me.trae.foundation.database.api.tier.Tier;
                import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Item;
                
                class TypedLookups {
                    void check(Holder<Item> holder, Property<Item, String> scalar, Property<Item, List<String>> collection) {
                        holder.findByProperty(scalar, null);
                        holder.findByProperty(scalar, null, Tier.LOCAL);
                        holder.findByProperty(scalar, null, Set.of(Tier.LOCAL));
                        holder.findAllByProperty(scalar, null);
                        holder.findAllByProperty(scalar, null, Tier.LOCAL);
                        holder.findAllByProperty(scalar, null, Set.of(Tier.LOCAL));
                        holder.findAllByQuery(Query.create(Item.class).where(collection, Condition.containsElement("valid")));
                    }
                }
                """;
        final JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        final DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();

        Files.writeString(file, source);

        try (final StandardJavaFileManager manager = compiler.getStandardFileManager(diagnostics, null, null)) {
            final List<String> options = List.of("-proc:none", "-classpath", System.getProperty("java.class.path"), "-d", directory.toString());

            assertTrue(compiler.getTask(null, manager, diagnostics, options, null, manager.getJavaFileObjects(file)).call(), () -> diagnostics.getDiagnostics().toString());

            Files.writeString(file, source.replace("containsElement(\"valid\")", "containsElement(42)"));

            assertFalse(compiler.getTask(null, manager, diagnostics, options, null, manager.getJavaFileObjects(file)).call());
            final long conditionLine = source.lines().takeWhile(line -> !line.contains("containsElement")).count() + 1L;
            final List<Long> errorLines = diagnostics.getDiagnostics().stream().filter(diagnostic -> diagnostic.getKind() == Diagnostic.Kind.ERROR).map(Diagnostic::getLineNumber).toList();

            assertEquals(List.of(conditionLine), errorLines);
        }
    }

    @Test
    void concurrentBeanUpdatesInvalidateLocalQueriesWithoutLosingChanges() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Set<Tier> tiers = Set.of(Tier.LOCAL, Tier.REDIS, Tier.POSTGRES);
            final Node writer = environment.open("bean-writer", tiers);
            final Node reader = environment.open("bean-reader", tiers);

            try (writer.engine; reader.engine; final ExecutorService workers = Executors.newFixedThreadPool(2)) {
                final EntityHolder<JsonItem> first = new EntityHolder<>(writer.engine, JsonItem.class, BeanFields.class, environment.namespace, environment.namespace, tiers, TenantScope.SHARED, CoherenceScope.DISTRIBUTED) {};
                final EntityHolder<JsonItem> second = new EntityHolder<>(reader.engine, JsonItem.class, BeanFields.class, environment.namespace, environment.namespace, tiers, TenantScope.SHARED, CoherenceScope.DISTRIBUTED) {};
                final JsonItem row = new JsonItem(UUID.randomUUID());
                final Profile profile = new Profile();

                profile.setLevels(new ArrayList<>(List.of(1)));
                row.setProfile(profile);
                writer.engine.registerHolder(first);
                reader.engine.registerHolder(second);
                first.save(row, () -> {}, failure -> fail("Save failed", failure));

                final Query<JsonItem> initial = Query.create(JsonItem.class).where(BeanFields.PROFILE, Condition.field(Integer.class, Condition.equalTo(1), "scores", "-1"));
                final JsonItem snapshot = second.findById(row.getId()).orElseThrow();

                assertEquals(List.of(row.getId()), second.findAllByQuery(initial, Tier.LOCAL).stream().map(JsonItem::getId).toList());

                final CountDownLatch start = new CountDownLatch(1);
                final Future<?> one = workers.submit(() -> {
                    assertTrue(start.await(3L, TimeUnit.SECONDS));
                    first.update(row, updated -> updated.getProfile().getLevels().add(2), () -> {}, failure -> fail("First update failed", failure));
                    return null;
                });
                final Future<?> two = workers.submit(() -> {
                    assertTrue(start.await(3L, TimeUnit.SECONDS));
                    second.update(row, updated -> updated.getProfile().getLevels().add(3), () -> {}, failure -> fail("Second update failed", failure));
                    return null;
                });

                start.countDown();
                one.get(10L, TimeUnit.SECONDS);
                two.get(10L, TimeUnit.SECONDS);

                final long deadline = System.nanoTime() + Duration.ofSeconds(5L).toNanos();

                while (second.findByQuery(initial, Tier.LOCAL).isPresent()) {
                    assertTrue(System.nanoTime() < deadline, "LOCAL retained the old JSON path after both commits");
                    Thread.sleep(10L);
                }

                assertEquals(List.of(1), snapshot.getProfile().getLevels());
                assertEquals(List.of(1, 2, 3), second.findById(row.getId()).orElseThrow().getProfile().getLevels().stream().sorted().toList());

                final Query<JsonItem> updated = Query.create(JsonItem.class).where(BeanFields.PROFILE, Condition.field(Integer.class, Condition.greaterThan(1), "scores", "2"));

                for (final Tier tier : tiers) {
                    final JsonItem result = second.findByQuery(updated, tier).orElseThrow();

                    assertEquals(row.getId(), result.getId());
                    assertEquals(List.of(1, 2, 3), result.getProfile().getLevels().stream().sorted().toList());
                }
            }
        }
    }

    @Test
    void redisQueriesFilterExpiredValuesAndEvaluateRecordPaths() throws InterruptedException {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open("redis", Set.of(Tier.REDIS));

            try (final DatabaseEngine engine = node.engine) {
                final EntityHolder<JsonItem> holder = new EntityHolder<>(engine, JsonItem.class, JsonFields.class, environment.namespace, environment.namespace, node.tiers, TenantScope.SHARED, CoherenceScope.DISTRIBUTED) {};
                final Storage<UUID, JsonItem> storage = engine.getStorageProvider(Tier.REDIS).createEntityStorage(JsonItem.class, environment.namespace, Map.of("details", JsonFields.DETAILS), TenantScope.SHARED);
                final ExpiringStorage<UUID, JsonItem> expiring = (ExpiringStorage<UUID, JsonItem>) storage;
                final JsonItem live = new JsonItem(new UUID(0L, 1L));
                final JsonItem expired = new JsonItem(new UUID(0L, 2L));

                live.setDetails(new Details(List.of(8)));
                expired.setDetails(new Details(List.of(9)));
                storage.save(live.getId(), live);
                expiring.saveWithExpiry(expired.getId(), expired, 1L);

                final long deadline = System.nanoTime() + Duration.ofSeconds(1L).toNanos();

                while (!expiring.isExpired(expired.getId()) && System.nanoTime() < deadline) {
                    Thread.sleep(2L);
                }

                assertTrue(expiring.isExpired(expired.getId()));
                assertTrue(storage.get(expired.getId()).isPresent());
                assertEquals(Set.of(live.getId()), expiring.getAllUnexpired(List.of(live.getId(), expired.getId())).keySet());

                final Query<JsonItem> query = Query.create(JsonItem.class).where(JsonFields.DETAILS, Condition.field(Integer.class, Condition.greaterThan(7), "levels", "0"));

                assertTrue(query.matches(live));
                assertEquals(List.of(1L), this.ids(holder.findAllByQuery(query, Tier.REDIS)));
            }
        }
    }

    @Test
    void localQueryUsesPinnedStateAndHonorsRemoteInvalidation() throws InterruptedException {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Set<Tier> tiers = Set.of(Tier.LOCAL, Tier.REDIS, Tier.POSTGRES);
            final Node writer = environment.open("writer", tiers);
            final Node reader = environment.open("reader", tiers);

            try (final DatabaseEngine writerEngine = writer.engine; final DatabaseEngine readerEngine = reader.engine) {
                final EntityHolder<Item> source = writer.holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
                final EntityHolder<Item> cache = new EntityHolder<>(readerEngine, Item.class, Properties.class, environment.namespace, environment.namespace, tiers, TenantScope.SHARED, CoherenceScope.DISTRIBUTED, LocalCachePolicy.MANUAL, Duration.ofMinutes(2L), Duration.ofMinutes(2L)) {};
                final Item item = this.item(1L, "shared", 1);
                final Query<Item> query = Query.create(Item.class).where(Properties.COUNT, Condition.equalTo(1));

                readerEngine.registerHolder(cache);
                EngineIntegrationEnvironment.save(source, item);
                cache.pin(cache.findByQuery(query).orElseThrow());

                final AtomicInteger borrows = this.trackBorrows(reader);
                final long reads = this.calls(reader, "hget") + this.calls(reader, "hmget") + this.calls(reader, "hscan");
                final Item snapshot = cache.findByQuery(query, Tier.LOCAL).orElseThrow();

                assertEquals(item.getId(), snapshot.getId());
                assertEquals(0, borrows.get());
                assertEquals(reads, this.calls(reader, "hget") + this.calls(reader, "hmget") + this.calls(reader, "hscan"));

                EngineIntegrationEnvironment.delete(source, item);

                final long deadline = System.nanoTime() + Duration.ofSeconds(2L).toNanos();

                while (cache.findByQuery(query, Tier.LOCAL).isPresent() && System.nanoTime() < deadline) {
                    Thread.sleep(5L);
                }

                assertTrue(cache.findByQuery(query, Tier.LOCAL).isEmpty());
                assertThrows(ConcurrentModificationException.class, () -> cache.pin(snapshot));
                assertTrue(cache.findById(item.getId()).isEmpty());
            }
        }
    }

    @Test
    void localQueriesRespectExpirationWithoutRefreshingCandidates() throws InterruptedException {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open("local-cache", Set.of(Tier.LOCAL, Tier.POSTGRES));

            try (final DatabaseEngine engine = node.engine) {
                final Duration ttl = Duration.ofMillis(300L);
                final EntityHolder<Item> holder = new EntityHolder<>(engine, Item.class, CacheFields.class, environment.namespace, environment.namespace, node.tiers, TenantScope.SHARED, CoherenceScope.STANDALONE, LocalCachePolicy.AUTOMATIC, ttl, Duration.ofMinutes(2L)) {};
                final Item item = this.item(1L, "local", 1);
                final Query<Item> query = Query.create(Item.class).where(Properties.COUNT, Condition.equalTo(1));

                EngineIntegrationEnvironment.save(holder, item);
                holder.findById(item.getId()).orElseThrow();

                final long expiry = System.nanoTime() + ttl.toNanos();

                assertEquals(List.of(1L), this.ids(holder.findAllByQuery(query, Tier.LOCAL)));

                while (System.nanoTime() < expiry) {
                    Thread.sleep(5L);
                }

                assertTrue(holder.findAllByQuery(query, Tier.LOCAL).isEmpty());
                assertEquals(List.of(1L), this.ids(holder.findAllByQuery(query, Tier.POSTGRES)));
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

    public static final class BeanFields {

        public static final Property<JsonItem, Profile> PROFILE = Property.create(JsonItem.class, Profile.class, "profile", JsonItem::getProfile, JsonItem::setProfile, Collections.emptySet());
        public static final Property<JsonItem, String> ALIAS = Property.create(JsonItem.class, String.class, "alias", JsonItem::getAlias, JsonItem::setAlias, Collections.emptySet(), new AliasConverter());
        public static final Property<JsonItem, Map<Integer, Profile>> PROFILES = Property.createMap(JsonItem.class, Integer.class, Profile.class, "profiles", JsonItem::getProfiles, JsonItem::setProfiles, Collections.emptySet());
    }

    public static final class CacheFields {

        public static final Property<Item, Integer> COUNT = Properties.COUNT;
    }

    @RequiredArgsConstructor
    @Getter
    @Setter
    public static final class JsonItem implements Entity {

        private final UUID id;

        private Details details;
        private Map<BigDecimal, String> decimals;
        private Profile profile;
        private String alias;
        private Map<Integer, Profile> profiles;
    }

    public record Details(List<Integer> levels) {
    }

    @Getter
    @Setter
    public static final class Profile {

        @JsonProperty("scores")
        private List<Integer> levels;
        @JsonSerialize(using = ProfileRankSerializer.class)
        @JsonDeserialize(using = ProfileRankDeserializer.class)
        private String rank;
        private String note;
        @JsonIgnore
        private String ignored;
    }

    public static final class ProfileRankSerializer extends ValueSerializer<String> {

        static final AtomicInteger calls = new AtomicInteger();

        @Override
        public void serialize(final String value, final JsonGenerator generator, final SerializationContext context) {
            calls.incrementAndGet();
            generator.writeString(value.toUpperCase(Locale.ROOT));
        }
    }

    public static final class ProfileRankDeserializer extends ValueDeserializer<String> {

        @Override
        public String deserialize(final JsonParser parser, final DeserializationContext context) {
            return parser.getString().toLowerCase(Locale.ROOT);
        }
    }

    public record Alias(@JsonProperty("stored_name") String value) {
    }

    private static final class AliasConverter implements ValueConverter<String, Alias> {

        @Override
        public Class<String> getValueType() {
            return String.class;
        }

        @Override
        public Class<Alias> getStoredType() {
            return Alias.class;
        }

        @Override
        public Alias serialize(final String value) {
            return new Alias(value);
        }

        @Override
        public String deserialize(final Alias stored) {
            return stored.value();
        }
    }
}