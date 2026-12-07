package me.trae.foundation.database.engine.integration;

import lombok.experimental.UtilityClass;
import me.trae.foundation.database.api.cache.LocalCachePolicy;
import me.trae.foundation.database.api.coherence.CoherenceScope;
import me.trae.foundation.database.api.property.Property;
import me.trae.foundation.database.api.storage.ExpiringStorage;
import me.trae.foundation.database.api.storage.Storage;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.engine.DatabaseEngine;
import me.trae.foundation.database.engine.holder.EntityHolder;
import me.trae.foundation.database.engine.registry.PinSnapshotRegistry;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Item;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Node;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Properties;
import org.jooq.impl.DSL;

import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

@UtilityClass
final class CacheFixture {

    static final Set<Tier> ALL = Set.of(Tier.LOCAL, Tier.REDIS, Tier.POSTGRES);
    static final Duration SHORT = Duration.ofMillis(300L);
    static final Duration LONG = Duration.ofMinutes(2L);

    static Holder open(final EngineIntegrationEnvironment environment, final Node node, final LocalCachePolicy policy, final Duration local, final Duration redis) {
        final Holder holder = new Holder(node, environment.namespace, TenantScope.SHARED, node.tiers.contains(Tier.REDIS) ? CoherenceScope.DISTRIBUTED : CoherenceScope.STANDALONE, policy, local, redis, Fields.class);
        node.engine.registerHolder(holder);

        return holder;
    }

    @SuppressWarnings("unchecked")
    static Storage<UUID, Item> store(final Holder holder, final Tier tier) throws ReflectiveOperationException {
        return ((Map<Tier, Storage<UUID, Item>>) RoundSixData.field(EntityHolder.class, holder, "storages")).get(tier);
    }

    @SuppressWarnings("unchecked")
    static ExpiringStorage<UUID, Item> redis(final Holder holder) throws ReflectiveOperationException {
        return (ExpiringStorage<UUID, Item>) store(holder, Tier.REDIS);
    }

    static PinSnapshotRegistry pins(final Holder holder) throws ReflectiveOperationException {
        return PinSnapshotRegistry.class.cast(RoundSixData.field(EntityHolder.class, holder, "pinSnapshotRegistry"));
    }

    static long rows(final Node node, final String table, final UUID id) {
        return node.postgres.getContext().fetchSingle("select count(*) from {0} where id = {1}", DSL.name("public", table), DSL.val(id)).get(0, Long.class);
    }

    static int value(final Node node, final String table, final UUID id) {
        return node.postgres.getContext().fetchSingle("select count from {0} where id = {1}", DSL.name("public", table), DSL.val(id)).get(0, Integer.class);
    }

    static void await(final Duration timeout, final BooleanSupplier condition) throws InterruptedException {
        final long deadline = System.nanoTime() + timeout.toNanos();

        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, "Condition did not converge within %s".formatted(timeout));

            Thread.sleep(10L);
        }
    }

    static ScheduledExecutorService scheduler(final DatabaseEngine engine, final String field) throws ReflectiveOperationException {
        return ScheduledExecutorService.class.cast(RoundSixData.field(DatabaseEngine.class, engine, field));
    }

    static Item item(final String code) {
        final Item item = new Item(UUID.randomUUID());
        item.setCode(code);
        item.setGroup("group");
        item.setCount(10);

        return item;
    }

    public static final class Fields {

        public static final Property<Item, String> CODE = Properties.CODE;
        public static final Property<Item, String> GROUP = Properties.GROUP;
        public static final Property<Item, Integer> COUNT = Properties.COUNT;
    }

    static final class Holder extends EntityHolder<Item> {

        Holder(final Node node, final String namespace, final TenantScope tenant, final CoherenceScope coherence, final LocalCachePolicy policy, final Duration local, final Duration redis, final Class<?> properties) {
            super(node.engine, Item.class, properties, namespace, namespace, node.tiers, tenant, coherence, policy, local, redis);
        }

        Holder(final Node node, final String namespace) {
            super(node.engine, Item.class, Fields.class, namespace, namespace, node.tiers, TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
        }
    }
}