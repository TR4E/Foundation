package me.trae.foundation.database.engine.integration;

import me.trae.foundation.database.api.coherence.CoherenceScope;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Item;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.ItemHolder;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Node;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

@Timeout(70)
final class DockerBackendRestartTest {

    @Test
    void openDriversAndIndexesRecoverAfterPersistedRedisRestart() throws Exception {
        final String container = requireContainer("FOUNDATION_TEST_REDIS_CONTAINER");

        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open("tenant", Set.of(Tier.LOCAL, Tier.POSTGRES, Tier.REDIS));
            final ItemHolder holder = node.holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
            final Item item = new Item(UUID.randomUUID());

            item.setCode("persistent");
            item.setGroup("before");

            EngineIntegrationEnvironment.save(holder, item);

            restart(container);

            assertEquals("PONG", awaitBackend(() -> node.redis.getCommands().ping()));
            assertEquals(item.getId(), holder.findByProperty(Properties.CODE, "persistent", Tier.REDIS).orElseThrow().getId());

            EngineIntegrationEnvironment.update(holder, item, value -> value.setGroup("after"));

            assertTrue(holder.findByProperty(Properties.GROUP, "before", Tier.REDIS).isEmpty());
            assertEquals("after", holder.findById(item.getId(), Tier.POSTGRES).orElseThrow().getGroup());
            assertEquals("after", holder.findById(item.getId(), Tier.REDIS).orElseThrow().getGroup());
        }
    }

    @Test
    void existingEngineRecoversAndWritesAfterPostgresRestart() throws Exception {
        final String container = requireContainer("FOUNDATION_TEST_POSTGRES_CONTAINER");

        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open("tenant", Set.of(Tier.POSTGRES, Tier.REDIS));
            final ItemHolder holder = node.holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
            final Item item = new Item(UUID.randomUUID());

            item.setCode("persistent");
            item.setCount(1);

            EngineIntegrationEnvironment.save(holder, item);

            restart(container);

            assertEquals(1, awaitBackend(() -> node.postgres.getContext().fetchSingle("select 1").get(0, Integer.class)));
            assertEquals(1, holder.findById(item.getId(), Tier.POSTGRES).orElseThrow().getCount());

            EngineIntegrationEnvironment.update(holder, item, value -> value.setCount(2));

            assertEquals(2, holder.findById(item.getId(), Tier.POSTGRES).orElseThrow().getCount());
            assertEquals(2, holder.findById(item.getId(), Tier.REDIS).orElseThrow().getCount());
        }
    }

    private static String requireContainer(final String name) {
        final String container = System.getenv(name);
        assumeTrue(container != null && !container.isBlank(), "Set %s to a disposable test container".formatted(name));

        return container;
    }

    private static void restart(final String container) throws Exception {
        final Process process = new ProcessBuilder("docker", "restart", "--timeout", "5", "--", container).inheritIO().start();

        try {
            assertTrue(process.waitFor(20L, TimeUnit.SECONDS), "Docker restart did not finish");
            assertEquals(0, process.exitValue());
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }

    private static <Value> Value awaitBackend(final Supplier<Value> supplier) {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15L);

        while (true) {
            try {
                return supplier.get();
            } catch (final RuntimeException exception) {
                if (System.nanoTime() >= deadline) {
                    throw exception;
                }

                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(50L));
            }
        }
    }
}