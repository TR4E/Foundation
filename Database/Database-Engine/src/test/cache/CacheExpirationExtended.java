package me.trae.foundation.database.engine.integration;

import io.lettuce.core.codec.ByteArrayCodec;
import io.lettuce.core.codec.RedisCodec;
import io.lettuce.core.codec.StringCodec;
import io.lettuce.core.output.IntegerListOutput;
import io.lettuce.core.protocol.CommandArgs;
import me.trae.foundation.database.api.cache.LocalCachePolicy;
import me.trae.foundation.database.api.storage.ExpiringStorage;
import me.trae.foundation.database.api.storage.Storage;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.engine.DatabaseEngine;
import me.trae.foundation.database.engine.holder.EntityHolder;
import me.trae.foundation.database.engine.integration.CacheFixture.Holder;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Item;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Node;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

public final class CacheExpirationExtended {

    public static void main(final String[] arguments) throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open("extended", CacheFixture.ALL);
            try (final DatabaseEngine engine = node.engine) {
                if (arguments[0].equals("defaults")) {
                    defaults(environment, node, arguments.length == 2 && arguments[1].equals("short"));
                } else if (arguments[0].equals("backlog")) {
                    backlog(environment, node);
                } else if (arguments[0].equals("redis-restart")) {
                    redisRestart(environment, node);
                } else {
                    throw new IllegalArgumentException(arguments[0]);
                }
            }
        }
    }

    private static void redisRestart(final EngineIntegrationEnvironment environment, final Node node) throws Exception {
        assertNotNull(System.getenv("FOUNDATION_RUN_OWNER"));
        final String container = System.getenv("FOUNDATION_TEST_REDIS_CONTAINER");
        final int port = Integer.parseInt(System.getenv("FOUNDATION_TEST_REDIS_PORT"));
        assertNotNull(container);

        final Holder holder = CacheFixture.open(environment, node, LocalCachePolicy.AUTOMATIC, CacheFixture.SHORT, CacheFixture.LONG);
        final ExpiringStorage<UUID, Item> redis = CacheFixture.redis(holder);
        final Item item = CacheFixture.item("durable-deadline");
        final String key = redis.getNamespace() + ":cache:expiry";
        EngineIntegrationEnvironment.save(holder, item);
        final double deadline = node.redis.getCommands().zrangeWithScores(key, 0, -1).getFirst().getScore();
        final RedisCodec<String, byte[]> codec = RedisCodec.of(StringCodec.UTF8, ByteArrayCodec.INSTANCE);
        final List<Long> fsynced = node.redis.getCommands().dispatch(() -> "WAITAOF".getBytes(StandardCharsets.US_ASCII), new IntegerListOutput<>(codec), new CommandArgs<>(codec).add(1).add(0).add(2200));
        assertEquals(1L, fsynced.getFirst());
        RoundSixFaults.command("kill", "--signal", "KILL", "--", container);

        try {
            assertFalse(RoundSixFaults.speaksBackend(port, true));
            final RuntimeException unavailable = assertThrows(RuntimeException.class, () -> holder.expireRedis(() -> false));
            System.out.printf("redis_expiration_unavailable,%s%n", unavailable.getClass().getName());
        } finally {
            RoundSixFaults.command("start", "--", container);
        }
        RoundSixFaults.awaitBackend(node, true);
        assertEquals(deadline, node.redis.getCommands().zrangeWithScores(key, 0, -1).getFirst().getScore());
        assertEquals(10, redis.getAndRefresh(item.getId(), 1L).orElseThrow().getCount());
        EngineIntegrationEnvironment.await(Duration.ofSeconds(5L), () -> redis.isExpired(item.getId()));
        holder.expireRedis(() -> false);
        assertEquals(0L, node.redis.getCommands().zcard(key));
        assertFalse(redis.contains(item.getId()));
        assertEquals(10, holder.findById(item.getId()).orElseThrow().getCount());
        assertTrue(redis.contains(item.getId()));
        System.out.printf("redis_restart_deadline,%.0f,PASS%n", deadline);
    }

    private static void defaults(final EngineIntegrationEnvironment environment, final Node node, final boolean shortened) throws Exception {
        final Holder defaults = new Holder(node, environment.namespace);
        assertEquals(Duration.ofMinutes(5L), defaults.getLocalCacheTTL());
        assertEquals(Duration.ofMinutes(10L), defaults.getRedisCacheTTL());

        if (shortened) {
            defaults.closeCoherence();
        }

        final Holder holder = shortened ? CacheFixture.open(environment, node, LocalCachePolicy.AUTOMATIC, Duration.ofSeconds(2L), Duration.ofSeconds(12L)) : defaults;
        final Storage<UUID, Item> local = CacheFixture.store(holder, Tier.LOCAL);
        final ExpiringStorage<UUID, Item> redis = CacheFixture.redis(holder);
        final Item item = CacheFixture.item("default");

        if (!shortened) {
            node.engine.registerHolder(holder);
        }

        final long starting = System.nanoTime();

        EngineIntegrationEnvironment.save(holder, item);
        final long saved = System.nanoTime();
        assertTrue(local.contains(item.getId()));
        assertTrue(redis.contains(item.getId()));
        Thread.sleep(Math.max(0L, TimeUnit.NANOSECONDS.toMillis(starting + holder.getLocalCacheTTL().minusSeconds(1L).toNanos() - System.nanoTime())));
        assertTrue(local.contains(item.getId()));
        EngineIntegrationEnvironment.await(Duration.ofSeconds(35L), () -> !local.contains(item.getId()));
        final long localElapsed = System.nanoTime() - starting;
        assertTrue(localElapsed >= holder.getLocalCacheTTL().toNanos());
        assertTrue(redis.contains(item.getId()));
        Thread.sleep(Math.max(0L, TimeUnit.NANOSECONDS.toMillis(starting + holder.getRedisCacheTTL().minusSeconds(1L).toNanos() - System.nanoTime())));
        assertTrue(redis.contains(item.getId()));
        EngineIntegrationEnvironment.await(Duration.ofSeconds(35L), () -> !redis.contains(item.getId()));
        final long redisElapsed = System.nanoTime() - starting;
        assertTrue(redisElapsed >= holder.getRedisCacheTTL().toNanos());
        assertEquals(1L, CacheFixture.rows(node, environment.namespace, item.getId()));
        System.out.printf("default_expiry,setup_ms,local_ms,redis_ms%n%s,%d,%d,%d%n", shortened ? "SHORT_DEFAULTS" : "DEFAULTS", TimeUnit.NANOSECONDS.toMillis(saved - starting), TimeUnit.NANOSECONDS.toMillis(localElapsed), TimeUnit.NANOSECONDS.toMillis(redisElapsed));
    }

    private static void backlog(final EngineIntegrationEnvironment environment, final Node node) throws Exception {
        final Holder holder = CacheFixture.open(environment, node, LocalCachePolicy.AUTOMATIC, CacheFixture.SHORT, CacheFixture.SHORT);
        final ExpiringStorage<UUID, Item> redis = CacheFixture.redis(holder);
        final String expiry = redis.getNamespace() + ":cache:expiry";
        CacheFixture.scheduler(node.engine, "cacheExpirationScheduler").shutdown();

        for (int index = 0; index < 1025; index++) {
            EngineIntegrationEnvironment.save(holder, CacheFixture.item("item-%d".formatted(index)));
        }
        EngineIntegrationEnvironment.await(Duration.ofSeconds(5L), () -> redis.findExpired(1025).size() == 1025);
        assertEquals(1025L, node.redis.getCommands().zcard(expiry));
        final long start = System.nanoTime();

        holder.expireRedis(() -> false);
        assertEquals(1L, node.redis.getCommands().zcard(expiry));
        holder.expireRedis(() -> false);
        holder.expireLocal();
        assertEquals(0L, node.redis.getCommands().zcard(expiry));
        assertEquals(0L, redis.size());
        assertEquals(0L, CacheFixture.store(holder, Tier.LOCAL).size());
        assertEquals(0, RoundSixData.localIndexKeys(holder, "uniqueIndexMap"));
        assertEquals(0, RoundSixData.localIndexKeys(holder, "groupIndexMap"));
        assertEquals(0, RoundSixData.entries(holder, "keyLock", "lockMap"));
        assertEquals(0, RoundSixData.entries(holder, "inFlight", "operationMap"));
        assertTrue(Map.class.cast(RoundSixData.field(EntityHolder.class, holder, "localAccessMap")).isEmpty());
        assertEquals(1025L, CacheFixture.store(holder, Tier.POSTGRES).size());
        System.out.printf("cache_backlog,entities,drain_ms%nBACKLOG,1025,%d%n", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
    }
}
