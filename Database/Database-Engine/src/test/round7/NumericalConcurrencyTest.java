package me.trae.foundation.database.engine.integration;

import me.trae.foundation.database.api.coherence.CoherenceScope;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.concurrency.MutationBuffer;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Node;
import me.trae.foundation.database.engine.integration.NumericalFixture.Counter;
import me.trae.foundation.database.engine.integration.NumericalFixture.Counters;
import me.trae.foundation.database.engine.integration.NumericalFixture.Properties;
import me.trae.foundation.database.engine.mutation.FailedBufferedMutation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static me.trae.foundation.database.engine.integration.NumericalFixture.*;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(60)
final class NumericalConcurrencyTest {

    @Test
    void drainMustPreserveBothGenerationsOfAKeyReinsertedDuringTraversal() throws Exception {
        final MutationBuffer<Integer, Long> buffer = new MutationBuffer<>();
        final CountDownLatch atNextKey = new CountDownLatch(1);
        final CountDownLatch reinserted = new CountDownLatch(1);

        buffer.compute(0, (_, _) -> 1L);
        buffer.compute(16, (_, _) -> 2L);

        try (final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor()) {
            final Future<Map<Integer, Long>> drain = workers.submit(() -> buffer.drain(key -> {
                if (key == 16) {
                    atNextKey.countDown();
                    try {
                        assertTrue(reinserted.await(4L, TimeUnit.SECONDS));
                    } catch (final InterruptedException failure) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(failure);
                    }
                }

                return true;
            }));

            try {
                assertTrue(atNextKey.await(4L, TimeUnit.SECONDS));
                buffer.compute(0, (_, prior) -> {
                    assertNull(prior, "First generation should already be detached");

                    return 3L;
                });
            } finally {
                reinserted.countDown();
            }

            final Map<Integer, Long> first = drain.get(4L, TimeUnit.SECONDS);
            final Map<Integer, Long> second = buffer.drain(_ -> true);
            assertEquals(4L, first.getOrDefault(0, 0L) + second.getOrDefault(0, 0L), () -> "Both accepted generations must survive: " + first + " and " + second);
            assertEquals(2L, first.getOrDefault(16, 0L) + second.getOrDefault(16, 0L));
            assertTrue(buffer.isEmpty());
        }
    }

    @Test
    void immediateBufferedAndOrdinaryUpdatesPreserveExactCountsAcrossEngines() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node primary = environment.open("one", DISTRIBUTED);
            final Node peer = environment.open("two", DISTRIBUTED);
            final Counters first = new Counters(primary, environment.namespace, TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
            final Counters second = new Counters(peer, environment.namespace, TenantScope.SHARED, CoherenceScope.DISTRIBUTED);

            try (final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor()) {
                final Counter item = item();
                final Counter neighboring = item();

                neighboring.setEncoded(55L);
                save(first, item);
                save(first, neighboring);
                final CountDownLatch start = new CountDownLatch(1);

                final List<Future<?>> work = IntStream.range(0, 12).mapToObj(worker -> workers.submit(() -> {
                    assertTrue(start.await(6L, TimeUnit.SECONDS));
                    final Counters holder = worker % 2 == 0 ? first : second;

                    for (int index = 0; index < 12; index++) {
                        holder.incrementBuffered(item, Properties.COUNT, 3);
                        holder.decrementBuffered(item, Properties.COUNT, 1);
                        holder.incrementBuffered(item, Properties.TOTAL, 2L);
                        holder.decrementBuffered(item, Properties.TOTAL, 2L);

                        if (worker < 4) {
                            complete((ok, error) -> holder.increment(item, Properties.COUNT, 1, ok, error));
                            complete((ok, error) -> holder.decrement(item, Properties.COUNT, 1, ok, error));
                        }

                        if (index % 4 == 0) {
                            holder.flushBufferedMutations();
                        }
                    }

                    return null;
                })).collect(java.util.stream.Collectors.<Future<?>>toList());

                final Future<?> ordinary = workers.submit(() -> {
                    assertTrue(start.await(6L, TimeUnit.SECONDS));
                    complete((ok, error) -> second.update(item, working -> working.setMarker("peer"), ok, error));

                    return null;
                });

                start.countDown();
                for (final Future<?> future : work) {
                    future.get(35L, TimeUnit.SECONDS);
                }

                ordinary.get(10L, TimeUnit.SECONDS);
                primary.engine.flushBufferedMutations();
                peer.engine.flushBufferedMutations();

                assertEquals(298L, count(primary, first, item));
                assertEquals(298, direct(second, Tier.REDIS, item).getCount());
                assertEquals(100L, row(primary, first, item.getId()).get("total", Long.class));
                assertEquals("peer", row(primary, first, item.getId()).get("marker", String.class));
                assertEquals(10L, count(primary, first, neighboring));
                assertEquals(10, item.getCount());
                assertFalse(first.hasBufferedMutations());
                assertFalse(second.hasBufferedMutations());
            } finally {
                primary.engine.close();
                peer.engine.close();
            }
        }
    }

    @Test
    void deletionRacingWithAFlushDoesNotResurrectTheEntity() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node writer = environment.open(TENANT, DISTRIBUTED);
            final Node deleter = environment.open(TENANT, DISTRIBUTED);
            final Counters holder = new Counters(writer, environment.namespace, TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
            final Counters peer = new Counters(deleter, environment.namespace, TenantScope.SHARED, CoherenceScope.DISTRIBUTED);

            try (final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor()) {
                scheduler(writer.engine).shutdown();
                final Counter item = item();
                save(holder, item);
                holder.incrementBuffered(item, Properties.COUNT, 5);
                final CountDownLatch ready = new CountDownLatch(2);
                final CountDownLatch start = new CountDownLatch(1);
                final Future<?> mutation = workers.submit(() -> {
                    ready.countDown();
                    assertTrue(start.await(4L, TimeUnit.SECONDS));
                    holder.flushBufferedMutations();

                    return null;
                });
                final Future<?> deletion = workers.submit(() -> {
                    ready.countDown();
                    assertTrue(start.await(4L, TimeUnit.SECONDS));
                    complete((ok, error) -> peer.delete(item, ok, error));

                    return null;
                });

                assertTrue(ready.await(4L, TimeUnit.SECONDS));
                start.countDown();
                mutation.get(15L, TimeUnit.SECONDS);
                deletion.get(15L, TimeUnit.SECONDS);
                assertNull(row(writer, holder, item.getId()));
                assertTrue(cached(peer, Tier.REDIS, item).isEmpty());
                assertTrue(peer.findByProperty(Properties.ENCODED, 50L, Tier.REDIS).isEmpty());

                final FailedBufferedMutation<Counter> retained = holder.getFailedBufferedMutations().get(item.getId());
                if (retained != null) {
                    assertInstanceOf(NoSuchElementException.class, retained.cause());
                    assertEquals(5L, retained.mutation().changes().get(Properties.COUNT));
                }
            } finally {
                holder.getFailedBufferedMutations().keySet().forEach(id -> holder.resolveBufferedMutationFailure(id, true));
                writer.engine.close();
                deleter.engine.close();
            }
        }
    }

    @Test
    void isolatedTenantsWithSameIdKeepIndependentAbsoluteAndBufferedValues() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node first = environment.open("one", DISTRIBUTED);
            final Node second = environment.open("two", DISTRIBUTED);
            final Counters one = new Counters(first, environment.namespace, TenantScope.ISOLATED, CoherenceScope.DISTRIBUTED);
            final Counters two = new Counters(second, environment.namespace, TenantScope.ISOLATED, CoherenceScope.DISTRIBUTED);

            try (final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor()) {
                scheduler(first.engine).shutdown();
                scheduler(second.engine).shutdown();
                final Counter left = item();
                final Counter right = item(left.getId(), 100);
                save(one, left);
                save(two, right);
                final CountDownLatch start = new CountDownLatch(1);

                final Future<?> leftWork = workers.submit(() -> {
                    assertTrue(start.await(4L, TimeUnit.SECONDS));
                    one.incrementBuffered(left, Properties.COUNT, 7);
                    complete((ok, error) -> one.update(left, current -> current.setCount(30), ok, error));
                    one.flushBufferedMutations();

                    return null;
                });
                final Future<?> rightWork = workers.submit(() -> {
                    assertTrue(start.await(4L, TimeUnit.SECONDS));
                    two.decrementBuffered(right, Properties.COUNT, 9);
                    complete((ok, error) -> two.decrement(right, Properties.TOTAL, 20L, ok, error));
                    two.flushBufferedMutations();

                    return null;
                });

                start.countDown();
                leftWork.get(20L, TimeUnit.SECONDS);
                rightWork.get(20L, TimeUnit.SECONDS);
                assertEquals(37L, count(first, one, left));
                assertEquals(91L, count(second, two, right));
                assertEquals(37, direct(one, Tier.REDIS, left).getCount());
                assertEquals(91, direct(two, Tier.REDIS, right).getCount());
                assertEquals(80L, row(second, two, right.getId()).get("total", Long.class));

                complete((ok, error) -> one.delete(left, ok, error));
                assertInstanceOf(NoSuchElementException.class, rejected((ok, error) -> one.increment(left, Properties.COUNT, 1, ok, error)));
                assertNull(row(first, one, left.getId()));
                assertEquals(91L, count(second, two, right));
            } finally {
                first.engine.close();
                second.engine.close();
            }
        }
    }

    @Test
    void helperJvmCommitsWhileHaltedJvmLosesOnlyPendingInMemoryWork() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node primary = environment.open(TENANT, DISTRIBUTED);
            final Counters holder = new Counters(primary, environment.namespace, TenantScope.SHARED, CoherenceScope.DISTRIBUTED);

            try {
                final Counter item = item();
                save(holder, item);

                holder.incrementBuffered(item, Properties.COUNT, 2);
                child(environment.namespace, item.getId(), "flush", 0);
                primary.engine.flushBufferedMutations();
                assertEquals(17L, count(primary, holder, item));
                assertEquals(17, direct(holder, Tier.REDIS, item).getCount());

                child(environment.namespace, item.getId(), "halt", 72);
                assertEquals(17L, count(primary, holder, item));
                assertEquals(17, direct(holder, Tier.REDIS, item).getCount());

                complete((ok, error) -> holder.increment(item, Properties.COUNT, 1, ok, error));
                assertEquals(18L, count(primary, holder, item));
            } finally {
                primary.engine.close();
            }
        }
    }

    public static void main(final String[] arguments) throws Exception {
        final Node node = new EngineIntegrationEnvironment(arguments[0]).open(TENANT, DISTRIBUTED);
        final Counters holder = new Counters(node, arguments[0], TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
        final Counter item = item(UUID.fromString(arguments[1]), 10);

        scheduler(node.engine).shutdown();
        holder.incrementBuffered(item, Properties.COUNT, 5);
        if ("halt".equals(arguments[2])) {
            assertTrue(holder.hasBufferedMutations());
            Runtime.getRuntime().halt(72);
        }

        node.engine.close();
        node.close();
    }

    private static void child(final String table, final UUID id, final String action, final int expected) throws Exception {
        final Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        final Process process = new ProcessBuilder(java.toString(), "-Xmx192m", "-XX:ActiveProcessorCount=2", "-cp", System.getProperty("java.class.path"), NumericalConcurrencyTest.class.getName(), table, id.toString(), action).inheritIO().start();

        try {
            assertTrue(process.waitFor(18L, TimeUnit.SECONDS));
            assertEquals(expected, process.exitValue());
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly().waitFor(5L, TimeUnit.SECONDS);
            }
        }
    }
}