package me.trae.foundation.database.engine.integration;

import me.trae.foundation.database.api.coherence.CoherenceScope;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Node;
import me.trae.foundation.database.engine.integration.NumericalFixture.Counter;
import me.trae.foundation.database.engine.integration.NumericalFixture.Counters;
import me.trae.foundation.database.engine.integration.NumericalFixture.Properties;
import org.jooq.Record;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static me.trae.foundation.database.engine.integration.NumericalFixture.*;
import static org.junit.jupiter.api.Assertions.*;

public final class NumericalSimulation {

    public static void main(final String[] arguments) throws Exception {
        final boolean minecraft = "minecraft".equals(arguments[0]);
        final int population = Integer.parseInt(arguments[1]);
        final int ticks = Integer.parseInt(arguments[2]);
        final int period = Integer.parseInt(arguments[3]);
        final boolean local = "local".equals(arguments[4]);

        if (population < 1 || population > 1_000_000 || ticks < 1 || ticks > 200 || period < 1 || (long) population * ticks > 10_000_000L) {
            throw new IllegalArgumentException("Simulation limits exceeded");
        }

        final Set<Tier> tiers = local ? Set.of(Tier.LOCAL) : DISTRIBUTED;
        final CoherenceScope coherence = local ? CoherenceScope.STANDALONE : CoherenceScope.DISTRIBUTED;

        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open("application-one", tiers);
            final Counters first = new Counters(node, environment.namespace, TenantScope.SHARED, coherence);
            final Node peer = !local && !minecraft ? environment.open("application-two", tiers) : node;
            final Counters second = peer == node ? first : new Counters(peer, environment.namespace, TenantScope.SHARED, coherence);

            try {
                final Counter[] itemArray = new Counter[population + 1];

                for (int index = 0; index < itemArray.length; index++) {
                    final Counter item = item(UUID.randomUUID(), 10);
                    item.setEncoded(50L + 2_000L * index);
                    save(first, item);
                    itemArray[index] = item;
                }

                final RoundSixMetrics calls = new RoundSixMetrics();
                final RoundSixMetrics tickMetrics = new RoundSixMetrics();

                calls.start();
                tickMetrics.start();
                final long begin = System.nanoTime();
                long shared = 0L;

                for (int tick = 0; tick < ticks; tick++) {
                    final long start = System.nanoTime();

                    for (int user = 0; user < population; user++) {
                        final long call = System.nanoTime();
                        final Counter item = itemArray[user];

                        if (minecraft) {
                            submitStat(first, item, user + tick);
                        } else {
                            final Counters holder = user % 2 == 0 ? first : second;
                            final boolean hot = (user + tick) % 8 == 0;
                            final Counter target = hot ? itemArray[population] : item;

                            if ((user + tick) % 67 == 0) {
                                complete((ok, error) -> holder.increment(target, Properties.COUNT, 1, ok, error));
                            } else {
                                holder.incrementBuffered(target, Properties.COUNT, 1);
                            }

                            if (hot) {
                                shared++;
                            }
                        }

                        calls.record(System.nanoTime() - call, true);
                    }

                    final long elapsed = System.nanoTime() - start;
                    tickMetrics.record(elapsed, true);
                    calls.sample();
                    final long pause = TimeUnit.MILLISECONDS.toNanos(period) - elapsed;

                    if (tick + 1 < ticks && pause > 0L) {
                        TimeUnit.NANOSECONDS.sleep(pause);
                    }
                }

                final double seconds = (System.nanoTime() - begin) / 1_000_000_000.0;
                final String callMeasurements = calls.finish(seconds, "measured");
                final String tickMeasurements = tickMetrics.finish(seconds, "measured");
                node.engine.flushBufferedMutations();
                if (peer != node) {
                    peer.engine.flushBufferedMutations();
                }

                System.out.println("simulation,logical_population,ticks,requested_period_ms,engines,metric," + RoundSixMetrics.HEADER.substring(RoundSixMetrics.HEADER.indexOf("seconds"), RoundSixMetrics.HEADER.indexOf(",warmup_calls")) + ",attempted,successful,failed,ops_sec,mean_ms,p50_ms,p90_ms,p95_ms,p99_ms,p999_ms,max_ms,cpu_ns_per_call,bytes_per_call,heap_peak_bytes,nonheap_peak_bytes,gc_count,gc_ms,status");
                final String prefix = "%s,%d,%d,%d,%d,".formatted(arguments[0], population, ticks, period, peer == node ? 1 : 2);
                System.out.println(prefix + "calls," + callMeasurements);
                System.out.println(prefix + "tick-calling-thread," + tickMeasurements);

                assertFalse(first.hasBufferedMutations());
                assertFalse(second.hasBufferedMutations());
                for (int user = 0; user < population; user++) {
                    final Counter item = itemArray[user];

                    if (minecraft) {
                        verifyStats(node, first, item, user, ticks);
                    } else {
                        long expected = 10L;

                        for (int tick = 0; tick < ticks; tick++) {
                            expected += (user + tick) % 8 == 0 ? 0L : 1L;
                        }

                        assertEquals(expected, count(node, first, item));
                    }
                }

                assertEquals(10L + shared, count(node, first, itemArray[population]));
                System.out.printf("verified,%d,%d%n", calls.successes(), shared);
            } finally {
                first.getFailedBufferedMutations().keySet().forEach(id -> first.resolveBufferedMutationFailure(id, true));
                second.getFailedBufferedMutations().keySet().forEach(id -> second.resolveBufferedMutationFailure(id, true));
                node.engine.close();
                if (peer != node) {
                    peer.engine.close();
                }
            }
        }
    }

    private static void submitStat(final Counters holder, final Counter item, final int index) {
        switch (index % 6) {
            case 0 -> holder.incrementBuffered(item, Properties.COUNT, 1);
            case 1 -> holder.incrementBuffered(item, Properties.TOTAL, 1L);
            case 2 -> holder.incrementBuffered(item, Properties.SINGLE, 1.0F);
            case 3 -> holder.incrementBuffered(item, Properties.DECIMAL, 1.0);
            case 4 -> holder.incrementBuffered(item, Properties.MEMORY, 1);
            default -> holder.incrementBuffered(item, Properties.ENCODED, 1L);
        }
    }

    private static void verifyStats(final Node node, final Counters holder, final Counter item, final int user, final int ticks) throws Exception {
        final int[] expected = new int[6];

        for (int tick = 0; tick < ticks; tick++) {
            expected[(user + tick) % expected.length]++;
        }

        final Counter stored = direct(holder, node.redis == null ? Tier.LOCAL : Tier.REDIS, item);
        assertEquals(10 + expected[0], stored.getCount());
        assertEquals(100L + expected[1], stored.getTotal());
        assertEquals(1.25F + expected[2], stored.getSingle());
        assertEquals(2.5 + expected[3], stored.getDecimal());
        assertEquals(30 + expected[4], stored.getMemory());
        assertEquals(item.getEncoded() + expected[5], stored.getEncoded());

        if (node.postgres != null) {
            final Record row = row(node, holder, item.getId());
            assertEquals(stored.getCount(), row.get("count", Integer.class));
            assertEquals(stored.getTotal(), row.get("total", Long.class));
            assertEquals(stored.getSingle(), row.get("single", Float.class));
            assertEquals(stored.getDecimal(), row.get("decimal", Double.class));
            assertEquals("counter:" + stored.getEncoded(), row.get("encoded", String.class));
        }
    }
}