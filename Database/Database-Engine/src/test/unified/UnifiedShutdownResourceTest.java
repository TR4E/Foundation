package me.trae.foundation.database.engine.integration;

import me.trae.foundation.database.api.coherence.CoherenceScope;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Node;
import me.trae.foundation.database.engine.integration.NumericalFixture.Counters;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static me.trae.foundation.database.engine.integration.NumericalFixture.DISTRIBUTED;
import static me.trae.foundation.database.engine.integration.NumericalFixture.TENANT;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

@Timeout(25)
final class UnifiedShutdownResourceTest {

    @Test
    void rejectedDistributedHolderConstructionDoesNotAllocateBackendResources() {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open(TENANT, DISTRIBUTED, driver -> spy(driver));
            final String table = "public." + environment.namespace;
            final String channel = "%s:coherence:%d".formatted(environment.namespace, node.redis.getSettings().getDatabase());

            node.engine.close();
            assertFalse(tableExists(node, table));
            assertEquals(0L, subscriptions(node, channel));

            for (int attempt = 0; attempt < 3; attempt++) {
                assertThrows(IllegalStateException.class, () -> new Counters(node, environment.namespace, TenantScope.SHARED, CoherenceScope.DISTRIBUTED));
            }

            final boolean createdTable = tableExists(node, table);
            final long subscriberCount = subscriptions(node, channel);

            System.out.printf("closed-holder-resources,attempts=3,postgres_table=%s,redis_subscriptions=%d%n", createdTable, subscriberCount);
            assertAll(
                    () -> assertFalse(createdTable, "Rejected Holder construction created a PostgreSQL table"),
                    () -> assertEquals(0L, subscriberCount, "Rejected Holder construction opened Redis subscriptions")
            );
            verify(node.redis, never()).openPubSub();
        }
    }

    private static boolean tableExists(final Node node, final String table) {
        return node.postgres.getContext().fetchSingle("select to_regclass(?) is not null", table).get(0, Boolean.class);
    }

    private static long subscriptions(final Node node, final String channel) {
        return node.redis.getCommands().pubsubNumsub(channel).getOrDefault(channel, 0L);
    }
}