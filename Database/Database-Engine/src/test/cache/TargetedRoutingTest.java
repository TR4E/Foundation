package me.trae.foundation.database.engine.integration;

import io.lettuce.core.pubsub.RedisPubSubAdapter;
import io.lettuce.core.pubsub.StatefulRedisPubSubConnection;
import me.trae.foundation.database.api.cache.LocalCachePolicy;
import me.trae.foundation.database.api.coherence.CoherenceScope;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.engine.DatabaseEngine;
import me.trae.foundation.database.engine.integration.CacheFixture.Holder;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Item;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Node;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

final class TargetedRoutingTest {

    @Test
    void fourServersRouteUpdatesAndDeletionsOnlyToInterestedAccounts() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Wire proxyOne = open(environment, "PROXY-01", LocalCachePolicy.AUTOMATIC);
            final Wire hubOne = open(environment, "HUB-01", LocalCachePolicy.HYBRID);
            final Wire proxyTwo = open(environment, "PROXY-02", LocalCachePolicy.AUTOMATIC);
            final Wire hubTwo = open(environment, "HUB-02", LocalCachePolicy.MANUAL);
            try (final DatabaseEngine first = proxyOne.node().engine; final DatabaseEngine second = hubOne.node().engine; final DatabaseEngine third = proxyTwo.node().engine; final DatabaseEngine fourth = hubTwo.node().engine) {
                final List<Wire> servers = List.of(proxyOne, hubOne, proxyTwo, hubTwo);
                final Item player1 = CacheFixture.item("Player1");
                final Item player2 = CacheFixture.item("Player2");
                final String namespace = environment.namespace + ":coherence:0";
                final String target = "%s:%s".formatted(namespace, player1.getId());
                final String other = "%s:%s".formatted(namespace, player2.getId());
                EngineIntegrationEnvironment.save(hubTwo.holder(), player1);
                EngineIntegrationEnvironment.save(hubTwo.holder(), player2);
                proxyOne.holder().findById(player1.getId()).orElseThrow();
                hubOne.holder().pin(hubOne.holder().findById(player1.getId()).orElseThrow());
                proxyTwo.holder().findById(player2.getId()).orElseThrow();
                final Item manual = hubTwo.holder().findById(player2.getId()).orElseThrow();
                assertEquals(0L, CacheFixture.store(hubTwo.holder(), Tier.LOCAL).size());
                hubTwo.holder().pin(manual);
                assertEquals(2L, subscribers(hubTwo.node(), target));
                assertEquals(2L, subscribers(hubTwo.node(), other));
                assertEquals(0L, subscribers(hubTwo.node(), namespace));

                servers.forEach(server -> server.connection().sync().subscribe(namespace));
                assertEquals(4L, hubTwo.node().redis.getCommands().publish(namespace, new byte[]{0}));
                EngineIntegrationEnvironment.await(Duration.ofSeconds(5L), () -> servers.stream().allMatch(server -> server.count(namespace) == 1));
                servers.forEach(server -> server.connection().sync().unsubscribe(namespace));

                EngineIntegrationEnvironment.update(hubTwo.holder(), player1, entity -> entity.setCount(42));
                awaitDeliveries(proxyOne, hubOne, target, 2);
                assertEquals(0, proxyTwo.count(target));
                assertEquals(0, hubTwo.count(target));
                assertFalse(CacheFixture.store(hubTwo.holder(), Tier.LOCAL).contains(player1.getId()));
                assertEquals(42, CacheFixture.value(hubTwo.node(), environment.namespace, player1.getId()));
                assertTrue(hubOne.holder().isPinnedById(player1.getId()));
                assertEquals(42, hubOne.holder().findById(player1.getId()).orElseThrow().getCount());

                EngineIntegrationEnvironment.delete(hubTwo.holder(), player1);
                awaitDeliveries(proxyOne, hubOne, target, 4);
                EngineIntegrationEnvironment.await(Duration.ofSeconds(5L), () -> !hubOne.holder().isPinnedById(player1.getId()));
                assertEquals(0, proxyTwo.count(target));
                assertEquals(0, hubTwo.count(target));
                assertEquals(0L, CacheFixture.rows(hubTwo.node(), environment.namespace, player1.getId()));
                assertEquals(10, CacheFixture.store(proxyTwo.holder(), Tier.LOCAL).get(player2.getId()).orElseThrow().getCount());
                assertTrue(hubTwo.holder().isPinnedById(player2.getId()));
                System.out.println("delivery,namespace=4,targeted_per_event=2,update_deliveries=4,delete_deliveries=4");

                EngineIntegrationEnvironment.update(proxyTwo.holder(), player2, entity -> entity.setCount(31));
                assertEquals(2L, proxyTwo.node().redis.getCommands().publish(other, new byte[]{0}));
                EngineIntegrationEnvironment.await(Duration.ofSeconds(5L), () -> proxyTwo.count(other) == 3 && hubTwo.count(other) == 3);
                assertEquals(31, CacheFixture.store(proxyTwo.holder(), Tier.LOCAL).get(player2.getId()).orElseThrow().getCount());
            }
        }
    }

    @Test
    void holderWithoutLocalPublishesAndStandaloneDoesNotSubscribe() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Wire peer = open(environment, "peer", LocalCachePolicy.AUTOMATIC);
            final Node backend = environment.open("publisher", Set.of(Tier.POSTGRES, Tier.REDIS));
            final AtomicReference<StatefulRedisPubSubConnection<String, byte[]>> subscription = new AtomicReference<>();
            final Node standalone = environment.open("standalone", CacheFixture.ALL, original -> CacheCoherenceTest.observeSubscription(original, subscription));
            try (final DatabaseEngine first = peer.node().engine; final DatabaseEngine second = backend.engine; final DatabaseEngine third = standalone.engine) {
                final Holder source = CacheFixture.open(environment, backend, LocalCachePolicy.AUTOMATIC, CacheFixture.LONG, CacheFixture.LONG);
                final Holder local = new Holder(standalone, environment.namespace, TenantScope.SHARED, CoherenceScope.STANDALONE, LocalCachePolicy.AUTOMATIC, CacheFixture.LONG, CacheFixture.LONG, CacheFixture.Fields.class);
                standalone.engine.registerHolder(local);
                final Item item = CacheFixture.item("remote-only");
                final String channel = "%s:coherence:0:%s".formatted(environment.namespace, item.getId());
                EngineIntegrationEnvironment.save(source, item);
                local.findById(item.getId()).orElseThrow();
                assertNull(subscription.get());
                peer.holder().findById(item.getId()).orElseThrow();
                assertEquals(1L, subscribers(backend, channel));
                EngineIntegrationEnvironment.update(source, item, entity -> entity.setCount(51));
                EngineIntegrationEnvironment.await(Duration.ofSeconds(5L), () -> peer.count(channel) == 2);
                assertFalse(CacheFixture.store(peer.holder(), Tier.LOCAL).contains(item.getId()));
                assertEquals(51, CacheFixture.value(backend, environment.namespace, item.getId()));
            }
        }
    }

    static long subscribers(final Node node, final String channel) {
        return node.redis.getCommands().pubsubNumsub(channel).getOrDefault(channel, 0L);
    }

    private static void awaitDeliveries(final Wire first, final Wire second, final String channel, final int count) throws InterruptedException {
        EngineIntegrationEnvironment.await(Duration.ofSeconds(5L), () -> first.count(channel) == count && second.count(channel) == count);
    }

    private static Wire open(final EngineIntegrationEnvironment environment, final String name, final LocalCachePolicy policy) {
        final AtomicReference<StatefulRedisPubSubConnection<String, byte[]>> subscription = new AtomicReference<>();
        final Node node = environment.open(name, CacheFixture.ALL, original -> CacheCoherenceTest.observeSubscription(original, subscription));
        final Holder holder = CacheFixture.open(environment, node, policy, CacheFixture.LONG, CacheFixture.LONG);
        final ConcurrentHashMap<String, AtomicInteger> messageMap = new ConcurrentHashMap<>();
        final StatefulRedisPubSubConnection<String, byte[]> connection = subscription.get();
        connection.addListener(new RedisPubSubAdapter<>() {

            @Override
            public void message(final String channel, final byte[] message) {
                messageMap.computeIfAbsent(channel, _ -> new AtomicInteger(0)).incrementAndGet();
            }
        });

        return new Wire(node, holder, connection, messageMap);
    }

    private record Wire(
            Node node,
            Holder holder,
            StatefulRedisPubSubConnection<String, byte[]> connection,
            ConcurrentHashMap<String, AtomicInteger> messageMap
    ) {

        int count(final String channel) {
            final AtomicInteger count = this.messageMap.get(channel);

            return count == null ? 0 : count.get();
        }
    }
}