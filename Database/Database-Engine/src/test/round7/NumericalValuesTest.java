package me.trae.foundation.database.engine.integration;

import me.trae.foundation.database.api.coherence.CoherenceScope;
import me.trae.foundation.database.api.property.Property;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Node;
import me.trae.foundation.database.engine.integration.NumericalFixture.Counter;
import me.trae.foundation.database.engine.integration.NumericalFixture.Counters;
import me.trae.foundation.database.engine.integration.NumericalFixture.Properties;
import org.jooq.Record;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.math.BigDecimal;
import java.util.EnumSet;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.UUID;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static me.trae.foundation.database.engine.integration.NumericalFixture.*;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(35)
final class NumericalValuesTest {

    @ParameterizedTest(name = "{0}, {1}, {2}")
    @MethodSource("matrix")
    void numericalMutationsMatchAuthoritativeState(final Set<Tier> tiers, final CoherenceScope coherence, final TenantScope scope) throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open(TENANT, tiers);
            final Counters holder = new Counters(node, environment.namespace, scope, coherence);

            try {
                scheduler(node.engine).shutdown();
                final Counter item = item();
                save(holder, item);

                complete((ok, error) -> holder.increment(item, Properties.COUNT, 0, ok, error));
                complete((ok, error) -> holder.increment(item, Properties.COUNT, 2, ok, error));
                complete((ok, error) -> holder.decrement(item, Properties.COUNT, -3, ok, error));
                complete((ok, error) -> holder.increment(item, Properties.TOTAL, -9L, ok, error));
                complete((ok, error) -> holder.decrement(item, Properties.SINGLE, 0.5F, ok, error));
                complete((ok, error) -> holder.increment(item, Properties.DECIMAL, 0.25, ok, error));
                complete((ok, error) -> holder.increment(item, Properties.ENCODED, 11L, ok, error));

                assertEquals(15L, count(node, holder, item));
                holder.incrementBuffered(item, Properties.COUNT, 5);
                holder.decrementBuffered(item, Properties.COUNT, 2);
                holder.incrementBuffered(item, Properties.TOTAL, 6L);
                holder.incrementBuffered(item, Properties.SINGLE, 0.125F);
                holder.decrementBuffered(item, Properties.DECIMAL, 0.5);
                holder.decrementBuffered(item, Properties.ENCODED, -1L);
                assertEquals(15L, count(node, holder, item), "Manual buffer has not been drained");

                holder.flushBufferedMutations();
                holder.flushBufferedMutations();

                assertFalse(holder.hasBufferedMutations());
                assertEquals(18L, count(node, holder, item));
                assertEquals(10, item.getCount(), "Stale caller object was modified");

                if (tiers.contains(Tier.POSTGRES)) {
                    final Record row = row(node, holder, item.getId());

                    assertEquals(97L, row.get("total", Long.class));
                    assertEquals(0.875F, row.get("single", Float.class));
                    assertEquals(2.25, row.get("decimal", Double.class));
                    assertEquals("counter:62", row.get("encoded", String.class));
                    assertEquals("original", row.get("marker", String.class));
                }

                if (tiers.contains(Tier.REDIS)) {
                    final Counter stored = direct(holder, Tier.REDIS, item);

                    assertEquals(18, stored.getCount());
                    assertEquals(97L, stored.getTotal());
                    assertEquals(0.875F, stored.getSingle());
                    assertEquals(2.25, stored.getDecimal());
                    assertEquals(62L, stored.getEncoded());
                }

                for (final Tier tier : tiers) {
                    assertTrue(holder.findAllByProperty(Properties.COUNT, 10, tier).isEmpty());
                    assertEquals(item.getId(), holder.findByProperty(Properties.ENCODED, 62L, tier).orElseThrow().getId());
                    assertTrue(holder.findByProperty(Properties.ENCODED, 50L, tier).isEmpty());
                }
            } finally {
                node.engine.close();
            }
        }
    }

    @Test
    void boundsAndNonFiniteValuesFailOnceWithoutPersisting() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open(TENANT, DISTRIBUTED);
            final Counters holder = new Counters(node, environment.namespace, TenantScope.SHARED, CoherenceScope.DISTRIBUTED);

            try {
                scheduler(node.engine).shutdown();
                final Counter item = item();
                item.setCount(Integer.MAX_VALUE);
                item.setTotal(Long.MIN_VALUE);
                item.setSingle(Float.MAX_VALUE);
                item.setDecimal(Double.MAX_VALUE);
                save(holder, item);
                final long revision = row(node, holder, item.getId()).get("revision", Long.class);

                assertInstanceOf(ArithmeticException.class, rejected((ok, error) -> holder.increment(item, Properties.COUNT, 1, ok, error)));
                assertInstanceOf(ArithmeticException.class, rejected((ok, error) -> holder.decrement(item, Properties.TOTAL, 1L, ok, error)));
                assertInstanceOf(ArithmeticException.class, rejected((ok, error) -> holder.increment(item, Properties.SINGLE, Float.MAX_VALUE, ok, error)));
                assertInstanceOf(ArithmeticException.class, rejected((ok, error) -> holder.increment(item, Properties.DECIMAL, Double.MAX_VALUE, ok, error)));

                for (final double nonFinite : new double[]{Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY}) {
                    assertInstanceOf(ArithmeticException.class, rejected((ok, error) -> holder.decrement(item, Properties.DECIMAL, nonFinite, ok, error)));
                    assertThrows(ArithmeticException.class, () -> holder.incrementBuffered(item, Properties.DECIMAL, nonFinite));
                }

                assertInstanceOf(IllegalArgumentException.class, rejected((ok, error) -> holder.increment(item, Properties.COUNT, null, ok, error)));
                assertThrows(IllegalArgumentException.class, () -> holder.incrementBuffered(item, Properties.COUNT, null));
                assertEquals(revision, row(node, holder, item.getId()).get("revision", Long.class));

                complete((ok, error) -> holder.update(item, working -> {
                    working.setCount(Integer.MIN_VALUE);
                    working.setTotal(Long.MAX_VALUE);
                }, ok, error));

                assertInstanceOf(ArithmeticException.class, rejected((ok, error) -> holder.decrement(item, Properties.COUNT, 1, ok, error)));
                assertInstanceOf(ArithmeticException.class, rejected((ok, error) -> holder.increment(item, Properties.TOTAL, 1L, ok, error)));

                holder.decrementBuffered(item, Properties.COUNT, 1);
                holder.flushBufferedMutations();

                assertInstanceOf(ArithmeticException.class, holder.getFailedBufferedMutations().get(item.getId()).cause());
                assertEquals(Integer.MIN_VALUE, count(node, holder, item));
                holder.resolveBufferedMutationFailure(item.getId(), true);
            } finally {
                node.engine.close();
            }
        }
    }

    @Test
    void coalescedRoundingAndCancellationPreserveAuthoritativeRevisionAndDeltas() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open(TENANT, DISTRIBUTED);
            final Counters holder = new Counters(node, environment.namespace, TenantScope.SHARED, CoherenceScope.DISTRIBUTED);

            try {
                scheduler(node.engine).shutdown();
                final Counter item = item();
                save(holder, item);

                holder.incrementBuffered(item, Properties.COUNT, 7);
                holder.decrementBuffered(item, Properties.COUNT, 7);
                holder.flushBufferedMutations();

                assertEquals(1L, row(node, holder, item.getId()).get("revision", Long.class));

                holder.incrementBuffered(item, Properties.SINGLE, 0.1F);
                holder.incrementBuffered(item, Properties.SINGLE, 0.1F);
                holder.decrementBuffered(item, Properties.DECIMAL, 0.1);
                holder.decrementBuffered(item, Properties.DECIMAL, 0.2);
                assertThrows(ArithmeticException.class, () -> holder.decrementBuffered(item, Properties.TOTAL, Long.MIN_VALUE));
                holder.flushBufferedMutations();

                final Record row = row(node, holder, item.getId());
                assertEquals((float) (1.25 + ((double) 0.1F + (double) 0.1F)), row.get("single", Float.class));
                assertEquals(2.5 - (0.1 + 0.2), row.get("decimal", Double.class));
                assertEquals(100L, row.get("total", Long.class));
                assertEquals(10L, count(node, holder, item));
                assertEquals(2L, row.get("revision", Long.class));
                assertFalse(holder.hasBufferedMutations());
            } finally {
                node.engine.close();
            }
        }
    }

    @Test
    void nullMissingAndDeletedCountersRemainUnchanged() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open(TENANT, DISTRIBUTED);
            final Counters holder = new Counters(node, environment.namespace, TenantScope.SHARED, CoherenceScope.DISTRIBUTED);

            try {
                scheduler(node.engine).shutdown();
                final Counter item = item();
                final Counter absent = item();

                item.setDecimal(null);
                save(holder, item);
                assertInstanceOf(IllegalArgumentException.class, rejected((ok, error) -> holder.increment(item, Properties.DECIMAL, 1.0, ok, error)));
                assertInstanceOf(NoSuchElementException.class, rejected((ok, error) -> holder.increment(absent, Properties.COUNT, 1, ok, error)));
                complete((ok, error) -> holder.delete(item, ok, error));
                holder.incrementBuffered(item, Properties.COUNT, 1);
                holder.incrementBuffered(absent, Properties.COUNT, 1);
                holder.flushBufferedMutations();

                assertEquals(Set.of(item.getId(), absent.getId()), holder.getFailedBufferedMutations().keySet());
                assertNull(row(node, holder, item.getId()));
                assertNull(row(node, holder, absent.getId()));
            } finally {
                holder.getFailedBufferedMutations().keySet().forEach(id -> holder.resolveBufferedMutationFailure(id, true));
                node.engine.close();
            }
        }
    }

    @Test
    void immediateRejectsUnregisteredDescriptorEvenIfItAliasesARegisteredField() throws Exception {
        final Property<Counter, Integer> alias = Property.create(Counter.class, Integer.class, "alias", Counter::getCount, Counter::setCount, Set.of());

        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open(TENANT, DISTRIBUTED);
            final Counters holder = new Counters(node, environment.namespace, TenantScope.SHARED, CoherenceScope.DISTRIBUTED);

            try {
                final Counter item = item();
                save(holder, item);

                assertThrows(IllegalArgumentException.class, () -> holder.incrementBuffered(item, alias, 3));
                assertAll(
                        () -> assertInstanceOf(IllegalArgumentException.class, rejected((ok, error) -> holder.increment(item, alias, 3, ok, error))),
                        () -> assertInstanceOf(IllegalArgumentException.class, rejected((ok, error) -> holder.decrement(item, alias, 3, ok, error))),
                        () -> assertEquals(10L, count(node, holder, item)),
                        () -> assertEquals(10, direct(holder, Tier.REDIS, item).getCount())
                );
            } finally {
                node.engine.close();
            }
        }
    }

    @Test
    void unsupportedNumberIsRejectedAndMemoryRemainsOutsidePostgres() throws Exception {
        final Property<Counter, BigDecimal> unsupported = Property.create(Counter.class, BigDecimal.class, "unsupported", _ -> BigDecimal.ONE, (_, _) -> {}, Set.of());

        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open(TENANT, DISTRIBUTED);
            final Counters holder = new Counters(node, environment.namespace, TenantScope.SHARED, CoherenceScope.DISTRIBUTED);

            try {
                scheduler(node.engine).shutdown();
                final Counter item = item();
                save(holder, item);

                assertInstanceOf(IllegalArgumentException.class, rejected((ok, error) -> holder.increment(item, unsupported, BigDecimal.ONE, ok, error)));
                assertThrows(IllegalArgumentException.class, () -> holder.incrementBuffered(item, unsupported, BigDecimal.ONE));
                complete((ok, error) -> holder.increment(item, Properties.MEMORY, 5, ok, error));
                holder.decrementBuffered(item, Properties.MEMORY, 2);
                holder.flushBufferedMutations();

                assertEquals(33, direct(holder, Tier.REDIS, item).getMemory());
                assertNull(row(node, holder, item.getId()).field("memory"));
                assertEquals(1L, row(node, holder, item.getId()).get("revision", Long.class));
            } finally {
                node.engine.close();
            }
        }
    }

    private static Stream<Arguments> matrix() {
        return IntStream.range(1, 1 << Tier.values().length).mapToObj(mask -> {
            final Set<Tier> tiers = EnumSet.noneOf(Tier.class);

            for (final Tier tier : Tier.values()) {
                if ((mask & (1 << tier.ordinal())) != 0) {
                    tiers.add(tier);
                }
            }

            return tiers;
        }).flatMap(tiers -> Stream.of(CoherenceScope.values())
                .filter(scope -> scope == CoherenceScope.STANDALONE || tiers.contains(Tier.REDIS))
                .flatMap(scope -> Stream.of(TenantScope.values()).map(tenant -> Arguments.of(tiers, scope, tenant))));
    }
}