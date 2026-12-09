package me.trae.foundation.database.engine.integration;

import io.lettuce.core.pubsub.StatefulRedisPubSubConnection;
import me.trae.foundation.database.api.cache.LocalCachePolicy;
import me.trae.foundation.database.api.coherence.CoherenceScope;
import me.trae.foundation.database.api.query.Condition;
import me.trae.foundation.database.api.storage.ExpiringStorage;
import me.trae.foundation.database.api.storage.Storage;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.engine.DatabaseEngine;
import me.trae.foundation.database.engine.holder.EntityHolder;
import me.trae.foundation.database.engine.integration.CacheFixture.Holder;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Item;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Node;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Properties;
import me.trae.foundation.database.redis.driver.RedisDriver;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ConcurrentModificationException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

public final class CacheCoherenceTest {

    @Test
    void independentJvmUpdatePreservesPinAndDeletionClearsPin() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open("parent", CacheFixture.ALL);
            try (final DatabaseEngine engine = node.engine) {
                final Holder holder = CacheFixture.open(environment, node, LocalCachePolicy.MANUAL, CacheFixture.LONG, CacheFixture.LONG);
                final Item item = CacheFixture.item("remote");
                final Storage<UUID, Item> local = CacheFixture.store(holder, Tier.LOCAL);

                EngineIntegrationEnvironment.save(holder, item);
                holder.pin(holder.findById(item.getId()).orElseThrow());
                remote(environment.namespace, item.getId(), "update");
                EngineIntegrationEnvironment.await(Duration.ofSeconds(5L), () -> !local.contains(item.getId()));
                assertTrue(holder.isPinnedById(item.getId()));
                assertEquals(42, holder.findById(item.getId()).orElseThrow().getCount());
                assertEquals(42, local.get(item.getId()).orElseThrow().getCount());

                remote(environment.namespace, item.getId(), "delete");
                EngineIntegrationEnvironment.await(Duration.ofSeconds(5L), () -> !holder.isPinnedById(item.getId()));
                assertFalse(local.contains(item.getId()));
                assertEquals(0L, CacheFixture.rows(node, environment.namespace, item.getId()));
                assertEquals(0L, node.redis.getCommands().zcard(CacheFixture.redis(holder).getNamespace() + ":cache:expiry"));
            }
        }
    }

    @Test
    void independentJvmMemoryUpdateDoesNotWritePostgres() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open("parent", CacheFixture.ALL);

            try (final DatabaseEngine engine = node.engine) {
                final Holder holder = new Holder(node, environment.namespace, TenantScope.SHARED, CoherenceScope.DISTRIBUTED, LocalCachePolicy.HYBRID, CacheFixture.LONG, CacheFixture.LONG, Properties.class);
                final Item item = CacheFixture.item("memory-transfer");

                engine.registerHolder(holder);
                item.setMemory("initial");
                EngineIntegrationEnvironment.save(holder, item);

                final Item old = holder.findById(item.getId()).orElseThrow();
                holder.pin(old);

                final String initialVersion = rowVersion(node, environment.namespace, item.getId());
                final Storage<UUID, Item> local = CacheFixture.store(holder, Tier.LOCAL);

                assertEquals(0, node.postgres.getContext().fetchCount(DSL.table(DSL.name("information_schema", "columns")), DSL.field("table_name", String.class).eq(environment.namespace).and(DSL.field("column_name", String.class).eq("memory"))));
                assertEquals(item.getId(), holder.findByCondition(Properties.MEMORY, Condition.equalTo("initial"), Tier.LOCAL).orElseThrow().getId());

                remote(environment.namespace, item.getId(), "memory");
                EngineIntegrationEnvironment.await(Duration.ofSeconds(5L), () -> !local.contains(item.getId()));

                assertTrue(holder.isPinnedById(item.getId()));
                assertEquals("initial", old.getMemory());
                assertTrue(holder.findByCondition(Properties.MEMORY, Condition.equalTo("initial"), Tier.LOCAL).isEmpty());
                assertTrue(holder.findByCondition(Properties.MEMORY, Condition.equalTo("initial"), Tier.REDIS).isEmpty());
                assertEquals(item.getId(), holder.findByCondition(Properties.MEMORY, Condition.equalTo("peer value"), Tier.REDIS).orElseThrow().getId());
                assertEquals("peer value", holder.findById(item.getId()).orElseThrow().getMemory());
                assertEquals(item.getId(), holder.findByCondition(Properties.MEMORY, Condition.equalTo("peer value"), Tier.LOCAL).orElseThrow().getId());
                assertEquals("peer value", local.get(item.getId()).orElseThrow().getMemory());
                assertNull(holder.findById(item.getId(), Tier.POSTGRES).orElseThrow().getMemory());
                assertEquals(initialVersion, rowVersion(node, environment.namespace, item.getId()));
            }
        }
    }

    @Test
    void pinningOldSnapshotAfterRemoteInvalidationMustNotInstallOldState() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node writer = environment.open("writer", CacheFixture.ALL);
            final Node reader = environment.open("reader", CacheFixture.ALL);
            try (final DatabaseEngine writerEngine = writer.engine; final DatabaseEngine readerEngine = reader.engine) {
                final Holder source = CacheFixture.open(environment, writer, LocalCachePolicy.MANUAL, CacheFixture.LONG, CacheFixture.LONG);
                final Holder peer = CacheFixture.open(environment, reader, LocalCachePolicy.MANUAL, CacheFixture.LONG, CacheFixture.LONG);
                final Storage<UUID, Item> local = CacheFixture.store(peer, Tier.LOCAL);
                final Item item = CacheFixture.item("stale");

                EngineIntegrationEnvironment.save(source, item);
                final Item old = peer.findById(item.getId()).orElseThrow();
                peer.pin(old);
                EngineIntegrationEnvironment.update(source, item, updated -> updated.setCount(42));
                EngineIntegrationEnvironment.await(Duration.ofSeconds(5L), () -> !local.contains(item.getId()));
                assertEquals(42, CacheFixture.value(writer, environment.namespace, item.getId()));

                assertThrows(ConcurrentModificationException.class, () -> peer.pin(old));
                assertTrue(local.get(item.getId()).isEmpty(), "Pin reinstalled the invalidated snapshot in LOCAL");
                final Item fresh = peer.findById(item.getId()).orElseThrow();
                assertEquals(42, fresh.getCount());
                peer.pin(fresh);
                assertEquals(42, local.get(item.getId()).orElseThrow().getCount());
            }
        }
    }

    @Test
    void redisSnapshotDiscoveredAfterMissedInvalidationCanBePinned() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final AtomicReference<StatefulRedisPubSubConnection<String, byte[]>> subscription = new AtomicReference<>();
            final Node writer = environment.open("writer", CacheFixture.ALL);
            final Node reader = environment.open("reader", CacheFixture.ALL, original -> observeSubscription(original, subscription));
            try (final DatabaseEngine writerEngine = writer.engine; final DatabaseEngine readerEngine = reader.engine) {
                final Holder source = CacheFixture.open(environment, writer, LocalCachePolicy.HYBRID, CacheFixture.LONG, CacheFixture.LONG);
                final Holder peer = CacheFixture.open(environment, reader, LocalCachePolicy.HYBRID, CacheFixture.LONG, CacheFixture.LONG);
                final Storage<UUID, Item> local = CacheFixture.store(peer, Tier.LOCAL);
                final Item item = CacheFixture.item("missed-update");
                final String channel = "%s:coherence:0:%s".formatted(environment.namespace, item.getId());

                EngineIntegrationEnvironment.save(source, item);
                final Item old = peer.findById(item.getId()).orElseThrow();
                assertEquals(10, old.getCount());
                subscription.get().sync().unsubscribe(channel);
                EngineIntegrationEnvironment.update(source, item, updated -> updated.setCount(42));
                subscription.get().sync().subscribe(channel);
                assertEquals(10, local.get(item.getId()).orElseThrow().getCount());

                final Item fresh = peer.findById(item.getId()).orElseThrow();
                assertEquals(42, fresh.getCount());
                assertEquals(42, CacheFixture.value(writer, environment.namespace, item.getId()));
                stopCacheChecks(writerEngine);
                stopCacheChecks(readerEngine);
                final RoundSixPostgresRetryChecks.Borrows borrows = RoundSixPostgresRetryChecks.track(reader);
                assertEquals(42, CacheFixture.value(reader, environment.namespace, item.getId()));
                assertEquals(1, borrows.count(), "PostgreSQL checkout counter must detect a real query");
                borrows.reset();
                final long beforeProbe = redisCommands(writer);
                assertEquals("PONG", reader.redis.getCommands().ping());
                final long beforePin = redisCommands(writer);
                assertEquals(2L, beforePin - beforeProbe, "Redis command counter must detect the observer INFO and the reader PING");

                assertThrows(ConcurrentModificationException.class, () -> peer.pin(old));
                assertFalse(local.contains(item.getId()));
                peer.pin(fresh);
                assertEquals(0, borrows.count(), "Pinning checked out a PostgreSQL connection");
                assertEquals(1L, redisCommands(writer) - beforePin, "Only the observer INFO may increment the Redis total");
                assertEquals(42, local.get(item.getId()).orElseThrow().getCount());
            }
        }
    }

    @Test
    void pointLookupOverlappingReceivedInvalidationCannotRegisterItsRetiredSnapshot() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node writer = environment.open("point-source", CacheFixture.ALL);
            final Node reader = environment.open("point-peer", CacheFixture.ALL);
            try (final DatabaseEngine writerEngine = writer.engine; final DatabaseEngine readerEngine = reader.engine; final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
                final Holder source = CacheFixture.open(environment, writer, LocalCachePolicy.HYBRID, CacheFixture.LONG, CacheFixture.LONG);
                final Holder peer = CacheFixture.open(environment, reader, LocalCachePolicy.HYBRID, CacheFixture.LONG, CacheFixture.LONG);
                final Item item = CacheFixture.item("point-overlap");
                EngineIntegrationEnvironment.save(source, item);
                final Item initial = peer.findById(item.getId()).orElseThrow();
                final Storage<UUID, Item> local = CacheFixture.store(peer, Tier.LOCAL);
                assertTrue(local.contains(item.getId()));
                assertTrue(CacheFixture.pins(peer).contains(initial));

                final CountDownLatch captured = new CountDownLatch(1);
                final CountDownLatch resume = new CountDownLatch(1);
                pauseRedisRead(peer, captured, resume);
                final Future<Item> pending = executor.submit(() -> peer.findById(item.getId()).orElseThrow());
                try {
                    assertTrue(captured.await(10L, TimeUnit.SECONDS));
                    peer.expireLocal();
                    assertEquals(2L, TargetedRoutingTest.subscribers(reader, "%s:coherence:0:%s".formatted(environment.namespace, item.getId())));
                    EngineIntegrationEnvironment.update(source, item, entity -> entity.setCount(42));
                    EngineIntegrationEnvironment.await(Duration.ofSeconds(5L), () -> !local.contains(item.getId()));
                } finally {
                    resume.countDown();
                }
                final Item retired = pending.get(10L, TimeUnit.SECONDS);
                assertEquals(10, retired.getCount());
                assertThrows(ConcurrentModificationException.class, () -> peer.pin(retired));
                assertFalse(local.contains(item.getId()));
                final Item current = peer.findById(item.getId()).orElseThrow();
                peer.pin(current);
                assertEquals(42, local.get(item.getId()).orElseThrow().getCount());
                assertEquals(42, CacheFixture.value(writer, environment.namespace, item.getId()));
                assertEquals(0, RoundSixData.entries(peer, "keyLock", "lockMap"));
            }
        }
    }

    @Test
    void replacementReadOverlappingReceivedInvalidationCannotRegisterItsRetiredSnapshot() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final AtomicReference<StatefulRedisPubSubConnection<String, byte[]>> subscription = new AtomicReference<>();
            final Node writer = environment.open("replacement-source", CacheFixture.ALL);
            final Node reader = environment.open("replacement-peer", CacheFixture.ALL, original -> observeSubscription(original, subscription));
            try (final DatabaseEngine writerEngine = writer.engine; final DatabaseEngine readerEngine = reader.engine; final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
                final Holder source = CacheFixture.open(environment, writer, LocalCachePolicy.HYBRID, CacheFixture.LONG, CacheFixture.LONG);
                final Holder peer = CacheFixture.open(environment, reader, LocalCachePolicy.HYBRID, CacheFixture.LONG, CacheFixture.LONG);
                final Storage<UUID, Item> local = CacheFixture.store(peer, Tier.LOCAL);
                final Item item = CacheFixture.item("replacement-overlap");
                final String channel = "%s:coherence:0:%s".formatted(environment.namespace, item.getId());

                EngineIntegrationEnvironment.save(source, item);
                final Item initial = peer.findById(item.getId()).orElseThrow();
                assertEquals(10, initial.getCount());
                assertTrue(CacheFixture.pins(peer).contains(initial));
                subscription.get().sync().unsubscribe(channel);
                EngineIntegrationEnvironment.update(source, item, entity -> entity.setCount(42));
                subscription.get().sync().subscribe(channel);
                assertEquals(10, local.get(item.getId()).orElseThrow().getCount());

                final CountDownLatch captured = new CountDownLatch(1);
                final CountDownLatch resume = new CountDownLatch(1);
                pauseRedisRead(peer, captured, resume);
                final Future<Item> pending = executor.submit(() -> peer.findById(item.getId()).orElseThrow());
                try {
                    assertTrue(captured.await(10L, TimeUnit.SECONDS));
                    EngineIntegrationEnvironment.update(source, item, entity -> entity.setCount(84));
                    EngineIntegrationEnvironment.await(Duration.ofSeconds(5L), () -> !local.contains(item.getId()));
                    assertFalse(CacheFixture.pins(peer).contains(initial));
                    assertEquals(84, CacheFixture.value(writer, environment.namespace, item.getId()));
                    assertEquals(84, CacheFixture.redis(source).get(item.getId()).orElseThrow().getCount());
                } finally {
                    resume.countDown();
                }
                final Item retired = pending.get(10L, TimeUnit.SECONDS);
                assertEquals(42, retired.getCount());
                assertFalse(CacheFixture.pins(peer).contains(retired));
                assertThrows(ConcurrentModificationException.class, () -> peer.pin(retired));
                assertFalse(local.contains(item.getId()));

                final Item current = peer.findById(item.getId()).orElseThrow();
                assertEquals(84, current.getCount());
                assertTrue(CacheFixture.pins(peer).contains(current));
                peer.pin(current);
                assertEquals(84, local.get(item.getId()).orElseThrow().getCount());
            }
        }
    }

    private static void stopCacheChecks(final DatabaseEngine engine) throws ReflectiveOperationException, InterruptedException {
        final ScheduledExecutorService scheduler = CacheFixture.scheduler(engine, "cacheExpirationScheduler");
        scheduler.shutdown();
        assertTrue(scheduler.awaitTermination(5L, TimeUnit.SECONDS));
    }

    private static long redisCommands(final Node observer) {
        final String prefix = "total_commands_processed:";
        return observer.redis.getCommands().info("stats").lines()
                .filter(line -> line.startsWith(prefix))
                .mapToLong(line -> Long.parseLong(line.substring(prefix.length())))
                .findFirst()
                .orElseThrow();
    }

    private static void pauseRedisRead(final Holder peer, final CountDownLatch captured, final CountDownLatch resume) throws ReflectiveOperationException {
        final Field field = EntityHolder.class.getDeclaredField("expiringRedis");
        field.setAccessible(true);
        final Object delegate = field.get(peer);
        final AtomicBoolean first = new AtomicBoolean(true);

        field.set(peer, Proxy.newProxyInstance(ExpiringStorage.class.getClassLoader(), new Class<?>[]{ExpiringStorage.class}, (_, method, arguments) -> {
            try {
                final Object value = method.invoke(delegate, arguments);

                if (method.getName().equals("getAndRefresh") && first.getAndSet(false)) {
                    captured.countDown();
                    assertTrue(resume.await(15L, TimeUnit.SECONDS));
                }
                return value;
            } catch (final InvocationTargetException exception) {
                throw exception.getCause();
            }
        }));
    }

    @Test
    void authoritativeMissClearsPinAfterDroppedDeletionNotification() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final AtomicReference<StatefulRedisPubSubConnection<String, byte[]>> subscription = new AtomicReference<>();
            final Node writer = environment.open("writer", CacheFixture.ALL);
            final Node reader = environment.open("reader", CacheFixture.ALL, original -> observeSubscription(original, subscription));
            try (final DatabaseEngine writerEngine = writer.engine; final DatabaseEngine readerEngine = reader.engine) {
                final Holder source = CacheFixture.open(environment, writer, LocalCachePolicy.MANUAL, CacheFixture.LONG, CacheFixture.LONG);
                final Holder peer = CacheFixture.open(environment, reader, LocalCachePolicy.MANUAL, CacheFixture.LONG, CacheFixture.LONG);
                final Item item = CacheFixture.item("dropped");
                final String channel = "%s:coherence:0:%s".formatted(environment.namespace, item.getId());

                EngineIntegrationEnvironment.save(source, item);
                peer.pin(peer.findById(item.getId()).orElseThrow());
                subscription.get().sync().unsubscribe(channel);
                EngineIntegrationEnvironment.delete(source, item);
                subscription.get().sync().subscribe(channel);

                assertTrue(peer.isPinnedById(item.getId()));
                assertTrue(peer.findById(item.getId()).isEmpty());
                assertFalse(peer.isPinnedById(item.getId()));
                assertFalse(CacheFixture.store(peer, Tier.LOCAL).contains(item.getId()));
                assertEquals(0L, CacheFixture.rows(writer, environment.namespace, item.getId()));
            }
        }
    }

    static RedisDriver observeSubscription(final RedisDriver original, final AtomicReference<StatefulRedisPubSubConnection<String, byte[]>> subscription) {
        final RedisDriver driver = spy(original);
        doAnswer(invocation -> {
            @SuppressWarnings("unchecked") final StatefulRedisPubSubConnection<String, byte[]> connection = (StatefulRedisPubSubConnection<String, byte[]>) invocation.callRealMethod();
            subscription.set(connection);
            return connection;
        }).when(driver).openPubSub();

        return driver;
    }

    public static void main(final String[] arguments) throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open("child", CacheFixture.ALL);
            try (final DatabaseEngine engine = node.engine) {
                final Holder holder = new Holder(node, arguments[0], TenantScope.SHARED, CoherenceScope.DISTRIBUTED, LocalCachePolicy.MANUAL, CacheFixture.LONG, CacheFixture.LONG, arguments[2].equals("memory") ? Properties.class : CacheFixture.Fields.class);
                engine.registerHolder(holder);
                if (arguments[2].equals("expire")) {
                    final Path ready = Path.of(arguments[3]);
                    final Path start = Path.of(arguments[4]);
                    holder.expireRedis(() -> rendezvous(ready, start));
                    return;
                }
                final Item current = holder.findById(UUID.fromString(arguments[1])).orElseThrow();
                assertFalse(holder.isPinnedById(current.getId()));

                if (arguments[2].equals("delete")) {
                    EngineIntegrationEnvironment.delete(holder, current);
                } else if (arguments[2].equals("memory")) {
                    assertEquals("initial", current.getMemory());
                    EngineIntegrationEnvironment.update(holder, current, item -> item.setMemory("peer value"));
                } else {
                    EngineIntegrationEnvironment.update(holder, current, item -> item.setCount(42));
                }
            }
        }
    }

    private static String rowVersion(final Node node, final String table, final UUID id) {
        return node.postgres.getContext().fetchSingle("select xmin::text || ':' || revision::text from {0} where id = {1}", DSL.name("public", table), DSL.val(id)).get(0, String.class);
    }

    private static void remote(final String namespace, final UUID id, final String operation) throws Exception {
        final Process process = child(namespace, id, operation);
        try {
            assertTrue(process.waitFor(30L, TimeUnit.SECONDS), "Peer JVM timed out");
            assertEquals(0, process.exitValue());
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                assertTrue(process.waitFor(5L, TimeUnit.SECONDS));
            }
        }
    }

    static Process child(final String namespace, final UUID id, final String... operation) throws Exception {
        final Path java = ProcessHandle.current().info().command().map(Path::of).orElseThrow();
        final ProcessBuilder builder = new ProcessBuilder(java.toString(), "-Xmx192m", "-XX:ActiveProcessorCount=2", "-cp", System.getProperty("java.class.path"), CacheCoherenceTest.class.getName(), namespace, id.toString());
        builder.command().addAll(List.of(operation));

        return builder.inheritIO().start();
    }

    static boolean rendezvous(final Path ready, final Path other) {
        try {
            Files.createFile(ready);
            EngineIntegrationEnvironment.await(Duration.ofSeconds(20L), () -> Files.exists(other));
        } catch (final InterruptedException exception) {
            Thread.currentThread().interrupt();
            fail("Expiration barrier interrupted", exception);
        } catch (final IOException exception) {
            fail("Could not publish expiration barrier", exception);
        }
        return false;
    }
}