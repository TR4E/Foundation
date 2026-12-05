package me.trae.foundation.database.engine.integration;

import lombok.Getter;
import lombok.Setter;
import lombok.experimental.UtilityClass;
import me.trae.foundation.database.api.coherence.CoherenceScope;
import me.trae.foundation.database.api.converter.ValueConverter;
import me.trae.foundation.database.api.entity.Entity;
import me.trae.foundation.database.api.index.IndexType;
import me.trae.foundation.database.api.property.Property;
import me.trae.foundation.database.api.property.PropertyTag;
import me.trae.foundation.database.api.storage.Storage;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.engine.DatabaseEngine;
import me.trae.foundation.database.engine.holder.EntityHolder;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Node;
import org.jooq.Record;
import org.jooq.impl.DSL;

import java.lang.reflect.Field;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

@UtilityClass
final class NumericalFixture {

    static final Set<Tier> DISTRIBUTED = Set.of(Tier.LOCAL, Tier.REDIS, Tier.POSTGRES);
    static final String TENANT = "round-seven";

    static Counter item() {
        return item(UUID.randomUUID(), 10);
    }

    static Counter item(final UUID id, final int count) {
        final Counter item = new Counter(id);

        item.setCount(count);
        item.setTotal(100L);
        item.setSingle(1.25F);
        item.setDecimal(2.5);
        item.setMemory(30);
        item.setEncoded(50L);
        item.setMarker("original");

        return item;
    }

    static void save(final Counters holder, final Counter item) {
        complete((success, failure) -> holder.save(item, success, failure));
    }

    static void complete(final BiConsumer<Runnable, Consumer<Throwable>> operation) {
        final AtomicInteger successes = new AtomicInteger(0);
        final AtomicReference<Throwable> error = new AtomicReference<>();

        operation.accept(successes::incrementAndGet, failure -> assertTrue(error.compareAndSet(null, failure), "Duplicate failure callback"));

        assertNull(error.get(), () -> "Unexpected failure: " + error.get());
        assertEquals(1, successes.get(), "Expected exactly one success callback");
    }

    static Throwable rejected(final BiConsumer<Runnable, Consumer<Throwable>> operation) {
        final AtomicInteger failures = new AtomicInteger(0);
        final AtomicReference<Throwable> error = new AtomicReference<>();

        operation.accept(() -> fail("Unexpected success callback"), failure -> {
            failures.incrementAndGet();
            error.set(failure);
        });

        assertEquals(1, failures.get(), "Expected exactly one failure callback");

        return error.get();
    }

    static Record row(final Node node, final Counters holder, final UUID id) {
        if (holder.getTenantScope() == TenantScope.ISOLATED) {
            return node.postgres.getContext().fetchOne("select * from {0} where id = {1} and tenant = {2}", table(holder), DSL.val(id), DSL.val(node.engine.getTenant()));
        }

        return node.postgres.getContext().fetchOne("select * from {0} where id = {1}", table(holder), DSL.val(id));
    }

    static org.jooq.Name table(final Counters holder) {
        return DSL.name("public", holder.getNamespace());
    }

    static long count(final Node node, final Counters holder, final Counter item) throws ReflectiveOperationException {
        if (node.tiers.contains(Tier.POSTGRES)) {
            return row(node, holder, item.getId()).get("count", Long.class);
        }

        final Tier tier = node.tiers.contains(Tier.REDIS) ? Tier.REDIS : Tier.LOCAL;

        return direct(holder, tier, item).getCount();
    }

    static Counter direct(final Counters holder, final Tier tier, final Counter item) throws ReflectiveOperationException {
        return cached(holder, tier, item).orElseThrow();
    }

    @SuppressWarnings("unchecked")
    static Optional<Counter> cached(final Counters holder, final Tier tier, final Counter item) throws ReflectiveOperationException {
        final Map<Tier, Storage<UUID, Counter>> storageMap = (Map<Tier, Storage<UUID, Counter>>) field(EntityHolder.class, "storages").get(holder);

        return storageMap.get(tier).get(item.getId());
    }

    static ScheduledExecutorService scheduler(final DatabaseEngine engine) throws ReflectiveOperationException {
        return ScheduledExecutorService.class.cast(field(DatabaseEngine.class, "bufferedMutationScheduler").get(engine));
    }

    static Field field(final Class<?> owner, final String name) throws ReflectiveOperationException {
        final Field field = owner.getDeclaredField(name);
        field.setAccessible(true);

        return field;
    }

    @Getter
    @Setter
    public static final class Counter implements Entity {

        private final UUID id;

        private Integer count, memory;
        private Long total, encoded;
        private Float single;
        private Double decimal;
        private String marker;

        public Counter(final UUID id) {
            this.id = id;
        }
    }

    static final class Counters extends EntityHolder<Counter> {

        Counters(final DatabaseEngine engine, final String namespace, final Set<Tier> tiers, final TenantScope tenantScope, final CoherenceScope coherenceScope) {
            super(engine, Counter.class, Properties.class, namespace, namespace, tiers, tenantScope, coherenceScope);
        }

        Counters(final Node node, final String namespace, final TenantScope tenantScope, final CoherenceScope coherenceScope) {
            this(node.engine, namespace, node.tiers, tenantScope, coherenceScope);
        }
    }

    public static final class Properties {

        public static final Property<Counter, Integer> COUNT = Property.create(Counter.class, Integer.class, "count", Counter::getCount, Counter::setCount, Set.of(PropertyTag.INDEX_GROUP), IndexType.BTREE);
        public static final Property<Counter, Integer> MEMORY = Property.create(Counter.class, Integer.class, "memory", Counter::getMemory, Counter::setMemory, Set.of(PropertyTag.MEMORY));
        public static final Property<Counter, Long> TOTAL = Property.create(Counter.class, Long.class, "total", Counter::getTotal, Counter::setTotal, Set.of());
        public static final Property<Counter, Long> ENCODED = Property.create(Counter.class, Long.class, "encoded", Counter::getEncoded, Counter::setEncoded, Set.of(PropertyTag.INDEX_UNIQUE), IndexType.UNIQUE, new DecimalConverter());
        public static final Property<Counter, Float> SINGLE = Property.create(Counter.class, Float.class, "single", Counter::getSingle, Counter::setSingle, Set.of());
        public static final Property<Counter, Double> DECIMAL = Property.create(Counter.class, Double.class, "decimal", Counter::getDecimal, Counter::setDecimal, Set.of());
        public static final Property<Counter, String> MARKER = Property.create(Counter.class, String.class, "marker", Counter::getMarker, Counter::setMarker, Set.of());
    }

    private static final class DecimalConverter implements ValueConverter<Long, String> {

        @Override
        public Class<Long> getValueType() {
            return Long.class;
        }

        @Override
        public Class<String> getStoredType() {
            return String.class;
        }

        @Override
        public String serialize(final Long value) {
            return "counter:%d".formatted(value);
        }

        @Override
        public Long deserialize(final String stored) {
            return Long.valueOf(stored.substring("counter:".length()));
        }
    }
}