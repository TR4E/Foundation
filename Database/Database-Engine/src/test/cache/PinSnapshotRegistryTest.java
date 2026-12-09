package me.trae.foundation.database.engine.integration;

import lombok.AllArgsConstructor;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import me.trae.foundation.database.api.cache.LocalCachePolicy;
import me.trae.foundation.database.api.entity.Entity;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.engine.DatabaseEngine;
import me.trae.foundation.database.engine.integration.CacheFixture.Holder;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Item;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Node;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Properties;
import me.trae.foundation.database.engine.registry.PinSnapshotRegistry;
import org.junit.jupiter.api.Test;

import java.lang.ref.WeakReference;
import java.time.Duration;
import java.util.ConcurrentModificationException;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

final class PinSnapshotRegistryTest {

    @Test
    void rememberReplacementRetiresPreviousPointAndBulkRegistrations() {
        final PinSnapshotRegistry registry = new PinSnapshotRegistry();
        final UUID id = UUID.randomUUID();
        final Snapshot point = new Snapshot(id);
        final Snapshot bulkSnapshot = new Snapshot(id);
        final Snapshot replacement = new Snapshot(id);
        final Snapshot equal = new Snapshot(id);
        final PinSnapshotRegistry.Read retired = registry.begin(id);
        final PinSnapshotRegistry.BulkRead bulk = registry.beginBulk();

        registry.remember(point, retired);
        registry.remember(bulkSnapshot, bulk);
        assertTrue(registry.contains(point));
        assertTrue(registry.contains(bulkSnapshot));

        assertTrue(registry.rememberReplacement(replacement, retired));
        assertFalse(registry.contains(point));
        assertFalse(registry.contains(bulkSnapshot));
        assertEquals(replacement, equal);
        assertTrue(registry.contains(replacement));
        assertFalse(registry.contains(equal));

        registry.remember(point, retired);
        registry.remember(bulkSnapshot, bulk);
        assertFalse(registry.rememberReplacement(equal, retired));
        assertFalse(registry.contains(point));
        assertFalse(registry.contains(bulkSnapshot));
        assertFalse(registry.contains(equal));
        assertTrue(registry.contains(replacement));

        registry.end(retired);
        registry.endBulk(bulk);
        assertTrue(registry.contains(replacement));
    }

    @Test
    void invalidationRejectsLatePointAndBulkRegistrationsByIdentity() throws Exception {
        final PinSnapshotRegistry registry = new PinSnapshotRegistry();
        final UUID id = UUID.randomUUID();
        final Snapshot stale = new Snapshot(id);
        final Snapshot fresh = new Snapshot(id);
        final Snapshot equal = new Snapshot(id);
        final PinSnapshotRegistry.Read first = registry.begin(id);
        final PinSnapshotRegistry.Read follower = registry.begin(id);
        final PinSnapshotRegistry.BulkRead bulk = registry.beginBulk();

        assertEquals(fresh, equal);
        assertSame(first, follower);
        registry.remember(stale, first);
        assertTrue(registry.contains(stale));
        registry.invalidate(id);
        registry.remember(stale, follower);
        registry.remember(stale, bulk);
        assertFalse(registry.contains(stale));
        final PinSnapshotRegistry.Read next = registry.begin(id);
        registry.remember(fresh, next);
        registry.end(first);
        registry.end(follower);
        registry.end(next);
        registry.endBulk(bulk);
        assertTrue(registry.contains(fresh));
        assertFalse(registry.contains(equal));
        registry.invalidate(id);
        assertTrue(Map.class.cast(RoundSixData.field(PinSnapshotRegistry.class, registry, "readMap")).isEmpty());
        assertTrue(Set.class.cast(RoundSixData.field(PinSnapshotRegistry.class, registry, "bulkReadSet")).isEmpty());
    }

    @Test
    void snapshotRegistrationFollowsPointBulkUpdateAndDelete() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open("snapshot", Set.of(Tier.LOCAL, Tier.POSTGRES));
            try (final DatabaseEngine engine = node.engine) {
                final Holder holder = CacheFixture.open(environment, node, LocalCachePolicy.MANUAL, CacheFixture.LONG, CacheFixture.LONG);
                final Item item = CacheFixture.item("pin");
                EngineIntegrationEnvironment.save(holder, item);

                final Item byProperty = holder.findByProperty(Properties.CODE, item.getCode()).orElseThrow();
                final Item byGroup = holder.findAllByProperty(Properties.GROUP, item.getGroup()).iterator().next();
                assertFalse(CacheFixture.store(holder, Tier.LOCAL).contains(item.getId()));
                assertThrows(ConcurrentModificationException.class, () -> holder.pin(item));
                final RoundSixPostgresRetryChecks.Borrows borrows = RoundSixPostgresRetryChecks.track(node);
                holder.pin(byProperty);
                holder.unpin(byProperty);
                holder.pin(byGroup);
                assertEquals(0, borrows.count());

                EngineIntegrationEnvironment.update(holder, item, updated -> updated.setCount(42));
                holder.unpin(item);
                assertThrows(ConcurrentModificationException.class, () -> holder.pin(byProperty));
                assertThrows(ConcurrentModificationException.class, () -> holder.pin(byGroup));
                assertFalse(CacheFixture.store(holder, Tier.LOCAL).contains(item.getId()));
                final Item fresh = holder.findById(item.getId()).orElseThrow();
                assertEquals(42, fresh.getCount());
                holder.pin(fresh);
                EngineIntegrationEnvironment.delete(holder, item);
                assertFalse(holder.isPinnedById(item.getId()));
                assertThrows(ConcurrentModificationException.class, () -> holder.pin(fresh));
                assertFalse(CacheFixture.store(holder, Tier.LOCAL).contains(item.getId()));
            }
        }
    }

    @Test
    void schedulerReclaimsCollectedSnapshotsAndIrrelevantPoliciesAllocateNothing() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node manual = environment.open("weak", Set.of(Tier.LOCAL, Tier.POSTGRES));
            final Node local = environment.open("authority", Set.of(Tier.LOCAL));
            final Node automatic = environment.open("automatic", Set.of(Tier.LOCAL, Tier.POSTGRES));
            try (final DatabaseEngine manualEngine = manual.engine; final DatabaseEngine localEngine = local.engine; final DatabaseEngine automaticEngine = automatic.engine) {
                final Holder holder = CacheFixture.open(environment, manual, LocalCachePolicy.MANUAL, CacheFixture.LONG, CacheFixture.LONG);
                assertNull(CacheFixture.pins(CacheFixture.open(environment, local, LocalCachePolicy.HYBRID, CacheFixture.LONG, CacheFixture.LONG)));
                assertNull(CacheFixture.pins(CacheFixture.open(environment, automatic, LocalCachePolicy.AUTOMATIC, CacheFixture.LONG, CacheFixture.LONG)));
                final Item item = CacheFixture.item("weak");
                EngineIntegrationEnvironment.save(holder, item);

                final PinSnapshotRegistry registry = CacheFixture.pins(holder);
                final Map<?, ?> reads = Map.class.cast(RoundSixData.field(PinSnapshotRegistry.class, registry, "readMap"));
                final WeakReference<Item> reference = new WeakReference<>(holder.findById(item.getId()).orElseThrow());
                assertFalse(reads.isEmpty());
                EngineIntegrationEnvironment.await(Duration.ofSeconds(5L), () -> {
                    System.gc();
                    return reference.refersTo(null);
                });
                EngineIntegrationEnvironment.await(Duration.ofSeconds(15L), () -> {
                    synchronized (registry) {
                        return reads.isEmpty();
                    }
                });
                assertFalse(CacheFixture.store(holder, Tier.LOCAL).contains(item.getId()));
            }
        }
    }

    @EqualsAndHashCode(onlyExplicitlyIncluded = true)
    @AllArgsConstructor
    @Getter
    private static final class Snapshot implements Entity {

        @EqualsAndHashCode.Include
        private final UUID id;
    }
}