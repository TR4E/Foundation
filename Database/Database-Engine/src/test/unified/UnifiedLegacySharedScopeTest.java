package me.trae.foundation.database.engine.integration;

import me.trae.foundation.database.api.coherence.CoherenceScope;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Item;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.ItemHolder;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Node;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Properties;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(25)
final class UnifiedLegacySharedScopeTest {

    @ParameterizedTest
    @MethodSource("storageConfigurations")
    void sharedScopePreservesOwnershipAcrossItsStorageTiers(final Set<Tier> tiers, final CoherenceScope coherenceScope) {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node first = environment.open("writer", tiers);
            final Node second = environment.open("reader", tiers);

            try (first.engine; second.engine) {
                final ItemHolder writer = first.holder(TenantScope.SHARED, coherenceScope);
                final ItemHolder reader = second.holder(TenantScope.SHARED, coherenceScope);
                final Item item = new Item(UUID.randomUUID());
                final Tier authoritative = tiers.contains(Tier.POSTGRES) ? Tier.POSTGRES : tiers.contains(Tier.REDIS) ? Tier.REDIS : Tier.LOCAL;

                item.setCode("original");
                item.setGroup("before");
                item.setMemory("working-copy");

                EngineIntegrationEnvironment.save(writer, item);

                for (final Tier tier : tiers) {
                    final ItemHolder observer = tier == Tier.LOCAL ? writer : reader;

                    assertEquals(item.getId(), observer.findByProperty(Properties.CODE, "original", tier).orElseThrow().getId());
                    assertEquals(tier == Tier.POSTGRES ? null : "working-copy", observer.findById(item.getId(), tier).orElseThrow().getMemory());
                }

                if (tiers.equals(Set.of(Tier.LOCAL))) {
                    assertTrue(reader.findById(item.getId()).isEmpty());
                }

                EngineIntegrationEnvironment.update(writer, item, value -> {
                    value.setCode("reserved");
                    value.setGroup("after");
                });

                final Item duplicate = new Item(UUID.randomUUID());
                duplicate.setCode("reserved");

                final AtomicInteger failures = new AtomicInteger(0);
                writer.save(duplicate, () -> fail("Duplicate owner reported success"), _ -> failures.incrementAndGet());
                assertEquals(1, failures.get());

                for (final Tier tier : tiers) {
                    final ItemHolder observer = tier == Tier.LOCAL ? writer : reader;

                    assertTrue(observer.findByProperty(Properties.CODE, "original", tier).isEmpty());
                    assertTrue(observer.findAllByProperty(Properties.GROUP, "before", tier).isEmpty());
                    assertEquals(Set.of(item.getId()), Set.copyOf(observer.findAllByProperty(Properties.GROUP, "after", tier).stream().map(Item::getId).toList()));
                    assertEquals(item.getId(), observer.findByProperty(Properties.CODE, "reserved", tier).orElseThrow().getId());
                    assertAbsent(observer, duplicate.getId(), tier, authoritative);
                }

                EngineIntegrationEnvironment.delete(writer, item);

                for (final Tier tier : tiers) {
                    final ItemHolder observer = tier == Tier.LOCAL ? writer : reader;

                    assertAbsent(observer, item.getId(), tier, authoritative);
                    assertTrue(observer.findAllByProperty(Properties.GROUP, "after", tier).isEmpty());
                }

                EngineIntegrationEnvironment.save(writer, duplicate);
                assertEquals(duplicate.getId(), writer.findByProperty(Properties.CODE, "reserved").orElseThrow().getId());
            }
        }
    }

    private static void assertAbsent(final ItemHolder holder, final UUID id, final Tier tier, final Tier authoritative) {
        if (tier == authoritative) {
            assertTrue(holder.findById(id, tier).isEmpty());
            return;
        }

        final IllegalStateException failure = assertThrows(IllegalStateException.class, () -> holder.findById(id, tier));
        assertEquals("Entity absence cannot be confirmed from the requested tiers", failure.getMessage());
    }

    private static Stream<Arguments> storageConfigurations() {
        final List<Tier> tierList = List.of(Tier.LOCAL, Tier.REDIS, Tier.POSTGRES);

        return IntStream.range(1, 1 << tierList.size()).mapToObj(mask -> {
            final Set<Tier> tiers = EnumSet.noneOf(Tier.class);

            for (int index = 0; index < tierList.size(); index++) {
                if ((mask & (1 << index)) != 0) {
                    tiers.add(tierList.get(index));
                }
            }

            return Set.copyOf(tiers);
        }).flatMap(tiers -> tiers.contains(Tier.REDIS)
                ? Stream.of(Arguments.of(tiers, CoherenceScope.STANDALONE), Arguments.of(tiers, CoherenceScope.DISTRIBUTED))
                : Stream.of(Arguments.of(tiers, CoherenceScope.STANDALONE)));
    }
}