package me.trae.foundation.database.deep;

import me.trae.foundation.database.api.key.EntityKey;
import me.trae.foundation.database.api.query.Query;
import me.trae.foundation.database.api.repository.Repository;
import me.trae.foundation.database.api.write.Write;
import me.trae.foundation.database.api.write.WriteKind;
import me.trae.foundation.database.postgres.repository.PostgresRepository;
import me.trae.foundation.database.postgres.schema.PostgresSynchronizer;
import me.trae.foundation.database.tenant.Tenant;
import me.trae.foundation.database.tenant.TenantScope;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

public final class AuditLifecycleTest extends RuntimeFixture {

    @Test
    void freshTenantedSchemaAndSaveBothScopeByTenantAndId() {
        try (final Node node = new Node(LocalBean.class, Duration.ofSeconds(30))) {
            final TenantRepository firstRepository = new TenantRepository(node, "audit_alpha");
            final TenantRepository secondRepository = new TenantRepository(node, "audit_beta");
            final UUID id = UUID.randomUUID();

            new PostgresSynchronizer(node.getPostgresDriver()).synchronize(firstRepository.getStatements());
            firstRepository.apply(new Write(new EntityKey(firstRepository.getTable(), "audit_alpha", id), WriteKind.SAVE, List.of(set("name", "alpha")), 0L));
            assertTrue(secondRepository.findById(id).isEmpty());
            secondRepository.apply(new Write(new EntityKey(secondRepository.getTable(), "audit_beta", id), WriteKind.SAVE, List.of(set("name", "beta")), 0L));

            assertEquals("alpha", firstRepository.findById(id).orElseThrow().getName());
            assertEquals("beta", secondRepository.findById(id).orElseThrow().getName());
            assertEquals(1L, firstRepository.count(Query.all()));
            assertEquals(1L, secondRepository.count(Query.all()));
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void coreStopFlushesOnceBeforeDisconnectingPostgres() {
        try (final Node node = new Node(LocalBean.class, Duration.ofSeconds(30))) {
            final Repository<Item> repository = mock(Repository.class);
            final AtomicInteger attempts = new AtomicInteger();

            doAnswer(_ -> {
                assertTrue(node.getPostgresDriver().isConnected());

                attempts.incrementAndGet();

                return null;
            }).when(repository).apply(anyList());
            node.getCoreDatabase().getRegistry().getTableMap().put("deep_items", repository);
            node.getCoreDatabase().getBatchQueue().add(write(UUID.randomUUID(), WriteKind.UPDATE, 0L, increment(1L)));
            node.getCoreDatabase().stop();

            assertEquals(1, attempts.get());
            assertEquals(0, node.getCoreDatabase().getBatchQueue().size());
            assertTrue(node.getItemHolder().getExecutor().isShutdown());
        }
    }

    @Test
    void unsubscribeRemovesChannelBeforeReturning() {
        try (final Node node = new Node(AllBean.class, Duration.ofSeconds(30))) {
            final Item item = node.seed();
            final String channel = channel(item.getId());

            node.getItemHolder().hold(item.getId());

            final var commands = node.getRedisDriver().getCommands();
            assertTrue(commands.pubsubChannels(channel).contains(channel));

            node.getRedisDriver().unsubscribe(channel);

            assertFalse(commands.pubsubChannels(channel).contains(channel));
            assertEquals(0L, commands.publish(channel, "trigger"));
            assertEquals("PONG", commands.ping());
        }
    }

    @Test
    void heldScanAndGroupedRenameUseCurrentValues() {
        try (final Node node = new Node(LocalBean.class, Duration.ofSeconds(30))) {
            final Item item = node.seed();

            node.getItemHolder().holdAll();

            final Item heldItem = node.getItemHolder().getByProperty(ItemProperty.VALUE, "initial").orElseThrow();

            assertEquals(item.getId(), heldItem.getId());
            assertEquals(List.of(heldItem), node.getItemHolder().getAllByIndex(ItemIndex.GROUP, item.getName()));
            node.getItemHolder().set(heldItem, ItemProperty.NAME, "renamed");
            assertTrue(node.getItemHolder().getAllByIndex(ItemIndex.GROUP, item.getName()).isEmpty());
            assertEquals(List.of(heldItem), node.getItemHolder().getAllByIndex(ItemIndex.GROUP, "renamed"));
        }
    }

    @Test
    void holdAllWithoutLocalRetainsNoHeldEntities() {
        try (final Node node = new Node(RedisBean.class, Duration.ofSeconds(30))) {
            final Item item = node.seed();

            node.getItemHolder().get(item.getId()).orElseThrow();
            node.getItemHolder().holdAll();
            assertTrue(node.getItemHolder().getHeld().isEmpty());
            assertFalse(node.getItemHolder().holds(item.getId()));
            assertEquals(item.getId(), node.getItemHolder().getAllByIndex(ItemIndex.GROUP, item.getName()).getFirst().getId());
            node.getItemHolder().release(item.getId());
            assertTrue(node.getItemHolder().getAllByIndex(ItemIndex.GROUP, item.getName()).isEmpty());
        }
    }

    private static final class TenantRepository extends PostgresRepository<Item> {

        private TenantRepository(final Node node, final String tenant) {
            super(Item.class, "audit_tenanted", node.getPostgresDriver(), new TenantScope(Tenant.of(tenant)), ItemProperty.class);
        }
    }
}
