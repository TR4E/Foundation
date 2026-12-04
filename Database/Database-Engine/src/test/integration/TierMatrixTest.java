package me.trae.foundation.database.engine.integration;

import me.trae.foundation.database.api.coherence.CoherenceScope;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Item;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.ItemHolder;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Properties;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.EnumSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(25)
final class TierMatrixTest {

    @ParameterizedTest
    @MethodSource("tierCombinations")
    void lifecycleKeepsEntityAndIndexesConsistent(final Set<Tier> tiers, final CoherenceScope coherenceScope) {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final ItemHolder holder = environment.open("team", tiers).holder(TenantScope.ISOLATED, coherenceScope);
            final Item first = new Item(UUID.randomUUID());
            final Item second = new Item(UUID.randomUUID());

            first.setCode("first");
            first.setGroup("before");
            first.setMemory("temporary");
            second.setGroup("before");

            EngineIntegrationEnvironment.save(holder, first);
            EngineIntegrationEnvironment.save(holder, second);

            first.setCode("caller change");

            assertEquals("first", holder.findById(first.getId()).orElseThrow().getCode());

            for (final Tier tier : tiers) {
                assertEquals(first.getId(), holder.findByProperty(Properties.CODE, "first", tier).orElseThrow().getId());
                assertEquals(2, holder.findAllByProperty(Properties.GROUP, "before", tier).size());
                assertEquals(tier == Tier.POSTGRES ? null : "temporary", holder.findById(first.getId(), tier).orElseThrow().getMemory());
            }

            EngineIntegrationEnvironment.update(holder, first, item -> {
                item.setCode("changed");
                item.setGroup("after");
                item.setCount(1);
            });

            for (final Tier tier : tiers) {
                assertTrue(holder.findByProperty(Properties.CODE, "first", tier).isEmpty());
                assertEquals(first.getId(), holder.findByProperty(Properties.CODE, "changed", tier).orElseThrow().getId());
                assertEquals(second.getId(), holder.findByProperty(Properties.GROUP, "before", tier).orElseThrow().getId());
                assertEquals(first.getId(), holder.findByProperty(Properties.GROUP, "after", tier).orElseThrow().getId());
            }

            EngineIntegrationEnvironment.delete(holder, first);

            assertTrue(holder.findById(first.getId()).isEmpty());
            assertTrue(holder.findByProperty(Properties.CODE, "changed").isEmpty());
            assertTrue(holder.findAllByProperty(Properties.GROUP, "after").isEmpty());
            assertEquals(second.getId(), holder.findByProperty(Properties.GROUP, "before").orElseThrow().getId());

            final AtomicReference<Throwable> failure = new AtomicReference<>();

            holder.save(second, () -> fail("Duplicate ID was saved"), failure::set);

            assertInstanceOf(IllegalStateException.class, failure.get());
        }
    }

    private static Stream<Arguments> tierCombinations() {
        return IntStream.range(1, 1 << Tier.values().length).mapToObj(mask -> {
            final Set<Tier> tiers = EnumSet.noneOf(Tier.class);

            for (final Tier tier : Tier.values()) {
                if ((mask & (1 << tier.ordinal())) != 0) {
                    tiers.add(tier);
                }
            }

            return tiers;
        }).flatMap(tiers -> tiers.contains(Tier.REDIS)
                ? Stream.of(Arguments.of(tiers, CoherenceScope.STANDALONE), Arguments.of(tiers, CoherenceScope.DISTRIBUTED))
                : Stream.of(Arguments.of(tiers, CoherenceScope.STANDALONE)));
    }
}