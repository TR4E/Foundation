package me.trae.foundation.database.engine.integration;

import io.lettuce.core.pubsub.StatefulRedisPubSubConnection;
import io.lettuce.core.pubsub.api.sync.RedisPubSubCommands;
import me.trae.foundation.database.api.cache.LocalCachePolicy;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.engine.DatabaseEngine;
import me.trae.foundation.database.engine.integration.CacheFixture.Holder;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Item;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Node;
import me.trae.foundation.database.redis.driver.RedisDriver;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.*;

final class TargetedSubscriptionFailureTest {

    @Test
    void pointReadsWaitForAcknowledgementAndRecoverFromLostSubscribeAndUnsubscribeReplies() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final AtomicReference<CommandProbe> commands = new AtomicReference<>();
            final Node node = environment.open("failed-ack", CacheFixture.ALL, original -> observeCommands(original, commands));
            try (final DatabaseEngine engine = node.engine; final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
                final Holder holder = CacheFixture.open(environment, node, LocalCachePolicy.MANUAL, CacheFixture.LONG, CacheFixture.LONG);
                CacheFixture.scheduler(engine, "cacheExpirationScheduler").shutdown();
                final Item item = CacheFixture.item("failed-ack");
                final String channel = "%s:coherence:0:%s".formatted(environment.namespace, item.getId());
                EngineIntegrationEnvironment.save(holder, item);
                final CommandProbe probe = commands.get();
                final RedisPubSubCommands<String, byte[]> sync = probe.sync();
                final CountDownLatch admitted = new CountDownLatch(1);
                final CountDownLatch resume = new CountDownLatch(1);
                final IllegalStateException lost = new IllegalStateException("Injected lost Redis subscription acknowledgement");
                final RoundSixPostgresRetryChecks.Borrows borrows = RoundSixPostgresRetryChecks.track(node);

                doAnswer(_ -> {
                    probe.delegate().subscribe(channel);
                    admitted.countDown();
                    assertTrue(resume.await(10L, TimeUnit.SECONDS));

                    throw lost;
                }).when(sync).subscribe(channel);
                final Future<IllegalStateException> read = executor.submit(() -> assertThrows(IllegalStateException.class, () -> holder.findById(item.getId(), Tier.POSTGRES)));
                try {
                    assertTrue(admitted.await(5L, TimeUnit.SECONDS));
                    assertEquals(1L, TargetedRoutingTest.subscribers(node, channel));
                    assertEquals(0, borrows.count());
                    assertFalse(read.isDone());
                } finally {
                    resume.countDown();
                }
                assertSame(lost, read.get(5L, TimeUnit.SECONDS));
                assertEquals(0, borrows.count());
                reset(sync);

                doAnswer(_ -> {
                    probe.delegate().unsubscribe(channel);
                    throw lost;
                }).when(sync).unsubscribe(channel);
                assertSame(lost, assertThrows(IllegalStateException.class, holder::expireLocal));
                assertEquals(0L, TargetedRoutingTest.subscribers(node, channel));
                reset(sync);

                final Item current = holder.findById(item.getId(), Tier.POSTGRES).orElseThrow();
                assertEquals(10, current.getCount());
                assertEquals(1, borrows.count());
                assertEquals(1L, TargetedRoutingTest.subscribers(node, channel));
                holder.pin(current);
                assertEquals(10, CacheFixture.store(holder, Tier.LOCAL).get(item.getId()).orElseThrow().getCount());
            }
        }
    }

    @Test
    void pointAdmissionCanResubscribeWhilePruningTheSameInterest() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final AtomicReference<CommandProbe> commands = new AtomicReference<>();
            final Node node = environment.open("resubscribe", CacheFixture.ALL, original -> observeCommands(original, commands));
            try (final DatabaseEngine engine = node.engine; final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
                final Holder holder = CacheFixture.open(environment, node, LocalCachePolicy.MANUAL, CacheFixture.LONG, CacheFixture.LONG);
                CacheFixture.scheduler(engine, "cacheExpirationScheduler").shutdown();
                final Item item = CacheFixture.item("resubscribe");
                final String channel = "%s:coherence:0:%s".formatted(environment.namespace, item.getId());
                assertTrue(holder.findById(item.getId()).isEmpty());
                EngineIntegrationEnvironment.save(holder, item);
                assertEquals(1L, TargetedRoutingTest.subscribers(node, channel));

                final CountDownLatch pruning = new CountDownLatch(1);
                final CountDownLatch reading = new CountDownLatch(1);
                final CountDownLatch resume = new CountDownLatch(1);
                final CommandProbe probe = commands.get();
                doAnswer(_ -> {
                    pruning.countDown();
                    assertTrue(resume.await(10L, TimeUnit.SECONDS));
                    probe.delegate().unsubscribe(channel);

                    return null;
                }).when(probe.sync()).unsubscribe(channel);
                final Future<?> cleanup = executor.submit(holder::expireLocal);
                final Future<Item> active;
                try {
                    assertTrue(pruning.await(5L, TimeUnit.SECONDS));
                    active = executor.submit(() -> {
                        reading.countDown();
                        return holder.findById(item.getId()).orElseThrow();
                    });
                    assertTrue(reading.await(5L, TimeUnit.SECONDS));
                    assertFalse(active.isDone());
                } finally {
                    resume.countDown();
                }
                cleanup.get(5L, TimeUnit.SECONDS);
                final Item snapshot = active.get(5L, TimeUnit.SECONDS);
                holder.pin(snapshot);
                assertEquals(1L, TargetedRoutingTest.subscribers(node, channel));
                assertEquals(10, CacheFixture.store(holder, Tier.LOCAL).get(item.getId()).orElseThrow().getCount());
            }
        }
    }

    private static RedisDriver observeCommands(final RedisDriver original, final AtomicReference<CommandProbe> commands) {
        final RedisDriver driver = spy(original);
        doAnswer(invocation -> {
            @SuppressWarnings("unchecked") final StatefulRedisPubSubConnection<String, byte[]> connection = (StatefulRedisPubSubConnection<String, byte[]>) invocation.callRealMethod();
            final RedisPubSubCommands<String, byte[]> delegate = connection.sync();
            @SuppressWarnings("unchecked") final RedisPubSubCommands<String, byte[]> sync = mock(RedisPubSubCommands.class, delegatesTo(delegate));
            @SuppressWarnings("unchecked") final StatefulRedisPubSubConnection<String, byte[]> wrapper = mock(StatefulRedisPubSubConnection.class, delegatesTo(connection));
            doReturn(sync).when(wrapper).sync();
            commands.set(new CommandProbe(sync, delegate));

            return wrapper;
        }).when(driver).openPubSub();

        return driver;
    }

    private record CommandProbe(RedisPubSubCommands<String, byte[]> sync, RedisPubSubCommands<String, byte[]> delegate) {
    }
}