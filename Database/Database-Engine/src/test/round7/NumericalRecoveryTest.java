package me.trae.foundation.database.engine.integration;

import me.trae.foundation.database.api.coherence.CoherenceScope;
import me.trae.foundation.database.api.storage.Storage;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.engine.DatabaseEngine;
import me.trae.foundation.database.engine.holder.EntityHolder;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Node;
import me.trae.foundation.database.engine.integration.NumericalFixture.Counter;
import me.trae.foundation.database.engine.integration.NumericalFixture.Counters;
import me.trae.foundation.database.engine.integration.NumericalFixture.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.EnumMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.BiConsumer;

import static me.trae.foundation.database.engine.integration.NumericalFixture.*;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(45)
final class NumericalRecoveryTest {

    @Test
    void preCommitRejectionRetainsDeltaAndDoesNotBlockAnotherEntityOrHolder() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open(TENANT, DISTRIBUTED);
            final Counters holder = new Counters(node, environment.namespace, TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
            final Counters secondHolder = new Counters(node, environment.namespace + "_other", TenantScope.SHARED, CoherenceScope.DISTRIBUTED);

            try {
                scheduler(node.engine).shutdown();
                final Counter failed = item();
                final Counter other = item();
                final Counter onSecondHolder = item();

                other.setEncoded(100L);
                save(holder, failed);
                save(holder, other);
                save(secondHolder, onSecondHolder);
                node.postgres.getContext().execute("alter table {0} add constraint reject_counter check (count <> 15)", table(holder));

                holder.incrementBuffered(failed, Properties.COUNT, 5);
                holder.incrementBuffered(other, Properties.COUNT, 2);
                secondHolder.incrementBuffered(onSecondHolder, Properties.COUNT, 3);
                node.engine.flushBufferedMutations();

                assertEquals(10L, count(node, holder, failed));
                assertTrue(cached(holder, Tier.REDIS, failed).isEmpty());
                assertEquals(12L, count(node, holder, other));
                assertEquals(13L, count(node, secondHolder, onSecondHolder));
                assertEquals(5L, holder.getFailedBufferedMutations().get(failed.getId()).mutation().changes().get(Properties.COUNT));

                holder.incrementBuffered(failed, Properties.COUNT, 3);
                node.engine.flushBufferedMutations();
                assertEquals(10L, count(node, holder, failed));

                node.postgres.getContext().execute("alter table {0} drop constraint reject_counter", table(holder));
                holder.resolveBufferedMutationFailure(failed.getId(), false);
                node.engine.flushBufferedMutations();

                assertEquals(18L, count(node, holder, failed));
                assertEquals(18, direct(holder, Tier.REDIS, failed).getCount());
                assertFalse(holder.hasBufferedMutations());
            } finally {
                holder.getFailedBufferedMutations().keySet().forEach(id -> holder.resolveBufferedMutationFailure(id, true));
                node.engine.close();
                node.postgres.getContext().dropTableIfExists(table(secondHolder)).execute();
            }
        }
    }

    @Test
    void postCommitPublishFailureCanBeDiscardedWithoutReplayingCommittedDelta() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open(TENANT, DISTRIBUTED);
            final Counters holder = new Counters(node, environment.namespace, TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
            final Field publisher = field(EntityHolder.class, "publisher");
            final Object original = publisher.get(holder);
            final Counter item = item();

            try {
                scheduler(node.engine).shutdown();
                save(holder, item);

                final AtomicInteger publications = new AtomicInteger(0);
                publisher.set(holder, (BiConsumer<UUID, Boolean>) (id, deleted) -> {
                    if (publications.incrementAndGet() == 2) {
                        throw new IllegalStateException("test: publication unavailable");
                    }

                    @SuppressWarnings("unchecked") final BiConsumer<UUID, Boolean> delegate = (BiConsumer<UUID, Boolean>) original;
                    delegate.accept(id, deleted);
                });
                holder.incrementBuffered(item, Properties.COUNT, 5);
                holder.flushBufferedMutations();

                assertEquals(15L, count(node, holder, item));
                assertEquals(15, direct(holder, Tier.REDIS, item).getCount());
                assertEquals("test: publication unavailable", holder.getFailedBufferedMutations().get(item.getId()).cause().getMessage());
                holder.incrementBuffered(item, Properties.COUNT, 2);
                holder.flushBufferedMutations();
                assertEquals(15L, count(node, holder, item));

                holder.resolveBufferedMutationFailure(item.getId(), true);
                publisher.set(holder, original);
                node.engine.flushBufferedMutations();

                assertEquals(17L, count(node, holder, item));
                assertEquals(17, direct(holder, Tier.REDIS, item).getCount());
                assertEquals(3L, row(node, holder, item.getId()).get("revision", Long.class));
                assertFalse(holder.hasBufferedMutations());
            } finally {
                publisher.set(holder, original);
                holder.getFailedBufferedMutations().keySet().forEach(id -> holder.resolveBufferedMutationFailure(id, true));
                node.engine.close();
            }
        }
    }

    @Test
    void overflowDuringFailureResolutionKeepsBothRetainedAndPendingDeltas() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open(TENANT, DISTRIBUTED);
            final Counters holder = new Counters(node, environment.namespace, TenantScope.SHARED, CoherenceScope.DISTRIBUTED);

            try {
                scheduler(node.engine).shutdown();
                final Counter item = item();
                item.setTotal(0L);
                save(holder, item);
                node.postgres.getContext().execute("alter table {0} add constraint reject_large_total check (total < 1000)", table(holder));

                holder.incrementBuffered(item, Properties.TOTAL, Long.MAX_VALUE);
                holder.flushBufferedMutations();
                holder.incrementBuffered(item, Properties.TOTAL, 1L);
                assertThrows(ArithmeticException.class, () -> holder.resolveBufferedMutationFailure(item.getId(), false));
                assertEquals(Long.MAX_VALUE, holder.getFailedBufferedMutations().get(item.getId()).mutation().changes().get(Properties.TOTAL));
                assertEquals(0L, row(node, holder, item.getId()).get("total", Long.class));

                holder.decrementBuffered(item, Properties.TOTAL, 1L);
                node.postgres.getContext().execute("alter table {0} drop constraint reject_large_total", table(holder));
                holder.resolveBufferedMutationFailure(item.getId(), false);
                holder.flushBufferedMutations();

                assertFalse(holder.hasBufferedMutations());
                assertEquals(Long.MAX_VALUE, row(node, holder, item.getId()).get("total", Long.class));
                assertEquals(Long.MAX_VALUE, direct(holder, Tier.REDIS, item).getTotal());
            } finally {
                holder.getFailedBufferedMutations().keySet().forEach(id -> holder.resolveBufferedMutationFailure(id, true));
                node.engine.close();
            }
        }
    }

    @Test
    void failedRedisReconciliationAfterCommitDoesNotRequireReplayingTheDelta() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open(TENANT, DISTRIBUTED);
            final Node peer = environment.open(TENANT, DISTRIBUTED);
            final Counters holder = new Counters(node, environment.namespace, TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
            final Counters reader = new Counters(peer, environment.namespace, TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
            final Field stores = field(EntityHolder.class, "storages");
            @SuppressWarnings("unchecked") final Map<Tier, Storage<UUID, Counter>> original = (Map<Tier, Storage<UUID, Counter>>) stores.get(holder);
            final Counter item = item();

            try {
                scheduler(node.engine).shutdown();
                save(holder, item);

                final AtomicBoolean once = new AtomicBoolean(true);
                final Storage<UUID, Counter> redis = original.get(Tier.REDIS);
                @SuppressWarnings("unchecked") final Storage<UUID, Counter> failSave = (Storage<UUID, Counter>) Proxy.newProxyInstance(Storage.class.getClassLoader(), new Class<?>[]{Storage.class}, (_, method, arguments) -> {
                    if (method.getName().equals("save") && once.getAndSet(false)) {
                        assertEquals(15L, count(peer, reader, item), "Cache failpoint must follow authoritative commit");
                        throw new IllegalStateException("test: cache reconciliation unavailable");
                    }

                    try {
                        return method.invoke(redis, arguments);
                    } catch (final InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                });

                final EnumMap<Tier, Storage<UUID, Counter>> replacement = new EnumMap<>(original);
                replacement.put(Tier.REDIS, failSave);
                stores.set(holder, Map.copyOf(replacement));
                holder.incrementBuffered(item, Properties.COUNT, 5);
                holder.flushBufferedMutations();

                assertEquals("test: cache reconciliation unavailable", holder.getFailedBufferedMutations().get(item.getId()).cause().getMessage());
                assertTrue(cached(reader, Tier.REDIS, item).isEmpty());
                assertEquals(15, reader.findById(item.getId()).orElseThrow().getCount());
                assertEquals(15, direct(reader, Tier.REDIS, item).getCount());
                holder.resolveBufferedMutationFailure(item.getId(), true);
                stores.set(holder, original);
                holder.incrementBuffered(item, Properties.COUNT, 2);
                holder.flushBufferedMutations();

                assertEquals(17L, count(peer, reader, item));
                assertEquals(17, direct(reader, Tier.REDIS, item).getCount());
                assertFalse(holder.hasBufferedMutations());
            } finally {
                stores.set(holder, original);
                holder.getFailedBufferedMutations().keySet().forEach(id -> holder.resolveBufferedMutationFailure(id, true));
                node.engine.close();
                peer.engine.close();
            }
        }
    }

    @Test
    void convertedUniqueConflictLeavesOwnerAndReplaysOnlyAfterExplicitResolution() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open(TENANT, DISTRIBUTED);
            final Counters holder = new Counters(node, environment.namespace, TenantScope.SHARED, CoherenceScope.DISTRIBUTED);

            try {
                scheduler(node.engine).shutdown();
                final Counter item = item();
                final Counter owner = item();

                owner.setEncoded(55L);
                save(holder, item);
                save(holder, owner);

                holder.incrementBuffered(item, Properties.ENCODED, 5L);
                holder.flushBufferedMutations();
                assertEquals("counter:50", row(node, holder, item.getId()).get("encoded", String.class));
                assertEquals("counter:55", row(node, holder, owner.getId()).get("encoded", String.class));
                assertEquals(owner.getId(), holder.findByProperty(Properties.ENCODED, 55L, Tier.REDIS).orElseThrow().getId());
                assertTrue(holder.getFailedBufferedMutations().containsKey(item.getId()));

                complete((ok, error) -> holder.delete(owner, ok, error));
                holder.resolveBufferedMutationFailure(item.getId(), false);
                holder.flushBufferedMutations();

                assertEquals("counter:55", row(node, holder, item.getId()).get("encoded", String.class));
                assertEquals(item.getId(), holder.findByProperty(Properties.ENCODED, 55L, Tier.REDIS).orElseThrow().getId());
                assertFalse(holder.hasBufferedMutations());
            } finally {
                holder.getFailedBufferedMutations().keySet().forEach(id -> holder.resolveBufferedMutationFailure(id, true));
                node.engine.close();
            }
        }
    }

    @Test
    void directAndRegisteredHoldersFlushWithoutDiAndSchedulerSurvivesRuntimeFailure() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open(TENANT, DISTRIBUTED);
            final Counters direct = new Counters(node, environment.namespace, TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
            final Counters registered = new Counters(node, environment.namespace + "_other", TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
            final AtomicInteger runs = new AtomicInteger(0);
            final CountDownLatch retried = new CountDownLatch(1);

            try {
                node.engine.registerHolder(registered);
                assertSame(registered, node.engine.getHolder(Counter.class));
                final Runnable throwOnce = () -> {
                    if (runs.getAndIncrement() == 0) {
                        throw new IllegalStateException("intentional scheduled callback failure");
                    }

                    retried.countDown();
                };

                registerFlush(node.engine, throwOnce);
                registerFlush(node.engine, throwOnce);
                assertEquals(3, Map.class.cast(field(DatabaseEngine.class, "bufferedMutationMap").get(node.engine)).size());

                final Counter first = item();
                final Counter second = item();
                save(direct, first);
                save(registered, second);

                final long submitted = System.nanoTime();
                direct.incrementBuffered(first, Properties.COUNT, 4);
                registered.decrementBuffered(second, Properties.COUNT, 3);

                awaitCount(node, direct, first, 14L);
                awaitCount(node, registered, second, 7L);
                System.out.printf("numerical_scheduler_observed_ms,%d%n", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - submitted));
                assertTrue(retried.await(9L, TimeUnit.SECONDS));
                assertFalse(direct.hasBufferedMutations());
                assertFalse(registered.hasBufferedMutations());
            } finally {
                node.engine.close();
                node.postgres.getContext().dropTableIfExists(table(registered)).execute();
            }
        }
    }

    @Test
    void shutdownFlushesAndSubsequentSubmissionsAreRejected() throws Exception {
        final DatabaseEngine engine = new DatabaseEngine(TENANT);
        final Counters holder = new Counters(engine, "round7_close", Set.of(Tier.LOCAL), TenantScope.SHARED, CoherenceScope.STANDALONE);
        final Counter item = item();

        try {
            save(holder, item);
            holder.incrementBuffered(item, Properties.COUNT, 4);
            closeWhileCheckingAdmission(engine, holder, item);

            assertEquals(14, direct(holder, Tier.LOCAL, item).getCount());
            assertTrue(scheduler(engine).isTerminated());
            assertThrows(IllegalStateException.class, () -> registerFlush(engine, () -> {}));
            assertThrows(IllegalStateException.class, () -> new Counters(engine, "round7_closed", Set.of(Tier.LOCAL), TenantScope.SHARED, CoherenceScope.STANDALONE));

            assertAll(
                    () -> assertThrows(IllegalStateException.class, () -> engine.registerHolder(holder)),
                    () -> assertThrows(IllegalStateException.class, () -> holder.incrementBuffered(item, Properties.COUNT, 1)),
                    () -> assertThrows(IllegalStateException.class, () -> holder.decrementBuffered(item, Properties.COUNT, 1)),
                    () -> assertFalse(holder.hasBufferedMutations(), "Closed Holder accepted pending work without a scheduler")
            );
        } finally {
            holder.flushBufferedMutations();
            engine.close();
        }
    }

    private static void closeWhileCheckingAdmission(final DatabaseEngine engine, final Counters holder, final Counter item) throws Exception {
        final CountDownLatch enteredFlush = new CountDownLatch(1);
        final CountDownLatch allowClose = new CountDownLatch(1);
        final AtomicReference<Thread> closingThread = new AtomicReference<>();

        registerFlush(engine, () -> {
            if (Thread.currentThread() != closingThread.get()) {
                return;
            }

            enteredFlush.countDown();
            try {
                assertTrue(allowClose.await(8L, TimeUnit.SECONDS), "Final flush was not released");
            } catch (final InterruptedException failure) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(failure);
            }
        });

        try (final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor()) {
            final Future<?> closing = workers.submit(() -> {
                closingThread.set(Thread.currentThread());

                engine.close();
            });

            try {
                assertTrue(enteredFlush.await(8L, TimeUnit.SECONDS), "Close did not reach final flush");
                assertAll(
                        () -> assertThrows(IllegalStateException.class, () -> engine.registerHolder(holder)),
                        () -> assertThrows(IllegalStateException.class, () -> holder.incrementBuffered(item, Properties.COUNT, 1)),
                        () -> assertThrows(IllegalStateException.class, () -> holder.decrementBuffered(item, Properties.COUNT, 1))
                );
            } finally {
                allowClose.countDown();
            }

            closing.get(10L, TimeUnit.SECONDS);
        }
    }

    private static void registerFlush(final DatabaseEngine engine, final Runnable flush) throws ReflectiveOperationException {
        final BooleanSupplier pending = () -> false;

        try {
            try {
                DatabaseEngine.class.getMethod("registerBufferedMutation", Runnable.class, BooleanSupplier.class, Runnable.class).invoke(engine, flush, pending, (Runnable) () -> {});
            } catch (final NoSuchMethodException historicalSignature) {
                DatabaseEngine.class.getMethod("registerBufferedMutation", Runnable.class, BooleanSupplier.class).invoke(engine, flush, pending);
            }
        } catch (final InvocationTargetException failure) {
            if (failure.getCause() instanceof final RuntimeException cause) {
                throw cause;
            }

            throw failure;
        }
    }

    private static void awaitCount(final Node node, final Counters holder, final Counter item, final long expected) throws Exception {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5L);

        while (count(node, holder, item) != expected && System.nanoTime() < deadline) {
            Thread.sleep(25L);
        }

        assertEquals(expected, count(node, holder, item));
    }
}