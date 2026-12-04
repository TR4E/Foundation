package me.trae.foundation.database.engine.integration;

import me.trae.foundation.database.api.coherence.CoherenceScope;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Item;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.ItemHolder;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Node;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(20)
final class PersistentCacheTest {

    @Test
    void duplicateSaveKeepsExistingMemoryProperty() {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final ItemHolder holder = environment.open("tenant", Set.of(Tier.LOCAL, Tier.POSTGRES)).holder(TenantScope.SHARED, CoherenceScope.STANDALONE);
            final Item item = new Item(UUID.randomUUID());

            item.setCode("original");
            item.setMemory("cached");

            EngineIntegrationEnvironment.save(holder, item);

            assertEquals("cached", holder.findById(item.getId(), Tier.LOCAL).orElseThrow().getMemory());
            assertNull(holder.findById(item.getId(), Tier.POSTGRES).orElseThrow().getMemory());

            final AtomicReference<Throwable> failure = new AtomicReference<>();

            holder.save(item, () -> fail("Duplicate ID was accepted"), failure::set);

            assertInstanceOf(IllegalStateException.class, failure.get());
            assertEquals("cached", holder.findById(item.getId()).orElseThrow().getMemory());
        }
    }

    @Test
    void failedPersistentInsertReleasesLocalUniqueReservation() {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open("tenant", Set.of(Tier.LOCAL, Tier.POSTGRES));
            final ItemHolder holder = node.holder(TenantScope.SHARED, CoherenceScope.STANDALONE);
            final Item rejected = new Item(UUID.randomUUID());

            node.postgres.getContext().execute("ALTER TABLE %s ADD CHECK (count >= 0)".formatted(environment.namespace));

            rejected.setCode("reusable");
            rejected.setCount(-1);

            final AtomicReference<Throwable> failure = new AtomicReference<>();

            holder.save(rejected, () -> fail("Constraint violation was accepted"), failure::set);

            assertNotNull(failure.get());
            assertTrue(holder.findById(rejected.getId()).isEmpty());
            assertTrue(holder.findByProperty(Properties.CODE, "reusable", Tier.LOCAL).isEmpty());

            final Item accepted = new Item(UUID.randomUUID());

            accepted.setCode("reusable");
            accepted.setCount(1);

            EngineIntegrationEnvironment.save(holder, accepted);

            assertEquals(accepted.getId(), holder.findByProperty(Properties.CODE, "reusable", Tier.LOCAL).orElseThrow().getId());
            assertEquals(accepted.getId(), holder.findByProperty(Properties.CODE, "reusable", Tier.POSTGRES).orElseThrow().getId());
        }
    }
}