package me.trae.foundation.database.engine.integration;

import me.trae.foundation.database.api.coherence.CoherenceScope;
import me.trae.foundation.database.api.property.Property;
import me.trae.foundation.database.api.property.PropertyTag;
import me.trae.foundation.database.api.storage.Storage;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.engine.holder.EntityHolder;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Item;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Node;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(20)
public final class MemoryReservationRecoveryTest {

    private static final Set<Tier> TIERS = Set.of(Tier.POSTGRES, Tier.REDIS);

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void liveOwnerKeepsMemoryReservationEvenWhenItsRedisPayloadIsMissing(final boolean evictPayload) {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node first = environment.open("first", TIERS);
            final Node second = environment.open("second", TIERS);
            final EntityHolder<Item> writer = holder(first, environment.namespace);
            final EntityHolder<Item> contender = holder(second, environment.namespace);
            final Storage<String, UUID> index = second.engine.getStorageProvider(Tier.REDIS).create("%s:index:memory".formatted(environment.namespace), TenantScope.SHARED);
            final Item owner = new Item(UUID.randomUUID());

            owner.setMemory("in-use");
            owner.setCount(20);

            EngineIntegrationEnvironment.save(writer, owner);

            assertEquals(owner.getId(), index.get("in-use").orElseThrow());

            if (evictPayload) {
                final Storage<UUID, Item> storage = first.engine.getStorageProvider(Tier.REDIS).createEntityStorage(Item.class, environment.namespace,
                        Map.of("memory", Properties.UNIQUE_MEMORY, "count", Properties.COUNT), TenantScope.SHARED);

                storage.delete(owner.getId());

                assertTrue(storage.get(owner.getId()).isEmpty());
            }

            final Item duplicate = new Item(UUID.randomUUID());
            final AtomicReference<Throwable> failure = new AtomicReference<>();

            duplicate.setMemory("in-use");
            duplicate.setCount(99);

            contender.save(duplicate, () -> fail("A live MEMORY reservation was taken"), failure::set);

            assertInstanceOf(IllegalStateException.class, failure.get());
            assertEquals(owner.getId(), index.get("in-use").orElseThrow());
            assertTrue(contender.findById(duplicate.getId(), Tier.POSTGRES).isEmpty());
            assertEquals(20, contender.findById(owner.getId(), Tier.POSTGRES).orElseThrow().getCount());

            if (!evictPayload) {
                assertEquals("in-use", contender.findByProperty(Properties.UNIQUE_MEMORY, "in-use", Tier.REDIS).orElseThrow().getMemory());
            }
        }
    }

    private static EntityHolder<Item> holder(final Node node, final String namespace) {
        return new EntityHolder<>(node.engine, Item.class, Properties.class, namespace, namespace, TIERS, TenantScope.SHARED, CoherenceScope.DISTRIBUTED) {};
    }

    public static final class Properties {

        public static final Property<Item, String> UNIQUE_MEMORY = Property.create(Item.class, String.class, "memory", Item::getMemory, Item::setMemory, Set.of(PropertyTag.MEMORY, PropertyTag.INDEX_UNIQUE));
        public static final Property<Item, Integer> COUNT = EngineIntegrationEnvironment.Properties.COUNT;
    }
}