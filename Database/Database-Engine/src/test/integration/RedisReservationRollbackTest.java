package me.trae.foundation.database.engine.integration;

import me.trae.foundation.database.api.Database;
import me.trae.foundation.database.api.coherence.CoherenceScope;
import me.trae.foundation.database.api.storage.DistributedStorageProvider;
import me.trae.foundation.database.api.storage.Storage;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.engine.holder.EntityHolder;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Item;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Node;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Properties;
import me.trae.foundation.database.engine.registry.PropertyRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.*;

@Timeout(25)
final class RedisReservationRollbackTest {

    @Test
    void expiredLeaseBeforeRedisEntityWriteDoesNotStrandUniqueReservation() {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node writer = environment.open("writer", Set.of(Tier.REDIS));
            final Node observer = environment.open("observer", Set.of(Tier.REDIS));
            final UUID rejectedId = UUID.randomUUID();
            final String namespace = environment.namespace;
            final String lockKey = "%s:lock:%s".formatted(namespace, rejectedId);
            final DistributedStorageProvider original = DistributedStorageProvider.class.cast(writer.engine.getStorageProvider(Tier.REDIS));
            final PropertyRegistry<Item> registry = new PropertyRegistry<>(Item.class, Properties.class);
            final Storage<UUID, Item> storage = spy(original.createEntityStorage(Item.class, namespace, registry.getPropertyMap(), TenantScope.SHARED));

            doAnswer(invocation -> {
                assertTrue(observer.redis.getCommands().pexpireat(lockKey, 1L));

                return invocation.callRealMethod();
            }).when(storage).save(eq(rejectedId), any(Item.class));

            final DistributedStorageProvider intercepted = mock(DistributedStorageProvider.class, delegatesTo(original));

            doReturn(storage).when(intercepted).createEntityStorage(eq(Item.class), eq(namespace), anyMap(), eq(TenantScope.SHARED));

            final Database database = mock(Database.class, delegatesTo(writer.engine));

            doReturn(intercepted).when(database).getStorageProvider(Tier.REDIS);

            final EntityHolder<Item> holder = new EntityHolder<>(database, Item.class, Properties.class, namespace, namespace,
                    Set.of(Tier.REDIS), TenantScope.SHARED, CoherenceScope.DISTRIBUTED) {};
            final Item rejected = new Item(rejectedId);
            final AtomicReference<Throwable> failure = new AtomicReference<>();

            rejected.setCode("reusable");

            holder.save(rejected, () -> fail("Expired owner reported success"), failure::set);

            final Throwable leaseLost = failure.get();

            assertNotNull(leaseLost);
            assertTrue(leaseLost.getMessage().contains("lease lost"));
            assertTrue(holder.findById(rejectedId, Tier.REDIS).isEmpty());

            final Item replacement = new Item(UUID.randomUUID());

            replacement.setCode("reusable");

            EngineIntegrationEnvironment.save(holder, replacement);

            assertEquals(replacement.getId(), holder.findByProperty(Properties.CODE, "reusable", Tier.REDIS).orElseThrow().getId());
        }
    }
}