package me.trae.foundation.database.engine.integration;

import me.trae.foundation.database.api.cache.LocalCachePolicy;
import me.trae.foundation.database.api.storage.ExpiringStorage;
import me.trae.foundation.database.api.storage.IndexStorage;
import me.trae.foundation.database.api.storage.Storage;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.engine.DatabaseEngine;
import me.trae.foundation.database.engine.integration.CacheFixture.Holder;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Item;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Node;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

final class RedisCacheTest {

    @Test
    void sharedDeadlineRefreshAndExpirationPreservePostgresOwnership() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node writer = environment.open("writer", CacheFixture.ALL);
            final Node reader = environment.open("reader", CacheFixture.ALL);
            try (final DatabaseEngine writerEngine = writer.engine; final DatabaseEngine readerEngine = reader.engine) {
                final Duration ttl = Duration.ofSeconds(2L);
                final Holder holder = CacheFixture.open(environment, writer, LocalCachePolicy.AUTOMATIC, CacheFixture.SHORT, ttl);
                final Holder peer = CacheFixture.open(environment, reader, LocalCachePolicy.AUTOMATIC, CacheFixture.SHORT, ttl);
                final Item item = CacheFixture.item("unique");
                final ExpiringStorage<UUID, Item> redis = CacheFixture.redis(holder);
                final String expiry = redis.getNamespace() + ":cache:expiry";
                final Storage<String, UUID> unique = writerEngine.getStorageProvider(Tier.REDIS).create(environment.namespace + ":index:code", TenantScope.SHARED);
                final IndexStorage group = writerEngine.getStorageProvider(Tier.REDIS).createIndex(environment.namespace + ":index:category", TenantScope.SHARED);
                final long before = serverTime(writer);

                EngineIntegrationEnvironment.save(holder, item);
                final double first = writer.redis.getCommands().zrangeWithScores(expiry, 0, -1).getFirst().getScore();
                assertTrue(first >= before + ttl.toMillis());
                assertTrue(first <= serverTime(writer) + ttl.toMillis());
                assertTrue(redis.contains(item.getId()));

                Thread.sleep(40L);
                assertEquals(item.getId(), peer.findById(item.getId(), Tier.REDIS).orElseThrow().getId());
                final double refreshed = writer.redis.getCommands().zrangeWithScores(expiry, 0, -1).getFirst().getScore();
                assertTrue(refreshed > first);
                assertFalse(redis.isExpired(item.getId()));
                EngineIntegrationEnvironment.await(Duration.ofSeconds(5L), () -> redis.isExpired(item.getId()));

                try (final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
                    final Future<?> a = executor.submit(() -> holder.expireRedis(() -> false));
                    final Future<?> b = executor.submit(() -> peer.expireRedis(() -> false));
                    a.get(15L, TimeUnit.SECONDS);
                    b.get(15L, TimeUnit.SECONDS);
                }
                assertEquals(0L, writer.redis.getCommands().zcard(expiry));
                assertFalse(redis.contains(item.getId()));
                assertTrue(unique.get("code:unique").isEmpty());
                assertTrue(group.get(item.getGroup()).isEmpty());
                assertEquals(1L, CacheFixture.rows(writer, environment.namespace, item.getId()));

                final Item duplicate = CacheFixture.item("unique");
                holder.save(duplicate, () -> fail("Duplicate committed after cache expiry"), failure -> assertNotNull(failure));
                assertEquals(0L, CacheFixture.rows(writer, environment.namespace, duplicate.getId()));
                assertEquals(1, peer.findAllByProperty(Properties.GROUP, item.getGroup()).size());
                assertFalse(CacheFixture.store(peer, Tier.LOCAL).contains(item.getId()));
                assertFalse(CacheFixture.redis(peer).contains(item.getId()));
                assertEquals(item.getId(), peer.findById(item.getId()).orElseThrow().getId());
                assertTrue(CacheFixture.store(peer, Tier.LOCAL).contains(item.getId()));
                assertEquals(item.getId(), unique.get("code:unique").orElseThrow());
                assertEquals(Set.of(item.getId()), group.get(item.getGroup()));

                EngineIntegrationEnvironment.update(holder, item, updated -> updated.setCode("changed"));
                assertTrue(unique.get("code:unique").isEmpty());
                assertEquals(item.getId(), unique.get("code:changed").orElseThrow());
                EngineIntegrationEnvironment.delete(holder, item);
                assertEquals(0L, writer.redis.getCommands().zcard(expiry));
                assertTrue(unique.get("code:changed").isEmpty());
                assertEquals(0L, CacheFixture.rows(writer, environment.namespace, item.getId()));
            }
        }
    }

    @Test
    void pendingDeltasSurviveBothCacheExpirations() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open("pending", CacheFixture.ALL);
            try (final DatabaseEngine engine = node.engine) {
                final Holder holder = CacheFixture.open(environment, node, LocalCachePolicy.AUTOMATIC, CacheFixture.SHORT, CacheFixture.SHORT);
                final Item item = CacheFixture.item("counter");
                final ExpiringStorage<UUID, Item> redis = CacheFixture.redis(holder);
                CacheFixture.scheduler(engine, "bufferedMutationScheduler").shutdown();

                EngineIntegrationEnvironment.save(holder, item);
                holder.incrementBuffered(item, Properties.COUNT, 9);
                holder.decrementBuffered(item, Properties.COUNT, 2);
                EngineIntegrationEnvironment.await(Duration.ofSeconds(5L), () -> redis.isExpired(item.getId()));
                holder.expireRedis(() -> false);
                holder.expireLocal();
                assertFalse(redis.contains(item.getId()));
                assertFalse(CacheFixture.store(holder, Tier.LOCAL).contains(item.getId()));
                assertEquals(10, CacheFixture.value(node, environment.namespace, item.getId()));
                assertTrue(holder.hasBufferedMutations());

                holder.flushBufferedMutations();
                holder.flushBufferedMutations();
                assertFalse(holder.hasBufferedMutations());
                assertTrue(holder.getFailedBufferedMutations().isEmpty());
                assertEquals(17, CacheFixture.value(node, environment.namespace, item.getId()));
                assertEquals(17, redis.get(item.getId()).orElseThrow().getCount());
            }
        }
    }

    @Test
    void expirationRechecksCandidatesAfterRefreshUpdateAndDelete() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open("race", CacheFixture.ALL);
            try (final DatabaseEngine engine = node.engine) {
                final Holder holder = CacheFixture.open(environment, node, LocalCachePolicy.AUTOMATIC, CacheFixture.SHORT, CacheFixture.SHORT);
                final ExpiringStorage<UUID, Item> redis = CacheFixture.redis(holder);
                final Item item = CacheFixture.item("race");
                CacheFixture.scheduler(engine, "cacheExpirationScheduler").shutdown();
                EngineIntegrationEnvironment.save(holder, item);

                EngineIntegrationEnvironment.await(Duration.ofSeconds(5L), () -> redis.isExpired(item.getId()));
                final AtomicInteger candidates = new AtomicInteger(0);
                holder.expireRedis(() -> {
                    candidates.incrementAndGet();
                    assertTrue(redis.getAndRefresh(item.getId(), 10_000L).isEmpty());
                    assertEquals(10, holder.findById(item.getId()).orElseThrow().getCount());
                    assertEquals(10, redis.getAndRefresh(item.getId(), 10_000L).orElseThrow().getCount());
                    return false;
                });
                assertEquals(1, candidates.get());
                assertTrue(redis.contains(item.getId()));
                assertFalse(redis.isExpired(item.getId()));

                redis.getAndRefresh(item.getId(), 1L);
                EngineIntegrationEnvironment.await(Duration.ofSeconds(5L), () -> redis.isExpired(item.getId()));
                holder.expireRedis(() -> {
                    candidates.incrementAndGet();
                    EngineIntegrationEnvironment.update(holder, item, updated -> updated.setCount(21));
                    redis.getAndRefresh(item.getId(), 10_000L);
                    return false;
                });
                assertEquals(2, candidates.get());
                assertEquals(21, redis.get(item.getId()).orElseThrow().getCount());
                assertEquals(21, CacheFixture.value(node, environment.namespace, item.getId()));

                redis.getAndRefresh(item.getId(), 1L);
                EngineIntegrationEnvironment.await(Duration.ofSeconds(5L), () -> redis.isExpired(item.getId()));
                holder.expireRedis(() -> {
                    candidates.incrementAndGet();
                    EngineIntegrationEnvironment.delete(holder, item);
                    return false;
                });
                assertEquals(3, candidates.get());
                assertFalse(redis.contains(item.getId()));
                assertEquals(0L, node.redis.getCommands().zcard(redis.getNamespace() + ":cache:expiry"));
                assertEquals(0L, CacheFixture.rows(node, environment.namespace, item.getId()));
            }
        }
    }

    @Test
    void failedLockCheckoutLeavesExpiryRecoverable() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open("pool", CacheFixture.ALL);
            try (final DatabaseEngine engine = node.engine) {
                final Holder holder = CacheFixture.open(environment, node, LocalCachePolicy.AUTOMATIC, CacheFixture.SHORT, CacheFixture.SHORT);
                final Item item = CacheFixture.item("pool");
                final ExpiringStorage<UUID, Item> redis = CacheFixture.redis(holder);
                final RoundSixPostgresRetryChecks.Borrows borrows = RoundSixPostgresRetryChecks.track(node);
                CacheFixture.scheduler(engine, "cacheExpirationScheduler").shutdown();
                EngineIntegrationEnvironment.save(holder, item);
                EngineIntegrationEnvironment.await(Duration.ofSeconds(5L), () -> redis.isExpired(item.getId()));

                try (final Connection first = borrows.acquire(); final Connection second = borrows.acquire(); final Connection third = borrows.acquire(); final Connection fourth = borrows.acquire()) {
                    assertThrows(org.jooq.exception.DataAccessException.class, () -> holder.expireRedis(() -> false));
                    assertTrue(redis.contains(item.getId()));
                    assertTrue(redis.isExpired(item.getId()));
                }
                holder.expireRedis(() -> false);
                assertFalse(redis.contains(item.getId()));
                assertTrue(redis.findExpired(1).isEmpty());
                assertEquals(0, RoundSixData.entries(holder, "keyLock", "lockMap"));
                assertEquals(1L, CacheFixture.rows(node, environment.namespace, item.getId()));
            }
        }
    }

    @Test
    void twoJvmsCanClaimTheSameExpirationCandidateSafely(@TempDir final Path signals) throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open("parent", CacheFixture.ALL);
            try (final DatabaseEngine engine = node.engine) {
                final Holder holder = CacheFixture.open(environment, node, LocalCachePolicy.AUTOMATIC, CacheFixture.SHORT, CacheFixture.SHORT);
                final ExpiringStorage<UUID, Item> redis = CacheFixture.redis(holder);
                final Item item = CacheFixture.item("two-jvms");
                final Path parent = signals.resolve("parent");
                final Path peer = signals.resolve("peer");
                CacheFixture.scheduler(engine, "cacheExpirationScheduler").shutdown();
                EngineIntegrationEnvironment.save(holder, item);
                EngineIntegrationEnvironment.await(Duration.ofSeconds(5L), () -> redis.isExpired(item.getId()));

                final Process child = CacheCoherenceTest.child(environment.namespace, item.getId(), "expire", peer.toString(), parent.toString());
                try {
                    holder.expireRedis(() -> CacheCoherenceTest.rendezvous(parent, peer));
                    assertTrue(child.waitFor(30L, TimeUnit.SECONDS));
                    assertEquals(0, child.exitValue());
                } finally {
                    if (child.isAlive()) {
                        child.destroyForcibly();
                        assertTrue(child.waitFor(5L, TimeUnit.SECONDS));
                    }
                }
                assertFalse(redis.contains(item.getId()));
                assertEquals(0L, node.redis.getCommands().zcard(redis.getNamespace() + ":cache:expiry"));
                assertEquals(1L, CacheFixture.rows(node, environment.namespace, item.getId()));
                assertEquals(10, holder.findById(item.getId()).orElseThrow().getCount());
            }
        }
    }

    @Test
    void groupLookupRetainsAllMatchesAndReportsPoolBorrows() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node writer = environment.open("writer", CacheFixture.ALL);
            final Node reader = environment.open("reader", CacheFixture.ALL);
            try (final DatabaseEngine writerEngine = writer.engine; final DatabaseEngine readerEngine = reader.engine) {
                final Holder source = CacheFixture.open(environment, writer, LocalCachePolicy.AUTOMATIC, CacheFixture.LONG, CacheFixture.LONG);
                final Holder peer = CacheFixture.open(environment, reader, LocalCachePolicy.AUTOMATIC, CacheFixture.LONG, CacheFixture.LONG);
                final RoundSixPostgresRetryChecks.Borrows borrows = RoundSixPostgresRetryChecks.track(reader);
                final int size = 32;

                for (int index = 0; index < size; index++) {
                    EngineIntegrationEnvironment.save(source, CacheFixture.item("group-%d".formatted(index)));
                }
                borrows.reset();
                assertEquals(size, peer.findAllByProperty(Properties.GROUP, "group", Tier.POSTGRES).size());
                final int postgresOnly = borrows.count();

                borrows.reset();
                assertEquals(size, peer.findAllByProperty(Properties.GROUP, "group").size());
                final int allTiers = borrows.count();
                assertEquals(1, postgresOnly);
                assertEquals(1, allTiers);
                assertEquals(0L, CacheFixture.store(peer, Tier.LOCAL).size());
                assertEquals(size, CacheFixture.store(peer, Tier.POSTGRES).size());
                System.out.printf("group_pool_borrows,%d,%d,%d%n", size, postgresOnly, allTiers);
            }
        }
    }

    private static long serverTime(final Node node) {
        final List<byte[]> time = node.redis.getCommands().time();

        return Long.parseLong(new String(time.getFirst(), StandardCharsets.US_ASCII)) * 1000L + Long.parseLong(new String(time.getLast(), StandardCharsets.US_ASCII)) / 1000L;
    }
}