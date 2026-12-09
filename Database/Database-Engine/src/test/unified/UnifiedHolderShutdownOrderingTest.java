package me.trae.foundation.database.engine.integration;

import me.trae.foundation.database.api.coherence.CoherenceScope;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.engine.DatabaseEngine;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Node;
import me.trae.foundation.database.engine.integration.NumericalFixture.Counters;
import me.trae.foundation.database.redis.driver.RedisDriver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import static me.trae.foundation.database.engine.integration.NumericalFixture.DISTRIBUTED;
import static me.trae.foundation.database.engine.integration.NumericalFixture.TENANT;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

@Timeout(30)
final class UnifiedHolderShutdownOrderingTest {

    @Test
    void constructionRegistersBeforeWaitingShutdown() throws Exception {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open(TENANT, DISTRIBUTED, driver -> pauseSubscription(driver, entered, release));
            final FutureTask<Counters> construction = new FutureTask<>(() -> new Counters(node, environment.namespace, TenantScope.SHARED, CoherenceScope.DISTRIBUTED));
            final Thread constructor = Thread.ofPlatform().daemon().start(construction);
            final FutureTask<Void> shutdown = new FutureTask<>(node.engine::close, null);

            try {
                assertTrue(entered.await(6L, TimeUnit.SECONDS), "Holder did not reach Redis subscription setup");

                final Thread closer = Thread.ofPlatform().daemon().start(shutdown);

                awaitEngineMonitor(closer, constructor, node.engine);
                assertFalse(shutdown.isDone());
            } finally {
                release.countDown();
            }

            assertEquals(environment.namespace, construction.get(10L, TimeUnit.SECONDS).getNamespace());
            shutdown.get(8L, TimeUnit.SECONDS);
            assertThrows(IllegalStateException.class, node.engine::requireOpen);
            assertResources(node, environment.namespace, true);
            verify(node.redis).openPubSub();
        }
    }

    @Test
    void shutdownRejectsWaitingConstructionWithoutAllocatingResources() throws Exception {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open(TENANT, DISTRIBUTED, driver -> spy(driver));
            node.engine.registerBufferedMutation(() -> {}, () -> false, () -> awaitRelease(entered, release));

            final FutureTask<Void> shutdown = new FutureTask<>(node.engine::close, null);
            final Thread closer = Thread.ofPlatform().daemon().start(shutdown);
            final FutureTask<IllegalStateException> construction = new FutureTask<>(() -> assertThrows(IllegalStateException.class, () -> new Counters(node, environment.namespace, TenantScope.SHARED, CoherenceScope.DISTRIBUTED)));

            try {
                assertTrue(entered.await(6L, TimeUnit.SECONDS), "Engine did not reach its close callback");

                final Thread constructor = Thread.ofPlatform().daemon().start(construction);

                awaitEngineMonitor(constructor, closer, node.engine);
                assertResources(node, environment.namespace, false);
                verify(node.redis, never()).openPubSub();
            } finally {
                release.countDown();
            }

            shutdown.get(8L, TimeUnit.SECONDS);
            assertEquals("Database is closed", construction.get(8L, TimeUnit.SECONDS).getMessage());
            assertResources(node, environment.namespace, false);
            verify(node.redis, never()).openPubSub();
        }
    }

    private static RedisDriver pauseSubscription(final RedisDriver driver, final CountDownLatch entered, final CountDownLatch release) {
        final RedisDriver decorated = spy(driver);

        doAnswer(invocation -> {
            awaitRelease(entered, release);

            return invocation.callRealMethod();
        }).when(decorated).openPubSub();

        return decorated;
    }

    private static void awaitRelease(final CountDownLatch entered, final CountDownLatch release) {
        entered.countDown();

        try {
            assertTrue(release.await(15L, TimeUnit.SECONDS), "Test did not release the lifecycle checkpoint");
        } catch (final InterruptedException exception) {
            Thread.currentThread().interrupt();

            fail("Lifecycle checkpoint interrupted", exception);
        }
    }

    private static void awaitEngineMonitor(final Thread waiter, final Thread owner, final DatabaseEngine engine) {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5L);

        while (System.nanoTime() < deadline && waiter.isAlive()) {
            final ThreadInfo info = ManagementFactory.getThreadMXBean().getThreadInfo(waiter.threadId());
            if (info != null && info.getThreadState() == Thread.State.BLOCKED && info.getLockOwnerId() == owner.threadId() && info.getLockInfo().getIdentityHashCode() == System.identityHashCode(engine)) {
                return;
            }

            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1L));
        }

        fail("Expected the second operation to wait on the Engine monitor");
    }

    private static void assertResources(final Node node, final String namespace, final boolean tableExists) {
        final String table = "public." + namespace;
        final String channel = "%s:coherence:%d".formatted(namespace, node.redis.getSettings().getDatabase());

        assertEquals(tableExists, node.postgres.getContext().fetchSingle("select to_regclass(?) is not null", table).get(0, Boolean.class));
        assertEquals(0L, node.redis.getCommands().pubsubNumsub(channel).getOrDefault(channel, 0L));
    }
}