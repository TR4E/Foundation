package me.trae.foundation.database.engine.integration;

import io.lettuce.core.pubsub.StatefulRedisPubSubConnection;
import me.trae.foundation.database.api.coherence.CoherenceScope;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Item;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.ItemHolder;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Properties;
import me.trae.foundation.database.redis.driver.RedisDriver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@Timeout(25)
final class MissedInvalidationTest {

    @Test
    void warmLocalReadRefreshesAfterSubscriberMissesRealPublication() {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Set<Tier> tiers = Set.of(Tier.LOCAL, Tier.REDIS, Tier.POSTGRES);
            final ItemHolder writer = environment.open("writer", tiers).holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
            final Item item = new Item(UUID.randomUUID());

            item.setCode("id");
            item.setGroup("before");

            EngineIntegrationEnvironment.save(writer, item);

            final AtomicReference<StatefulRedisPubSubConnection<String, byte[]>> subscription = new AtomicReference<>();
            final ItemHolder reader = environment.open("reader", tiers, original -> observeSubscription(original, subscription)).holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);

            assertEquals("before", reader.findById(item.getId()).orElseThrow().getGroup());
            assertEquals("before", reader.findById(item.getId(), Tier.LOCAL).orElseThrow().getGroup());

            final StatefulRedisPubSubConnection<String, byte[]> connection = subscription.get();

            assertNotNull(connection);

            final String channel = "%s:coherence:0".formatted(environment.namespace);

            connection.sync().unsubscribe(channel);

            EngineIntegrationEnvironment.update(writer, item, changed -> changed.setGroup("after"));

            connection.sync().subscribe(channel);

            assertEquals("after", reader.findById(item.getId(), Tier.LOCAL).orElseThrow().getGroup());
            assertTrue(reader.findByProperty(Properties.GROUP, "before", Tier.LOCAL).isEmpty());
            assertEquals(item.getId(), reader.findByProperty(Properties.GROUP, "after", Tier.REDIS).orElseThrow().getId());
        }
    }

    private static RedisDriver observeSubscription(final RedisDriver original, final AtomicReference<StatefulRedisPubSubConnection<String, byte[]>> subscription) {
        final RedisDriver driver = spy(original);

        doAnswer(invocation -> {
            @SuppressWarnings("unchecked") final StatefulRedisPubSubConnection<String, byte[]> connection = (StatefulRedisPubSubConnection<String, byte[]>) invocation.callRealMethod();

            subscription.set(connection);

            return connection;
        }).when(driver).openPubSub();

        return driver;
    }
}