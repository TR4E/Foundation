package me.trae.foundation.database.engine.integration;

import me.trae.foundation.database.api.coherence.CoherenceScope;
import me.trae.foundation.database.api.storage.Storage;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.engine.holder.EntityHolder;
import me.trae.foundation.database.engine.integration.ConvertedLookupTest.Label;
import me.trae.foundation.database.engine.integration.ConvertedLookupTest.Properties;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Node;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(20)
final class ConvertedReservationRecoveryTest {

    @Test
    void unchangedConvertedSnapshotAllowsRecoveryWithoutReplayingUpdate() {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Set<Tier> tiers = Set.of(Tier.REDIS);
            final Node node = environment.open("writer", tiers);
            final EntityHolder<Label> holder = new EntityHolder<>(node.engine, Label.class, Properties.class, environment.namespace, environment.namespace,
                    tiers, TenantScope.SHARED, CoherenceScope.DISTRIBUTED) {};
            final Label target = new Label(UUID.randomUUID());
            final AtomicInteger calls = new AtomicInteger(0);
            final AtomicInteger successes = new AtomicInteger(0);
            final AtomicReference<Throwable> failure = new AtomicReference<>();

            target.setValue(new StringBuilder("original"));

            holder.save(target, () -> {}, error -> fail("Initial save failed", error));

            final Storage<String, UUID> index = node.engine.getStorageProvider(Tier.REDIS).create("%s:index:label".formatted(environment.namespace), TenantScope.SHARED);

            index.save("available", UUID.randomUUID());

            holder.update(target, changed -> {
                assertEquals(1, calls.incrementAndGet());

                changed.setValue(new StringBuilder("available"));
            }, successes::incrementAndGet, failure::set);

            assertEquals(1, calls.get());
            assertNull(failure.get());
            assertEquals(1, successes.get());
            assertEquals(target.getId(), index.get("available").orElseThrow());
            assertTrue(index.get("original").isEmpty());
            assertEquals("available", holder.findById(target.getId()).orElseThrow().getValue().toString());
        }
    }

    @Test
    void localUniqueIndexUsesTheSameConverterEqualityAsLookups() {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Set<Tier> tiers = Set.of(Tier.LOCAL);
            final Node node = environment.open("writer", tiers);
            final EntityHolder<Label> holder = new EntityHolder<>(node.engine, Label.class, Properties.class, environment.namespace, environment.namespace,
                    tiers, TenantScope.SHARED, CoherenceScope.STANDALONE) {};
            final Label owner = new Label(UUID.randomUUID());
            final Label duplicate = new Label(UUID.randomUUID());
            final AtomicInteger accepted = new AtomicInteger(0);
            final AtomicReference<Throwable> failure = new AtomicReference<>();

            owner.setValue(new StringBuilder("same"));
            duplicate.setValue(new StringBuilder("same"));

            holder.save(owner, () -> {}, error -> fail("Initial save failed", error));

            final UUID found = holder.findByProperty(Properties.VALUE, new StringBuilder("same"), Tier.LOCAL).map(Label::getId).orElse(null);

            holder.save(duplicate, accepted::incrementAndGet, failure::set);

            assertAll(() -> assertEquals(owner.getId(), found),
                    () -> assertEquals(0, accepted.get()),
                    () -> assertInstanceOf(IllegalStateException.class, failure.get()),
                    () -> assertTrue(holder.findById(duplicate.getId()).isEmpty()));
        }
    }
}