package me.trae.foundation.database.deep;

import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import me.trae.foundation.database.api.entity.Entity;
import me.trae.foundation.database.api.event.ChangeEvent;
import me.trae.foundation.database.api.exception.VersionConflictException;
import me.trae.foundation.database.api.key.EntityKey;
import me.trae.foundation.database.api.repository.Repository;
import me.trae.foundation.database.api.write.WriteKind;
import me.trae.foundation.database.holder.entity.EntityHolder;
import me.trae.foundation.database.index.GroupedIndexStore;
import me.trae.foundation.database.index.UniqueIndexStore;
import me.trae.foundation.database.index.stripe.IndexStripes;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public final class SevenFixesRegressionTest extends RuntimeFixture {

    @Test
    void committedRemoteDeleteClearsLocalIndexesAndRejectsDetachedWrites() throws Exception {
        try (final Node firstNode = new Node(AllBean.class, Duration.ofSeconds(30));
             final Node secondNode = new Node(AllBean.class, Duration.ofSeconds(30))) {
            final Item item = firstNode.seed();

            firstNode.getItemHolder().hold(item.getId());
            secondNode.getItemHolder().hold(item.getId());

            final Item detachedItem = secondNode.getItemHolder().get(item.getId()).orElseThrow();

            firstNode.getItemHolder().increment(firstNode.getItemHolder().get(item.getId()).orElseThrow(), ItemProperty.COUNTER, 1L);
            await(() -> detachedItem.getCounter() == 1L);
            firstNode.getItemHolder().delete(firstNode.getItemHolder().get(item.getId()).orElseThrow());
            await(() -> !secondNode.getItemHolder().holds(item.getId()));

            assertThrows(VersionConflictException.class, () -> secondNode.getItemHolder().increment(detachedItem, ItemProperty.COUNTER, 1L));
            this.assertReleased(secondNode, item.getId());
        }
    }

    @Test
    void holdSeedsVersionAndNextWriteRejectsChangedBackend() {
        try (final Node node = new Node(AllBean.class, Duration.ofSeconds(30))) {
            final Item item = node.seed();

            node.getItemHolder().getRefresher().stop();
            final long version = node.getItemRepository().apply(write(item.getId(), WriteKind.UPDATE, 0L, set("value", "committed"))).getVersion();
            node.getItemHolder().hold(item.getId());

            assertEquals(version, node.getItemHolder().getWriter().getVersion(item.getId()));

            node.getItemRepository().apply(write(item.getId(), WriteKind.UPDATE, 0L, set("value", "newer")));

            assertThrows(VersionConflictException.class, () -> node.getItemHolder().set(node.getItemHolder().get(item.getId()).orElseThrow(), ItemProperty.VALUE, "must-conflict"));
        }
    }

    @Test
    void asynchronousRefetchSeedsVersionAndNextWriteUsesIt() throws Exception {
        try (final Node node = new Node(AllBean.class, Duration.ofSeconds(30))) {
            final Item item = node.seed();

            node.getItemHolder().getRefresher().stop();
            node.getItemHolder().hold(item.getId());
            final long version = node.getItemRepository().apply(write(item.getId(), WriteKind.UPDATE, 0L, set("value", "refetched"))).getVersion();
            node.getItemHolder().getMailbox().accept(new ChangeEvent(new EntityKey("deep_items", null, item.getId()), version, WriteKind.UPDATE, List.of()));
            await(() -> node.getItemHolder().getWriter().getVersion(item.getId()) == version);

            assertEquals("refetched", node.getItemHolder().get(item.getId()).orElseThrow().getValue());

            node.getItemRepository().apply(write(item.getId(), WriteKind.UPDATE, 0L, set("value", "newer")));

            assertThrows(VersionConflictException.class, () -> node.getItemHolder().set(node.getItemHolder().get(item.getId()).orElseThrow(), ItemProperty.VALUE, "must-conflict"));
        }
    }

    @Test
    void releaseWithoutLocalClearsIndexesAndTrackedVersion() throws Exception {
        try (final Node node = new Node(RedisBean.class, Duration.ofSeconds(30))) {
            final Item item = node.seed();

            node.getItemHolder().hold(item.getId());
            node.getItemHolder().release(item.getId());

            assertFalse(node.getItemHolder().getWriter().getVersionMap().containsKey(item.getId()), "Tracked version retained");
            this.assertReleased(node, item.getId());
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void coreStopClosesEveryRegisteredHolderAndExecutor() {
        try (final Node node = new Node(AllBean.class, Duration.ofSeconds(30))) {
            final Repository<OtherEntity> repository = mock(Repository.class);
            final EntityHolder<OtherEntity, Repository<OtherEntity>> entityHolder = mock(EntityHolder.class);

            when(repository.getEntityType()).thenReturn(OtherEntity.class);
            when(repository.getTable()).thenReturn("other_entity");
            node.getCoreDatabase().getRegistry().register(repository, entityHolder);
            node.getCoreDatabase().stop();

            assertTrue(node.getItemHolder().getExecutor().isShutdown());
            assertTrue(node.getItemHolder().getRefresher().getExecutor().isShutdown());
            verify(entityHolder).close();
        }
    }

    private void assertReleased(final Node node, final UUID id) throws Exception {
        final List<org.junit.jupiter.api.function.Executable> assertionList = new ArrayList<>();

        assertionList.add(() -> assertFalse(node.getItemHolder().holds(id), "Local copy retained"));

        for (final UniqueIndexStore uniqueIndexStore : node.getItemHolder().getContext().getIndexStores().getUniqueStores()) {
            assertionList.add(() -> assertFalse(this.keyMap(uniqueIndexStore, id).containsKey(id), "Unique reverse map retained"));
        }

        for (final GroupedIndexStore groupedIndexStore : node.getItemHolder().getContext().getIndexStores().getGroupedStores()) {
            assertionList.add(() -> assertFalse(this.keyMap(groupedIndexStore, id).containsKey(id), "Grouped reverse map retained"));
        }

        assertAll(assertionList);
    }

    private Map<UUID, Object> keyMap(final Object indexStore, final UUID id) throws Exception {
        final Field field = indexStore.getClass().getDeclaredField("stripes");

        field.setAccessible(true);

        return IndexStripes.class.cast(field.get(indexStore)).keys(id);
    }

    @EqualsAndHashCode(onlyExplicitlyIncluded = true)
    @RequiredArgsConstructor
    @Getter
    private static final class OtherEntity implements Entity {

        @EqualsAndHashCode.Include
        private final UUID id;
    }
}
