package me.trae.foundation.database.engine.integration;

import me.trae.foundation.database.api.coherence.CoherenceScope;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Item;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.ItemHolder;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Node;

import java.util.Set;

public final class RunnerPreflight {

    public static void main(final String[] arguments) {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open("preflight", Set.of(Tier.LOCAL, Tier.REDIS, Tier.POSTGRES));

            try (node.engine) {
                if (!"PONG".equals(node.redis.getCommands().ping())) {
                    throw new IllegalStateException("Redis preflight failed");
                }

                if (!Integer.valueOf(1).equals(node.postgres.getContext().fetchSingle("select 1").get(0, Integer.class))) {
                    throw new IllegalStateException("PostgreSQL preflight failed");
                }

                final ItemHolder holder = node.holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
                final Item item = RunDatabaseBenchmark.item(0);

                EngineIntegrationEnvironment.save(holder, item);

                if (holder.findById(item.getId()).isEmpty()) {
                    throw new IllegalStateException("Holder preflight failed");
                }

                EngineIntegrationEnvironment.delete(holder, item);
                System.out.println("Integration preflight passed");
            }
        }
    }
}