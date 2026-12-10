package me.trae.foundation.database.engine.integration;

import me.trae.foundation.database.api.coherence.CoherenceScope;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Node;
import me.trae.foundation.database.engine.integration.NumericalFixture.Counter;
import me.trae.foundation.database.engine.integration.NumericalFixture.Counters;
import me.trae.foundation.database.engine.integration.NumericalFixture.Properties;

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static me.trae.foundation.database.engine.integration.NumericalFixture.*;
import static org.junit.jupiter.api.Assertions.*;

public final class NumericalSoak {

    private static final int WORKERS = 10;
    private static final int PER_WORKER = 20;

    public static void main(final String[] arguments) throws Exception {
        final int seconds = Integer.parseInt(arguments[0]);
        final int dataset = Integer.parseInt(arguments[1]);

        if (seconds < 5 || seconds > 86_400 || dataset < 8 || dataset > 2000) {
            throw new IllegalArgumentException("Invalid soak bounds");
        }

        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment();
             final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor()) {
            final Node node = environment.open(TENANT, DISTRIBUTED);
            final Counters holder = new Counters(node, environment.namespace, TenantScope.SHARED, CoherenceScope.DISTRIBUTED);

            try {
                final Counter[] itemArray = new Counter[dataset];
                for (int index = 0; index < dataset; index++) {
                    final Counter item = item(UUID.randomUUID(), 10);
                    item.setEncoded(8000L + index);
                    save(holder, item);
                    itemArray[index] = item;
                }

                final long[] expected = new long[dataset];
                java.util.Arrays.fill(expected, 10L);
                System.out.println("phase,seconds,submitted,pending,failed,used_heap,committed_heap,nonheap,platform_threads,gc_count,gc_ms");
                System.gc();
                sample("initial-gc", 0, 0L, holder);
                final long started = System.nanoTime();
                long accepted = 0L;

                for (int second = 1; second <= seconds; second++) {
                    final int startIndex = (second - 1) * PER_WORKER * WORKERS;
                    final List<Future<?>> producerList = new ArrayList<>();

                    for (int worker = 0; worker < WORKERS; worker++) {
                        final int start = startIndex + worker * PER_WORKER;
                        producerList.add(workers.submit(() -> {
                            for (int ordinal = start; ordinal < start + PER_WORKER; ordinal++) {
                                final Counter item = itemArray[target(ordinal, dataset)];
                                if (ordinal % 4 == 0) {
                                    holder.decrementBuffered(item, Properties.COUNT, 1);
                                } else {
                                    holder.incrementBuffered(item, Properties.COUNT, 1);
                                }
                            }
                        }));
                    }

                    for (final Future<?> producer : producerList) {
                        producer.get(8L, TimeUnit.SECONDS);
                    }
                    accepted += WORKERS * PER_WORKER;

                    for (int ordinal = startIndex; ordinal < startIndex + WORKERS * PER_WORKER; ordinal++) {
                        expected[target(ordinal, dataset)] += ordinal % 4 == 0 ? -1L : 1L;
                    }

                    if (second % 5 == 0) {
                        sample("measured", second, accepted, holder);
                    }

                    final long wait = started + TimeUnit.SECONDS.toNanos(second) - System.nanoTime();
                    if (wait > 0L) {
                        TimeUnit.NANOSECONDS.sleep(wait);
                    }
                }

                holder.flushBufferedMutations();
                assertFalse(holder.hasBufferedMutations());
                long expectedTotal = 0L;
                long actualTotal = 0L;
                long mismatches = 0L;

                for (int index = 0; index < dataset; index++) {
                    final Counter item = itemArray[index];
                    final long postgres = count(node, holder, item);
                    final long redis = direct(holder, Tier.REDIS, item).getCount();

                    expectedTotal += expected[index];
                    actualTotal += postgres;
                    if (expected[index] != postgres || redis != postgres) {
                        mismatches++;
                    }
                }

                final double measured = (System.nanoTime() - started) / 1_000_000_000.0;
                System.gc();
                sample("final-gc", seconds, accepted, holder);
                System.out.printf(java.util.Locale.ROOT, "soak_reconciled,%.3f,%d,%d,%d,%d%n", measured, accepted, mismatches, expectedTotal, actualTotal);
                assertEquals(0L, mismatches, "Steady state exact counter reconciliation");
            } finally {
                holder.getFailedBufferedMutations().keySet().forEach(id -> holder.resolveBufferedMutationFailure(id, true));
                node.engine.close();
            }
        }
    }

    private static int target(final int ordinal, final int size) {
        return ordinal % 5 == 0 ? Math.floorMod(Integer.rotateLeft(ordinal * 0x9E3779B9, 13), size) : ordinal % Math.min(8, size);
    }

    private static void sample(final String status, final int seconds, final long accepted, final Counters holder) throws Exception {
        final Object registry = field(me.trae.foundation.database.engine.holder.EntityHolder.class, "bufferedMutationRegistry").get(holder);
        final Object buffer = field(registry.getClass(), "mutationBuffer").get(registry);
        final int pending = me.trae.foundation.database.concurrency.MutationBuffer.class.cast(buffer).size();
        final MemoryMXBean memory = ManagementFactory.getMemoryMXBean();
        final long gcCount = ManagementFactory.getGarbageCollectorMXBeans().stream().mapToLong(bean -> bean.getCollectionCount()).sum();
        final long gcMillis = ManagementFactory.getGarbageCollectorMXBeans().stream().mapToLong(bean -> bean.getCollectionTime()).sum();

        System.out.printf("%s,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d%n", status, seconds, accepted, pending, holder.getFailedBufferedMutations().size(), memory.getHeapMemoryUsage().getUsed(), memory.getHeapMemoryUsage().getCommitted(), memory.getNonHeapMemoryUsage().getUsed(), ManagementFactory.getThreadMXBean().getThreadCount(), gcCount, gcMillis);
    }
}