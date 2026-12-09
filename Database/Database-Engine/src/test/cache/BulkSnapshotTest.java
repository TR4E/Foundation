package me.trae.foundation.database.engine.integration;

import me.trae.foundation.database.api.cache.LocalCachePolicy;
import me.trae.foundation.database.api.coherence.CoherenceScope;
import me.trae.foundation.database.api.property.Property;
import me.trae.foundation.database.api.storage.PersistentStorage;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.engine.DatabaseEngine;
import me.trae.foundation.database.engine.holder.EntityHolder;
import me.trae.foundation.database.engine.integration.CacheFixture.Holder;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Item;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Node;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Properties;
import me.trae.foundation.database.engine.registry.PinSnapshotRegistry;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.Collection;
import java.util.ConcurrentModificationException;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

final class BulkSnapshotTest {

    @Test
    void largeGroupsReconstructMemoryInOneBatchWithoutPopulatingCaches() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node writer = environment.open("bulk-writer", CacheFixture.ALL);
            final Node reader = environment.open("bulk-reader", CacheFixture.ALL);
            try (final DatabaseEngine writerEngine = writer.engine; final DatabaseEngine readerEngine = reader.engine) {
                final Holder source = memoryHolder(environment, writer);
                final Holder peer = memoryHolder(environment, reader);
                final RoundSixPostgresRetryChecks.Borrows borrows = RoundSixPostgresRetryChecks.track(reader);

                for (final int size : new int[]{100, 1000, 2000, 2500}) {
                    final String group = "group-%d".formatted(size);
                    final Map<UUID, Item> expected = new HashMap<>();

                    for (int index = 0; index < size; index++) {
                        final Item item = CacheFixture.item("%s-%d".formatted(group, index));
                        item.setGroup(group);
                        item.setMemory("note-%d".formatted(index));
                        expected.put(item.getId(), item);
                    }
                    CacheFixture.store(source, Tier.POSTGRES).saveAll(expected);
                    CacheFixture.store(source, Tier.REDIS).saveAll(expected);
                    final long batches = calls(reader, "hmget");
                    final long points = calls(reader, "hget");
                    borrows.reset();

                    final Collection<Item> actual = peer.findAllByProperty(Properties.GROUP, group);
                    assertEquals(1, borrows.count(), group);
                    assertEquals(1L, calls(reader, "hmget") - batches, group);
                    assertEquals(0L, calls(reader, "hget") - points, group);
                    assertEquals(size, actual.size(), group);
                    assertEquals(expected.keySet(), ids(actual), group);
                    for (final Item entity : actual) {
                        assertEquals(expected.get(entity.getId()).getMemory(), entity.getMemory());
                        assertEquals(expected.get(entity.getId()).getCode(), entity.getCode());
                    }
                    assertEquals(0L, CacheFixture.store(peer, Tier.LOCAL).size());
                    final Item snapshot = actual.iterator().next();
                    peer.pin(snapshot);
                    assertEquals(expected.get(snapshot.getId()).getMemory(), CacheFixture.store(peer, Tier.LOCAL).get(snapshot.getId()).orElseThrow().getMemory());
                    peer.unpin(snapshot);
                    snapshot.setMemory("caller mutation");
                    assertEquals(expected.get(snapshot.getId()).getMemory(), CacheFixture.store(peer, Tier.REDIS).get(snapshot.getId()).orElseThrow().getMemory());
                    System.out.printf("group_bulk_batches,%d,1,1,0%n", size);
                }
            }
        }
    }

    @Test
    void invalidationsDuringBulkReadCannotRegisterObsoleteSnapshots() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node writer = environment.open("bulk-source", CacheFixture.ALL);
            final Node reader = environment.open("bulk-peer", CacheFixture.ALL);
            try (final DatabaseEngine writerEngine = writer.engine; final DatabaseEngine readerEngine = reader.engine; final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
                final Holder source = CacheFixture.open(environment, writer, LocalCachePolicy.MANUAL, CacheFixture.LONG, CacheFixture.LONG);
                final Holder peer = CacheFixture.open(environment, reader, LocalCachePolicy.MANUAL, CacheFixture.LONG, CacheFixture.LONG);
                final Item changed = CacheFixture.item("changed");
                final Item deleted = CacheFixture.item("deleted");
                final Item encounteredInBulk = CacheFixture.item("bulk-only");
                EngineIntegrationEnvironment.save(source, changed);
                EngineIntegrationEnvironment.save(source, deleted);
                EngineIntegrationEnvironment.save(source, encounteredInBulk);
                final PinSnapshotRegistry pins = CacheFixture.pins(peer);
                final Item changedBefore = peer.findById(changed.getId()).orElseThrow();
                final Item deletedBefore = peer.findById(deleted.getId()).orElseThrow();
                assertTrue(pins.contains(changedBefore));
                assertTrue(pins.contains(deletedBefore));

                final CountDownLatch selected = new CountDownLatch(1);
                final CountDownLatch resume = new CountDownLatch(1);
                pauseBulkRead(peer, selected, resume);
                final Future<Set<Item>> pending = executor.submit(() -> peer.findAllByProperty(Properties.GROUP, changed.getGroup()));
                try {
                    assertTrue(selected.await(10L, TimeUnit.SECONDS));
                    final String namespaceChannel = environment.namespace + ":coherence:0";
                    assertEquals(1L, TargetedRoutingTest.subscribers(reader, namespaceChannel));
                    assertEquals(0L, TargetedRoutingTest.subscribers(reader, "%s:%s".formatted(namespaceChannel, encounteredInBulk.getId())));
                    EngineIntegrationEnvironment.delete(source, encounteredInBulk);
                    EngineIntegrationEnvironment.update(source, changed, entity -> entity.setCount(42));
                    EngineIntegrationEnvironment.delete(source, deleted);
                    EngineIntegrationEnvironment.await(Duration.ofSeconds(5L), () -> !pins.contains(changedBefore) && !pins.contains(deletedBefore));
                } finally {
                    resume.countDown();
                }
                final Set<Item> prior = pending.get(10L, TimeUnit.SECONDS);
                assertEquals(Set.of(changed.getId(), deleted.getId(), encounteredInBulk.getId()), ids(prior));
                assertEquals(0L, TargetedRoutingTest.subscribers(reader, environment.namespace + ":coherence:0"));
                for (final Item obsolete : prior) {
                    assertThrows(ConcurrentModificationException.class, () -> peer.pin(obsolete));
                    assertFalse(CacheFixture.store(peer, Tier.LOCAL).contains(obsolete.getId()));
                }
                final Set<Item> current = peer.findAllByProperty(Properties.GROUP, changed.getGroup());
                assertEquals(Set.of(changed.getId()), ids(current));
                final Item refreshed = current.iterator().next();
                assertEquals(42, refreshed.getCount());
                assertEquals(42, CacheFixture.value(writer, environment.namespace, changed.getId()));
                assertEquals(0L, CacheFixture.rows(writer, environment.namespace, deleted.getId()));
                peer.pin(refreshed);
                assertEquals(42, CacheFixture.store(peer, Tier.LOCAL).get(changed.getId()).orElseThrow().getCount());
                assertTrue(Set.class.cast(RoundSixData.field(PinSnapshotRegistry.class, pins, "bulkReadSet")).isEmpty());
                assertEquals(0, RoundSixData.entries(peer, "keyLock", "lockMap"));
            }
        }
    }

    private static Holder memoryHolder(final EngineIntegrationEnvironment environment, final Node node) {
        final Holder holder = new Holder(node, environment.namespace, TenantScope.SHARED, CoherenceScope.DISTRIBUTED, LocalCachePolicy.MANUAL, CacheFixture.LONG, CacheFixture.LONG, MemoryFields.class);
        node.engine.registerHolder(holder);

        return holder;
    }

    private static Set<UUID> ids(final Collection<Item> entities) {
        return entities.stream().map(Item::getId).collect(Collectors.toUnmodifiableSet());
    }

    private static long calls(final Node node, final String command) {
        final String prefix = "cmdstat_%s:calls=".formatted(command);
        return node.redis.getCommands().info("commandstats").lines()
                .filter(line -> line.startsWith(prefix))
                .mapToLong(line -> Long.parseLong(line.substring(prefix.length(), line.indexOf(','))))
                .findFirst()
                .orElse(0L);
    }

    private static void pauseBulkRead(final Holder holder, final CountDownLatch selected, final CountDownLatch resume) throws ReflectiveOperationException {
        final Field field = EntityHolder.class.getDeclaredField("persistentStorage");
        field.setAccessible(true);
        final Object delegate = field.get(holder);
        final AtomicBoolean first = new AtomicBoolean(true);

        field.set(holder, Proxy.newProxyInstance(PersistentStorage.class.getClassLoader(), new Class<?>[]{PersistentStorage.class}, (_, method, arguments) -> {
            try {
                final Object result = method.invoke(delegate, arguments);

                if (method.getName().equals("findAllBy") && first.getAndSet(false)) {
                    selected.countDown();
                    assertTrue(resume.await(15L, TimeUnit.SECONDS));
                }
                return result;
            } catch (final InvocationTargetException exception) {
                throw exception.getCause();
            }
        }));
    }

    public static final class MemoryFields {

        public static final Property<Item, String> CODE = Properties.CODE;
        public static final Property<Item, String> GROUP = Properties.GROUP;
        public static final Property<Item, Integer> COUNT = Properties.COUNT;
        public static final Property<Item, String> MEMORY = Properties.MEMORY;
    }
}