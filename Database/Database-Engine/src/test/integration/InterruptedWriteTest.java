package me.trae.foundation.database.engine.integration;

import me.trae.foundation.database.api.Database;
import me.trae.foundation.database.api.coherence.CoherenceScope;
import me.trae.foundation.database.api.storage.StorageProvider;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.engine.holder.EntityHolder;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Item;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.ItemHolder;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Node;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Properties;
import me.trae.foundation.database.postgres.storage.PostgresStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.*;

@Timeout(40)
public final class InterruptedWriteTest {

    private static final Set<Tier> TIERS = Set.of(Tier.POSTGRES, Tier.REDIS);
    private static final int HALTED_AFTER_COMMIT = 42;

    @Test
    void abandonedWriterDoesNotLeaveOldUniqueValueReserved() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node reader = environment.open("tenant", TIERS);
            final ItemHolder holder = reader.holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
            final Item original = new Item(UUID.randomUUID());

            original.setCode("old");

            EngineIntegrationEnvironment.save(holder, original);

            final Path java = Path.of(System.getProperty("java.home"), "bin", "java");
            final Process process = new ProcessBuilder(java.toString(), "-Xmx192m", "-XX:ActiveProcessorCount=2", "-cp", System.getProperty("java.class.path"), InterruptedWriteTest.class.getName(), environment.namespace, original.getId().toString()).inheritIO().start();

            try {
                assertTrue(process.waitFor(20L, TimeUnit.SECONDS), "Writer did not reach the commit failpoint");
                assertEquals(HALTED_AFTER_COMMIT, process.exitValue());

                final String lockKey = "%s:lock:%s".formatted(environment.namespace, original.getId());

                assertTrue(reader.redis.getCommands().pexpireat(lockKey, 1L));
                assertEquals("committed", holder.findById(original.getId(), Tier.POSTGRES).orElseThrow().getCode());
                assertEquals("committed", holder.findById(original.getId()).orElseThrow().getCode());
                assertEquals("committed", holder.findById(original.getId(), Tier.REDIS).orElseThrow().getCode());

                final Item replacement = new Item(UUID.randomUUID());

                replacement.setCode("old");

                EngineIntegrationEnvironment.save(holder, replacement);

                assertEquals(replacement.getId(), holder.findByProperty(Properties.CODE, "old", Tier.REDIS).orElseThrow().getId());
            } finally {
                if (process.isAlive()) {
                    process.destroyForcibly().waitFor(5L, TimeUnit.SECONDS);
                }
            }
        }
    }

    public static void main(final String[] arguments) {
        final String namespace = arguments[0];
        final UUID id = UUID.fromString(arguments[1]);
        final Node node = new EngineIntegrationEnvironment(namespace).open("tenant", TIERS);
        final StorageProvider realProvider = node.engine.getStorageProvider(Tier.POSTGRES);

        @SuppressWarnings("unchecked") final PostgresStorage<Item> storage = (PostgresStorage<Item>) spy(realProvider.createEntityStorage(Item.class, namespace, Map.of("code", Properties.CODE), TenantScope.SHARED));

        doAnswer(invocation -> {
            final boolean updated = Boolean.TRUE.equals(invocation.callRealMethod());

            if (updated) {
                Runtime.getRuntime().halt(HALTED_AFTER_COMMIT);
            }

            return updated;
        }).when(storage).update(any(UUID.class), anyLong(), anyMap());

        final StorageProvider interceptedProvider = mock(StorageProvider.class, delegatesTo(realProvider));

        doReturn(storage).when(interceptedProvider).createEntityStorage(eq(Item.class), eq(namespace), anyMap(), eq(TenantScope.SHARED));

        final Database database = mock(Database.class, delegatesTo(node.engine));

        doReturn(interceptedProvider).when(database).getStorageProvider(Tier.POSTGRES);

        final EntityHolder<Item> holder = new EntityHolder<>(database, Item.class, Properties.class, namespace, namespace, TIERS, TenantScope.SHARED, CoherenceScope.STANDALONE) {};

        EngineIntegrationEnvironment.update(holder, new Item(id), item -> item.setCode("committed"));

        throw new IllegalStateException("Mutation completed without reaching the failpoint");
    }
}