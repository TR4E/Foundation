package me.trae.foundation.database.engine.integration;

import io.lettuce.core.KillArgs;
import me.trae.foundation.database.api.coherence.CoherenceScope;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Item;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.ItemHolder;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Node;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.jooq.exception.DataAccessException;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(45)
final class RoundFiveIntegrityTest {

    private static final Set<Tier> TIERS = Set.of(Tier.LOCAL, Tier.REDIS, Tier.POSTGRES);

    @Test
    void staleCallerCannotOverwriteConcurrentChangesToDifferentProperties() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment(); final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final Node first = environment.open("mixed", TIERS);
            final Node second = environment.open("mixed", TIERS);
            final ItemHolder writer = first.holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
            final ItemHolder peer = second.holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
            final Item caller = RunDatabaseBenchmark.item(0);
            final UUID id = caller.getId();

            EngineIntegrationEnvironment.save(writer, caller);

            final CountDownLatch start = new CountDownLatch(1);

            final Future<?> counts = executor.submit(() -> {
                await(start);

                for (int index = 0; index < 12; index++) {
                    EngineIntegrationEnvironment.update(writer, caller, item -> item.setCount(item.getCount() + 1));
                }
            });
            final Future<?> groups = executor.submit(() -> {
                await(start);

                for (int index = 0; index < 12; index++) {
                    final String group = "group-%d".formatted(index);

                    EngineIntegrationEnvironment.update(peer, caller, item -> item.setGroup(group));
                }
            });

            start.countDown();

            counts.get(20L, TimeUnit.SECONDS);
            groups.get(20L, TimeUnit.SECONDS);

            assertEquals(0, caller.getCount());
            assertEquals("before", caller.getGroup());
            assertEquals(12, peer.findById(id).orElseThrow().getCount());

            for (final Tier tier : Set.of(Tier.REDIS, Tier.POSTGRES)) {
                final Item stored = peer.findById(id, tier).orElseThrow();

                assertEquals(12, stored.getCount());
                assertEquals("group-11", stored.getGroup());
                assertTrue(peer.findAllByProperty(Properties.GROUP, "before", tier).isEmpty());
                assertEquals(id, peer.findByProperty(Properties.GROUP, "group-11", tier).orElseThrow().getId());
                assertEquals(id, peer.findByProperty(Properties.CODE, "code-0", tier).orElseThrow().getId());
            }

            final Long revision = first.postgres.getContext().fetchSingle("select revision from %s".formatted(environment.namespace)).get(0, Long.class);

            assertEquals(25L, revision);
        }
    }

    @Test
    void rejectedConsumerNeverExposesItsWorkingCopyToWarmPeerReads() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment(); final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final Node first = environment.open("rejection", TIERS);
            final Node second = environment.open("rejection", TIERS);
            final ItemHolder writer = first.holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
            final ItemHolder reader = second.holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
            final Item caller = RunDatabaseBenchmark.item(0);
            final UUID id = caller.getId();

            caller.setMemory("original-memory");

            EngineIntegrationEnvironment.save(writer, caller);

            assertEquals("original-memory", reader.findById(id).orElseThrow().getMemory());

            final CountDownLatch changed = new CountDownLatch(1);
            final CountDownLatch release = new CountDownLatch(1);
            final IllegalArgumentException rejection = new IllegalArgumentException("Injected consumer rejection");
            final AtomicReference<Throwable> failure = new AtomicReference<>();
            final Future<?> updating = executor.submit(() -> writer.update(caller, item -> {
                item.setCode("discarded");
                item.setGroup("discarded");
                item.setMemory("discarded");
                item.setCount(99);

                changed.countDown();

                await(release);

                throw rejection;
            }, () -> fail("Rejected consumer completed successfully"), failure::set));

            try {
                await(changed);

                final Future<?> reading = executor.submit(() -> {
                    for (int attempt = 0; attempt < 20; attempt++) {
                        assertOriginal(reader.findById(id).orElseThrow());
                    }
                });

                reading.get(4L, TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }

            updating.get(10L, TimeUnit.SECONDS);

            assertSame(rejection, failure.get());
            assertOriginal(caller);
            assertOriginal(reader.findById(id).orElseThrow());
            assertOriginal(reader.findById(id, Tier.REDIS).orElseThrow());

            final Item persisted = reader.findById(id, Tier.POSTGRES).orElseThrow();

            assertEquals("code-0", persisted.getCode());
            assertEquals(0, persisted.getCount());
            assertTrue(reader.findByProperty(Properties.CODE, "discarded").isEmpty());

            EngineIntegrationEnvironment.update(reader, caller, item -> {
                item.setCode("discarded");
                item.setCount(1);
            });

            assertEquals(id, writer.findByProperty(Properties.CODE, "discarded").orElseThrow().getId());
            assertEquals(1, writer.findById(id, Tier.POSTGRES).orElseThrow().getCount());
        }
    }

    @Test
    void deleteFollowingAnInFlightUpdateRemovesTheCommittedEntityAndIndexes() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment(); final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final Node first = environment.open("delete", TIERS);
            final Node second = environment.open("delete", TIERS);
            final ItemHolder writer = first.holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
            final ItemHolder peer = second.holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
            final Item caller = RunDatabaseBenchmark.item(0);

            EngineIntegrationEnvironment.save(writer, caller);

            assertTrue(peer.findById(caller.getId()).isPresent());

            final CountDownLatch changed = new CountDownLatch(1);
            final CountDownLatch deleting = new CountDownLatch(1);
            final CountDownLatch release = new CountDownLatch(1);
            final Future<?> update = executor.submit(() -> EngineIntegrationEnvironment.update(writer, caller, item -> {
                item.setCode("changed");
                item.setGroup("changed");

                changed.countDown();

                await(release);
            }));

            try {
                await(changed);

                final Future<?> delete = executor.submit(() -> {
                    deleting.countDown();

                    EngineIntegrationEnvironment.delete(peer, caller);
                });

                await(deleting);

                assertTrue(awaitAdvisoryWait(first), "Delete did not contend for the writer's advisory lock");

                release.countDown();

                update.get(12L, TimeUnit.SECONDS);
                delete.get(12L, TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }

            assertTrue(writer.findById(caller.getId()).isEmpty());
            assertTrue(peer.findById(caller.getId(), Tier.POSTGRES).isEmpty());
            assertTrue(peer.findByProperty(Properties.CODE, "code-0").isEmpty());
            assertTrue(peer.findByProperty(Properties.CODE, "changed").isEmpty());
            assertTrue(peer.findAllByProperty(Properties.GROUP, "changed").isEmpty());

            final Item replacement = new Item(UUID.randomUUID());

            replacement.setCode("changed");

            EngineIntegrationEnvironment.save(writer, replacement);

            assertEquals(replacement.getId(), peer.findByProperty(Properties.CODE, "changed", Tier.REDIS).orElseThrow().getId());
        }
    }

    @Test
    void repeatedConnectionInterruptionsAllowLaterIndexedMutations() {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node first = environment.open("reconnect", TIERS);
            final Node second = environment.open("reconnect", TIERS);
            final ItemHolder writer = first.holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
            final ItemHolder peer = second.holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
            final Item caller = RunDatabaseBenchmark.item(0);
            final UUID id = caller.getId();

            EngineIntegrationEnvironment.save(writer, caller);

            for (int cycle = 1; cycle <= 3; cycle++) {
                final long clientId = first.redis.getCommands().clientId();

                assertEquals(1L, second.redis.getCommands().clientKill(new KillArgs().id(clientId)));
                assertNotEquals(clientId, first.redis.getCommands().clientId());

                final int pid = first.postgres.getContext().fetchSingle("select pg_backend_pid()").get(0, Integer.class);

                assertEquals(Boolean.TRUE, second.postgres.getContext().fetchSingle("select pg_terminate_backend(?, 3000)", pid).get(0, Boolean.class));

                assertNotEquals(pid, backendPidAfterReconnect(first));

                verifyRecoveredMutation(writer, peer, caller, cycle);
            }
        }
    }

    private static boolean awaitAdvisoryWait(final Node node) throws InterruptedException {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4L);

        while (System.nanoTime() < deadline) {
            final Boolean waiting = node.postgres.getContext().fetchSingle("select exists(select 1 from pg_locks where locktype = 'advisory' and not granted and database = (select oid from pg_database where datname = current_database()))").get(0, Boolean.class);

            if (Boolean.TRUE.equals(waiting)) {
                return true;
            }

            Thread.sleep(10L);
        }

        return false;
    }

    private static int backendPidAfterReconnect(final Node node) {
        try {
            return node.postgres.getContext().fetchSingle("select pg_backend_pid()").get(0, Integer.class);
        } catch (final DataAccessException exception) {
            return node.postgres.getContext().fetchSingle("select pg_backend_pid()").get(0, Integer.class);
        }
    }

    private static void verifyRecoveredMutation(final ItemHolder writer, final ItemHolder peer, final Item caller, final int cycle) {
        final String previous = cycle == 1 ? "code-0" : "recovered-%d".formatted(cycle - 1);
        final String code = "recovered-%d".formatted(cycle);

        assertEquals(cycle - 1, writer.findById(caller.getId(), Tier.POSTGRES).orElseThrow().getCount());

        EngineIntegrationEnvironment.update(writer, caller, item -> {
            item.setCount(item.getCount() + 1);
            item.setCode(code);
        });

        for (final Tier tier : Set.of(Tier.REDIS, Tier.POSTGRES)) {
            assertTrue(peer.findByProperty(Properties.CODE, previous, tier).isEmpty());
            assertEquals(cycle, peer.findByProperty(Properties.CODE, code, tier).orElseThrow().getCount());
        }
    }

    private static void assertOriginal(final Item item) {
        assertEquals("code-0", item.getCode());
        assertEquals("before", item.getGroup());
        assertEquals("original-memory", item.getMemory());
        assertEquals(0, item.getCount());
    }

    private static void await(final CountDownLatch latch) {
        try {
            assertTrue(latch.await(8L, TimeUnit.SECONDS), "Timed out waiting for test barrier");
        } catch (final InterruptedException exception) {
            Thread.currentThread().interrupt();

            fail("Interrupted waiting for test barrier", exception);
        }
    }
}