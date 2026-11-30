package me.trae.foundation.database.deep;

import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.Setter;
import lombok.experimental.UtilityClass;
import me.trae.foundation.database.api.entity.Entity;
import me.trae.foundation.database.api.key.EntityKey;
import me.trae.foundation.database.api.property.Property;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.api.write.Write;
import me.trae.foundation.database.api.write.WriteKind;
import me.trae.foundation.database.core.database.CoreDatabase;
import me.trae.foundation.database.core.settings.DatabaseSettings;
import me.trae.foundation.database.holder.context.HolderContextFactory;
import me.trae.foundation.database.holder.entity.EntityHolder;
import me.trae.foundation.database.postgres.driver.PostgresDriver;
import me.trae.foundation.database.postgres.driver.PostgresSettings;
import me.trae.foundation.database.postgres.repository.PostgresRepository;
import me.trae.foundation.database.redis.driver.RedisDriver;
import me.trae.foundation.database.redis.driver.RedisSettings;
import me.trae.foundation.database.tenant.TenantScope;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

public final class BufferedCountersTest extends RuntimeFixture {

    @Test
    void coalescesHotCountersAndKeepsOrdinaryWritesPostgresFirst() throws Exception {
        try (
                final StatsNode firstNode = new StatsNode(8);
                final StatsNode secondNode = new StatsNode(8)
        ) {
            final UUID id = firstNode.saveStats();
            secondNode.getStatsHolder().hold(id);

            final PlayerStats localStats = firstNode.getStatsHolder().get(id).orElseThrow();
            final PlayerStats remoteStats = secondNode.getStatsHolder().get(id).orElseThrow();
            final long version = firstNode.getStatsRepository().snapshot(id).orElseThrow().getVersion();

            IntStream.range(0, 50_000).parallel()
                    .forEach(_ -> assertTrue(firstNode.getStatsHolder().incrementBuffered(id, StatsProperty.BROKEN_BLOCK_COUNT, 1L)));
            assertTrue(firstNode.getStatsHolder().incrementBuffered(id, StatsProperty.PLACED_BLOCK_COUNT, 7L));

            assertEquals(50_000L, localStats.getBrokenBlockCount());
            assertEquals(7L, localStats.getPlacedBlockCount());
            assertEquals(0L, remoteStats.getBrokenBlockCount());
            assertEquals(0L, firstNode.getStatsRepository().findById(id).orElseThrow().getBrokenBlockCount());
            assertEquals("0", firstNode.getRedisDriver().getCommands().hget(statsPath(id), "broken_blocks"));

            final Item item = new Item(UUID.randomUUID());
            item.setName("account-%s".formatted(item.getId()));
            firstNode.getItemHolder().save(item);
            firstNode.getItemHolder().update(item, ItemProperty.VALUE, "rank-change");

            assertEquals("rank-change", firstNode.getItemHolder().getRepository().findById(item.getId()).orElseThrow().getValue());
            assertEquals("rank-change", firstNode.getRedisDriver().getCommands().hget("deep_items:committed:%s".formatted(item.getId()), "value"));
            assertTrue(firstNode.getCoreDatabase().getBatchQueue().keys().isEmpty());

            firstNode.getStatsHolder().release(id);
            firstNode.close();

            await(() -> {
                synchronized (secondNode.getStatsHolder().getWriter().state(id)) {
                    return remoteStats.getBrokenBlockCount() == 50_000L && remoteStats.getPlacedBlockCount() == 7L;
                }
            });

            assertSame(remoteStats, secondNode.getStatsHolder().get(id).orElseThrow());
            assertEquals(50_000L, secondNode.getStatsRepository().findById(id).orElseThrow().getBrokenBlockCount());
            assertEquals(7L, secondNode.getStatsRepository().findById(id).orElseThrow().getPlacedBlockCount());
            assertEquals(version + 1L, secondNode.getStatsRepository().snapshot(id).orElseThrow().getVersion());
            assertEquals("50000", secondNode.getRedisDriver().getCommands().hget(statsPath(id), "broken_blocks"));
        }
    }

    @Test
    void boundsPendingIdsAndSkipsDeletedPostgresRows() {
        try (
                final StatsNode firstNode = new StatsNode(1);
                final StatsNode secondNode = new StatsNode(1)
        ) {
            final UUID firstId = firstNode.saveStats();
            final UUID secondId = firstNode.saveStats();

            assertTrue(firstNode.getStatsHolder().incrementBuffered(firstId, StatsProperty.BROKEN_BLOCK_COUNT, 2L));
            assertTrue(firstNode.getStatsHolder().incrementBuffered(firstId, StatsProperty.BROKEN_BLOCK_COUNT, 3L));
            assertFalse(firstNode.getStatsHolder().incrementBuffered(secondId, StatsProperty.BROKEN_BLOCK_COUNT, 1L));
            assertFalse(firstNode.getStatsHolder().incrementBuffered(UUID.randomUUID(), StatsProperty.BROKEN_BLOCK_COUNT, 1L));
            assertEquals(0L, firstNode.getStatsHolder().get(secondId).orElseThrow().getBrokenBlockCount());

            secondNode.getStatsRepository().apply(new Write(
                    new EntityKey("deep_player_stats", null, firstId),
                    WriteKind.DELETE,
                    List.of(),
                    0L
            ));

            firstNode.close();

            assertEquals("5", secondNode.getRedisDriver().getCommands().hget(statsPath(firstId), "broken_blocks"));
            assertTrue(secondNode.getStatsRepository().findById(firstId).isEmpty());
        }
    }

    @Test
    void publishesWhilePostgresIsUnavailableAndLeavesNoRetryQueue() throws Exception {
        try (
                final StatsNode firstNode = new StatsNode(1);
                final StatsNode secondNode = new StatsNode(1)
        ) {
            final UUID id = firstNode.saveStats();
            secondNode.getStatsHolder().hold(id);

            firstNode.getPostgresDriver().disconnect();
            firstNode.getRedisDriver().disconnect();

            assertTrue(firstNode.getStatsHolder().incrementBuffered(id, StatsProperty.BROKEN_BLOCK_COUNT, 9L));

            firstNode.getRedisDriver().connect();
            firstNode.close();

            final PlayerStats remoteStats = secondNode.getStatsHolder().get(id).orElseThrow();
            await(() -> {
                synchronized (secondNode.getStatsHolder().getWriter().state(id)) {
                    return remoteStats.getBrokenBlockCount() == 9L;
                }
            });

            assertEquals(0L, secondNode.getStatsRepository().findById(id).orElseThrow().getBrokenBlockCount());
            assertTrue(firstNode.getCoreDatabase().getBatchQueue().keys().isEmpty());
        }
    }

    @Test
    void periodicFlushCombinesCountersAcrossInstances() throws Exception {
        try (
                final StatsNode firstNode = new StatsNode(8, Duration.ofMillis(75L));
                final StatsNode secondNode = new StatsNode(8, Duration.ofMillis(75L))
        ) {
            final UUID id = firstNode.saveStats();
            secondNode.getStatsHolder().hold(id);

            final PlayerStats firstStats = firstNode.getStatsHolder().get(id).orElseThrow();
            final PlayerStats secondStats = secondNode.getStatsHolder().get(id).orElseThrow();

            IntStream.range(0, 10_000).parallel().forEach(index -> {
                final StatsHolder statsHolder = index % 2 == 0 ? firstNode.getStatsHolder() : secondNode.getStatsHolder();

                assertTrue(statsHolder.incrementBuffered(id, StatsProperty.BROKEN_BLOCK_COUNT, 1L));
            });

            await(() -> firstNode.getStatsRepository().findById(id).orElseThrow().getBrokenBlockCount() == 10_000L);
            await(() -> count(firstNode.getStatsHolder(), firstStats) == 10_000L && count(secondNode.getStatsHolder(), secondStats) == 10_000L);

            assertEquals("10000", firstNode.getRedisDriver().getCommands().hget(statsPath(id), "broken_blocks"));
        }
    }

    private static long count(final StatsHolder statsHolder, final PlayerStats playerStats) {
        synchronized (statsHolder.getWriter().state(playerStats.getId())) {
            return playerStats.getBrokenBlockCount();
        }
    }

    private static String statsPath(final UUID id) {
        return "deep_player_stats:%s".formatted(id);
    }

    @EqualsAndHashCode(onlyExplicitlyIncluded = true)
    @RequiredArgsConstructor
    @Getter
    @Setter
    public static final class PlayerStats implements Entity {

        @EqualsAndHashCode.Include
        private final UUID id;

        private Long brokenBlockCount = 0L, placedBlockCount = 0L;
    }

    @UtilityClass
    public static final class StatsProperty {

        public static final Property<PlayerStats, Long> BROKEN_BLOCK_COUNT = Property.persistent(
                PlayerStats.class,
                "broken_blocks",
                Long.class,
                PlayerStats::getBrokenBlockCount,
                PlayerStats::setBrokenBlockCount
        );
        public static final Property<PlayerStats, Long> PLACED_BLOCK_COUNT = Property.persistent(
                PlayerStats.class,
                "placed_blocks",
                Long.class,
                PlayerStats::getPlacedBlockCount,
                PlayerStats::setPlacedBlockCount
        );
    }

    private static final class StatsRepository extends PostgresRepository<PlayerStats> {

        private StatsRepository(final PostgresDriver postgresDriver, final TenantScope tenantScope) {
            super(PlayerStats.class, "deep_player_stats", postgresDriver, tenantScope, StatsProperty.class);
        }
    }

    private static final class StatsHolder extends EntityHolder<PlayerStats, StatsRepository> {

        private StatsHolder(final StatsRepository statsRepository, final HolderContextFactory contextFactory, final Duration interval, final int limit) {
            super(PlayerStats.class, statsRepository, contextFactory, Tier.ALL, interval, limit, StatsProperty.class);
        }
    }

    @Getter
    private static final class StatsNode implements AutoCloseable {

        private final PostgresDriver postgresDriver;
        private final RedisDriver redisDriver;
        private final CoreDatabase coreDatabase;
        private final ItemHolder itemHolder;
        private final StatsRepository statsRepository;
        private final StatsHolder statsHolder;

        private StatsNode(final int limit) {
            this(limit, Duration.ofHours(1L));
        }

        private StatsNode(final int limit, final Duration interval) {
            this.postgresDriver = new PostgresDriver(new PostgresSettings(
                    POSTGRES.getHost(),
                    POSTGRES.getMappedPort(5432),
                    "deep",
                    "deep",
                    "deep",
                    4
            ));
            this.redisDriver = new RedisDriver(new RedisSettings(REDIS.getHost(), REDIS.getMappedPort(6379), null, 0, Duration.ofSeconds(3L)));

            final DatabaseSettings databaseSettings = new DatabaseSettings(
                    Tier.ALL,
                    null,
                    Duration.ofMinutes(5L),
                    Duration.ofMillis(100L),
                    Duration.ofSeconds(1L),
                    Duration.ofSeconds(5L),
                    Duration.ofSeconds(2L),
                    Duration.ZERO,
                    0,
                    0
            ).withPostgresFirst();

            this.coreDatabase = new CoreDatabase(databaseSettings, this.postgresDriver, this.redisDriver);
            this.itemHolder = new AllBean(new ItemRepository(this.postgresDriver, this.coreDatabase.getTenantScope()), this.coreDatabase.getContextFactory());
            this.statsRepository = new StatsRepository(this.postgresDriver, this.coreDatabase.getTenantScope());
            this.statsHolder = new StatsHolder(this.statsRepository, this.coreDatabase.getContextFactory(), interval, limit);
            this.coreDatabase.start();
        }

        private UUID saveStats() {
            final UUID id = UUID.randomUUID();
            this.statsHolder.save(new PlayerStats(id));
            this.statsHolder.hold(id);

            return id;
        }

        @Override
        public void close() {
            this.coreDatabase.stop();
        }
    }
}